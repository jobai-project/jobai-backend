"""Kafka 장애 실험 실행기.  python run.py --label before --kind pilot --reps 1 --parallel 3 [--exp E0,E1]

실행마다 kexp-s<n>-* 컨테이너와 내부망을 새로 만들고 끝나면 그것만 지운다.
"""
import argparse, base64, collections, datetime, hashlib, hmac, json, queue, statistics, subprocess, sys, threading, time, urllib.request
from pathlib import Path
HERE = Path(__file__).resolve().parent
OUT = HERE / "results"
ADMIN, SECRET = "exp-admin@example.invalid", "kafka-failure-experiment-secret-01"
TOPIC = "jobai.scoring.request"
EMB = "jobai.pipeline.embedding-complete"
SPECS = ",".join(p.stem for p in (HERE.parents[1] / "src/main/resources/specs").glob("*.yaml"))
# N: 공고 수, public: 공기업 공고 수
EXPS = {"E0": dict(n=600), "E1": dict(n=600), "E2a": dict(n=600), "E2b": dict(n=60), "E3": dict(n=600), "E4": dict(n=600),
        "P1": dict(n=60), "P2": dict(n=5), "P3": dict(n=12), "P4": dict(n=120, public=5)}
NEAR = {"P1n": dict(n=60)}            # v3: P1 의 지점이 사라졌을 때 재는 가장 가까운 지점. 기본 목록에는 없다
SMOKE = {"SMOKE": dict(n=12, public=1)}   # 환경 확인용. 실험 아님
LIMIT = 300          # 장애를 푼 뒤 기다리는 시간(초). 수정 전후가 같다
RERUNS = 2           # 실험별 재실행 한도
FAILED = "5분 안에 복구 못 함"


def sh(*a, check=True, inp=None, timeout=90):
    r = subprocess.run(a, input=inp, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout)
    if check and r.returncode: raise RuntimeError(f"{' '.join(a[:6])}: {r.stderr.strip()[-500:]}")
    return r.stdout.strip()


def jwt():
    b = lambda x: base64.urlsafe_b64encode(x).rstrip(b"=")
    t = int(time.time()); h = b(b'{"alg":"HS256"}') + b"." + b(json.dumps({"sub": ADMIN, "iat": t - 60, "exp": t + 10800}).encode())
    return (h + b"." + b(hmac.new(SECRET.encode(), h, hashlib.sha256).digest())).decode()


class Invalid(Exception): pass
class NoPoint(Exception): pass      # 수정 후 멈출 지점이 사라짐. 통과도 무효도 아니다


def build_info(label):
    img = f"kexp-app:{label}"
    d = json.loads(sh("docker", "image", "inspect", img))[0]
    commit = ((d["Config"].get("Labels") or {}).get("commit") or "")
    if len(commit) != 40: raise SystemExit(f"{img} 에 commit 라벨이 없다")
    jar = sh("docker", "run", "--rm", "--network", "none", "--entrypoint", "sha256sum", img, "/app.jar").split()[0]
    g = lambda *a: sh("git", "-C", str(HERE), *a, check=False)
    return dict(image=d["Id"], commit=commit, jar_sha256=jar, plan=g("describe", "--tags", "--always"),
                harness_dirty=bool(g("status", "--porcelain", "--", "run.py", "lab.py", "PLAN.md", "Dockerfile")))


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
    def topic_lag(self, group, topic):
        """(읽을 위치, 끝 위치)의 합. 커밋이 없으면 0 에서 읽는 것으로 본다."""
        cur = end = 0; seen = False
        for l in self.kafka(f"kafka-consumer-groups --describe --group {group}").splitlines():
            f = l.split()
            if len(f) > 5 and f[1] == topic and f[4].isdigit(): seen = True; cur += int(f[3]) if f[3].isdigit() else 0; end += int(f[4])
        return (cur, end) if seen else None
    def produced(self, topic):
        r = [int(l.split(":")[2]) for l in self.kafka(f"kafka-get-offsets --topic {topic}").splitlines() if l.count(":") == 2]
        return sum(r) if r else None
    def state(self, name):
        d = json.loads(sh("docker", "inspect", "-f", "{{json .State}}", self.c(name)))
        ts = lambda x: datetime.datetime.fromisoformat(x[:19] + "+00:00").timestamp()
        return dict(exit=d["ExitCode"], started=ts(d["StartedAt"]), finished=ts(d["FinishedAt"]) if d["FinishedAt"][0] != "0" else 0)
    def ai_port(self): return sh("docker", "exec", self.c("app"), "bash", "-c", "timeout 3 bash -c '</dev/tcp/lab/8001' 2>/dev/null && echo open || echo refused")
    def dlt(self):
        return {l.split(":")[0]: int(l.split(":")[2]) for l in self.kafka("kafka-get-offsets --topic '.*DLT'").splitlines() if l.count(":") == 2 and l.split(":")[2] != "0"}


