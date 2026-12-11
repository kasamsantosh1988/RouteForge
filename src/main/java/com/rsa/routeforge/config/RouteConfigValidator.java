package com.rsa.routeforge.config;

import com.rsa.routeforge.error.OrchestrationException;
import com.rsa.routeforge.soap.QNames;
import com.rsa.routeforge.soap.SoapResponseConfig;
import com.rsa.routeforge.soap.SoapRouteConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validates the whole route-config graph up front.
 * <p>
 * This exists because a family of config mistakes previously surfaced only when a request arrived,
 * and then only as a generic {@code INTERNAL_SERVER_ERROR}: a null {@code type} NPEs past the
 * {@code UNKNOWN_STEP_TYPE} arm of the switch, a {@code parallel} step with null branches NPEs on
 * {@code branches().size()}, a {@code call} with a null uri NPEs on {@code contains("?")}, and a
 * mistyped JOLT spec path fails on first use. All of those are deterministic properties of the
 * config, so they belong at startup.
 * <p>
 * Every problem is collected rather than thrown on first sight — one startup failure listing eight
 * problems beats eight restart cycles.
 */
@Component
public class RouteConfigValidator {

    private static final Logger log = LoggerFactory.getLogger(RouteConfigValidator.class);

    private static final Set<String> KNOWN_STEP_TYPES =
            Set.of("call", "businessLogic", "conditional", "parallel", "validation");
    private static final Set<String> ALLOWED_METHODS =
            Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([^}]*)}}");
    private static final int MAX_DEPTH = 20;

    private final JoltTransformer joltTransformer;
    private final ApplicationContext applicationContext;

    /** Collected bean references, checked once the context is fully built. */
    private final List<BeanRefUsage> beanRefs = new ArrayList<>();

    public RouteConfigValidator(JoltTransformer joltTransformer, ApplicationContext applicationContext) {
        this.joltTransformer = joltTransformer;
        this.applicationContext = applicationContext;
    }

    /**
     * Structural validation of one route. Returns every problem found; an empty list means valid.
     * Bean references are recorded here but verified later — see {@link #verifyBeanRefs()}.
     */
    public List<String> validate(TransactionConfig cfg, String fileName) {
        log.debug("Validating route config: file={}, routeId={}, path={}", fileName, cfg.routeId(), cfg.path());
        List<String> errors = new ArrayList<>();
        String where = fileName + " (routeId=" + cfg.routeId() + ")";

        if (isBlank(cfg.routeId())) {
            errors.add(where + ": routeId is required");
        }
        if (isBlank(cfg.path())) {
            errors.add(where + ": path is required");
        } else if (!cfg.path().startsWith("/")) {
            errors.add(where + ": path must start with '/' but was '" + cfg.path() + "'");
        }

        checkSpec(cfg.requestJoltSpec(), where + " requestJoltSpec", errors);
        checkSpec(cfg.responseJoltSpec(), where + " responseJoltSpec", errors);

        // A null steps list is legal — bima_routes-config.json relies on it for a passthrough route.
        validateSteps(cfg.steps(), where, "steps", 0, errors);

        validateChannel(cfg, where, errors);
        validateResponseControls(cfg, where, errors);

        if (!errors.isEmpty()) {
            log.warn("Route validation failed: file={}, routeId={}, errors={}",fileName, cfg.routeId(), errors.size());
        } else {
            log.debug("Route validation successful: file={}, routeId={}",fileName, cfg.routeId());
        }
        return errors;
    }

    private void validateSteps(List<OrchestrationStep> steps, String where, String path,
                               int depth, List<String> errors) {
        if (steps == null) {
            return;
        }
        if (depth > MAX_DEPTH) {
            errors.add(where + " " + path + ": nesting deeper than " + MAX_DEPTH + " levels");
            return;
        }
        for (int i = 0; i < steps.size(); i++) {
            OrchestrationStep step = steps.get(i);
            String at = path + "[" + i + "]";
            if (step == null) {
                errors.add(where + " " + at + ": step is null");
                continue;
            }
            validateStep(step, where, at + (step.id() == null ? "" : "(" + step.id() + ")"), depth, errors);
        }
    }

    private void validateStep(OrchestrationStep step, String where, String at,
                              int depth, List<String> errors) {
        if (isBlank(step.id())) {
            errors.add(where + " " + at + ": id is required");
        }
        if (step.type() == null) {
            // Guarded explicitly: a null here would NPE inside switch-on-String at runtime.
            errors.add(where + " " + at + ": type is required (one of " + KNOWN_STEP_TYPES + ")");
            return;
        }
        if (!KNOWN_STEP_TYPES.contains(step.type())) {
            errors.add(where + " " + at + ": unknown type '" + step.type() + "', expected one of " + KNOWN_STEP_TYPES);
            return;
        }

        checkSpec(step.requestJoltSpec(), where + " " + at + " requestJoltSpec", errors);
        checkSpec(step.responseJoltSpec(), where + " " + at + " responseJoltSpec", errors);
        if ((step.retry() != null || step.record() != null) && !"call".equals(step.type())) {
            errors.add(where + " " + at + ": retry and record apply to call steps only");
        }

        switch (step.type()) {
            case "call" -> validateCall(step, where, at, errors);
            case "businessLogic" -> {
                if (isBlank(step.beanRef())) {
                    errors.add(where + " " + at + ": businessLogic requires beanRef");
                } else {
                    beanRefs.add(new BeanRefUsage(where + " " + at, step.beanRef(), OrchestrationBusinessLogic.class));
                }
            }
            case "validation" -> {
                boolean hasFields = step.requiredFields() != null && !step.requiredFields().isEmpty();
                boolean hasFieldValidations = step.fieldValidations() != null && !step.fieldValidations().isEmpty();
                if (!hasFields && isBlank(step.beanRef())
                    && !hasFieldValidations) {
                    errors.add(where + " " + at + ": validation step has neither requiredFields nor beanRef, so it can never fail");
                }
                if (!isBlank(step.beanRef())) {
                    beanRefs.add(new BeanRefUsage(where + " " + at, step.beanRef(), OrchestrationValidator.class));
                }
                if (hasFields) {
                    for (String field : step.requiredFields()) {
                        if (isBlank(field)) {
                            errors.add(where + " " + at + ": requiredFields contains a blank entry");
                        }
                    }
                }
            }
            case "conditional" -> {
                if (isBlank(step.condition())) {
                    errors.add(where + " " + at + ": conditional requires a condition");
                } else {
                    try {
                        new SpelExpressionParser().parseExpression(step.condition());
                    } catch (Exception e) {
                        errors.add(where + " " + at + ": condition is not valid SpEL: " + e.getMessage());
                    }
                }
                if ((step.thenSteps() == null || step.thenSteps().isEmpty())
                        && (step.elseSteps() == null || step.elseSteps().isEmpty())) {
                    errors.add(where + " " + at + ": conditional has neither thenSteps nor elseSteps");
                }
                validateSteps(step.thenSteps(), where, at + ".thenSteps", depth + 1, errors);
                validateSteps(step.elseSteps(), where, at + ".elseSteps", depth + 1, errors);
            }
            case "parallel" -> {
                if (step.branches() == null || step.branches().isEmpty()) {
                    errors.add(where + " " + at + ": parallel requires a non-empty branches list");
                }
                validateSteps(step.branches(), where, at + ".branches", depth + 1, errors);
            }
            default -> throw new IllegalStateException("unreachable: " + step.type());
        }
    }

    /**
     * {@code responseEnvelope}, {@code responseHttpStatus}, the error JOLTs and {@code finallySteps}.
     * All are optional; a route without them is checked exactly as before.
     */
    private void validateResponseControls(TransactionConfig cfg, String where, List<String> errors) {
        if (cfg.responseEnvelope() != null && !TransactionConfig.ENVELOPES.contains(cfg.responseEnvelope())) {
            errors.add(where + ": unknown responseEnvelope '" + cfg.responseEnvelope()
                    + "', expected one of " + TransactionConfig.ENVELOPES);
        }
        if (cfg.responseHttpStatus() != null
                && (cfg.responseHttpStatus() < 100 || cfg.responseHttpStatus() > 599)) {
            errors.add(where + ": responseHttpStatus must be between 100 and 599 but was " + cfg.responseHttpStatus());
        }
        if (cfg.responseJoltSpecRules() != null) {
            checkRules(cfg.responseJoltSpecRules(), where + " responseJoltSpecRules", errors);
        }
        checkSpec(cfg.errorResponseJoltSpec(), where + " errorResponseJoltSpec", errors);
        if (cfg.errorResponseJoltSpecRules() != null) {
            checkRules(cfg.errorResponseJoltSpecRules(), where + " errorResponseJoltSpecRules", errors);
        }
        validateSteps(cfg.finallySteps(), where, "finallySteps", 0, errors);
        if (cfg.isSoap() && (cfg.isRawResponse() || cfg.hasErrorResponseJolt())) {
            errors.add(where + ": responseEnvelope none and error response JOLTs are not supported on SOAP routes");
        }
    }

    private void checkRules(List<ConditionalJoltSpec> rules, String label, List<String> errors) {
        for (int i = 0; i < rules.size(); i++) {
            ConditionalJoltSpec rule = rules.get(i);
            String at = label + "[" + i + "]";
            if (rule == null || isBlank(rule.condition()) || isBlank(rule.joltSpec())) {
                errors.add(at + ": condition and joltSpec are required");
                continue;
            }
            try {
                new SpelExpressionParser().parseExpression(rule.condition());
            } catch (Exception e) {
                errors.add(at + ": condition is not valid SpEL: " + e.getMessage());
            }
            checkSpec(rule.joltSpec(), at + " joltSpec", errors);
        }
    }

    private void validateCall(OrchestrationStep step, String where, String at, List<String> errors) {
        if (isBlank(step.uri())) {
            errors.add(where + " " + at + ": call requires a uri");
        } else {
            Matcher m = PLACEHOLDER.matcher(step.uri());
            while (m.find()) {
                if (m.group(1).trim().isEmpty()) {
                    errors.add(where + " " + at + ": empty placeholder '{{}}' in uri");
                }
            }
            if (step.uri().contains("${ctx.}")) {
                errors.add(where + " " + at + ": empty placeholder '${ctx.}' in uri");
            }
            // Placeholders are not legal URI characters, so substitute before parsing.
            /*String probe = PLACEHOLDER.matcher(step.uri()).replaceAll("placeholder");
            try {
               URI parsed = URI.create(probe);
                if (parsed.getScheme() == null) {
                    errors.add(where + " " + at + ": uri has no scheme: '" + step.uri() + "'");
                }
            } catch (Exception e) {
                errors.add(where + " " + at + ": uri is not parseable: " + e.getMessage());
            }*/
        }
        if (step.method() != null && !ALLOWED_METHODS.contains(step.method().toUpperCase())) {
            errors.add(where + " " + at + ": unsupported method '" + step.method() + "'");
        }
        RetryConfig retry = step.retry();
        if (retry != null) {
            if (retry.maxAttempts() != null && (retry.maxAttempts() < 1 || retry.maxAttempts() > 10)) {
                errors.add(where + " " + at + ": retry.maxAttempts must be between 1 and 10");
            }
            if (retry.delayMs() != null && (retry.delayMs() < 0 || retry.delayMs() > 60000)) {
                errors.add(where + " " + at + ": retry.delayMs must be between 0 and 60000");
            }
            if (!isBlank(retry.when())) {
                try {
                    new SpelExpressionParser().parseExpression(retry.when());
                } catch (Exception e) {
                    errors.add(where + " " + at + ": retry.when is not valid SpEL: " + e.getMessage());
                }
            }
        }
    }

    /**
     * {@code channel} and the {@code soap} block. REST routes (no channel, or {@code rest}) are
     * checked only for a stray {@code soap} block, so existing route files are unaffected.
     */
    private void validateChannel(TransactionConfig cfg, String where, List<String> errors) {
        if (cfg.channel() != null && !TransactionConfig.CHANNELS.contains(cfg.channel())) {
            errors.add(where + ": unknown channel '" + cfg.channel() + "', expected one of " + TransactionConfig.CHANNELS);
            return;
        }
        if (!cfg.isSoap()) {
            if (cfg.soap() != null) {
                errors.add(where + ": a soap block is only valid with \"channel\": \"soap\"");
            }
            return;
        }

        SoapRouteConfig soap = cfg.soap();
        if (soap == null) {
            errors.add(where + ": channel soap requires a soap block");
            return;
        }
        if (cfg.httpMethod() != null && !"POST".equalsIgnoreCase(cfg.httpMethod())) {
            errors.add(where + ": SOAP operations are POST only; httpMethod was '" + cfg.httpMethod() + "'");
        }
        if (cfg.encryptionProfile() != null) {
            errors.add(where + ": encryptionProfile is not supported on SOAP routes");
        }
        if (cfg.openApiValidation() != null) {
            errors.add(where + ": openApiValidation is not supported on SOAP routes");
        }

        Map<String, String> ns = soap.namespacesOrEmpty();
        ns.forEach((prefix, uri) -> {
            if (isBlank(prefix) || isBlank(uri)) {
                errors.add(where + ": soap.namespaces has a blank prefix or URI");
            }
        });
        checkQName(soap.operation(), ns, where + ": soap.operation", errors);

        Map<String, String> fields = soap.fieldsOrEmpty();
        if (fields.isEmpty()) {
            errors.add(where + ": soap.fields is empty, so the operation passes no input to its steps");
        }
        fields.forEach((name, path) -> {
            if (isBlank(name) || isBlank(path)) {
                errors.add(where + ": soap.fields has a blank name or path");
                return;
            }
            for (String step : path.split("/")) {
                checkQName(step, ns, where + ": soap.fields." + name, errors);
            }
        });

        SoapResponseConfig response = soap.response();
        if (response == null) {
            errors.add(where + ": soap.response is required");
        } else {
            checkQName(response.element(), ns, where + ": soap.response.element", errors);
            if (isBlank(response.returnElement()) || response.returnElement().contains(":")) {
                errors.add(where + ": soap.response.returnElement must be a local name without prefix");
            }
            if (response.prefixStyle() != null && !SoapResponseConfig.PREFIX_STYLES.contains(response.prefixStyle())) {
                errors.add(where + ": soap.response.prefixStyle must be one of " + SoapResponseConfig.PREFIX_STYLES);
            }
            if (response.returnEncoding() != null && !SoapResponseConfig.ENCODINGS.contains(response.returnEncoding())) {
                errors.add(where + ": soap.response.returnEncoding must be one of " + SoapResponseConfig.ENCODINGS);
            }
            if (response.returnType() != null && !SoapResponseConfig.RETURN_TYPES.contains(response.returnType())) {
                errors.add(where + ": soap.response.returnType must be one of " + SoapResponseConfig.RETURN_TYPES);
            }
        }

        if (!isBlank(soap.wsdl())) {
            try {
                if (!applicationContext.getResource(soap.wsdl()).exists()) {
                    errors.add(where + ": soap.wsdl '" + soap.wsdl() + "' not found");
                }
            } catch (Exception e) {
                errors.add(where + ": soap.wsdl '" + soap.wsdl() + "' cannot be resolved: " + e.getMessage());
            }
        }
    }

    private static void checkQName(String name, Map<String, String> namespaces, String label, List<String> errors) {
        try {
            QNames.resolve(name, namespaces);
        } catch (IllegalArgumentException e) {
            errors.add(label + ": " + e.getMessage());
        }
    }

    /** Resolves and compiles the spec now, so a mistyped path cannot become a runtime 500. */
    private void checkSpec(String specPath, String label, List<String> errors) {
        if (isBlank(specPath)) {
            return;
        }
        try {
            joltTransformer.preload(specPath);
        } catch (Exception e) {
            errors.add(label + ": " + diagnostic(e));
        }
    }

    /**
     * The message to put in a startup report.
     * <p>
     * {@link OrchestrationException#getMessage()} is deliberately the client-safe text ("An
     * unexpected error occurred."), which is useless to an operator reading a boot failure. The
     * detail naming the file and spec path lives in {@code internalDetail()}.
     */
    private static String diagnostic(Throwable t) {
        if (t instanceof OrchestrationException oe && oe.internalDetail() != null) {
            return oe.internalDetail();
        }
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }

    /**
     * Bean references are verified after the context is built — during route building the
     * application context may still be mid-refresh.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void verifyBeanRefs() {
        List<String> errors = new ArrayList<>();
        for (BeanRefUsage usage : beanRefs) {
            Object bean;
            try {
                bean = applicationContext.getBean(usage.beanRef());
            } catch (Exception e) {
                errors.add(usage.where() + ": bean '" + usage.beanRef() + "' not found");
                continue;
            }
            if (!usage.requiredType().isInstance(bean)) {
                errors.add(usage.where() + ": bean '" + usage.beanRef() + "' must implement "
                        + usage.requiredType().getSimpleName()
                        + " but is " + bean.getClass().getName());
            }
        }
        if (!errors.isEmpty()) {
            // Warn rather than kill a running context: routes still report BEAN_NOT_FOUND /
            // INVALID_BEAN_TYPE per request, and this is the early warning for that.
            log.error("Route config references {} invalid bean(s):\n  - {}",
                    errors.size(), String.join("\n  - ", errors));
        } else if (!beanRefs.isEmpty()) {
            log.info("Verified {} route bean reference(s)", beanRefs.size());
        }
    }

    /** Called by the loader before each full reload so references don't accumulate. */
    public void resetBeanRefs() {
        beanRefs.clear();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private record BeanRefUsage(String where, String beanRef, Class<?> requiredType) {
    }
}
