package com.jobai.backend.global.cache;

import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 첫 연결을 기다리는 시간도 제한하는 캐시 전용 연결.
 *
 * <p>{@link LettuceConnectionFactory}는 첫 연결을 한 번에 한 스레드만 시도한다. Redis가 응답 없이 멈추면
 * 나머지가 제한 없이 줄을 서서, 뒤쪽 요청은 앞선 시도의 시간을 모두 더한 만큼 기다린다.
 * 여기서는 정해진 시간 안에 차례가 오지 않으면 연결 실패로 끝내 캐시 미스로 처리되게 한다.</p>
 */
class CacheRedisConnectionFactory extends LettuceConnectionFactory {

    private final Duration maxWait;
    private final ReentrantLock firstConnect = new ReentrantLock();
    private volatile boolean connected;

    CacheRedisConnectionFactory(RedisStandaloneConfiguration server, LettuceClientConfiguration client, Duration maxWait) {
        super(server, client);
        this.maxWait = maxWait;
    }

    @Override
    public RedisConnection getConnection() {
        // 한 번 연결된 뒤에는 끊겨도 Lettuce가 다시 연결하고 명령마다 제한 시간이 적용된다
        if (connected) {
            return super.getConnection();
        }
        awaitTurn();
        try {
            RedisConnection connection = super.getConnection();
            connected = true;
            return connection;
        } finally {
            firstConnect.unlock();
        }
    }

    private void awaitTurn() {
        try {
            if (!firstConnect.tryLock(maxWait.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new RedisConnectionFailureException("다른 요청이 Redis 첫 연결을 시도하는 중");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RedisConnectionFailureException("Redis 첫 연결을 기다리다 중단됨", e);
        }
    }
}
