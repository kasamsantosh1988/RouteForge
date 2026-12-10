package com.rsa.routeforge.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.List;

/**
 * Cross-origin (CORS) access, off by default.
 * <p>
 * CORS only matters when JavaScript in a browser page on another domain calls an endpoint and reads the
 * answer. Server-to-server callbacks (a payment gateway or KYC provider posting to us) and browser redirects
 * or form posts to a callback URL do not need it. So nothing is allowed unless the host application lists
 * the paths and the exact origins that need it:
 * <pre>
 * routeforge.cors.enabled=true
 * routeforge.cors.paths=/rsa/payments/callback
 * routeforge.cors.allowed-origins=https://partner-portal.example.com
 * routeforge.cors.allowed-methods=POST        # default POST
 * routeforge.cors.allowed-headers=Content-Type # default Content-Type
 * </pre>
 * A wildcard origin ({@code *}, or any pattern containing {@code *}) is refused at start-up, and credentials
 * (cookies, Authorization) are never allowed cross-origin.
 */
@Configuration
@EnableConfigurationProperties(CorsConfig.CorsProperties.class)
public class CorsConfig {

    private static final Logger log = LoggerFactory.getLogger(CorsConfig.class);

    @ConfigurationProperties(prefix = "routeforge.cors")
    public record CorsProperties(Boolean enabled, List<String> paths, List<String> allowedOrigins,
                                 List<String> allowedMethods, List<String> allowedHeaders, Long maxAgeSeconds) {
    }

    @Bean
    @ConditionalOnProperty(prefix = "routeforge.cors", name = "enabled", havingValue = "true")
    public CorsFilter corsFilter(CorsProperties props) {
        return new CorsFilter(corsSource(props));
    }

    /** Builds the per-path CORS rules and refuses unsafe settings. */
    static UrlBasedCorsConfigurationSource corsSource(CorsProperties props) {
        List<String> paths = nonBlank(props.paths());
        List<String> origins = nonBlank(props.allowedOrigins());
        if (paths.isEmpty() || origins.isEmpty()) {
            throw new IllegalStateException(
                    "routeforge.cors.enabled=true needs routeforge.cors.paths and routeforge.cors.allowed-origins");
        }
        for (String origin : origins) {
            if (origin.contains("*")) {
                throw new IllegalStateException("routeforge.cors.allowed-origins must list exact origins; '"
                        + origin + "' is a wildcard");
            }
            if (!origin.startsWith("https://") && !origin.startsWith("http://localhost")) {
                log.warn("CORS origin '{}' is not https", origin);
            }
        }

        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(origins);
        config.setAllowedMethods(nonBlank(props.allowedMethods()).isEmpty() ? List.of("POST") : nonBlank(props.allowedMethods()));
        config.setAllowedHeaders(nonBlank(props.allowedHeaders()).isEmpty() ? List.of("Content-Type") : nonBlank(props.allowedHeaders()));
        config.setAllowCredentials(false);
        config.setMaxAge(props.maxAgeSeconds() != null ? props.maxAgeSeconds() : 1800L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        paths.forEach(path -> source.registerCorsConfiguration(path, config));
        log.info("CORS allowed for {} from {} (methods {}, headers {})", paths, origins,
                config.getAllowedMethods(), config.getAllowedHeaders());
        return source;
    }

    private static List<String> nonBlank(List<String> values) {
        return values == null ? List.of() : values.stream().filter(v -> v != null && !v.isBlank()).map(String::trim).toList();
    }
}
