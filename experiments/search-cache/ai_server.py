"""팀 AI 서버 주소를 이 폴더의 .env(git 제외)에서 읽는다. 주소는 출력하지 않는다. 요청은 /health, /embed/jd, /rerank 만 보낸다."""
import http.client, json, os, socket, time
from pathlib import Path
from urllib.parse import urlsplit

ENV = Path(__file__).resolve().parent / ".env"

def address():
    url = os.environ.get("MEASURE_AI_URL")
    if not url:
        lines = [l.strip() for l in ENV.read_text("utf-8").splitlines()]
        url = [l.split("=", 1)[1].strip().strip("\"'") for l in lines if l.startswith("AI_SERVER_BASE_URL=")][-1]
    u = urlsplit(url)
    return u.hostname, u.port or 80

def tcp_ms():
    """TCP 연결 한 번에 걸린 시간. 왕복 시간 한 번과 거의 같다."""
    t = time.perf_counter(); socket.create_connection(address(), 5).close()
    return (time.perf_counter() - t) * 1000

class Client:
    def __init__(self): self.c = http.client.HTTPConnection(*address(), timeout=30)
    def health(self):
        t = time.perf_counter()
        self.c.request("GET", "/health"); r = self.c.getresponse(); r.read()
        if r.status != 200: raise RuntimeError(f"/health HTTP {r.status}")
        return (time.perf_counter() - t) * 1000
    def post(self, path, body):
        assert path in ("/embed/jd", "/rerank")
        t = time.perf_counter()
        self.c.request("POST", path, json.dumps(body).encode(), {"Content-Type": "application/json"})
        r = self.c.getresponse(); raw = r.read()
        if r.status != 200: raise RuntimeError(f"{path} HTTP {r.status}")
        return json.loads(raw), (time.perf_counter() - t) * 1000
