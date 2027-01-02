"""검색 응답 시간: 캐시 없음(miss) / 있음(hit) 비교. 표준 라이브러리만 쓴다.

  python measure.py run --out results/main       본 측정 (유료 LLM 호출 발생, --paid-ok 필요)
  python measure.py run --out results/trial --trial --paid-ok   검색어 1개, 예열 없이 1회씩 시험
  python measure.py run --out results/dry --dry  가짜 서버로 도구만 점검
  python measure.py report results/main          요약 다시 만들기
"""
import argparse, base64, hashlib, hmac, http.client, json, math, os, random, socket, statistics, subprocess, sys, time
from pathlib import Path
from urllib.parse import quote

import ai_server

HERE = Path(__file__).parent
APP = ("127.0.0.1", 18080)
REDIS = ("127.0.0.1", 56379)
DB = "jobai-cache-measure-db"
PREFIX = "jobai:cache:"
CACHES = ("jobSearch", "queryExpansion", "queryEmbedding")
STAGES = ("llm", "embedding", "search", "rerank")
SIZE = 20
SEED = 20270101
PAID_LIMIT = 225                       # 시험·예열·재시도를 모두 합친 유료 호출 상한
LEDGER = HERE / "paid_calls.txt"       # 누적 유료 호출 수. 지우거나 고치지 않는다

def paid_calls(): return int(LEDGER.read_text()) if LEDGER.exists() else 0

def network():
    """내 PC 와 AI 서버 사이 왕복 시간(ms). 연결을 유지한 채 /health 를 20번 부른다."""
    c = ai_server.Client(); c.health()
    v = [c.health() for _ in range(20)]
    return {"median": round(statistics.median(v), 1), "p95": round(p95(v), 1), "max": round(max(v), 1)}

class Redis:
    def __init__(self):
        self.s = socket.create_connection(REDIS, 5); self.f = self.s.makefile("rb")
    def cmd(self, *args):
        b = b"*%d\r\n" % len(args)
        for a in args:
            a = str(a).encode(); b += b"$%d\r\n%s\r\n" % (len(a), a)
        self.s.sendall(b); return self.read()
    def read(self):
        line = self.f.readline()[:-2]; t, v = line[:1], line[1:]
        if t == b"-": raise RuntimeError(v.decode())
        if t == b":": return int(v)
        if t == b"$": return None if v == b"-1" else self.f.read(int(v) + 2)[:-2]
        if t == b"*": return [self.read() for _ in range(int(v))]
        return v
    def keys(self, query):
        """이 검색어의 검색 캐시 키만 찾는다. 다른 키는 건드리지 않는다."""
        return {c: self.cmd("KEYS", f"{PREFIX}{c}::{query}*") for c in CACHES}
    def clear(self, query):
        for ks in self.keys(query).values():
            for k in ks: self.cmd("DEL", k.decode())

def login_cookie():
    """복사본 DB 의 점수가 있는 회원으로 로그인한다. 이메일은 출력하거나 저장하지 않는다."""
    sql = ("select m.email from members m join resumes r on r.member_id=m.id where r.is_active "
           "and exists (select 1 from private_match_scores s where s.resume_id=r.id) limit 1")
    email = subprocess.run(["docker", "exec", DB, "psql", "-U", "postgres", "-d", "jobai", "-Atc", sql],
                           capture_output=True, text=True, encoding="utf-8", check=True).stdout.strip()
    if not email: sys.exit("점수가 있는 회원이 DB 에 없습니다")
    b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=")
    now = int(time.time())
    body = b64(b'{"alg":"HS256"}') + b"." + b64(json.dumps({"sub": email, "iat": now, "exp": now + 10800}).encode())
    sig = hmac.new(os.environ.get("JWT_SECRET", "measure-only-secret-0123456789abcdef").encode(), body, hashlib.sha256).digest()
    return "accessToken=" + (body + b"." + b64(sig)).decode()

