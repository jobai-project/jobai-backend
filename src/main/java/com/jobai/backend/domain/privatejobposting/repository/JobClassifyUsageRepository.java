package com.jobai.backend.domain.privatejobposting.repository;

import com.jobai.backend.domain.privatejobposting.entity.JobClassifyUsage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;

public interface JobClassifyUsageRepository extends JpaRepository<JobClassifyUsage, LocalDate> {

    /** 상한 안이면 1을 더하고 1을, 상한이면 그대로 두고 0을 돌려준다. 바깥 트랜잭션이 되돌려져도 호출 수는 남긴다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Modifying
    @Query(value = """
            INSERT INTO job_classify_usage (call_date, calls) VALUES (:date, 1)
            ON CONFLICT (call_date) DO UPDATE SET calls = job_classify_usage.calls + 1
            WHERE job_classify_usage.calls < :limit
            """, nativeQuery = true)
    int addCallWithin(@Param("date") LocalDate date, @Param("limit") int limit);
}
