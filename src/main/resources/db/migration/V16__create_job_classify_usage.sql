-- 공고 분류 LLM 의 하루 호출 수. 하루 상한을 서버 재시작과 여러 서버에서도 지키려고 DB 에 둔다.
-- 되돌리기: 이전 버전 코드는 이 테이블을 쓰지 않는다. 지우려면 DROP TABLE job_classify_usage;
CREATE TABLE IF NOT EXISTS job_classify_usage (
    call_date DATE PRIMARY KEY,
    calls     INTEGER NOT NULL DEFAULT 0
);