class App:
    def __init__(self, cookie): self.c = http.client.HTTPConnection(*APP, timeout=90); self.h = {"Cookie": cookie}
    def search(self, query):
        path = f"/api/search/jobs?query={quote(query)}&page=0&size={SIZE}"
        t = time.perf_counter()
        self.c.request("GET", path, headers=self.h)
        r = self.c.getresponse(); body = r.read()
        ms = (time.perf_counter() - t) * 1000
        st = {}
        for part in filter(None, (r.getheader("X-Measure") or "").split(";")):
            k, v = part.split("="); us, n, f = map(int, v.split("/")); st[k] = (us / 1000, n, f)
        return r.status, ms, st, body

def check(kind, status, st, before, after, res):
    """무효 사유 목록. 느리다는 이유는 넣지 않는다."""
    bad = []
    if status != 200: bad.append(f"http_{status}")
    if "server" not in st: bad.append("no_timing_header")
    bad += [f"{k}_failed" for k, v in st.items() if v[2]]
    if not res.get("jobs"): bad.append("empty_result")
    elif not any(j.get("matchScore") is not None for j in res["jobs"]): bad.append("no_match_score")
    if kind == "miss":
        if any(before.values()): bad.append("cache_not_empty_before")
        bad += [f"{c}_not_cached" for c in CACHES if not after[c]]
        bad += [f"{s}_not_called" for s in STAGES if st.get(s, (0, 0, 0))[1] == 0]
        if st.get("llm", (0, 0, 0))[1] > 1: bad.append("llm_called_twice")
    else:
        if not before["jobSearch"]: bad.append("cache_empty_before")
        bad += [f"{s}_called" for s in STAGES if st.get(s, (0, 0, 0))[1]]
    return bad

def run(a):
    if not a.dry and not a.paid_ok: sys.exit("유료 호출이 생깁니다. 승인 뒤 --paid-ok 를 붙여 실행하세요")
    conf = json.loads((HERE / "queries.json").read_text("utf-8"))
    queries = conf["queries"][:1] if a.trial else conf["queries"]
    warm = [] if a.trial else conf["warmup"]
    rounds = 1 if a.trial else 2 if a.dry else a.rounds
    out = HERE / a.out
    if out.exists(): sys.exit(f"{out} 가 이미 있습니다. 덮어쓰지 않습니다")
    out.mkdir(parents=True)
    commit = subprocess.run(["git", "rev-parse", "HEAD"], cwd=HERE, capture_output=True, text=True).stdout.strip()
    (out / "meta.json").write_text(json.dumps({"commit": commit, "dry": a.dry, "rounds": rounds, "seed": SEED,
        "size": SIZE, "paid_before": paid_calls(), "ai_network_ms_before": None if a.dry else network(), "started": time.strftime("%Y-%m-%dT%H:%M:%S"), "queries": queries},
        ensure_ascii=False, indent=1), "utf-8")
    redis, app, rng, llm, streak = Redis(), App(login_cookie()), random.Random(SEED), 0, 0
    with open(out / "requests.jsonl", "w", encoding="utf-8") as log:
        def one(phase, rnd, query, kind, attempt):
            nonlocal llm, streak
            if kind == "miss":
                redis.clear(query)
                if not a.dry:  # 보내기 전에 먼저 적는다. 중간에 죽어도 적게 세지 않는다
                    if paid_calls() >= PAID_LIMIT: sys.exit(f"누적 유료 호출 상한 {PAID_LIMIT}회에 도달해 멈춥니다")
                    LEDGER.write_text(str(paid_calls() + 1))
            before = {c: len(k) for c, k in redis.keys(query).items()}
            try: status, ms, st, body = app.search(query)
            except OSError as e:
                llm += kind == "miss"  # 호출됐을 수 있으므로 센다
                app.c.close(); status, ms, st, body = f"error_{type(e).__name__}", 0, {}, b"{}"
            else: llm += max(st.get("llm", (0, 0, 0))[1], int(kind == "miss" and "server" not in st))
            after = {c: len(k) for c, k in redis.keys(query).items()}
            try: res = (json.loads(body).get("result") or {})
            except ValueError: res = {}
            bad = check(kind, status, st, before, after, res)
            row = {"at": time.strftime("%Y-%m-%dT%H:%M:%S"), "phase": phase, "round": rnd, "attempt": attempt,
                   "query": query, "kind": kind, "status": status, "client_ms": round(ms, 3),
                   **{f"{k}_ms": round(v[0], 3) for k, v in st.items()},
                   "calls": {k: v[1] for k, v in st.items()},
                   "jobs": len(res.get("jobs") or []), "total": res.get("totalCount"),
                   "method": (res.get("searchInfo") or {}).get("method"),
                   "llm_so_far": llm, "invalid": bad}
            log.write(json.dumps(row, ensure_ascii=False) + "\n"); log.flush()
            streak = streak + 1 if bad else 0
            if streak >= 3: sys.exit(f"무효가 3번 이어져 멈춥니다: {query} {kind} {bad}")
            return not bad
        def until_valid(rnd, q, kind):
            for attempt in (1, 2):  # 무효면 한 번만 다시 잰다
                if one("main", rnd, q, kind, attempt): return True
                if kind == "hit" and not redis.keys(q)["jobSearch"]: return False  # 채워진 캐시가 없으면 재시도도 무효
        for q in warm: one("warmup", 0, q, "miss", 1)
        for _ in range(1 if a.dry else 10):
            for q in warm: one("warmup", 0, q, "hit", 1)
        for rnd in range(1, rounds + 1):
            order = queries[:]; rng.shuffle(order)
            for q in order:
                for kind in (("miss", "hit") if rnd % 2 else ("hit", "miss")): 
                    if not until_valid(rnd, q, kind) and rnd == 1:
                        sys.exit(f"1회차에 두 번 무효라 멈춥니다: {q} {kind}")
            print(f"{rnd}/{rounds}회 완료, 이번 실행 LLM {llm}회", flush=True)
    if not a.dry:
        meta = json.loads((out / "meta.json").read_text("utf-8"))
        meta |= {"paid_after": paid_calls(), "ai_network_ms_after": network(), "ended": time.strftime("%Y-%m-%dT%H:%M:%S")}
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), "utf-8")
    report(out)

