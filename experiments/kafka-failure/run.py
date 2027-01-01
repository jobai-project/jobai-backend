"""Kafka 장애 실험 실행기.  python run.py --label before --kind pilot --reps 1 --parallel 3 [--exp E0,E1]

실행마다 kexp-s<n>-* 컨테이너와 내부망을 새로 만들고 끝나면 그것만 지운다.
"""
import argparse, base64, hashlib, hmac, json, os, queue, subprocess, sys, threading, time, urllib.request
from pathlib import Path
HERE = Path(__file__).resolve().parent
OUT = HERE / "results"
ADMIN, SECRET = "exp-admin@example.invalid", "kafka-failure-experiment-secret-01"
TOPIC = "jobai.scoring.request"
SPECS = ",".join(p.stem for p in (HERE.parents[1] / "src/main/resources/specs").glob("*.yaml"))
# N: 공고 수, public: 공기업 공고 수
EXPS = {"E0": dict(n=600), "E1": dict(n=600), "E2a": dict(n=600), "E2b": dict(n=60), "E3": dict(n=600), "E4": dict(n=600),
        "P1": dict(n=60), "P2": dict(n=5), "P3": dict(n=12), "P4": dict(n=120, public=5)}
SMOKE = {"SMOKE": dict(n=12, public=1)}   # 환경 확인용. 실험 아님
QUIET, LIMIT = 60, 600


def sh(*a, check=True, inp=None, timeout=90):
    r = subprocess.run(a, input=inp, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout)
    if check and r.returncode: raise RuntimeError(f"{' '.join(a[:6])}: {r.stderr.strip()[-500:]}")
    return r.stdout.strip()


def jwt():
    b = lambda x: base64.urlsafe_b64encode(x).rstrip(b"=")
    t = int(time.time()); h = b(b'{"alg":"HS256"}') + b"." + b(json.dumps({"sub": ADMIN, "iat": t - 60, "exp": t + 10800}).encode())
    return (h + b"." + b(hmac.new(SECRET.encode(), h, hashlib.sha256).digest())).decode()


class Invalid(Exception): pass