def until(f, limit, what):
    end = time.time() + limit
    while time.time() < end:
        if f(): return
        time.sleep(.1)
    raise Invalid(what)


def verdict(exp, n, st, base):
    """합격 상태인지 본다. 값은 모두 저장된 기록에서 읽는다."""
    s, r, c = st.stats(), st.rows(), st.counters()
    d = dict(rows=r["rows"], missing=n - r["distinct"], dup_rows=r["rows"] - r["distinct"], notif=r["notif"], notif_items=r["items"],
             counters=c, ai=s, rows_at_result=None)
    if c.get("result_at"):
        d["rows_at_result"] = int(st.sql(f"select count(*) from private_match_scores where extract(epoch from created_at) <= {c['result_at']}"))
    times = [t for t in (r["last"], c.get("result_at")) if t]
    if exp == "P2": ok = bool(c.get("result")) and c.get("failed") == str(n)
    else:
        # E2b 는 수정 후 Redis 완료 기록이 없는 순차 경로로 갈 수 있어 완료 기록 대신 알림으로 본다
        done = exp == "E2b" or (bool(c.get("result")) and c.get("failed") in ("", None, "0") and d["rows_at_result"] == n)
        ok = r["rows"] == n and not d["dup_rows"] and r["notif"] == 1 and r["items"] == str(n) and done
    ok = ok and max(times, default=0) <= base + LIMIT
    return ok, d, r["last"], c.get("result_at")


def evidence(exp, n, st, ev):
    """장애가 실제로 일어났는지. 점수, 알림, 완료 판정 결과는 쓰지 않는다. (일어남, 근거)"""
    calls = st.http("/ctl/calls")[1]; f, r = ev.get("fault"), ev.get("restore")
    if exp in ("E0", "SMOKE"): return True, "장애 없음"
    if exp in ("E1", "P1", "P1n", "P4", "E2a", "E2b"):
        x = ev["stopped"]; down = st.state("kafka" if exp[:2] == "E2" else "app")["started"] - x["finished"]; need = {"E1": 30, "E2a": 60, "E2b": 90}.get(exp, 3)
        if x["exit"] != 137 or down < need - 1.5: return False, f"종료 코드 {x['exit']}, 중단 {down:.0f}초"
        why = f"강제 종료(137), 중단 {down:.0f}초"
        if exp == "E2b":
            # 앱이 만든 첫 이벤트가 Kafka 가 죽은 동안에는 저장될 수 없었는지: 종료 시점에 0건이었음을 쓴다
            return ev["before_kill"] == 0 and f <= ev["trigger"], why + f", 종료 전 발행 {ev['before_kill']}건, 시작 요청은 종료 뒤"
        if exp == "P1": a = ev["at_kill"]; why += f", 종료 시점 기록 {a['processed']}건 중 완료 수 반영 {a['completed']}건"
        if exp == "P1n": a = ev["at_kill"]; p = int(a.get("processed") or 0); return a["rows"] > p, why + f", 종료 시점 점수 {a['rows']}건 중 완료 기록이 시작된 것 {p}건"
        if exp == "P4": a = ev["redelivery"]; cur, end = st.topic_lag("jobai-pipeline-group", EMB) or (None, None); why += f", 이벤트 {end}건, 종료 시점 커밋 {a[0]} → 마지막 커밋 {cur}"; return a == [0, 1] and (cur, end) == (1, 1), why
        return True, why
    if exp == "E3":
        ok = sum(1 for c in calls if f + 1 < c[2] < r and c[3] == 200); return ev["ai_port"] == "refused" and ok == 0, f"앱에서 AI 접속 {ev['ai_port']}, 중단 중 성공 응답 {ok}건"
    if exp == "E4":
        w = [c for c in calls if f <= c[1] < r - 15]; slow = sum(c[2] - c[1] >= 14.5 for c in w); return bool(w) and slow == len(w), f"지연 중 시작한 호출 {len(w)}건 중 15초 지연 {slow}건"
    if exp == "P2": return ev["limit"] and st.produced(TOPIC) == 0 and ev["attempted"], f"토픽 한도 적용 {ev['limit']}, 발행 시도 {ev['attempted']}, 저장된 메시지 {st.produced(TOPIC)}건"
    if exp == "P3":
        bad = [c for c in calls if c[3] == 503]
        if len(bad) != 1: return False, f"503 {len(bad)}건"
        others = [c for c in calls if c[0] != bad[0][0] and c[3] == 200]; again = any(c[0] == bad[0][0] and c[3] == 200 and c[1] > bad[0][2] for c in calls)
        return len({c[0] for c in others}) == n - 1 and max(c[2] for c in others) < bad[0][2], f"503 1건, 그 전에 다른 {len({c[0] for c in others})}건 응답 끝남, 재시도 {'성공' if again else '없음'}"


