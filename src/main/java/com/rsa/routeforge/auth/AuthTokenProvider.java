package com.rsa.routeforge.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rsa.routeforge.crypto.SecretStoreClient;
import com.rsa.routeforge.error.ErrorCode;
import com.rsa.routeforge.error.ExceptionTranslator;
import com.rsa.routeforge.error.OrchestrationException;
import io.micrometer.common.util.StringUtils;
import lombok.RequiredArgsConstructor;
import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class AuthTokenProvider {

    private static final Logger log = LoggerFactory.getLogger(AuthTokenProvider.class);
    private static final Pattern SECRET_PATTERN = Pattern.compile("\\$\\{([^}]+)}");
    private final SecretStoreClient secretStoreClient;
    private final ProducerTemplate producerTemplate;
    private final ObjectMapper objectMapper;
    private final ExceptionTranslator translator;

    private static final String MASK = "****";
    private static final Set<String> TOKEN_FIELDS =
            Set.of("access_token", "refresh_token", "id_token", "token", "accessToken", "refreshToken", "idToken");
    private final Map<String, CachedToken> cache = new ConcurrentHashMap<>();
    @Autowired
    private Environment env;
    /**
     * Returns a valid token for this auth config, fetching a fresh one only if the cached entry
     * is missing or within its expiry buffer.
     * <p>
     * compute() is atomic per key, so concurrent callers for the same cache key serialize on the
     * fetch rather than each firing their own token request. A still-valid entry short-circuits
     * without ever entering fetchToken.
     */
    public String getToken(AuthConfig auth) {
        return getToken(auth, null);
    }

    /**
     * As {@link #getToken(AuthConfig)}, and reports the token request to {@code onFetch} when one is
     * actually sent (a cached token sends nothing, so reports nothing). The report is made after
     * the cache lock is released, and also when the request fails.
     */
    public String getToken(AuthConfig auth, Consumer<TokenFetch> onFetch) {
        String cacheKey = cacheKeyFor(auth);
        log.info("check cacheKey  Avilability {}",cacheKey);
        TokenFetch[] fetched = new TokenFetch[1];
        try {
            CachedToken token = cache.compute(cacheKey, (key, existing) ->
                    (existing != null && !existing.isNearExpiry(auth.expiryBufferSeconds()))
                            ? existing
                            : fetchToken(auth, fetched));
            //commented this line as listed in rsa security assessment report
            //log.info("token returned {}",token);
            return token.value();
        } finally {
            if (onFetch != null && fetched[0] != null) {
                try {
                    onFetch.accept(fetched[0]);
                } catch (RuntimeException e) {
                    log.warn("Could not report the token request for '{}'", cacheKey, e);
                }
            }
        }
    }

    /**
     * One token request, for the step-call audit. Secret parameters, and the token fields of the
     * response, are already masked.
     */
    public record TokenFetch(String uri, String method, String requestBody, String responseBody,
                             Integer httpStatus, boolean success, long durationMs) {}

    /** Call after a downstream 401 using this auth config — forces a real refetch on the next getToken. */
    public void invalidate(AuthConfig auth) {
        cache.remove(cacheKeyFor(auth));
    }

    private String cacheKeyFor(AuthConfig auth) {
        return auth.name() != null ? auth.name() : auth.tokenUri() + "|" + auth.secretKeyId();
    }

    private CachedToken fetchToken(AuthConfig auth, TokenFetch[] report) {
        long started = System.currentTimeMillis();
        Set<String> secretValues = new HashSet<>();
        Set<String> secretParams = new HashSet<>();
        String resolvedTokenUri = auth.tokenUri() != null ? env.resolvePlaceholders(auth.tokenUri()) : null;
        String method = auth.method() != null ? auth.method() : "POST";
        boolean isJson = "json".equalsIgnoreCase(auth.bodyType());
        String auditRequest = null;
        String raw = null;
        Integer status = null;
        boolean success = false;
        try {
            Map<String, String> params = new LinkedHashMap<>();
            log.info("resolving keys before getToken Call Initiating ");
            if (auth.staticParams() != null) {
                for (Map.Entry<String, String> entry : auth.staticParams().entrySet()) {
                    String value = entry.getValue();
                    Matcher matcher = value == null ? null : SECRET_PATTERN.matcher(value);
                    if (matcher != null && matcher.matches()) {
                        value = secretStoreClient.fetchSecretValue(matcher.group(1));
                        secretParams.add(entry.getKey());
                        if (value != null) secretValues.add(value);
                    }
                    params.put(entry.getKey(), value);
                }
            }
            if (auth.secretKeyId() != null || auth.secretKeyIdPointer()!=null) {
                if (auth.secretParamName() == null) {
                    throw new OrchestrationException(ErrorCode.CONFIG_ERROR,
                            "Auth config '" + cacheKeyFor(auth) + "' sets secretKeyId but not secretParamName");
                }
                String secretKeyId=auth.secretKeyId();
                if(StringUtils.isBlank(secretKeyId))
                    secretKeyId = secretStoreClient.fetchSecretValue(auth.secretKeyIdPointer());

                String secretBytes = secretStoreClient.fetchSecretValue(secretKeyId);
                params.put(auth.secretParamName(), secretBytes);
                secretParams.add(auth.secretParamName());
                if (secretBytes != null) secretValues.add(secretBytes);
            }

            String body = isJson ? toJsonSafely(params) : toFormEncoded(params);
            Map<String, String> masked = new LinkedHashMap<>(params);
            secretParams.forEach(k -> masked.put(k, MASK));
            auditRequest = isJson ? toJsonSafely(masked) : toFormEncoded(masked);

            // The resolved URI (without any query string), so the log shows which endpoint this
            // environment really calls, not the ${...} template.
            log.info("Fetching auth token for '{}' from {}", cacheKeyFor(auth), withoutQuery(resolvedTokenUri));
            Exchange result;
            try {
                result = producerTemplate.request(
                        resolvedTokenUri + "?bridgeEndpoint=true&throwExceptionOnFailure=false",
                        ex -> {
                            ex.getIn().setBody(body);
                            ex.getIn().setHeader(Exchange.HTTP_METHOD, method);
                            ex.getIn().setHeader(Exchange.CONTENT_TYPE,
                                    isJson ? "application/json" : "application/x-www-form-urlencoded");
                        });
            } catch (Exception e) {
                throw translator.translateDownstream(e, "auth:" + cacheKeyFor(auth));
            }

            if (result.getException() != null) {
                throw translator.translateDownstream(result.getException(), "auth:" + cacheKeyFor(auth));
            }

            status = result.getMessage().getHeader(Exchange.HTTP_RESPONSE_CODE, Integer.class);
            raw = result.getMessage().getBody(String.class);

            // Body intentionally omitted from the exception message — token endpoints often echo
            // request params, including the secret, back in error responses.
            if (status != null && status >= 400) {
                throw new OrchestrationException(ErrorCode.DOWNSTREAM_INVALID_RESPONSE,
                        "Auth token fetch for '" + cacheKeyFor(auth) + "' failed with status " + status);
            }

            Map<String, Object> parsed;
            try {
                parsed = objectMapper.readValue(raw, Map.class);
            } catch (Exception e) {
                throw new OrchestrationException(ErrorCode.DOWNSTREAM_INVALID_RESPONSE,
                        "Auth token response for '" + cacheKeyFor(auth) + "' is not JSON", e);
            }

            //  Object tokenValue = parsed.get(auth.tokenField());
            Object tokenValue = getNestedValue(parsed,auth.tokenField());
            if (tokenValue == null) {
                // Field names only, never values: they show what the endpoint sent instead (often an
                // error envelope with HTTP 200) without logging a token or secret.
                throw new OrchestrationException(ErrorCode.CONFIG_ERROR,
                        "Auth field '" + auth.tokenField() + "' missing from token response for '" + cacheKeyFor(auth)
                                + "' (HTTP " + status + ", response fields: " + fieldNames(parsed) + ")");
            }

            long expiresIn = 3600;
            if (auth.expiresInField() != null && parsed.get(auth.expiresInField()) != null) {
                try {
                    expiresIn = Long.parseLong(String.valueOf(parsed.get(auth.expiresInField())));
                } catch (NumberFormatException e) {
                    log.warn("Auth '{}': expiresInField '{}' was not numeric, defaulting to 3600s",
                            cacheKeyFor(auth), auth.expiresInField());
                }
            }

            log.info("Fetched auth token for '{}', expires in {}s", cacheKeyFor(auth), expiresIn);
            success = true;
            return new CachedToken(String.valueOf(tokenValue), Instant.now().plusSeconds(expiresIn));
        } finally {
            report[0] = new TokenFetch(resolvedTokenUri, method, auditRequest,
                    maskResponse(raw, auth.tokenField(), secretValues), status, success,
                    System.currentTimeMillis() - started);
        }
    }

    /**
     * The token response as it may be audited: every token field replaced, and any secret we sent
     * removed wherever it appears (token endpoints echo request parameters in error responses).
     */
    private String maskResponse(String raw, String tokenField, Set<String> secretValues) {
        if (raw == null) {
            return null;
        }
        String text = raw;
        try {
            Object parsed = objectMapper.readValue(raw, Object.class);
            if (parsed instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> body = (Map<String, Object>) map;
                if (tokenField != null) {
                    maskPath(body, tokenField);
                }
                for (String key : TOKEN_FIELDS) {
                    if (body.containsKey(key)) body.put(key, MASK);
                }
                text = objectMapper.writeValueAsString(body);
            }
        } catch (Exception notJson) {
            // audited as text, with the secrets removed below
        }
        for (String secret : secretValues) {
            if (!secret.isEmpty()) {
                text = text.replace(secret, MASK);
            }
        }
        return text;
    }

    @SuppressWarnings("unchecked")
    private static void maskPath(Map<String, Object> map, String path) {
        String[] parts = path.split("\\.");
        Map<String, Object> current = map;
        for (int i = 0; i < parts.length - 1; i++) {
            if (!(current.get(parts[i]) instanceof Map<?, ?> next)) return;
            current = (Map<String, Object>) next;
        }
        if (current.containsKey(parts[parts.length - 1])) {
            current.put(parts[parts.length - 1], MASK);
        }
    }

    private static String withoutQuery(String uri) {
        if (uri == null) {
            return null;
        }
        int q = uri.indexOf('?');
        return q < 0 ? uri : uri.substring(0, q) + "?...";
    }

    /** "status_code, error{code, message}" — the shape of a response, without its values. */
    private static String fieldNames(Map<?, ?> map) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.getKey());
            if (e.getValue() instanceof Map<?, ?> child && !child.isEmpty()) {
                sb.append('{').append(fieldNames(child)).append('}');
            }
        }
        return sb.length() == 0 ? "none" : sb.toString();
    }

    private Object getNestedValue(Map<String, Object> map, String path) {
        Object current = map;

        for (String part : path.split("\\.")) {
            if (!(current instanceof Map)) {
                return null;
            }
            current = ((Map<?, ?>) current).get(part);
        }

        return current;
    }
    private String toFormEncoded(Map<String, String> params) {
        return params.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private String toJsonSafely(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new OrchestrationException(ErrorCode.SERIALIZATION_FAILED,
                    "Failed to serialize auth request: " + e.getMessage(), e);
        }
    }

    private record CachedToken(String value, Instant expiresAt) {
        boolean isNearExpiry(long bufferSeconds) {
            return Instant.now().isAfter(expiresAt.minusSeconds(bufferSeconds));
        }
    }
}
