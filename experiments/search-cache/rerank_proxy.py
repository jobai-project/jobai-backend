"""앱과 외부 서버 사이의 로컬 중계(127.0.0.1:18098). 앱 코드를 바꾸지 않고 수정 전후를 같은 조건으로 잰다.

- LLM, 임베딩: replay_store.json 의 답을 기록된 시간만큼 기다린 뒤 돌려준다. 없으면 record 상태에서만 실제로 부르고 저장한다.
- 재정렬: 팀 AI 서버로 보낸다. 한 번에 하나씩. 예열과 저장 때는 가짜 점수(stub)로 답한다.
"""
import http.client, json, os, re, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import ai_server

HERE = Path(__file__).parent
STORE, LEDGER = HERE / "replay_store.json", HERE / "rerank_requests.json"
TEAM_LIMIT, PAID_LIMIT, USD_LIMIT, USD_MAX_CALL = 3240, 25, 0.10, 0.0042
load = lambda p, d: json.loads(p.read_text("utf-8")) if p.exists() else d
store = load(STORE, {"llm": {}, "embedding": {}})
used = load(LEDGER, {"embedding": 0, "rerank": 0, "llm": 0, "llm_usd": 0.0})
state, events, lock = {"rerank": "stub", "record": False}, [], threading.Lock()
save = lambda p, o: p.write_text(json.dumps(o, ensure_ascii=False, indent=1 if p == LEDGER else None), "utf-8")

def wait(start, ms):
    """Windows 의 sleep 은 최대 16ms 늦으므로 마지막 20ms 는 시계를 보며 기다린다."""
    end = start + ms / 1000
    if end - time.perf_counter() > 0.02: time.sleep(end - time.perf_counter() - 0.02)
    while time.perf_counter() < end: pass

class Team:
    conn, last = None, 0.0
    def post(self, kind, path, raw):
        for attempt in (0, 1):
            if used["embedding"] + used["rerank"] >= TEAM_LIMIT: raise RuntimeError("team_limit")
            reused = self.conn is not None and time.perf_counter() - self.last < 3
            if not reused:
                if self.conn: self.conn.close()
                self.conn = http.client.HTTPConnection(*ai_server.address(), timeout=15)
            used[kind] += 1; save(LEDGER, used)
            try:
                self.conn.request("POST", path, raw, {"Content-Type": "application/json"})
                r = self.conn.getresponse(); body = r.read()
                self.last = time.perf_counter()
                if r.status != 200: raise RuntimeError(f"team_http_{r.status}")
                return body
            except (ConnectionError, http.client.RemoteDisconnected):
                self.conn.close(); self.conn = None
                if attempt or not reused: raise
team = Team()

def call_llm(raw):
    if used["llm"] >= PAID_LIMIT or used["llm_usd"] + USD_MAX_CALL > USD_LIMIT: raise RuntimeError("paid_limit")
    used["llm"] += 1; save(LEDGER, used)
    c = http.client.HTTPSConnection("api.anthropic.com", timeout=30)
    c.request("POST", "/v1/messages", raw, {"Content-Type": "application/json", "anthropic-version": "2023-06-01",
                                            "x-api-key": os.environ["ANTHROPIC_API_KEY"]})
    r = c.getresponse(); body = json.loads(r.read())
    if r.status != 200: used["llm_usd"] += USD_MAX_CALL; save(LEDGER, used); raise RuntimeError(f"llm_http_{r.status}")
    used["llm_usd"] += (body["usage"]["input_tokens"] * 1 + body["usage"]["output_tokens"] * 5) / 1e6; save(LEDGER, used)
    return body

class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def read(self):
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            raw = b""
            while (n := int(self.rfile.readline().strip(), 16)):
                raw += self.rfile.read(n); self.rfile.readline()
            self.rfile.readline(); return raw
        return self.rfile.read(int(self.headers.get("Content-Length", 0)))
    def out(self, body, code=200):
        if not isinstance(body, bytes): body = json.dumps(body).encode()
        self.wfile.write(b"HTTP/1.1 %d X\r\nContent-Type: application/json\r\nContent-Length: %d\r\n\r\n" % (code, len(body)) + body)
        self.wfile.flush()
    def do_GET(self):  # /_take: 지난번 이후의 호출 기록을 돌려주고 비운다
        got = events[:]; events.clear(); self.out({"events": got, "used": used})
    def do_POST(self):
        start = time.perf_counter(); raw = self.read()
        if self.path == "/_ctl": state.update(json.loads(raw)); return self.out(state)
        with lock:
            kind, n = {"/v1/messages": "llm", "/embed/jd": "embedding", "/rerank": "rerank"}.get(self.path), None
            try:
                body = json.loads(raw)
                if kind == "rerank":
                    n = len(body["candidates"])
                    answer = team.post(kind, self.path, raw) if state["rerank"] == "real" else \
                        {"results": [{"id": c["id"], "source": c["source"], "score": 1 / (i + 1)} for i, c in enumerate(body["candidates"])]}
                elif kind in ("llm", "embedding"):
                    key = body["text"] if kind == "embedding" else re.search(r"원본 검색어: (.*)", body["messages"][0]["content"])[1].strip()
                    hit = store[kind].get(key)
                    if hit: wait(start, hit["ms"])
                    else:
                        if not state["record"]: raise RuntimeError("not_in_store")
                        t = time.perf_counter()
                        value = call_llm(raw)["content"][0]["text"] if kind == "llm" else json.loads(team.post(kind, self.path, raw))["vector"]
                        hit = store[kind][key] = {"value": value, "ms": round((time.perf_counter() - t) * 1000, 1)}
                        save(STORE, store)
                    answer = {"content": [{"type": "text", "text": hit["value"]}]} if kind == "llm" else {"vector": hit["value"]}
                else: raise RuntimeError("unknown_path")
                error, code = None, 200
            except Exception as e:
                answer, error, code = {"error": "proxy"}, str(e) if isinstance(e, RuntimeError) else type(e).__name__, 502
            events.append({"kind": kind, "n": n, "ms": round((time.perf_counter() - start) * 1000, 2), "error": error})
        self.out(answer, code)

ThreadingHTTPServer(("127.0.0.1", 18098), H).serve_forever()
