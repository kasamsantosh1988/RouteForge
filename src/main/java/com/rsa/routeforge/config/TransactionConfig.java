package com.rsa.routeforge.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.rsa.routeforge.openapi.OpenApiValidationConfig;
import com.rsa.routeforge.soap.SoapRouteConfig;

import java.util.List;
import java.util.Set;

/**
 * One route file: an API exposed at {@code path}, implemented by {@code steps}.
 *
 * @param requestJoltSpec            optional: reshape the parsed request before it becomes {@code ctx.input}
 * @param responseJoltSpec           final shape sent back to the partner, built from the full ctx
 * @param channel                    {@code rest} (default when absent: a JSON API) or {@code soap}
 * @param soap                       required when {@code channel} is {@code soap}: operation, fields,
 *                                   authentication and response shape. Route files with the same
 *                                   {@code path} form one SOAP service
 * @param responseEnvelope           {@code standard} (default): the body is wrapped as
 *                                   {@code {uuid, status_code, error, data}}. {@code none}: the
 *                                   response JOLT output is the body, as it is
 * @param responseHttpStatus         optional: the HTTP status sent for every response of this route,
 *                                   success or error (for example 201)
 * @param errorResponseJoltSpec      optional: when a step fails, the body is this JOLT's output, built
 *                                   from the ctx plus {@code error} (code, message, messages, step)
 * @param errorResponseJoltSpecRules optional: the first rule whose condition is true picks the error
 *                                   JOLT; {@code errorResponseJoltSpec} is the fallback
 * @param finallySteps               optional: steps that run after the route succeeds or fails, before
 *                                   the response is written. They see {@code ctx.response} and, on
 *                                   failure, {@code ctx.error}. Their failures are logged and never
 *                                   change the response
 */
public record TransactionConfig(
        String routeId,
        String path,
        String partnerCode,
        String requestJoltSpec,
        List<OrchestrationStep> steps,
        String responseJoltSpec,
        String encryptionProfile,
        String httpMethod,
        List<ConditionalJoltSpec> responseJoltSpecRules,
        OpenApiValidationConfig openApiValidation,
        String channel,
        SoapRouteConfig soap,
        String responseEnvelope,
        Integer responseHttpStatus,
        String errorResponseJoltSpec,
        List<ConditionalJoltSpec> errorResponseJoltSpecRules,
        List<OrchestrationStep> finallySteps)
{
    public static final String CHANNEL_REST = "rest";
    public static final String CHANNEL_SOAP = "soap";
    public static final Set<String> CHANNELS = Set.of(CHANNEL_REST, CHANNEL_SOAP);

    public static final String ENVELOPE_STANDARD = "standard";
    public static final String ENVELOPE_NONE = "none";
    public static final Set<String> ENVELOPES = Set.of(ENVELOPE_STANDARD, ENVELOPE_NONE);

    @JsonCreator
    public TransactionConfig {}

    /** The pre-SOAP shape, kept so existing callers compile; the route is a REST (JSON) route. */
    public TransactionConfig(String routeId, String path, String partnerCode, String requestJoltSpec,
                             List<OrchestrationStep> steps, String responseJoltSpec, String encryptionProfile,
                             String httpMethod, List<ConditionalJoltSpec> responseJoltSpecRules,
                             OpenApiValidationConfig openApiValidation) {
        this(routeId, path, partnerCode, requestJoltSpec, steps, responseJoltSpec, encryptionProfile,
                httpMethod, responseJoltSpecRules, openApiValidation, null, null);
    }

    /** The SOAP-era shape, kept so existing callers compile; no response controls. */
    public TransactionConfig(String routeId, String path, String partnerCode, String requestJoltSpec,
                             List<OrchestrationStep> steps, String responseJoltSpec, String encryptionProfile,
                             String httpMethod, List<ConditionalJoltSpec> responseJoltSpecRules,
                             OpenApiValidationConfig openApiValidation, String channel, SoapRouteConfig soap) {
        this(routeId, path, partnerCode, requestJoltSpec, steps, responseJoltSpec, encryptionProfile,
                httpMethod, responseJoltSpecRules, openApiValidation, channel, soap,
                null, null, null, null, null);
    }

    /** Whether this route is an operation of a SOAP service. Not a JSON property: it would clash with {@code soap}. */
    @JsonIgnore
    public boolean isSoap() {
        return CHANNEL_SOAP.equals(channel);
    }

    /** Whether the response JOLT output is sent as it is, without the standard envelope. */
    @JsonIgnore
    public boolean isRawResponse() {
        return ENVELOPE_NONE.equals(responseEnvelope);
    }

    /** Whether a step failure is turned into a body by an error JOLT. */
    @JsonIgnore
    public boolean hasErrorResponseJolt() {
        return errorResponseJoltSpec != null
                || (errorResponseJoltSpecRules != null && !errorResponseJoltSpecRules.isEmpty());
    }

    /** A copy with other steps, finally steps and SOAP block; every other field is kept. */
    public TransactionConfig withSteps(List<OrchestrationStep> newSteps, List<OrchestrationStep> newFinallySteps,
                                       SoapRouteConfig newSoap) {
        return new TransactionConfig(routeId, path, partnerCode, requestJoltSpec, newSteps, responseJoltSpec,
                encryptionProfile, httpMethod, responseJoltSpecRules, openApiValidation, channel, newSoap,
                responseEnvelope, responseHttpStatus, errorResponseJoltSpec, errorResponseJoltSpecRules,
                newFinallySteps);
    }
}
