-- 끝까지 받은 수집에서 연속으로 안 보인 날 수. 2가 되면 마감한다. 다시 보이면 0.
-- 기존 행은 모두 0에서 시작한다. 마감 여부(is_closed)는 바꾸지 않는다.
-- 되돌리기: 이전 버전 코드는 이 컬럼을 몰라도 동작한다(기본값이 있어 INSERT 도 된다). 지우려면
--   ALTER TABLE private_job_postings DROP COLUMN missing_count, DROP COLUMN last_missing_date;
ALTER TABLE private_job_postings ADD COLUMN IF NOT EXISTS missing_count INTEGER NOT NULL DEFAULT 0;
ALTER TABLE private_job_postings ADD COLUMN IF NOT EXISTS last_missing_date DATE;
