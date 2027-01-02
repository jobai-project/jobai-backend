"""도구 점검용 가짜 LLM·AI 서버. 127.0.0.1 에서만 듣는다. 여기서 나온 시간은 결과로 쓰지 않는다."""
import json, subprocess
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# 빈 결과가 나오지 않게, 복사본 DB 에 있는 공고 벡터 하나를 모든 임베딩 응답으로 쓴다.
VECTOR = json.loads(subprocess.run(["docker", "exec", "jobai-cache-measure-db", "psql", "-U", "postgres", "-d", "jobai",
    "-Atc", "select embedding from job_embeddings order by id limit 1"], capture_output=True, text=True, check=True).stdout)

class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def do_GET(self): self.out({"status": "ok"})
    def do_POST(self):
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            raw = b""
            while (n := int(self.rfile.readline().strip(), 16)):
                raw += self.rfile.read(n); self.rfile.readline()
            self.rfile.readline()
        else:
            raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        body = json.loads(raw)
        if self.path == "/v1/messages":
            self.out({"content": [{"type": "text", "text": "SEMANTIC_PREFERRED[STUB]: 협업, 성장"}]})
        elif self.path.startswith("/embed"):
            self.out({"vector": VECTOR})
        elif self.path == "/rerank":
            self.out({"results": [{"id": c["id"], "source": c["source"], "score": 1.0 / (i + 1)}
                                  for i, c in enumerate(body["candidates"])]})
        else: self.send_error(404)
    def out(self, o):
        b = json.dumps(o).encode()
        self.send_response(200); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)

ThreadingHTTPServer(("127.0.0.1", 18099), H).serve_forever()
