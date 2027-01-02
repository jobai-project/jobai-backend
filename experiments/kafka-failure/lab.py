"""실험용 보조 서버. 표준 라이브러리만 쓴다.

8001  가짜 AI 서버 (/score/private, /score/public, 공공데이터 빈 목록)
6379  Redis 중계기 (지정한 명령 직전에서 멈출 수 있다)
9000  제어·앱 중계 (/ctl/..., /app/...)
"""
import json, re, socket, threading, time, urllib.request, urllib.error
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

lock = threading.Lock()
S = {"mode": "normal", "delay": 0.5, "slow": 15.0, "public_delay": 4.0,
     "fail_last_of": 0, "calls": [], "inflight": 0, "ok_pairs": {}, "seen": set(), "public": 0}
R = {"arm": 0, "count": 0, "fired": None, "frozen": False, "conns": set(), "writes": {}, "rec_arm": 0, "rec": 0}


class Quiet(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def reply(self, code, obj):
        b = json.dumps(obj).encode() if not isinstance(obj, bytes) else obj
        self.send_response(code); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def body(self):
        n = self.headers.get("Content-Length")
        if n: return self.rfile.read(int(n))
        if "chunked" in (self.headers.get("Transfer-Encoding") or ""):
            out = b""
            while True:
                size = int(self.rfile.readline().strip() or b"0", 16)
                if size == 0: self.rfile.readline(); return out
                out += self.rfile.read(size); self.rfile.readline()
        return b""


class AI(Quiet):
    def do_GET(self): self.reply(200, {"resultCode": 200, "resultMsg": "ok", "totalCount": 0, "result": []})
    def do_POST(self):
        req = json.loads(self.body() or b"{}")
        if self.path == "/score/public":
            with lock: S["public"] += 1
            time.sleep(S["public_delay"])
            return self.reply(200, dict(score=10, above_threshold=False, kw=0, cs=0, ws=0, gp=0, matched_skills=[],
                missing_skills=[], matched_certs=[], missing_certs=[], job_cluster="x", resume_cluster="x",
                score_reason="fake", penalties=[]))
        if self.path != "/score/private": return self.reply(404, {})
        pid = int(re.match(r"POST-(\d+)", req["jd_text"]).group(1))
        t0 = time.time()
        with lock:
            first = pid not in S["seen"]; S["seen"].add(pid); S["inflight"] += 1
            mode = S["mode"]; delay = S["slow"] if mode == "slow" else S["delay"]; code = 200
            if first and S["fail_last_of"] and len(S["seen"]) == S["fail_last_of"]: delay, code = 3.0, 503
        try:
            time.sleep(delay)
            if S["mode"] == "down": self.close_connection = True; code = 0; return
            self.reply(code, dict(score=80 + pid % 20, above_threshold=True, matched_skills=["Java"], missing_skills=[],
                career_met=True, score_reason="fake", model_version="fake-1") if code == 200 else {"detail": "fake"})
        except OSError: code = -1
        finally:
            with lock:
                S["inflight"] -= 1; S["calls"].append([pid, t0, time.time(), code])
                if code == 200: S["ok_pairs"][pid] = S["ok_pairs"].get(pid, 0) + 1


class AiServer(ThreadingHTTPServer):
    daemon_threads = True; allow_reuse_address = True; request_queue_size = 128
    def __init__(self): self.socks = set(); super().__init__(("0.0.0.0", 8001), AI)
    def process_request(self, r, a): self.socks.add(r); super().process_request(r, a)
    def handle_error(self, *a): pass
    def kill(self):
        self.shutdown(); self.server_close()
        for s in list(self.socks):
            try: s.shutdown(socket.SHUT_RDWR)
            except OSError: pass
ai = {"srv": None}
def ai_up():
    ai["srv"] = AiServer(); threading.Thread(target=ai["srv"].serve_forever, kwargs={"poll_interval": .05}, daemon=True).start()
def set_mode(m):
    if m == S["mode"]: return
    old, S["mode"] = S["mode"], m
    if m == "down": ai["srv"].kill()
    elif old == "down": ai_up()


WRITE = re.compile(rb"\r\n(SADD|INCR|INCRBY|HINCRBY|HSET|SET|EVAL|EVALSHA|MULTI|EXEC|DECR|SREM|ZADD)\r\n", re.I)
INCR = re.compile(rb"\*2\r\n\$4\r\nINCR\r\n\$\d+\r\njobai:scoring:[^\r]*:completed\r\n", re.I)
# 완료 기록의 첫 쓰기. 처리됨 표시(:processed)를 직접 쓰거나 스크립트로 쓰는 명령이며, 실행 시작 스크립트는 뺀다
RECORD = re.compile(rb"\*\d+\r\n\$\d+\r\n(?:SADD|EVALSHA|EVAL)\r\n(?:(?!\r\n\*\d+\r\n\$).)*?jobai:scoring:[^:\r]+:processed\r\n", re.I | re.S)
def pump(src, dst, inspect):
    try:
        while True:
            d = src.recv(65536)
            if not d: break
            while R["frozen"]: time.sleep(.01)
            if inspect and b"jobai:scoring:" in d:
                with lock:
                    for w in WRITE.findall(d): k = w.decode().upper(); R["writes"][k] = R["writes"].get(k, 0) + 1
            if inspect and R["arm"] and not R["fired"]:
                for m in INCR.finditer(d):
                    with lock: R["count"] += 1; hit = R["count"] == R["arm"]
                    if hit:
                        R["frozen"] = True
                        if m.start(): dst.sendall(d[:m.start()])
                        R["fired"] = time.time()      # 이 INCR 과 뒤의 명령은 전달하지 않는다
                        return
            if inspect and R["rec_arm"] and not R["fired"]:
                for m in RECORD.finditer(d):
                    if b":targets:next" in m.group(0): continue
                    with lock: R["rec"] += 1; hit = R["rec"] == R["rec_arm"]
                    if hit:
                        R["frozen"] = True
                        if m.start(): dst.sendall(d[:m.start()])
                        R["fired"] = time.time()
                        return
            dst.sendall(d)
    except OSError: pass
    finally:
        if not R["frozen"]:
            for s in (src, dst):
                try: s.close()
                except OSError: pass
def redis_proxy():
    l = socket.socket(); l.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); l.bind(("0.0.0.0", 6379)); l.listen(64)
    while True:
        c, _ = l.accept()
        try: u = socket.create_connection(("redis", 6379))
        except OSError: c.close(); continue
        R["conns"] |= {c, u}
        threading.Thread(target=pump, args=(c, u, True), daemon=True).start()
        threading.Thread(target=pump, args=(u, c, False), daemon=True).start()


