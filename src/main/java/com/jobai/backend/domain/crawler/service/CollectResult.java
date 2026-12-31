package com.jobai.backend.domain.crawler.service;

import java.util.List;

/**
 * 수집 결과와, 목록을 끝까지 받았는지.
 *
 * @param incompleteReason 끝까지 받았다고 확신할 수 없는 이유. null 이면 끝까지 받음
 */
public record CollectResult(List<JobRecord> records, IncompleteReason incompleteReason) {

    public enum IncompleteReason {
        /** 0건. 정말 없는지, 못 받았는지 구분할 수 없음 */
        EMPTY,
        /** 쪽 수 상한에서 멈춤 */
        MAX_PAGES,
        /** 응답의 총건수보다 적게 받음 */
        FEWER_THAN_TOTAL,
        /** 중간에 빠진 공고가 있을 수 있음: offset 이동량이 받은 건수보다 크거나, 중간 쪽이 짧음 */
        SKIPPED_ITEMS,
        /** 빈 쪽을 만났지만 마지막 쪽인지 알 수 없음 */
        END_UNCERTAIN,
        /** 수집 중 예외 */
        FETCH_ERROR,
        /** 저장 중 예외 */
        SAVE_ERROR
    }

    public boolean complete() {
        return incompleteReason == null;
    }
}
