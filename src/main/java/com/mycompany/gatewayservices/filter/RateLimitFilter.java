package com.mycompany.gatewayservices.filter;

import com.mycompany.gatewayservices.route.RouterValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Fixed one-minute window per client IP, counted in Redis so every gateway instance shares the count.
 * Auth endpoints (sign-in, sign-up, forgot/reset password...) get a much lower limit: brute-force and abuse target.
 */
@Slf4j
@Component
public class RateLimitFilter implements GlobalFilter, Ordered {
    static final long WINDOW_SECONDS = 60;
    // Public auth endpoints + the signed-in password change (guessing the current password).
    static final Set<String> STRICT_PATHS = Stream.concat(RouterValidator.openApiEndpoints.stream(),
            Stream.of("/api/v1/auth/reset-password")).collect(Collectors.toUnmodifiableSet());

    private final StringRedisTemplate redis;
    private final long requestsPerMinute;
    private final long authRequestsPerMinute;

    public RateLimitFilter(StringRedisTemplate redis,
                           @Value("${applications.rateLimit.requestsPerMinute:100}") long requestsPerMinute,
                           @Value("${applications.rateLimit.authRequestsPerMinute:10}") long authRequestsPerMinute) {
        this.redis = redis;
        this.requestsPerMinute = requestsPerMinute;
        this.authRequestsPerMinute = authRequestsPerMinute;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();
        boolean authEndpoint = STRICT_PATHS.contains(path);
        long limit = authEndpoint ? authRequestsPerMinute : requestsPerMinute;
        long now = Instant.now().getEpochSecond();
        String key = "rate:" + (authEndpoint ? path : "all") + ":" + clientIp(exchange) + ":" + now / WINDOW_SECONDS;

        // StringRedisTemplate (Jedis) is blocking: keep it off the Netty event loop.
        return Mono.fromCallable(() -> {
                    redis.opsForValue().setIfAbsent(key, "0", Duration.ofSeconds(WINDOW_SECONDS)); // TTL set before counting
                    Long count = redis.opsForValue().increment(key);
                    return count != null ? count : 0L;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(ex -> {
                    log.error("Rate limit check skipped, Redis error: {}", ex.getMessage());
                    return Mono.just(0L); // Redis down must not take every API down with it
                })
                .flatMap(count -> {
                    if (count > limit) {
                        exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER,
                                String.valueOf(WINDOW_SECONDS - now % WINDOW_SECONDS));
                        return Mono.error(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many requests. Please try again later."));
                    }
                    return chain.filter(exchange);
                });
    }

    // shortcut: uses the TCP peer address; behind a load balancer every client shares its IP - then read X-Forwarded-For set by that trusted proxy.
    private static String clientIp(ServerWebExchange exchange) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        return remote != null && remote.getAddress() != null ? remote.getAddress().getHostAddress() : "unknown";
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE; // first: floods are cut before API-key and JWT work
    }
}
