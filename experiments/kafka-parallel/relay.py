"""앱이 밖으로 나가는 유일한 길. 표준 라이브러리만 쓴다.
8001  /score/private 만 팀 AI 서버로 넘긴다(stub 이면 가짜 답). 그 밖의 주소는 막고 기록한다
9000  제어와 앱 중계 (/ctl/..., /app/...). 호스트의 127.0.0.1 에만 연다
"""
import http.client, json, os, threading, time, urllib.error, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HOST, PORT, LIMIT = os.environ["AI_HOST"], int(os.environ["AI_PORT"]), int(os.environ["AI_LIMIT"])
lock, gate, local = threading.Lock(), threading.Semaphore(6), threading.local()
S = {"mode": "stub", "stub_ms": 20, "used": int(os.environ["AI_USED"]), "inflight": 0, "peak": 0, "calls": [], "blocked": []}

def team(raw):
    """앱 연결 하나가 팀 서버 연결 하나를 쓴다. 쉬던 연결이 끊긴 경우에만 새로 연결해 한 번 더 보낸다."""
    for attempt in (0, 1):
        conn = getattr(local, "conn", None); reused = conn is not None and time.time() - local.last < 3
        if not reused:
            if conn: conn.close()
            conn = local.conn = http.client.HTTPConnection(HOST, PORT, timeout=15)
        with lock:
            if S["used"] >= LIMIT: return 503, b'{"error":"limit"}', attempt
            S["used"] += 1
        try:
            conn.request("POST", "/score/private", raw, {"Content-Type": "application/json"})
            r = conn.getresponse(); body = r.read(); local.last = time.time(); return r.status, body, attempt
        except (ConnectionError, http.client.HTTPException, OSError) as e:
            conn.close(); local.conn = None
            if attempt or not reused or isinstance(e, TimeoutError): return 502, json.dumps({"error": type(e).__name__}).encode(), attempt

class Base(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"; disable_nagle_algorithm = True; wbufsize = -1
    def log_message(self, *a): pass
    def body(self):
        if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
            out = b""
            while (n := int(self.rfile.readline().strip() or b"0", 16)): out += self.rfile.read(n); self.rfile.readline()
            self.rfile.readline(); return out
        return self.rfile.read(int(self.headers.get("Content-Length") or 0))
    def reply(self, code, b):
        if not isinstance(b, bytes): b = json.dumps(b).encode()
        self.send_response(code); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(b)))
        self.end_headers(); self.wfile.write(b); self.wfile.flush()

class AI(Base):
    def go(self):
        raw = self.body()
        if self.command != "POST" or self.path != "/score/private":
            with lock: S["blocked"].append(f"{self.command} {self.path}")
            return self.reply(403, {"error": "blocked"})
        with lock: S["inflight"] += 1; S["peak"] = max(S["peak"], S["inflight"])
        t = time.time(); retried = 0
        with gate:
            if S["mode"] == "real": code, out, retried = team(raw)
            else:
                time.sleep(S["stub_ms"] / 1000); code = 200
                out = json.dumps(dict(score=50.0, above_threshold=False, ts=0, cs=0, qs=0, gp=0, matched_skills=[], missing_skills=[], career_met=True, score_reason="stub", penalties=[])).encode()
        with lock: S["inflight"] -= 1; S["calls"].append([round(t, 4), round((time.time() - t) * 1000, 2), code, retried, len(raw)])
        self.reply(code, out)
    do_GET = do_POST = go

class Ctl(Base):
    def go(self):
        raw = self.body(); p = self.path
        if p == "/ctl/take":          # 지난번 이후의 기록을 돌려주고 비운다
            with lock:
                out = {k: S[k] for k in ("mode", "used", "peak", "calls", "blocked", "inflight")} | {"now": time.time()}
                S.update(calls=[], blocked=[], peak=0)
            return self.reply(200, out)
        if p == "/ctl/set": S.update({k: v for k, v in json.loads(raw).items() if k in ("mode", "stub_ms")}); return self.reply(200, {})
        r = urllib.request.Request("http://app:8080" + p[4:], data=raw if self.command == "POST" else None, method=self.command)
        r.add_header("Cookie", self.headers.get("Cookie") or ""); sent = time.time()
        try:
            with urllib.request.urlopen(r, timeout=20) as x: code, out = x.status, x.read().decode()
        except urllib.error.HTTPError as e: code, out = e.code, e.read().decode(errors="replace")[:300]
        except OSError as e: code, out = 599, str(e)
        self.reply(200, {"sent": sent, "status": code, "body": out})
    do_GET = do_POST = go

class Srv(ThreadingHTTPServer): daemon_threads = True; request_queue_size = 64
threading.Thread(target=Srv(("0.0.0.0", 8001), AI).serve_forever, daemon=True).start()
Srv(("0.0.0.0", 9000), Ctl).serve_forever()
