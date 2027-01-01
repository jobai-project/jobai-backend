"""Kafka 채점 시간: 순차와 병렬 비교. 규칙은 PLAN.md.
  python run.py trial             공고 10건으로 두 방식 1회씩 + OpenTelemetry 1회
  python run.py main              본 측정(승인 뒤에만)
"""
import base64, hashlib, hmac, json, statistics, subprocess, sys, time, urllib.request
from pathlib import Path
HERE = Path(__file__).resolve().parent
SRC, IMG, LIMIT = "jobai-cache-measure-db", "kpar-app", 11590     # 시험 90 + 본 측정 11,500. SRC 는 읽기만 한다
ADMIN, SECRET = "kpar-admin@example.invalid", "kafka-parallel-measure-secret-0001"
MODES = {"seq": ("/api/v1/scheduler/scoring", "scoring"), "par": ("/api/v1/scheduler/scoring-kafka", "scoring-kafka")}
LEDGER, IDS = HERE / "requests_used.json", HERE / "posting_ids.json"
def sh(*a, inp=None, check=True, timeout=180):
    r = subprocess.run(a, input=inp, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout)
    if check and r.returncode: raise RuntimeError(f"{' '.join(a[:5])}: {r.stderr.strip()[-400:]}")
    return r.stdout.strip()
def jwt():
    b = lambda x: base64.urlsafe_b64encode(x).rstrip(b"="); t = int(time.time())
    h = b(b'{"alg":"HS256"}') + b"." + b(json.dumps({"sub": ADMIN, "iat": t - 60, "exp": t + 10800}).encode())
    return (h + b"." + b(hmac.new(SECRET.encode(), h, hashlib.sha256).digest())).decode()
def src(q): return sh("docker", "exec", "-e", "PGOPTIONS=-c default_transaction_read_only=on", "-i", SRC, "psql", "-U", "postgres", "jobai", "-qtAX", "-v", "ON_ERROR_STOP=1", inp=q)
def until(f, limit, what, step=.5):
    end = time.time() + limit
    while time.time() < end:
        try:
            if (v := f()): return v
        except (RuntimeError, OSError): pass
        time.sleep(step)
    raise RuntimeError(f"시간 초과: {what}")

