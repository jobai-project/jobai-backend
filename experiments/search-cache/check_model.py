"""AI 서버의 JD 모델이 DB 임베딩을 만든 모델과 같은지 확인한다. 유료 호출 없음."""
import json, math, subprocess, sys
import ai_server

sys.stdout.reconfigure(encoding="utf-8")
sql = ("select json_build_object('id', source_id, 't', embedding_text, 'v', embedding::text) from job_embeddings "
       "where source='PRIVATE' order by md5(id::text) limit 5")
rows = subprocess.run(["docker", "exec", "jobai-cache-measure-db", "psql", "-U", "postgres", "-d", "jobai", "-Atc", sql],
                      capture_output=True, text=True, encoding="utf-8", check=True).stdout.splitlines()
client, worst = ai_server.Client(), 1.0
for row in map(json.loads, rows):
    new, ms = client.post("/embed/jd", {"text": row["t"]})
    new, old = new["vector"], json.loads(row["v"])
    cos = sum(a * b for a, b in zip(new, old)) / math.hypot(*new) / math.hypot(*old)
    worst = min(worst, cos)
    print(f"공고 {row['id']}: 유사도 {cos:.6f}, {ms:.0f}ms")
print(f"{len(rows)}건, 가장 낮은 유사도 {worst:.6f}")
sys.exit(0 if rows and worst > 0.999 else "모델이 다릅니다. 측정하지 마세요")