class Stack:
    def __init__(self, i, label): self.p = f"kexp-s{i}"; self.port = 19100 + i; self.label = label; self.tok = jwt()
    def c(self, n): return f"{self.p}-{n}"
    def run(self, name, *a, nets=("in",), alias=None):
        sh("docker", "run", "-d", "--name", self.c(name), "--label", "kexp=1", "--network", self.c("in"),
           "--network-alias", alias or name, *a)
    def down(self):
        for n in ("app", "kafka", "redis", "db", "lab"): sh("docker", "rm", "-f", "-v", self.c(n), check=False)
        for n in ("in", "out"): sh("docker", "network", "rm", self.c(n), check=False)
    def up(self):
        self.down()
        sh("docker", "network", "create", "--internal", "--label", "kexp=1", self.c("in"))
        sh("docker", "network", "create", "--label", "kexp=1", self.c("out"))
        self.run("db", "-e", "POSTGRES_DB=jobai", "-e", "POSTGRES_PASSWORD=exp", "-m", "512m", "pgvector/pgvector:pg17")
        self.run("redis", "-m", "128m", "redis:7-alpine")
        self.run("kafka", "-m", "900m", *sum((["-e", e] for e in [
            "KAFKA_NODE_ID=1", "KAFKA_PROCESS_ROLES=broker,controller", "KAFKA_LISTENERS=PLAINTEXT://:9092,CONTROLLER://:9093",
            "KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://kafka:9092", "KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER",
            "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT",
            "KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093", "CLUSTER_ID=MkU3OEVBNTcwNTJENDM2Qk",
            "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1", "KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1",
            "KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1", "KAFKA_MESSAGE_MAX_BYTES=1048576", "KAFKA_HEAP_OPTS=-Xms256m -Xmx384m"]), []),
            "confluentinc/cp-kafka:7.7.0")
        # 밖으로 포트를 여는 것은 보조 서버뿐이다. 앱은 내부망에만 있다.
        sh("docker", "create", "--name", self.c("lab"), "--label", "kexp=1", "--network", self.c("out"),
           "-p", f"127.0.0.1:{self.port}:9000", "python:3.12-alpine", "python", "-u", "/lab.py")
        sh("docker", "cp", str(HERE / "lab.py"), self.c("lab") + ":/lab.py")
        sh("docker", "network", "connect", "--alias", "lab", self.c("in"), self.c("lab")); sh("docker", "start", self.c("lab"))
        self.wait(lambda: "ok" in sh("docker", "exec", self.c("kafka"), "bash", "-c", "kafka-topics --bootstrap-server kafka:9092 --list >/dev/null 2>&1 && echo ok", check=False), 60, "kafka")
        self.wait(lambda: self.sql("select 1") == "1", 40, "db")
        self.run("app", "-m", "1400m", *sum((["-e", e] for e in [
            "SPRING_PROFILES_ACTIVE=local,kafka", "POSTGRES_HOST=db", "POSTGRES_PORT=5432", "POSTGRES_DB=jobai", "POSTGRES_USER=postgres",
            "POSTGRES_PASSWORD=exp", "REDIS_HOST=lab", "REDIS_PORT=6379", "KAFKA_BOOTSTRAP_SERVERS=kafka:9092",
            "AI_SERVER_BASE_URL=http://lab:8001", "API_DATA_GO_KR_BASE_URL=http://lab:8001", f"JWT_SECRET={SECRET}",
            f"APP_AUTH_ADMIN_EMAILS={ADMIN}", "ANTHROPIC_API_KEY=dummy", "OPENAI_API_KEY=dummy", "SES_FROM_EMAIL=",
            "AWS_REGION=ap-northeast-2", "AWS_ACCESS_KEY_ID=dummy", "AWS_SECRET_ACCESS_KEY=dummy", "AWS_EC2_METADATA_DISABLED=true",
            "PUBLIC_JOB_SYNC_ENABLED=false", "DAILY_SCHEDULER_CRON=-", "TECHCARD_SCHEDULER_CRON=-",
            f"DAILY_SCHEDULER_EXCLUDE_COMPANIES={SPECS}", "SPRING_JPA_PROPERTIES_HIBERNATE_GENERATE_STATISTICS=false",
            "JAVA_TOOL_OPTIONS=-Xms256m -Xmx640m -XX:+UseSerialGC"]), []), f"kexp-app:{self.label}")
        self.ready()
    def wait(self, f, limit, what):
        end = time.time() + limit
        while time.time() < end:
            try:
                if f(): return
            except (RuntimeError, OSError): pass
            time.sleep(.5)
        raise Invalid(f"준비 실패: {what}")
    def http(self, path, body=None, method=None):
        r = urllib.request.Request(f"http://127.0.0.1:{self.port}{path}", method=method or ("POST" if body is not None else "GET"),
                                   data=None if body is None else json.dumps(body).encode(), headers={"Cookie": "accessToken=" + self.tok})
        try:
            with urllib.request.urlopen(r, timeout=30) as x: return x.status, json.loads(x.read() or b"null") if "/ctl/" in path or "status" in path or "health" in path else x.read().decode()
        except urllib.error.HTTPError as e: return e.code, e.read().decode(errors="replace")[:300]
    def ready(self): self.wait(lambda: self.http("/app/actuator/health")[0] in (200, 503, 401), 120, "app")
    def stats(self): return self.http("/ctl/stats")[1]
    def set(self, **k): return self.http("/ctl/set", k)[1]["now"]
    def sql(self, q): return sh("docker", "exec", "-i", self.c("db"), "psql", "-h", "127.0.0.1", "-U", "postgres", "jobai", "-qtAX", "-v", "ON_ERROR_STOP=1", inp=q)
    def redis(self, *a): return sh("docker", "exec", self.c("redis"), "redis-cli", "--raw", *a)
    def kafka(self, cmd, inp=None): return sh("docker", "exec", "-i", self.c("kafka"), "bash", "-c", cmd + " --bootstrap-server kafka:9092 2>/dev/null", inp=inp, check=False)
    def seed(self, n, public):
        vec = "(select ('['||string_agg((random()*0.1)::real::text, ',')||']')::vector from generate_series(1,768) where g is not null)"
        self.sql(f"""
        insert into members(name,email,onboarding_completed,created_at) values('exp','{ADMIN}',true,now() at time zone 'utc');
        insert into resumes(member_id,is_active,extracted_text,resume_skills,experience_years,embedding,ncs_embedding)
          select (select id from members where email='{ADMIN}'),true,'resume','["Java"]',3,{vec},{"null" if not public else vec} from generate_series(1,1) g;
        insert into notification(member_id,email_notification,slack_notification,discord_notification,match_score_threshold) values((select id from members where email='{ADMIN}'),false,false,false,70);
        insert into private_job_postings(company,source_job_id,title,location,employment_type,job_category,experience_level,description,is_closed,last_seen_at,created_at,updated_at)
          select 'exp',g::text,'POST-'||g,'서울','정규직','백엔드','경력',repeat('설명 ',500),false,t,t,t from generate_series(1,{n}) g, (select now() at time zone 'utc' t) x;
        insert into job_embeddings(source,source_id,embedding,embedding_text,created_at) select 'PRIVATE',g,{vec},'x',now() from generate_series(1,{n}) g;
        """)
        if public: self.sql(f"""
        insert into job_postings(id,dtype,title,company_name,created_at,updated_at) select g,'PUBLIC','PUB-'||g,'exp',now(),now() from generate_series(1,{public}) g;
        insert into public_job_postings(id,pblntf_no,is_closed,html_content) select g,g::text,false,'x' from generate_series(1,{public}) g;
        insert into job_embeddings(source,source_id,embedding,embedding_text,created_at) select 'PUBLIC',g,{vec},'x',now() from generate_series(1,{public}) g;""")
    def counters(self):
        k = self.redis("--scan", "--pattern", "jobai:scoring:*:total").split()
        if not k: return {}
        p = k[0][:-6]; g = self.redis("MGET", *[p + s for s in (":total", ":completed", ":failed", ":result")]).split("\n")
        g += [""] * (4 - len(g)); d = dict(runs=len(k), total=g[0], completed=g[1], failed=g[2], result=g[3], processed=self.redis("SCARD", p + ":processed"))
        if d["result"]:
            # 완료 기록은 24시간 만료로 저장되므로 남은 시간으로 기록 시각을 거꾸로 계산한다
            sec, us, left = self.redis("EVAL", "local t=redis.call('TIME') return {t[1],t[2],redis.call('PTTL',KEYS[1])}", "1", p + ":result").split("\n")
            d["result_at"] = int(sec) + int(us) / 1e6 - 86400 + int(left) / 1000
        return d
    def rows(self):
        a = self.sql("select count(*),count(distinct private_job_posting_id),coalesce(extract(epoch from max(created_at)),0) from private_match_scores").split("|")
        b = self.sql("select count(*),coalesce(string_agg(item_count::text,','),'') from notification_match_batches").split("|")
        return dict(rows=int(a[0]), distinct=int(a[1]), last=float(a[2]), notif=int(b[0]), items=b[1])
    def lag(self):
        """그룹별 남은 메시지. 커밋이 없는 파티션은 전체를 남은 것으로 본다. 읽지 못하면 None."""
        out = self.kafka("kafka-consumer-groups --describe --all-groups"); r = {}
        for l in out.splitlines():
            f = l.split()
            if len(f) < 6 or not f[0].startswith("jobai") or not f[2].isdigit(): continue
            r[f[0]] = r.get(f[0], 0) + (int(f[5]) if f[5].isdigit() else int(f[4]) if f[4].isdigit() else 0)
        return r or None
    def dlt(self):
        return {l.split(":")[0]: int(l.split(":")[2]) for l in self.kafka("kafka-get-offsets --topic '.*DLT'").splitlines() if l.count(":") == 2 and l.split(":")[2] != "0"}


