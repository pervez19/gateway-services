package com.mycompany.gatewayservices.filter;

import com.mycompany.gatewayservices.route.RouterValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.support.ipresolver.RemoteAddressResolver;
import org.springframework.cloud.gateway.support.ipresolver.XForwardedRemoteAddressResolver;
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
 * SECURITY STEP 1 of 3: "Is this client sending too many requests?"
 *
 * How it works:
 *   - Time is cut into 1-minute windows.
 *   - For every client IP we keep a counter in Redis for the current window,
 *     e.g. key "rate:all:10.0.0.5:29012345" (29012345 = minute number since 1970).
 *   - Each request adds 1 to the counter. Above the limit -> 429 Too Many Requests + "Retry-After" header.
 *   - The counter expires by itself after 1 minute, so a new window starts from 0.
 *   - Redis is shared, so all gateway instances see the same count.
 *
 * Two limits:
 *   - Login-type endpoints (sign-in, sign-up, forgot/reset password...) -> authRequestsPerMinute (default 10),
 *     because attackers brute-force passwords there.
 *   - Everything else -> requestsPerMinute (default 100).
 *
 * If Redis is down, requests are let through: a Redis outage must not take the whole API down.
 * (The API key check in step 2 still protects the services.)
 */
@Slf4j
@Component
public class RateLimitFilter implements GlobalFilter, Ordered {

    static final long WINDOW_SECONDS = 60;

    /** Endpoints with the strict limit: the public auth endpoints + password change. */
    static final Set<String> STRICT_PATHS = Stream.concat(
                    RouterValidator.openApiEndpoints.stream(),
                    Stream.of("/api/v1/auth/reset-password"))
            .collect(Collectors.toUnmodifiableSet());

    private final StringRedisTemplate redis;
    private final long requestsPerMinute;
    private final long authRequestsPerMinute;
    private final RemoteAddressResolver clientAddressResolver;

    /**
     * @param trustedProxyCount how many proxies / load balancers of OUR OWN sit in front of the gateway.
     *                          0 (default) = clients connect directly: use the TCP connection address and
     *                          ignore X-Forwarded-For (a client could write any IP in it to dodge the limit).
     *                          1 = one load balancer: take the client IP it wrote into X-Forwarded-For.
     */
    public RateLimitFilter(StringRedisTemplate redis,
                           @Value("${applications.rateLimit.requestsPerMinute:100}") long requestsPerMinute,
                           @Value("${applications.rateLimit.authRequestsPerMinute:10}") long authRequestsPerMinute,
                           @Value("${applications.rateLimit.trustedProxyCount:0}") int trustedProxyCount) {
        this.redis = redis;
        this.requestsPerMinute = requestsPerMinute;
        this.authRequestsPerMinute = authRequestsPerMinute;
        this.clientAddressResolver = trustedProxyCount > 0
                ? XForwardedRemoteAddressResolver.maxTrustedIndex(trustedProxyCount)
                : new RemoteAddressResolver() { }; // default implementation = TCP connection address
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();
        boolean isAuthEndpoint = STRICT_PATHS.contains(path);
        long limit = isAuthEndpoint ? authRequestsPerMinute : requestsPerMinute;

        long nowSeconds = Instant.now().getEpochSecond();
        long currentMinute = nowSeconds / WINDOW_SECONDS;
        String endpointGroup = isAuthEndpoint ? path : "all"; // each auth endpoint has its own counter
        String counterKey = "rate:" + endpointGroup + ":" + clientIp(exchange) + ":" + currentMinute;

        return countThisRequest(counterKey).flatMap(requestCount -> {
            if (requestCount <= limit) {
                return chain.filter(exchange); // under the limit: go on to step 2 (ApiKeyFilter)
            }
            long secondsUntilNextWindow = WINDOW_SECONDS - nowSeconds % WINDOW_SECONDS;
            exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER, String.valueOf(secondsUntilNextWindow));
            return Mono.error(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Too many requests. Please try again later."));
        });
    }

    /** Adds 1 to the counter and returns the new value. Returns 0 (= allow) when Redis is unreachable. */
    private Mono<Long> countThisRequest(String counterKey) {
        return Mono.fromCallable(() -> {
                    // Create the counter with its 1-minute expiry first, so it can never live forever.
                    redis.opsForValue().setIfAbsent(counterKey, "0", Duration.ofSeconds(WINDOW_SECONDS));
                    Long count = redis.opsForValue().increment(counterKey);
                    return count != null ? count : 0L;
                })
                .subscribeOn(Schedulers.boundedElastic()) // Redis client is blocking: keep it off the Netty event loop
                .onErrorResume(ex -> {
                    log.error("Rate limit check skipped, Redis error: {}", ex.getMessage());
                    return Mono.just(0L);
                });
    }

    private String clientIp(ServerWebExchange exchange) {
        InetSocketAddress address = clientAddressResolver.resolve(exchange);
        return address != null && address.getAddress() != null ? address.getAddress().getHostAddress() : "unknown";
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE; // runs first: floods are cut before any API-key or JWT work
    }
}
