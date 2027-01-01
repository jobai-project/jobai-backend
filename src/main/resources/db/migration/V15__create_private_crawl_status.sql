-- 회사별로 목록을 끝까지 받았는지. 계속 미완료인 회사는 끝난 공고가 마감되지 않으므로 찾아낼 수 있어야 한다.
-- 되돌리기: 이전 버전 코드는 이 테이블을 쓰지 않는다. 지우려면 DROP TABLE private_crawl_status;
CREATE TABLE IF NOT EXISTS private_crawl_status (
    company              VARCHAR(255) PRIMARY KEY,
    incomplete_days      INTEGER NOT NULL DEFAULT 0,
    last_incomplete_date DATE,
    last_complete_date   DATE,
    last_reason          VARCHAR(50)
);
