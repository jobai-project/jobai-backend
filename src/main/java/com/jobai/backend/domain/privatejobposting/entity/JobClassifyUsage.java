package com.jobai.backend.domain.privatejobposting.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDate;

/** 공고 분류 LLM 의 하루(한국 시간) 호출 수. */
@Entity
@Table(name = "job_classify_usage")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class JobClassifyUsage {

    @Id
    private LocalDate callDate;

    @Column(nullable = false)
    private int calls;
}