def run(exp, label, kind, rep, i, build, tag=""):
    cfg = {**EXPS, **NEAR, **SMOKE}[exp]; n = cfg["n"]; st = Stack(i, label); ev = {}
    res = dict(exp=exp, label=label, kind=kind, rep=rep, stack=i, n=n, build=build, events=ev)
    wall = time.time(); name = f"{kind}-{label}-{exp}-{rep}{tag}"
    now = lambda: st.stats()["now"]
    def go(path="scoring-kafka"):
        ev["trigger"] = now(); code, b = st.http("/app/api/v1/scheduler/" + path, {})
        if code != 202: raise Invalid(f"시작 요청 실패 {code} {b}")
    def at30():
        until(lambda: st.stats()["ok_distinct"] >= n * .3, 120, "30% 도달 실패"); s = st.stats(); ev["progress"] = round(s["ok_distinct"] / n, 3)
    def kill(c): sh("docker", "kill", st.c(c)); ev["fault"] = now(); ev["stopped"] = st.state(c)
    def start_app(): ev["restore"] = now(); sh("docker", "start", st.c("app")); st.ready(); ev["app_ready"] = now()
    try:
        st.up(); st.seed(n, cfg.get("public", 0)); ev["setup_s"] = round(time.time() - wall, 1)
        if sh("docker", "exec", st.c("app"), "bash", "-c", "timeout 3 bash -c '</dev/tcp/1.1.1.1/443' 2>/dev/null && echo open || echo blocked") != "blocked": raise Invalid("앱이 외부로 나갈 수 있음")
        r0 = st.rows()
        if r0["rows"] or r0["notif"] or st.counters() or st.dlt() or any((st.lag() or {}).values()): raise Invalid("시작 전 데이터가 남아 있음")
        if exp in ("E0", "SMOKE"): go()
        elif exp == "E1": go(); at30(); kill("app"); time.sleep(30); start_app()
        elif exp in ("E2a", "E2b"):
            if exp == "E2a": go(); at30()
            else: ev["before_kill"] = st.produced("jobai.pipeline.collection-complete")
            kill("kafka")
            if exp == "E2b": go("daily-pipeline")
            time.sleep(60 if exp == "E2a" else 90); ev["restore"] = now(); sh("docker", "start", st.c("kafka"))
        elif exp in ("E3", "E4"):
            go(); at30(); ev["fault"] = st.set(mode="down" if exp == "E3" else "slow"); time.sleep(30); ev["ai_port"] = st.ai_port()
            time.sleep(max(0, 60 - (now() - ev["fault"]))); ev["restore"] = st.set(mode="normal")
        elif exp == "P1":
            st.set(redis_arm=int(n * .3)); go()
            try: until(lambda: st.stats()["redis_fired"], 90, "지정 지점에 도달하지 못함")
            except Invalid:
                s = st.stats(); res["redis_writes"] = s["redis_writes"]
                if label != "before" and s["incr"] == 0 and st.rows()["rows"] == n: raise NoPoint("완료 수를 따로 올리는 쓰기가 한 번도 없음")
                raise
            kill("app"); ev["at_kill"] = a = st.counters(); res["redis_writes"] = st.stats()["redis_writes"]
            if int(a.get("processed") or 0) <= int(a.get("completed") or 0):
                raise (NoPoint if label != "before" else Invalid)("종료 시점에 반만 남은 완료 기록이 없음")
            time.sleep(3); st.set(redis_release=True); start_app()
        elif exp == "P1n":
            st.set(record_arm=int(n * .3)); go(); until(lambda: st.stats()["redis_fired"], 90, "지정 지점에 도달하지 못함")
            kill("app"); ev["at_kill"] = {**st.counters(), **st.rows()}; time.sleep(3); st.set(redis_release=True); start_app()
        elif exp == "P2":
            st.kafka(f"kafka-configs --alter --entity-type topics --entity-name {TOPIC} --add-config max.message.bytes=20000"); time.sleep(3)
            ev["limit"] = "max.message.bytes=20000" in st.kafka(f"kafka-configs --describe --entity-type topics --entity-name {TOPIC}"); go()
        elif exp == "P3": st.set(fail_last_of=n); go()
        elif exp == "P4":
            ev["trigger"] = now()
            st.kafka(f"kafka-console-producer --topic {EMB}", inp=json.dumps(dict(pipelineRunId="exp-run-1", stage="EMBEDDING", processedCount=0, summary="exp", completedAt="2027-01-01T00:00:00Z")) + "\n")
            at30(); kill("app"); ev["at_kill"] = {**st.counters(), **st.rows()}
            ev["published"] = st.produced(TOPIC); lag = st.topic_lag("jobai-pipeline-group", EMB); ev["redelivery"] = list(lag or ())
            if ev["published"] != n: raise Invalid(f"종료 전에 채점 메시지가 다 발행되지 않음 {ev['published']}/{n}")
            if lag and lag[0] == lag[1]: raise (NoPoint if label != "before" else Invalid)("종료 시점에 이벤트 처리 완료가 이미 기록됨")
            start_app()
        # 합격 상태가 되거나, 장애를 푼 뒤 5분이 지날 때까지 기다린다
        base = ev.get("restore") or ev["trigger"]; ok = False
        while True:
            ok, d, last, rat = verdict(exp, n, st, base)
            if ok:
                time.sleep(10); ok, d, last, rat = verdict(exp, n, st, base)     # 늦게 오는 중복 알림까지 본다
                lag = st.lag(); dlt = st.dlt(); ok = ok and not dlt and lag is not None and not any(lag.values())
                if ok: break
            if now() > base + LIMIT: break
            time.sleep(1)
        lag, dlt = st.lag(), st.dlt(); res.update(d, dlt=dlt, lag=lag, end="합격 상태" if ok else FAILED)
        res["pass"] = ok and not dlt and lag is not None and not any(lag.values())
        # 복구하지 못했으면 숫자를 적지 않는다
        res["last_save_s"] = (round(last - base, 1) if last else None) if res["pass"] else "복구 못 함"
        res["result_s"] = (round(rat - base, 1) if rat else None) if res["pass"] else "복구 못 함"
        if exp == "P2": ev["attempted"] = bool(d["counters"].get("total")) or "RecordTooLarge" in sh("docker", "logs", st.c("app"))
        pr = ev.get("progress"); bad = []
        if pr is not None and not .25 <= pr <= .35: bad.append(f"장애 시점 {pr}")
        for x in ("db", "redis", "kafka", "app", "lab"):
            if sh("docker", "inspect", "-f", "{{.State.Running}} {{.State.OOMKilled}}", st.c(x)) != "true false": bad.append(f"{x} 비정상")
        hit, why = evidence(exp, n, st, ev); res["evidence"] = why
        if not hit:
            if exp == "P2" and label != "before" and ev["limit"] and st.produced(TOPIC): raise NoPoint("메시지가 한도보다 작아져 거절되지 않음")
            bad.append("장애 발생 증거 없음: " + why)
        if bad: res["invalid"] = "; ".join(bad)
    except NoPoint as e: res["no_point"] = str(e); res["pass"] = None
    except (Invalid, RuntimeError, OSError, subprocess.TimeoutExpired) as e: res["invalid"] = f"{type(e).__name__}: {e}"
    finally:
        if res.get("invalid"): res["pass"] = None
        res["wall_s"] = round(time.time() - wall, 1)
        (OUT / "logs").mkdir(parents=True, exist_ok=True)
        if (OUT / f"{name}.json").exists(): name += f"-{int(wall)}"      # 앞선 결과를 덮어쓰지 않는다
        with open(OUT / "logs" / f"{name}.log", "wb") as f: subprocess.run(["docker", "logs", st.c("app")], stdout=f, stderr=subprocess.STDOUT)
        try: (OUT / "logs" / f"{name}-calls.json").write_text(json.dumps(st.http("/ctl/calls")[1]))
        except OSError: pass
        st.down(); res["file"] = name; save(res)
        what = "지점 없음: " + res["no_point"] if res.get("no_point") else "무효: " + res["invalid"] if res.get("invalid") else "통과" if res["pass"] else FAILED
        print(f"{name:26} s{i} {res['wall_s']:6}s {what} | 저장={res.get('rows')}/{n} DLT={sum((res.get('dlt') or {}).values())} 알림={res.get('notif')}({res.get('notif_items')}) 완료수={(res.get('counters') or {}).get('completed')}/{(res.get('counters') or {}).get('total')} | 증거: {res.get('evidence')}", flush=True)
    return res


