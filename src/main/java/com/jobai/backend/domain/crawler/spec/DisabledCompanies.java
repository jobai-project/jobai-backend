package com.jobai.backend.domain.crawler.spec;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 수집을 끈 회사(스펙 {@code enabled: false}). 이 회사의 공고는 더 갱신되지 않으므로 홈·검색·매칭 등 목록 조회에서 뺀다.
 * 공고는 지우지 않으며, 스크랩 목록과 상세 화면에서는 계속 보인다. 스펙에서 enabled 를 지우고 배포하면 다시 보인다.
 */
@Slf4j
public final class DisabledCompanies {

    /** 스펙은 배포할 때만 바뀌므로 한 번만 읽는다. NOT IN 에 넘기는 목록이 비지 않도록 회사명이 될 수 없는 빈 문자열을 항상 넣는다. */
    private static final List<String> NAMES = load("classpath*:specs/*.yaml");

    private DisabledCompanies() {}

    /** 조회 조건 {@code company NOT IN (...)} 에 넘길 목록. 비어 있지 않다. */
    public static List<String> names() {
        return NAMES;
    }

    static List<String> load(String pattern) {
        List<String> names = new ArrayList<>(List.of(""));
        try {
            for (Resource resource : new PathMatchingResourcePatternResolver().getResources(pattern)) {
                try (InputStream in = resource.getInputStream()) {
                    CrawlSpec spec = new SpecLoader().loadFromString(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    if (!spec.isEnabled() && spec.getCompany() != null && !names.contains(spec.getCompany())) {
                        names.add(spec.getCompany());
                    }
                } catch (IOException e) {
                    log.warn("[수집끔] 스펙을 읽지 못해 켜진 회사로 봅니다: {} ({})", resource.getFilename(), e.getClass().getSimpleName());
                }
            }
        } catch (IOException e) {
            log.error("[수집끔] 스펙 목록을 읽지 못해 아무 회사도 숨기지 않습니다", e);
        }
        return List.copyOf(names);
    }
}