class Stack:
    """kpar-* 컨테이너와 내부망. 앱, DB, Redis, Kafka 는 밖으로 나갈 수 없는 내부망에만 있다."""
    names = ("app", "kafka", "redis", "db", "relay")
    def down(self):
        LEDGER.write_text(json.dumps({"team_ai": self.used()}))
        for n in self.names: sh("docker", "rm", "-f", "-v", f"kpar-{n}", check=False)
        for n in ("in", "out"): sh("docker", "network", "rm", f"kpar-{n}", check=False)
    def used(self):
        old = json.loads(LEDGER.read_text())["team_ai"] if LEDGER.exists() else 0
        try: return max(old, self.peek)
        except AttributeError: return old
    def run(self, n, *a): sh("docker", "run", "-d", "--name", f"kpar-{n}", "--network", "kpar-in", "--network-alias", n, *a)
    def up(self):
        self.down(); sh("docker", "network", "create", "--internal", "kpar-in"); sh("docker", "network", "create", "kpar-out")
        addr = [l.split("=", 1)[1].strip() for l in (HERE / ".env").read_text("utf-8").splitlines() if l.startswith("AI_SERVER_BASE_URL=")][-1]
        host, port = addr.split("//")[1].rstrip("/").split(":")
        if port != "8001": sys.exit("AI 서버 포트가 8001 이 아니다")
        self.run("db", "-e", "POSTGRES_DB=jobai", "-e", "POSTGRES_PASSWORD=exp", "pgvector/pgvector:pg17", "-c", "track_commit_timestamp=on")
        self.run("redis", "redis:7-alpine")
        self.run("kafka", *sum((["-e", e] for e in ["KAFKA_NODE_ID=1", "KAFKA_PROCESS_ROLES=broker,controller", "KAFKA_LISTENERS=PLAINTEXT://:9092,CONTROLLER://:9093",
            "KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://kafka:9092", "KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER", "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT",
            "KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093", "CLUSTER_ID=MkU3OEVBNTcwNTJENDM2Qk", "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1", "KAFKA_MESSAGE_MAX_BYTES=1048576"]), []), "confluentinc/cp-kafka:7.7.0")
        sh("docker", "create", "--name", "kpar-relay", "--network", "kpar-out", "-p", "127.0.0.1:19200:9000", "-e", f"AI_HOST={host}", "-e", f"AI_PORT={port}",
           "-e", f"AI_LIMIT={LIMIT}", "-e", f"AI_USED={self.used()}", "python:3.12-alpine", "python", "-u", "/relay.py")
        sh("docker", "cp", str(HERE / "relay.py"), "kpar-relay:/relay.py"); sh("docker", "network", "connect", "--alias", "relay", "kpar-in", "kpar-relay"); sh("docker", "start", "kpar-relay")
        until(lambda: self.sql("select 1") == "1", 60, "db")
        until(lambda: "ok" in sh("docker", "exec", "kpar-kafka", "bash", "-c", "kafka-topics --bootstrap-server kafka:9092 --list >/dev/null 2>&1 && echo ok", check=False), 90, "kafka")
        self.app(); self.seed()
    def app(self, otel=False):
        sh("docker", "rm", "-f", "kpar-app", check=False)
        specs = ",".join(p.stem for p in (HERE.parents[1] / "src/main/resources/specs").glob("*.yaml"))
        opts = "-Xms1g -Xmx1g" + (" -javaagent:/otel.jar" if otel else "")
        env = ["SPRING_PROFILES_ACTIVE=local,kafka", "POSTGRES_HOST=db", "POSTGRES_PORT=5432", "POSTGRES_DB=jobai", "POSTGRES_USER=postgres", "POSTGRES_PASSWORD=exp", "REDIS_HOST=redis",
            "KAFKA_BOOTSTRAP_SERVERS=kafka:9092", "AI_SERVER_BASE_URL=http://relay:8001", "API_DATA_GO_KR_BASE_URL=http://relay:8001", f"JWT_SECRET={SECRET}", f"APP_AUTH_ADMIN_EMAILS={ADMIN}",
            "ANTHROPIC_API_KEY=dummy", "OPENAI_API_KEY=dummy", "SES_FROM_EMAIL=", "AWS_REGION=ap-northeast-2", "AWS_ACCESS_KEY_ID=dummy", "AWS_SECRET_ACCESS_KEY=dummy", "AWS_EC2_METADATA_DISABLED=true",
            "PUBLIC_JOB_SYNC_ENABLED=false", "PUBLIC_JOB_SYNC_CRON=-", "DAILY_SCHEDULER_CRON=-", "TECHCARD_SCHEDULER_CRON=-", f"DAILY_SCHEDULER_EXCLUDE_COMPANIES={specs}",
            "SPRING_JPA_PROPERTIES_HIBERNATE_GENERATE_STATISTICS=false", "LOGGING_LEVEL_ORG_HIBERNATE_STAT=info", f"JAVA_TOOL_OPTIONS={opts}"]
        if otel: env += ["OTEL_SERVICE_NAME=backend", "OTEL_TRACES_EXPORTER=experimental-otlp/stdout", "OTEL_METRICS_EXPORTER=none", "OTEL_LOGS_EXPORTER=none", "OTEL_TRACES_SAMPLER=always_on", "OTEL_BSP_MAX_QUEUE_SIZE=100000"]
        self.run("app", *sum((["-e", e] for e in env), []), IMG)
        until(lambda: self.http("/app/actuator/health")["status"] in (200, 503, 401), 150, "app")
        until(lambda: sh("docker", "logs", "kpar-app").count("partitions assigned: [jobai.scoring.request-") >= 6, 60, "consumer 6개 배정")
    def sql(self, q): return sh("docker", "exec", "-i", "kpar-db", "psql", "-h", "127.0.0.1", "-U", "postgres", "jobai", "-qtAX", "-v", "ON_ERROR_STOP=1", inp=q)
    def http(self, path, body=None):
        r = urllib.request.Request("http://127.0.0.1:19200" + path, data=None if body is None else json.dumps(body).encode(), headers={"Cookie": "accessToken=" + jwt()})
        with urllib.request.urlopen(r, timeout=30) as x: d = json.loads(x.read())
        if "used" in d: self.peek = d["used"]; LEDGER.write_text(json.dumps({"team_ai": self.peek}))
        return d
    def seed(self):
        """공고와 임베딩, 이력서 1건의 기술·경력·임베딩만 옮긴다. 이름, 이메일, 이력서 본문과 파일 정보는 옮기지 않는다."""
        ids = ",".join(map(str, json.loads(IDS.read_text())))
        def copy(table, cond):
            q = f"select string_agg(quote_ident(column_name),',' order by column_name) from information_schema.columns where table_schema='public' and table_name='{table}'"
            cols = sorted(set(src(q).split(",")) & set(self.sql(q).split(","))); c = ",".join(cols)
            a = subprocess.Popen(["docker", "exec", SRC, "psql", "-U", "postgres", "jobai", "-qX", "-c", f"copy (select {c} from {table} where {cond}) to stdout"], stdout=subprocess.PIPE)
            subprocess.run(["docker", "exec", "-i", "kpar-db", "psql", "-h", "127.0.0.1", "-U", "postgres", "jobai", "-qX", "-v", "ON_ERROR_STOP=1", "-c", f"copy {table}({c}) from stdin"], stdin=a.stdout, check=True)
        copy("private_job_postings", f"id in ({ids})"); copy("job_embeddings", f"source='PRIVATE' and source_id in ({ids})")
        skills, years, emb = json.loads(src("select json_build_array(resume_skills,experience_years,embedding::text) from resumes where is_active and embedding is not null"))
        lit = lambda s: "'" + s.replace("'", "''") + "'"
        self.sql(f"""insert into members(name,email,onboarding_completed,created_at) values('kpar','{ADMIN}',true,now());
            insert into resumes(member_id,is_active,resume_skills,experience_years,embedding) select id,true,{lit(skills)},{years},{lit(emb)}::vector from members where email='{ADMIN}';
            insert into notification(member_id,email_notification,slack_notification,discord_notification,match_score_threshold) select id,false,false,false,70 from members where email='{ADMIN}'; analyze;""")
    def open_only(self, ids):
        if self.sql('select count(*) from resumes') != '1': sys.exit('이력서가 1건이 아니다')
        self.sql(f"update private_job_postings set is_closed = id not in ({','.join(map(str, ids))})")

