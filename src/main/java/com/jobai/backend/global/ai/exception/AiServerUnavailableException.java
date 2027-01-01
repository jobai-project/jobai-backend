package com.jobai.backend.global.ai.exception;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.netty.handler.timeout.TimeoutException;
import org.springframework.web.reactive.function.client.WebClientRequestException;

import java.io.IOException;

/**
 * AI 서버가 일시적으로 응답하지 못하는 상태. 잠시 뒤 같은 요청을 다시 보내면 성공할 수 있다.
 *
 * <p>연결 실패, 응답 시간 초과, 5xx, 서킷 열림을 한 타입으로 묶는다. Kafka 에러 핸들러는
 * 예외 타입이 바뀌면 재시도 횟수를 처음부터 세므로, 타입이 섞이면 재시도 한도가 지켜지지 않는다.</p>
 */
public class AiServerUnavailableException extends RuntimeException {

    private AiServerUnavailableException(Throwable cause) {
        super("AI 서버 일시 장애: " + cause.getMessage(), cause);
    }

    /** 일시 장애면 이 타입으로 감싸고, 잘못된 요청처럼 다시 보내도 소용없는 오류는 그대로 돌려준다. */
    public static RuntimeException wrapIfUnavailable(RuntimeException e) {
        return isUnavailable(e) ? new AiServerUnavailableException(e) : e;
    }

    private static boolean isUnavailable(Throwable e) {
        if (e instanceof AiClientException ace) {
            return ace.getStatus().is5xxServerError();
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof JsonProcessingException) return false; // 응답 형식 오류 (IOException 하위 타입)
            if (t instanceof CallNotPermittedException
                    || t instanceof WebClientRequestException
                    || t instanceof TimeoutException
                    || t instanceof IOException) {
                return true;
            }
        }
        return false;
    }
}