def until(f, limit, what):
    end = time.time() + limit
    while time.time() < end:
        if f(): return
        time.sleep(.1)
    raise Invalid(what)


def run(exp, label, kind, rep, i):
    cfg = {**EXPS, **SMOKE}[exp]; n = cfg["n"]; st = Stack(i, label); ev = {}; res = dict(exp=exp, label=label, kind=kind, rep=rep, stack=i, n=n, events=ev)
    wall = time.time(); name = f"{kind}-{label}-{exp}-{rep}"
    post = lambda p: st.http("/app/api/v1/scheduler/" + p, {})
    def go(path="scoring-kafka"):
        ev["trigger"] = st.stats()["now"]; code, b = post(path)
        if code != 202: raise Invalid(f"시작 요청 실패 {code} {b}")
    def at30():
        until(lambda: st.stats()["ok_distinct"] >= n * .3, 120, "30% 도달 실패"); s = st.stats(); ev["progress"] = round(s["ok_distinct"] / n, 3); return s["now"]
    def kill_app(down):
        sh("docker", "kill", st.c("app")); ev["fault"] = st.stats()["now"]; time.sleep(down)
    def start_app(): ev["restore"] = st.stats()["now"]; sh("docker", "start", st.c("app")); st.ready(); ev["app_ready"] = st.stats()["now"]
    try:
        st.up(); st.seed(n, cfg.get("public", 0)); ev["setup_s"] = round(time.time() - wall, 1)
        if sh("docker", "exec", st.c("app"), "bash", "-c", "timeout 3 bash -c '</dev/tcp/1.1.1.1/443' 2>/dev/null && echo open || echo blocked") != "blocked": raise Invalid("앱이 외부로 나갈 수 있음")
        r0 = st.rows()
        if r0["rows"] or r0["notif"] or st.counters() or st.dlt() or any((st.lag() or {}).values()): raise Invalid("시작 전 데이터가 남아 있음")
        if exp in ("E0", "SMOKE"): go()
        elif exp == "E1": go(); at30(); kill_app(30); start_app()
        elif exp in ("E2a", "E2b"):
            down = 60
            if exp == "E2a": go(); at30()
            else: down = 90
            sh("docker", "kill", st.c("kafka")); ev["fault"] = st.stats()["now"]
            if exp == "E2b": go("daily-pipeline")
            time.sleep(down); ev["restore"] = st.stats()["now"]; sh("docker", "start", st.c("kafka"))
        elif exp in ("E3", "E4"):
            go(); at30(); ev["fault"] = st.set(mode="down" if exp == "E3" else "slow"); time.sleep(60); ev["restore"] = st.set(mode="normal")
        elif exp == "P1":
            st.set(redis_arm=int(n * .3)); go(); until(lambda: st.stats()["redis_fired"], 90, "지정 지점에 도달하지 못함"); kill_app(3)
            ev["at_kill"] = st.counters(); st.set(redis_release=True); start_app()
        elif exp == "P2":
            st.kafka(f"kafka-configs --alter --entity-type topics --entity-name {TOPIC} --add-config max.message.bytes=20000"); time.sleep(3); go()
        elif exp == "P3": st.set(fail_last_of=n); go()
        elif exp == "P4":
            ev["trigger"] = st.stats()["now"]
            st.kafka("kafka-console-producer --topic jobai.pipeline.embedding-complete", inp=json.dumps(dict(pipelineRunId="exp-run-1", stage="EMBEDDING", processedCount=0, summary="exp", completedAt="2027-01-01T00:00:00Z")) + "\n")
            at30(); kill_app(3); ev["at_kill"] = {**st.counters(), **st.rows()}; start_app()
        # 끝날 때까지 관찰
        t0 = time.time(); last, since = None, time.time(); end = None
        while not end:
            s = st.stats(); r = st.rows(); c = st.counters(); cur = (s["calls"], s["inflight"], r["rows"], r["notif"], c.get("processed"), c.get("result"))
            if cur != last: last, since = cur, time.time()
            if r["rows"] == n and c.get("result") and not s["inflight"]: time.sleep(10); end = "완료"
            elif time.time() - since > QUIET:
                lag = st.lag()
                if lag is not None and not any(lag.values()): end = "정지(더 진행 없음)"
            if not end and time.time() - t0 > LIMIT: end = "시간초과"
            time.sleep(1)
        s, r, c = st.stats(), st.rows(), st.counters(); res.update(end=end, rows=r["rows"], missing=n - r["distinct"], dup_rows=r["rows"] - r["distinct"],
            notif=r["notif"], notif_items=r["items"], dlt=st.dlt(), lag=st.lag(), counters=c, ai=s, status=st.http("/app/api/v1/scheduler/status")[1])
        if c.get("result_at"):
            res["rows_at_result"] = int(st.sql(f"select count(*) from private_match_scores where extract(epoch from created_at) <= {c['result_at']}"))
        b = ev.get("restore") or ev["trigger"]
        res["last_save_s"] = round(r["last"] - b, 1) if r["rows"] else None; res["result_s"] = round(c["result_at"] - b, 1) if c.get("result_at") else None
        pr = ev.get("progress")
        if pr is not None and not .25 <= pr <= .35: res["invalid"] = f"장애 시점 {pr}"
        for x in ("db", "redis", "kafka", "app", "lab"):
            if sh("docker", "inspect", "-f", "{{.State.Running}} {{.State.OOMKilled}}", st.c(x)) != "true false": res["invalid"] = f"{x} 비정상"
        lagged = res["lag"] is None or any(res["lag"].values())
        # E2b 는 수정 후 Redis 완료 기록이 없는 순차 경로로 갈 수 있어 완료 기록 대신 알림으로 본다
        done = exp == "E2b" or (bool(c.get("result")) and c.get("failed") in ("", None, "0") and res.get("rows_at_result") == n)
        if exp == "P2": res["pass"] = bool(c.get("result")) and c.get("failed") == str(n) and not lagged   # 발행이 모두 거절되는 실험
        else: res["pass"] = r["rows"] == n and not res["dup_rows"] and not res["dlt"] and not lagged and r["notif"] == 1 and r["items"] == str(n) and done
    except (Invalid, RuntimeError, OSError, subprocess.TimeoutExpired) as e: res["invalid"] = f"{type(e).__name__}: {e}"
    finally:
        res["wall_s"] = round(time.time() - wall, 1)
        (OUT / "logs").mkdir(parents=True, exist_ok=True)
        with open(OUT / "logs" / f"{name}.log", "wb") as f: subprocess.run(["docker", "logs", st.c("app")], stdout=f, stderr=subprocess.STDOUT)
        try: (OUT / "logs" / f"{name}-calls.json").write_text(json.dumps(st.http("/ctl/calls")[1]))
        except OSError: pass
        st.down(); f = OUT / f"{name}.json"
        if f.exists(): f = OUT / f"{name}-{int(wall)}.json"   # 무효 결과를 덮어쓰지 않는다
        f.write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding="utf-8")
        print(f"{name:26} s{i} {res['wall_s']:6}s 무효={res.get('invalid')} 통과={res.get('pass')} 끝={res.get('end')} 저장={res.get('rows')}/{n} DLT={sum((res.get('dlt') or {}).values())} 알림={res.get('notif')}({res.get('notif_items')}) 완료수={(res.get('counters') or {}).get('completed')}/{(res.get('counters') or {}).get('total')}", flush=True)
    return res


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    a = argparse.ArgumentParser(); a.add_argument("--label", default="before"); a.add_argument("--kind", default="pilot"); a.add_argument("--exp", default=",".join(EXPS))
    a.add_argument("--reps", type=int, default=1); a.add_argument("--first", type=int, default=1); a.add_argument("--parallel", type=int, default=3); o = a.parse_args()
    OUT.mkdir(exist_ok=True); q = queue.Queue()
    for k in range(o.first, o.first + o.reps):
        for l in (o.label.split(",") if k % 2 else o.label.split(",")[::-1]):     # 수정 전후 순서를 번갈아
            for e in o.exp.split(","): q.put((e, l, o.kind, k))
    def work(i):
        while True:
            try: j = q.get_nowait()
            except queue.Empty: return
            run(*j, i)
    ts = [threading.Thread(target=work, args=(i,)) for i in range(1, o.parallel + 1)]
    for t in ts: t.start(); time.sleep(4)
    for t in ts: t.join()
