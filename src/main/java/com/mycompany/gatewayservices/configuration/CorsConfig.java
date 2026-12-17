package com.mycompany.gatewayservices.configuration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;

import java.time.Duration;
import java.util.List;

/**
 * CORS: which websites may call this API from a browser.
 *
 * The gateway is the only entry point, so CORS is answered here and nowhere else
 * (routes remove the "Origin" header before proxying, so services never add duplicate CORS headers).
 * This filter runs before the rate-limit / API-key / JWT filters: a browser "preflight" (OPTIONS)
 * request is answered here directly - 200 for an allowed website, 403 for any other.
 *
 * Allowed websites: applications.cors.allowedOrigins, comma-separated, e.g.
 *   http://localhost:[*],https://app.example.com      ("[*]" = any port)
 * Default when the setting is missing: http://localhost:[*]
 */
@Configuration
public class CorsConfig {

    @Bean
    public CorsWebFilter corsWebFilter(@Value("${applications.cors.allowedOrigins:http://localhost:[*]}") String[] allowedOrigins) {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOriginPatterns(List.of(allowedOrigins)); // patterns, so "[*]" works
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("*"));
        cors.setAllowCredentials(true);                         // browser may send cookies / Authorization
        cors.setMaxAge(Duration.ofHours(1));                    // browser caches the preflight answer for 1 hour

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cors);
        return new CorsWebFilter(source);
    }
}
