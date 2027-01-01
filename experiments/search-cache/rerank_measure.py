"""방법 A(필요한 그룹만 재정렬) 수정 전후 비교. 조건은 RERANK_PLAN.md 7번.
  python rerank_measure.py repeat|compare10|record20|final20"""
import hashlib, http.client, json, math, random, statistics, sys, time
from pathlib import Path
from urllib.parse import quote
import measure

HERE, SIZE, SEED = Path(__file__).parent, 20, 20270102
PORTS = {"before": 18080, "after": 18081}
OLD = json.loads((HERE / "queries.json").read_text("utf-8"))["queries"]
NEW = json.loads((HERE / "queries_final.json").read_text("utf-8"))
sha = lambda b: hashlib.sha256(b).hexdigest()[:16]

class Runner:
    def __init__(self, name):
        self.dir = HERE / "results" / name
        if self.dir.exists(): sys.exit(f"{self.dir} 가 이미 있습니다. 덮어쓰지 않습니다")
        self.dir.mkdir(parents=True); self.log = open(self.dir / "requests.jsonl", "w", encoding="utf-8")
        self.redis, self.head, self.rows, self.streak = measure.Redis(), {"Cookie": measure.login_cookie()}, [], 0
        self.app = {v: http.client.HTTPConnection("127.0.0.1", p, timeout=90) for v, p in PORTS.items()}
        self.proxy = http.client.HTTPConnection("127.0.0.1", 18098, timeout=30)
    def ctl(self, **k): self.proxy.request("POST", "/_ctl", json.dumps(k)); self.proxy.getresponse().read()
    def take(self): self.proxy.request("GET", "/_take"); return json.loads(self.proxy.getresponse().read())
    def once(self, phase, rnd, v, q, page, attempt=1):
        self.redis.clear(q); self.take()
        t = time.perf_counter()
        try:
            self.app[v].request("GET", f"/api/search/jobs?query={quote(q)}&page={page}&size={SIZE}", headers=self.head)
            r = self.app[v].getresponse(); body = r.read(); status = r.status
        except OSError as e: self.app[v].close(); body, status = b"{}", type(e).__name__
        ms = (time.perf_counter() - t) * 1000
        got = self.take(); ev = got["events"]; res = json.loads(body).get("result") or {}
        cached = self.redis.cmd("GET", f"{measure.PREFIX}jobSearch::{q}:{page}:{SIZE}")
        bad = ([f"http_{status}"] if status != 200 else []) + [f"{e['kind']}_{e['error']}" for e in ev if e["error"]]
        row = {"at": time.strftime("%Y-%m-%dT%H:%M:%S"), "phase": phase, "round": rnd, "attempt": attempt, "variant": v,
               "query": q, "page": page, "client_ms": round(ms, 2),
               "llm_ms": sum(e["ms"] for e in ev if e["kind"] == "llm"), "embedding_ms": sum(e["ms"] for e in ev if e["kind"] == "embedding"),
               "rerank": [[e["n"], e["ms"]] for e in ev if e["kind"] == "rerank"],
               "jobs": [f"{j['source']}:{j['id']}" for j in res.get("jobs") or []], "total": res.get("totalCount"),
               "method": (res.get("searchInfo") or {}).get("method"),
               "result_hash": sha(json.dumps(res, sort_keys=True).encode()), "cache_hash": sha(cached) if cached else None, "invalid": bad}
        self.log.write(json.dumps(row, ensure_ascii=False) + "\n"); self.log.flush(); self.rows.append(row)
        self.streak = self.streak + 1 if bad else 0
        if self.streak >= 3: sys.exit(f"무효가 3번 이어져 멈춥니다: {bad}")
        if any("limit" in b for b in bad): sys.exit(f"상한에 도달해 멈춥니다: {bad}")
        return row
    def valid(self, *a):
        if self.once(*a)["invalid"]: self.once(*a, attempt=2)
    def warm(self, variants, record=False):
        self.ctl(rerank="stub", record=record)
        for _ in range(3):
            for q in OLD:
                for v in variants: self.once("warmup", 0, v, q, 0)
        self.ctl(rerank="real")
    def speed(self, queries, rounds):
        rng = random.Random(SEED)
        for rnd in range(1, rounds + 1):
            order = queries[:]; rng.shuffle(order)
            for q in order:
                for v in ("before", "after") if rnd % 2 else ("after", "before"): self.valid("speed", rnd, v, q, 0)
            print(f"속도 {rnd}/{rounds}회", flush=True)

