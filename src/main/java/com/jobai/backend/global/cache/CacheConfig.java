package com.jobai.backend.global.cache;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.util.StringUtils;

import java.time.Duration;

/** L1(Caffeine) + L2(Redis) 2단계 캐시 매니저를 등록하는 설정. */
@Configuration
@EnableCaching
@Profile("!classify & !export & !collect")
public class CacheConfig {

    /**
     * 캐시가 Redis 를 기다리는 최대 시간. 설정하지 않으면 명령 60초, 접속 10초(Lettuce 기본값)다.
     *
     * <p>검색 한 번은 캐시를 순서대로 최대 6번 부른다(결과·쿼리 확장·임베딩의 조회와 저장).
     * 연결된 뒤에는 Redis 가 응답 없이 멈춰도 500ms × 6 = 3초만 더 걸려, 같은 요청의 외부 호출 제한(10초, 30초)보다 짧다.
     * 첫 연결 전에는 차례를 기다리는 시간이 더해질 수 있어 그 시간도 같은 값으로 제한한다({@link CacheRedisConnectionFactory}).
     * 정상일 때는 같은 서버의 Redis 가 몇 ms 안에 답하므로 걸리지 않는다.</p>
     */
    static final Duration REDIS_TIMEOUT = Duration.ofMillis(500);

    /** 캐시 전용 연결. 알림과 Kafka 가 쓰는 연결의 동작을 바꾸지 않도록 따로 둔다. */
    @Bean(defaultCandidate = false)
    public LettuceConnectionFactory cacheRedisConnectionFactory(
            @Value("${redis.host}") String host,
            @Value("${redis.port}") int port,
            @Value("${redis.password:}") String password
    ) {
        RedisStandaloneConfiguration server = new RedisStandaloneConfiguration(host, port);
        if (StringUtils.hasText(password)) {
            server.setPassword(password);
        }
        return new CacheRedisConnectionFactory(server, LettuceClientConfiguration.builder()
                .commandTimeout(REDIS_TIMEOUT)
                .clientOptions(ClientOptions.builder()
                        .socketOptions(SocketOptions.builder().connectTimeout(REDIS_TIMEOUT).build())
                        .build())
                .build(), REDIS_TIMEOUT);
    }

    @Bean
    public CacheManager cacheManager(@Qualifier("cacheRedisConnectionFactory") RedisConnectionFactory redisConnectionFactory,
                                     MeterRegistry meterRegistry) {
        return new TwoLevelCacheManager(redisConnectionFactory, meterRegistry);
    }
}