class Ctl(Quiet):
    def go(self):
        p = self.path; data = self.body()
        if p == "/ctl/stats":
            with lock:
                ok = S["ok_pairs"]; c = S["calls"]
                return self.reply(200, dict(now=time.time(), calls=len(c), inflight=S["inflight"], ok_distinct=len(ok),
                    ok_total=sum(ok.values()), dup_ok=sum(v - 1 for v in ok.values()), seen=len(S["seen"]), public=S["public"],
                    first=min((x[1] for x in c), default=None), last_ok=max((x[2] for x in c if x[3] == 200), default=None),
                    mode=S["mode"], redis_fired=R["fired"], incr=R["count"], redis_writes=dict(R["writes"])))
        if p == "/ctl/calls": return self.reply(200, S["calls"])
        if p == "/ctl/set":
            j = json.loads(data)
            if "mode" in j: set_mode(j.pop("mode"))
            if "redis_arm" in j: R["arm"] = j.pop("redis_arm")
            if "record_arm" in j: R["rec_arm"] = j.pop("record_arm")
            if j.pop("redis_release", None):
                old, R["conns"] = R["conns"], set(); R["arm"] = R["rec_arm"] = 0
                for s in old:
                    try: s.close()
                    except OSError: pass
                R["frozen"] = False
            S.update(j); return self.reply(200, {"now": time.time()})
        if p.startswith("/app/"):
            port = 8080
            r = urllib.request.Request(f"http://app:{port}" + p[4:], data=data if self.command == "POST" else None, method=self.command)
            if self.headers.get("Cookie"): r.add_header("Cookie", self.headers["Cookie"])
            try:
                with urllib.request.urlopen(r, timeout=20) as x: return self.reply(x.status, x.read())
            except urllib.error.HTTPError as e: return self.reply(e.code, e.read())
            except Exception as e: return self.reply(599, {"error": str(e)})
        self.reply(404, {})
    do_GET = do_POST = go


ai_up()
threading.Thread(target=redis_proxy, daemon=True).start()
ThreadingHTTPServer(("0.0.0.0", 9000), Ctl).serve_forever()