def once(s, log, phase, rnd, mode, n):
    """한 번 잰다. 시작은 중계기가 앱에 요청을 보낸 때, 끝은 마지막 점수가 커밋된 때(DB 기록). 같은 PC 커널 시계다."""
    s.sql("truncate private_match_scores, notification_match_batches, notification_match_batch_items"); path, task = MODES[mode]
    time.sleep(5); s.http("/ctl/take"); start = sh("docker", "inspect", "-f", "{{.State.StartedAt}}", "kpar-app")
    r = s.http("/app" + path, {}); bad = [] if r["status"] == 202 else [f"http_{r['status']}"]
    def done():
        t = json.loads(s.http("/app/api/v1/scheduler/status")["body"]).get(task, {})
        return t if t.get("status") in ("COMPLETED", "FAILED") else None
    try: st = until(done, 300, "완료", 1) if not bad else {}
    except RuntimeError: st = {}; bad.append("300초 안에 안 끝남")
    k = s.http("/ctl/take"); c = k["calls"]
    rows, distinct, first, last = s.sql("select count(*),count(distinct private_job_posting_id),extract(epoch from min(pg_xact_commit_timestamp(xmin))),extract(epoch from max(pg_xact_commit_timestamp(xmin))) from private_match_scores").split("|")
    body = s.sql("select private_job_posting_id||'|'||score||'|'||coalesce(score_reason,'')||'|'||coalesce(matched_skills,'')||'|'||coalesce(missing_skills,'')||'|'||coalesce(career_met::text,'')||'|'||coalesce(model_version,'') from private_match_scores order by private_job_posting_id")
    if int(rows) != n or int(distinct) != n: bad.append(f"저장 {rows}건")
    if len(c) != n: bad.append(f"AI 호출 {len(c)}회")
    if any(x[2] != 200 for x in c): bad.append("AI 오류")
    if any(x[3] for x in c): bad.append("연결 재시도")
    if k["blocked"]: bad.append("막은 요청: " + ",".join(sorted(set(k["blocked"]))))
    if start != sh("docker", "inspect", "-f", "{{.State.StartedAt}}", "kpar-app"): bad.append("앱 재시작")
    ms = [x[1] for x in c] or [0]
    row = dict(at=time.strftime("%Y-%m-%dT%H:%M:%S"), phase=phase, round=rnd, mode=mode, n=n, total_s=round(float(last) - r["sent"], 3) if last else None,
               first_commit_s=round(float(first) - r["sent"], 3) if first else None, saved=int(rows), app_result=st.get("result"), ai_mean_ms=round(statistics.mean(ms), 1),
               ai_median_ms=statistics.median(ms), ai_max_ms=max(ms), ai_peak=k["peak"], ai_calls=len(c), bytes_mean=round(statistics.mean(x[4] for x in c)) if c else 0,
               notified=int(s.sql("select count(*) from notification_match_batches")), score_hash=hashlib.sha256(body.encode()).hexdigest()[:16], invalid=bad)
    log.write(json.dumps(row, ensure_ascii=False) + "\n"); log.flush(); print(json.dumps(row, ensure_ascii=False), flush=True)
    if phase == "warmup" and bad: sys.exit("예열이 무효라 팀 서버를 부르기 전에 멈춘다")
    return row

