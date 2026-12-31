package com.jobai.backend.domain.privatejobposting.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDate;

/** 회사별 수집 완료 상태. 재시작해도 며칠째 미완료인지 알 수 있게 DB 에 둔다. */
@Entity
@Table(name = "private_crawl_status")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PrivateCrawlStatus {

    @Id
    private String company;

    /** 완료 없이 이어진 미완료 날 수. 끝까지 받으면 0. */
    @Column(nullable = false)
    private int incompleteDays;

    private LocalDate lastIncompleteDate;
    private LocalDate lastCompleteDate;

    @Column(length = 50)
    private String lastReason;

    public PrivateCrawlStatus(String company) {
        this.company = company;
    }

    public void recordComplete(LocalDate today) {
        incompleteDays = 0;
        lastCompleteDate = today;
        lastReason = null;
    }

    /** 같은 날 여러 번 수집하면 하루로 세고, 그날 이미 끝까지 받은 적이 있으면 세지 않는다. */
    public void recordIncomplete(LocalDate today, String reason) {
        if (!today.equals(lastIncompleteDate) && !today.equals(lastCompleteDate)) {
            incompleteDays++;
        }
        lastIncompleteDate = today;
        lastReason = reason;
    }
}
