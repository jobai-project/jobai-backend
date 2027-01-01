package com.jobai.backend.domain.privatejobposting.repository;

import com.jobai.backend.domain.privatejobposting.entity.PrivateCrawlStatus;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PrivateCrawlStatusRepository extends JpaRepository<PrivateCrawlStatus, String> {
}
