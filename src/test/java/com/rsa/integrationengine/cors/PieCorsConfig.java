package com.rsa.integrationengine.cors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Cross-origin (CORS) access for the paths listed in {@code cors.paths}, from the origins listed in
 * {@code cors.allowed-origins} only. Every other path gets no CORS headers, so browsers block cross-origin reads.
 * <pre>
 * cors.paths=/rsa/payments/callback,/rsa/kyc/callback/datafetch
 * cors.allowed-origins=https://pg.partner.example,kyc.partner.example
 * cors.allowed-methods=POST            # optional, default POST
 * cors.allowed-headers=Content-Type    # optional, default Content-Type
 * cors.max-age-seconds=1800            # optional
 * </pre>
 * <ul>
 *   <li>Lists are comma-separated (or {@code cors.paths[0]=...}, {@code cors.paths[1]=...}).</li>
 *   <li>A path may end with {@code /**} to cover everything under it.</li>
 *   <li>An origin without a scheme ({@code kyc.partner.example}) is taken as {@code https://kyc.partner.example}.
 *       Write {@code http://host:port} explicitly when needed.</li>
 *   <li>Wildcards ({@code *}) are refused at start-up, and credentials (cookies) are never allowed cross-origin.</li>
 *   <li>A browser request to a listed path from an origin that is not listed is refused (403) by Spring's CORS
 *       check. Server-to-server calls carry no {@code Origin} header and are not affected.</li>
 * </ul>
 * Replaces {@code DynamicCorsFilter}. Delete that class and the {@code allowedOrigins} property.
 */


public class PieCorsConfig {

    private static final Logger log = LoggerFactory.getLogger(PieCorsConfig.class);

    @ConfigurationProperties(prefix = "cors")
    public record CorsProperties(List<String> paths, List<String> allowedOrigins, List<String> allowedMethods,
                                 List<String> allowedHeaders, Long maxAgeSeconds) {
    }

    @Bean
    public CorsFilter corsFilter(CorsProperties props) {
        return new CorsFilter(corsSource(props));
    }

    /** Builds the per-path CORS rules and refuses unsafe settings. */
    static UrlBasedCorsConfigurationSource corsSource(CorsProperties props) {
        List<String> paths = clean(props.paths());
        List<String> origins = new ArrayList<>();
        for (String origin : clean(props.allowedOrigins())) {
            origins.add(toOrigin(origin));
        }
        if (paths.isEmpty() || origins.isEmpty()) {
            throw new IllegalStateException("CorsConfig needs cors.paths and cors.allowed-origins");
        }

        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(origins);
        config.setAllowedMethods(clean(props.allowedMethods()).isEmpty() ? List.of("POST") : clean(props.allowedMethods()));
        config.setAllowedHeaders(clean(props.allowedHeaders()).isEmpty() ? List.of("Content-Type") : clean(props.allowedHeaders()));
        config.setAllowCredentials(false);
        config.setMaxAge(props.maxAgeSeconds() != null ? props.maxAgeSeconds() : 1800L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        for (String path : paths) {
            source.registerCorsConfiguration(path, config);
        }
        log.info("CORS allowed for {} from {} (methods {}, headers {})", paths, origins,
                config.getAllowedMethods(), config.getAllowedHeaders());
        return source;
    }

    /** "kyc.partner.example" → "https://kyc.partner.example"; refuses wildcards, paths and "null". */
    static String toOrigin(String value) {
        String v = value.trim();
        if (v.contains("*")) {
            throw new IllegalStateException("cors.allowed-origins must list exact origins; '" + v + "' is a wildcard");
        }
        if (v.equalsIgnoreCase("null")) {
            throw new IllegalStateException("cors.allowed-origins must not contain 'null'");
        }
        String origin = v.contains("://") ? v : "https://" + v;
        while (origin.endsWith("/")) {
            origin = origin.substring(0, origin.length() - 1);
        }
        if (origin.indexOf('/', origin.indexOf("://") + 3) >= 0) {
            throw new IllegalStateException("cors.allowed-origins takes scheme://host[:port] only, not a URL path: '" + v + "'");
        }
        if (!origin.toLowerCase(Locale.ROOT).startsWith("https://") && !origin.startsWith("http://localhost")) {
            log.warn("CORS origin '{}' is not https", origin);
        }
        return origin;
    }

    private static List<String> clean(List<String> values) {
        return values == null ? List.of() : values.stream().filter(v -> v != null && !v.isBlank()).map(String::trim).toList();
    }
}