def save(res): (OUT / f"{res['file']}.json").write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding="utf-8")


def judge(before, after):
    """유효한 회차의 통과 여부 목록으로 분류한다. 지점 없음은 목록에 넣지 않는다."""
    if not before or not after: return "비교 불가"
    if all(before): return "기존에도 견딤" if all(after) else "수정 후 나빠짐"
    if any(before): return "판단 보류(수정 전에도 일부 통과)"
    return "개선" if all(after) else "일부만 개선" if any(after) else "그대로"


def slowdown(before, after):
    b, a = statistics.median(before), statistics.median(after); r = (a / b - 1) * 100
    return f"E0 중앙값 {b:.1f}초 → {a:.1f}초 ({r:+.1f}%) " + ("성능 저하" if r > 10 else "10% 이내")


def summary(results, labels):
    if len(labels) != 2: return
    x, y = "before", next(l for l in labels if l != "before")
    pick = lambda e, l: [r for r in results if r["exp"] == e and r["label"] == l and not r.get("invalid")]
    for e in dict.fromkeys(r["exp"] for r in results):
        b, a = pick(e, x), pick(e, y); np = sum(bool(r.get("no_point")) for r in a)
        v = lambda q: [r["pass"] for r in q if not r.get("no_point")]
        print(f"{e:4} 전 {sum(v(b))}/{len(v(b))} 후 {sum(v(a))}/{len(v(a))} " + (f"지점 없음 {np}회(통과로 세지 않음)" if np else judge(v(b), v(a))))
    t = lambda l: [r["last_save_s"] for r in pick("E0", l) if r["pass"]]
    if t(x) and t(y): print(slowdown(t(x), t(y)))