def p95(v): return sorted(v)[math.ceil(0.95 * len(v)) - 1]

def report(out):
    rows = [json.loads(l) for l in open(Path(out) / "requests.jsonl", encoding="utf-8")]
    main = [r for r in rows if r["phase"] == "main"]; ok = [r for r in main if not r["invalid"]]
    L = ["| 검색어 | 조건 | 유효 | 중앙값 ms | p95 ms |", "|---|---|---|---|---|"]
    def line(name, kind, rs, key="client_ms"):
        v = [r[key] for r in rs if r["kind"] == kind]
        if v: L.append(f"| {name} | {kind} | {len(v)} | {statistics.median(v):.1f} | {p95(v):.1f} |")
    for q in [None, *dict.fromkeys(r["query"] for r in main)]:
        for kind in ("miss", "hit"): line(q or "**전체**", kind, [r for r in ok if q in (None, r["query"])])
    L += ["", "캐시 없음 구간별 (전체)", "", "| 구간 | 조건 | 유효 | 중앙값 ms | p95 ms |", "|---|---|---|---|---|"]
    for r in ok: r["other_ms"] = r["client_ms"] - sum(r.get(f"{s}_ms", 0) for s in STAGES)
    for s in (*STAGES, "other"): line(s, "miss", ok, f"{s}_ms")
    bad = [r for r in main if r["invalid"]]
    L += ["", f"무효 {len(bad)}건 / 본 측정 {len(main)}건, LLM 호출 {rows[-1]['llm_so_far']}회"]
    L += [f"- {r['round']}회 {r['kind']} {r['query']}: {', '.join(r['invalid'])}" for r in bad]
    text = "\n".join(L) + "\n"
    (Path(out) / "summary.md").write_text(text, "utf-8"); print(text)

if __name__ == "__main__":
    p = argparse.ArgumentParser(); sub = p.add_subparsers(dest="c", required=True)
    r = sub.add_parser("run"); r.add_argument("--out", required=True); r.add_argument("--rounds", type=int, default=20)
    r.add_argument("--trial", action="store_true"); r.add_argument("--dry", action="store_true"); r.add_argument("--paid-ok", action="store_true")
    q = sub.add_parser("report"); q.add_argument("out")
    a = p.parse_args()
    sys.stdout.reconfigure(encoding="utf-8")
    run(a) if a.c == "run" else report(HERE / a.out)