def traces(log_text, n):
    """OTLP JSON 에서 발행, 대기, AI 호출, 저장 시간을 나눈다."""
    import re
    # 앱 로그 줄이 JSON 한가운데에 끼어들 수 있다. 로그 줄만 걷어 내면 앞뒤가 다시 이어진다
    log_text = re.sub(r"\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3} +(?:TRACE|DEBUG|INFO|WARN|ERROR) [^\n]*\n", "", log_text); sp = []; broken = 0
    for l in log_text.splitlines():
        i = l.find('{"resourceSpans"')
        if i < 0: continue
        try: d = json.loads(l[i:])
        except ValueError: broken += 1; continue
        for r in d.get("resourceSpans", [d]):
            for ss in r.get("scopeSpans", []):
                for x in ss["spans"]:
                    sp.append(dict(id=x["spanId"], parent=x.get("parentSpanId"), trace=x["traceId"], name=x["name"], kind=x.get("kind"), a=int(x["startTimeUnixNano"]) / 1e6, b=int(x["endTimeUnixNano"]) / 1e6, scope=ss["scope"]["name"]))
    if broken: print('읽지 못한 추적 묶음', broken)
    return sp

def split(sp):
    """마지막 채점 요청의 추적에서 공고마다 발행, 대기, AI 호출, 저장 시간(ms)을 낸다."""
    t = max((x for x in sp if x["name"] == "POST /api/v1/scheduler/scoring-kafka"), key=lambda x: x["a"])["trace"]; kids = {}
    for x in sp:
        if x["trace"] == t: kids.setdefault(x["parent"], []).append(x)
    out = []
    for p in (x for x in sp if x["trace"] == t and x["name"] == "jobai.scoring.request publish"):
        for c in (x for x in kids.get(p["id"], []) if x["name"] == "jobai.scoring.request process"):
            k = {x["name"]: x["b"] - x["a"] for x in kids.get(c["id"], [])}; ai, save = k.get("POST", 0), k.get("PrivateMatchScoreRepository.save", 0)
            out.append(dict(발행=p["b"] - p["a"], 대기=c["a"] - p["b"], AI호출=ai, 저장=save, 그외=c["b"] - c["a"] - ai - save))
    return out