def campaign(exps, labels, kind, first, reps, parallel):
    build = {l: build_info(l) for l in labels}; results = []; used = collections.Counter(); stopped = set(); lk = threading.Lock()
    def batch(jobs):
        # E0 은 시간을 비교하므로 하나씩 먼저 끝내고, 나머지를 동시에 돌린다
        return go([j for j in jobs if j[0] == "E0"], 1) + go([j for j in jobs if j[0] != "E0"], parallel)
    def go(jobs, width):
        q = queue.Queue(); [q.put(j) for j in jobs]; out = []
        def work(i):
            while True:
                try: e, l, k, tag = q.get_nowait()
                except queue.Empty: return
                while e not in stopped:
                    r = run(e, l, kind, k, i, build[l], tag)
                    with lk:
                        out.append(r); results.append(r)
                        if not r.get("invalid"): break
                        again = retry(e)
                    if not again: break
                    tag = f"-r{used[e]}"
        ts = [threading.Thread(target=work, args=(i,)) for i in range(1, min(width, len(jobs)) + 1)]
        for t in ts: t.start(); time.sleep(4)
        for t in ts: t.join()
        return out
    def retry(e):
        if e in stopped: return False
        if used[e] >= RERUNS: stopped.add(e); print(f"{e}: 재실행 {RERUNS}번을 넘어 멈춤", flush=True); return False
        used[e] += 1; return True
    # 같은 실험의 전후를 이웃하게 놓고, 먼저 도는 쪽을 회차와 실험마다 번갈아 바꾼다
    jobs = [(e, l, k, "") for k in range(first, first + reps) for n, e in enumerate(exps)
            for l in (labels if (k + n) % 2 else labels[::-1])]
    while jobs:
        out = batch(jobs); jobs = []
        # 같은 회차의 E0 가 불합격이면 그 회차의 다른 실험은 무효. E0 의 불합격 자체는 결과로 남긴다
        for z in [r for r in out if r["exp"] == "E0" and r["pass"] is False]:
            hit = [r for r in results if r["label"] == z["label"] and r["rep"] == z["rep"] and r["exp"] != "E0" and not r.get("invalid")]
            for r in hit:
                r["invalid"] = "같은 회차의 E0 불합격"; r["pass"] = None; save(r)
                if retry(r["exp"]): jobs.append((r["exp"], r["label"], r["rep"], f"-r{used[r['exp']]}"))
            if jobs and retry("E0"): jobs.append(("E0", z["label"], z["rep"], f"-r{used['E0']}"))
    if stopped: print("멈춘 실험:", ", ".join(sorted(stopped)))
    summary(results, labels)


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    a = argparse.ArgumentParser(); a.add_argument("--label", default="before"); a.add_argument("--kind", default="pilot"); a.add_argument("--exp", default=",".join(EXPS))
    a.add_argument("--reps", type=int, default=1); a.add_argument("--first", type=int, default=1); a.add_argument("--parallel", type=int, default=3); o = a.parse_args()
    OUT.mkdir(exist_ok=True); campaign(o.exp.split(","), o.label.split(","), o.kind, o.first, o.reps, o.parallel)