def compare(a, b):
    """공고·순서·건수가 다른 (검색어, 페이지) 목록과, 응답 전체나 캐시 내용이 다른 수."""
    key = lambda r: (r["query"], r["page"])
    b = {key(r): r for r in b}; diff, other = [], 0
    for r in a:
        s = b[key(r)]
        if (r["jobs"], r["total"]) != (s["jobs"], s["total"]): diff.append(key(r))
        other += (r["result_hash"], r["cache_hash"]) != (s["result_hash"], s["cache_hash"])
    return diff, other

def summary(rows):
    ok = [r for r in rows if r["phase"] == "speed" and not r["invalid"]]
    L, slow, not_faster = ["| 검색어 | 전 중앙값 | 전 p95 | 후 중앙값 | 후 p95 | 감소 | 재정렬 호출 전→후 |", "|---|---|---|---|---|---|---|"], [], []
    for q in [None, *dict.fromkeys(r["query"] for r in sorted(ok, key=lambda r: r["query"]))]:
        g = {v: [r for r in ok if r["variant"] == v and q in (None, r["query"])] for v in PORTS}
        m = {v: statistics.median(r["client_ms"] for r in g[v]) for v in PORTS}; p = {v: measure.p95([r["client_ms"] for r in g[v]]) for v in PORTS}
        c = {v: sum(len(r["rerank"]) for r in g[v]) for v in PORTS}; cut = 1 - m["after"] / m["before"]
        if q and cut < -0.05: slow.append(q)
        if q and cut < 0.05: not_faster.append(q)
        L.append(f"| {q or '**전체**'} | {m['before']:.0f} | {p['before']:.0f} | {m['after']:.0f} | {p['after']:.0f} | {cut:.1%} | {c['before']}→{c['after']} |")
    L += ["", f"빨라지지 않은 검색어(감소 5% 미만) {len(not_faster)}개: {', '.join(not_faster) or '없음'}", f"5% 넘게 느려진 검색어 {len(slow)}개: {', '.join(slow) or '없음'}",
          f"무효 {sum(bool(r['invalid']) for r in rows)}건"]
    return "\n".join(L)

def pages(R, queries, phase, rnd, v, which=(0, 1, 2)):
    for q in queries:
        for p in which: R.valid(phase, rnd, v, q, p)
    return [r for r in R.rows if (r["phase"], r["round"], r["variant"]) == (phase, rnd, v) and not r["invalid"]]

def report(R, lines):
    used = R.take()["used"]; lines += ["", f"누적 요청: {json.dumps(used)}"]
    text = "\n".join(lines) + "\n"; (R.dir / "summary.md").write_text(text, "utf-8"); print(text)

def main(cmd):
    R = Runner(f"rerank-{cmd}")
    if cmd == "repeat":
        R.warm(["before"], record=True); R.ctl(record=False)
        a, b = (pages(R, OLD, "pages", i, "before") for i in (1, 2))
        diff, other = compare(a, b); report(R, [f"같은 코드 두 번: {len(a)}쌍 중 공고·순서·건수 다름 {len(diff)} {diff}, 응답·캐시 내용 다름 {other}"])
    elif cmd == "compare10":
        R.warm(list(PORTS))
        a, b = (pages(R, OLD, "pages", 1, v) for v in PORTS)
        diff, other = compare(a, b)
        if not diff: R.speed(OLD, 5)
        report(R, [f"수정 전후: {len(a)}쌍 중 공고·순서·건수 다름 {len(diff)} {diff}, 응답·캐시 내용 다름 {other}", "", *([summary(R.rows)] if not diff else [])])
    elif cmd == "record20":
        R.warm(["before"]); R.ctl(rerank="stub", record=True)
        for q in NEW: R.valid("record", 1, "before", q, 0)
        report(R, [f"저장용 요청 {len(NEW)}개, 무효 {sum(bool(r['invalid']) for r in R.rows)}건"])
    elif cmd == "final20":
        R.warm(list(PORTS)); R.speed(NEW, 20)
        a, b = (pages(R, NEW, "pages", 1, v, (1, 2)) for v in PORTS)
        diff, other = compare(a, b)
        first = {}; bad = {}; bad_other = 0
        for r in R.rows:
            if r["phase"] != "speed" or r["invalid"]: continue
            f = first.setdefault(r["query"], r)
            if (r["jobs"], r["total"]) != (f["jobs"], f["total"]): bad.setdefault(r["query"], []).append((r["variant"], r["round"]))
            bad_other += (r["result_hash"], r["cache_hash"]) != (f["result_hash"], f["cache_hash"])
        report(R, [f"1페이지: {len(first)}개 검색어 중 다른 것 {len(bad)} {bad}, 응답·캐시 내용 다름 {bad_other}",
                   f"2~3페이지: {len(a)}쌍 중 다른 것 {len(diff)} {diff}, 응답·캐시 내용 다름 {other}", "", summary(R.rows)])

if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8"); main(sys.argv[1])