def p95(v): return sorted(v)[-(-95 * len(v) // 100) - 1]
def show(sp, n):
    o = split(sp); print(f"추적된 공고 {len(o)}/{n}")
    L = ["| 구간 | 중앙값(ms) | p95 | 최소 | 최대 |", "|---|---|---|---|---|"] + [f"| {k} | {statistics.median(x[k] for x in o):.1f} | {p95([x[k] for x in o]):.1f} | {min(x[k] for x in o):.1f} | {max(x[k] for x in o):.1f} |" for k in o[0]]
    print("\n".join(L)); return "\n".join(L)

def trial():
    out = HERE / "results/trial"
    if out.exists(): sys.exit("results/trial 이 이미 있다")
    (HERE / "results/logs").mkdir(parents=True, exist_ok=True); out.mkdir(parents=True); ids = json.loads(IDS.read_text())[:10]; s = Stack(); log = open(out / "runs.jsonl", "w", encoding="utf-8")
    try:
        s.up(); s.open_only(ids)
        print("앱에서 밖으로:", sh("docker", "exec", "kpar-app", "bash", "-c", "timeout 4 bash -c '</dev/tcp/1.1.1.1/443' 2>/dev/null && echo 열림 || echo 막힘"))
        s.http("/ctl/set", {"mode": "stub"})
        for m in MODES: once(s, log, "warmup", 0, m, 10)
        s.http("/ctl/set", {"mode": "real"}); rows = [once(s, log, "trial", 1, m, 10) for m in MODES]
        (HERE / "results/logs/app.log").write_text(sh("docker", "logs", "kpar-app"), "utf-8")
        s.app(otel=True); s.http("/ctl/set", {"mode": "stub"}); once(s, log, "warmup", 0, "par", 10)
        mark = len(sh("docker", "logs", "kpar-app")); s.http("/ctl/set", {"mode": "real"}); rows.append(once(s, log, "otel", 1, "par", 10)); time.sleep(7)
        text = sh("docker", "logs", "kpar-app"); (HERE / "results/logs/otel.log").write_text(text, "utf-8"); sp = traces(text[mark:], 10); (out / "spans.json").write_text(json.dumps(split(sp), ensure_ascii=False), "utf-8"); (out / "otel.md").write_text(show(sp, 10) + "\n", "utf-8")
        print("점수 같음:", len({r["score_hash"] for r in rows}) == 1)
    finally: s.down(); print("팀 AI 누적 요청:", json.loads(LEDGER.read_text())["team_ai"])

def provenance():
    """재는 앱이 fix/kafka-failure-recovery 의 코드인지 확인한다. 아니면 멈춘다."""
    g = lambda *a: sh("git", "-C", str(HERE), *a); ref = "origin/fix/kafka-failure-recovery"; head = g("rev-parse", ref)
    if g("merge-base", "HEAD", ref) != head or g("diff", ref, "--", ":/", ":(exclude,top)experiments"): sys.exit("앱 코드가 fix/kafka-failure-recovery 와 다르다")
    jar = hashlib.sha256((HERE / "build/app.jar").read_bytes()).hexdigest()
    if sh("docker", "run", "--rm", "--network", "none", "--entrypoint", "sha256sum", IMG, "/app.jar").split()[0] != jar: sys.exit("이미지의 앱이 빌드한 파일과 다르다")
    return dict(branch="fix/kafka-failure-recovery", commit=head, jar_sha256=jar, harness=g("rev-parse", "HEAD"), harness_dirty=bool(g("status", "--porcelain")), image=sh("docker", "image", "inspect", "-f", "{{.Id}}", IMG))

def drained(s):
    """무효 뒤 남은 메시지가 다음 회차에 섞이지 않는지 본다."""
    out = sh("docker", "exec", "kpar-kafka", "bash", "-c", "kafka-consumer-groups --bootstrap-server kafka:9092 --describe --group jobai-scoring-group 2>/dev/null", check=False)
    lag = [l.split()[5] for l in out.splitlines() if len(l.split()) > 5 and l.split()[1] == "jobai.scoring.request"]
    return bool(lag) and all(x in ("0", "-") for x in lag) and s.http("/ctl/take")["inflight"] == 0

def main(rehearse=False):
    out = HERE / ("results/logs/rehearsal" if rehearse else "results/main"); real, rounds = ("stub", 2) if rehearse else ("real", 10)
    if out.exists(): sys.exit(f"{out.name} 이 이미 있다. 다시 재지 않는다")
    meta = provenance(); out.mkdir(parents=True); (out / "meta.json").write_text(json.dumps(meta, indent=1), "utf-8"); print(json.dumps(meta), flush=True)
    ids = json.loads(IDS.read_text()); n = len(ids); s = Stack(); log = open(out / "runs.jsonl", "w", encoding="utf-8"); redo = 0; good = []; rnd = 1
    try:
        s.up(); s.open_only(ids); s.http("/ctl/set", {"mode": "stub"})
        for m in MODES: once(s, log, "warmup", 0, m, n)
        s.http("/ctl/set", {"mode": real})
        while rnd <= rounds:
            pair = []
            for m in ("seq", "par") if rnd % 2 else ("par", "seq"):
                pair.append(once(s, log, "main", rnd, m, n))
                if pair[-1]["invalid"]: break          # 짝이 이미 무효라 나머지 방식은 부르지 않는다
            if pair[-1]["invalid"]:
                redo += 1
                if redo > 1: sys.exit("무효가 두 번 나와 멈춘다")
                until(lambda: drained(s), 60, "남은 메시지 처리"); continue
            good += pair; rnd += 1
        (HERE / "results/logs/app-main.log").write_text(sh("docker", "logs", "kpar-app"), "utf-8")
        g = {m: [r for r in good if r["mode"] == m] for m in MODES}; t = {m: [r["total_s"] for r in v] for m, v in g.items()}; med = {m: statistics.median(v) for m, v in t.items()}
        name = {"seq": "순차", "par": "병렬"}; L = ["| 방식 | 중앙값(초) | 최소 | 최대 | AI 호출 평균(ms) | 동시 호출 최대 |", "|---|---|---|---|---|---|"]
        L += [f"| {name[m]} | {med[m]:.2f} | {min(t[m]):.2f} | {max(t[m]):.2f} | {statistics.mean(r['ai_mean_ms'] for r in g[m]):.0f} | {max(r['ai_peak'] for r in g[m])} |" for m in MODES]
        L += ["", "| 짝 | 먼저 | 순차(초) | 병렬(초) | 차이(초) | 감소 | AI 평균 순차/병렬(ms) | 저장 순차/병렬 |", "|---|---|---|---|---|---|---|---|"]
        for i, (a, b) in enumerate(zip(g["seq"], g["par"]), 1):
            L.append(f"| {i} | {'순차' if i % 2 else '병렬'} | {a['total_s']:.2f} | {b['total_s']:.2f} | {a['total_s'] - b['total_s']:.2f} | {1 - b['total_s'] / a['total_s']:.1%} | {a['ai_mean_ms']:.0f} / {b['ai_mean_ms']:.0f} | {a['saved']} / {b['saved']} |")
        d = med["seq"] - med["par"]; wins = sum(a > b for a, b in zip(*t.values())); same = len({r["score_hash"] for r in good}) == 1; fast = d / med["seq"] >= .2 and d >= 3 and wins >= 9
        L += ["", f"- 점수: {'모두 같음' if same else '다름'} (해시 {len({r['score_hash'] for r in good})}종)", f"- 중앙값 차이: {d:.2f}초, {d / med['seq']:.1%} 감소. 병렬이 빠른 짝 {wins}/{len(t['seq'])}",
              f"- 기준: 점수 {'합격' if same else '불합격'}, 속도 {'합격' if fast else '불합격'}. 다시 잰 짝 {redo}"]
        (out / "summary.md").write_text("\n".join(L) + "\n", "utf-8"); print("\n".join(L), flush=True)
        s.app(otel=True); s.http("/ctl/set", {"mode": "stub"}); once(s, log, "warmup", 0, "par", n); mark = len(sh("docker", "logs", "kpar-app"))
        s.http("/ctl/set", {"mode": real}); once(s, log, "otel", 1, "par", n); time.sleep(8); text = sh("docker", "logs", "kpar-app")[mark:]; (HERE / "results/logs/otel-main.log").write_text(text, "utf-8")
        sp = traces(text, n); (out / "spans.json").write_text(json.dumps(split(sp), ensure_ascii=False), "utf-8"); (out / "otel.md").write_text(show(sp, n) + "\n", "utf-8")
    finally: s.down(); print("팀 AI 누적 요청:", json.loads(LEDGER.read_text())["team_ai"])

if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8"); {"trial": trial, "main": main, "rehearse": lambda: main(True)}[sys.argv[1]]()
