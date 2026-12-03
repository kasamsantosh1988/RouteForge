package com.rsa.routeforge.config;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * Repeats a {@code call} step.
 *
 * <pre>
 * "retry": { "maxAttempts": 3, "onError": true,
 *            "when": "['status'] != null and ['status']['message'] == 'UNABLE TO PROCESS REQUEST'" }
 * </pre>
 *
 * @param maxAttempts total attempts, the first one included (1 means no retry)
 * @param when        optional SpEL on the parsed response, like {@code errorCheck.condition}: true
 *                    means call again. It is checked before {@code errorCheck}, so the last
 *                    attempt's response is the one the error check sees
 * @param onError     whether to call again when the call itself fails: no answer, timeout, or an
 *                    HTTP error status
 * @param delayMs     optional pause between attempts
 */
public record RetryConfig(Integer maxAttempts, String when, Boolean onError, Integer delayMs) {

    @JsonCreator
    public RetryConfig {}

    public int attempts() {
        return maxAttempts == null || maxAttempts < 1 ? 1 : maxAttempts;
    }

    public boolean retriesOnError() {
        return Boolean.TRUE.equals(onError);
    }
}
