package com.rsa.routeforge.validation;

import java.util.List;
import java.util.Map;

import org.springframework.expression.Expression;
import org.springframework.expression.spel.SpelEvaluationException;
import org.springframework.expression.spel.SpelMessage;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.stereotype.Component;

/**
 * A business rule written in the route file.
 *
 * <pre>
 * { "beanRef": "ruleValidator", "fields": ["input"],
 *   "params": { "failWhen": "is('Vehicle.VehicleType','PCV') and num('Vehicle.SeatingCapacity') > 6" },
 *   "errorCode": "MIBL_QUOTE_RULE", "errorMessage": "..." }
 * </pre>
 *
 * The request is invalid when {@code failWhen} is true. Paths are read from {@code ctx.input}; a
 * number in a path selects a list item ({@code IDV.0.VehicleIDV}). Comparisons ignore case and
 * treat a missing value as blank. Expressions can call only the helpers below: {@code T(...)}
 * type references are refused. (The helper is {@code is}, not {@code eq}: {@code eq} is a SpEL operator.)
 */
@Component("ruleValidator")
public class RuleValidator implements FieldValidator {

    private static final SpelExpressionParser PARSER = new SpelExpressionParser();

    @Override
    public boolean isValid(Object fieldValue, Map<String, Object> params, Map<String, Object> ctx) {
        Object rule = params == null ? null : params.get("failWhen");
        if (rule == null) {
            throw new IllegalArgumentException("ruleValidator requires a 'failWhen' param");
        }
        Expression expression = PARSER.parseExpression(rule.toString());
        StandardEvaluationContext eval = new StandardEvaluationContext(new Root(ctx.get("input")));
        eval.setTypeLocator(typeName -> {
            throw new SpelEvaluationException(SpelMessage.TYPE_NOT_FOUND, typeName);
        });
        return !Boolean.TRUE.equals(expression.getValue(eval, Boolean.class));
    }

    /** The helpers a rule can call. */
    public static final class Root {
        private final Object input;

        Root(Object input) { this.input = input; }

        public Object v(String path) {
            Object current = input;
            for (String part : path.split("\\.")) {
                if (current instanceof Map<?, ?> map) {
                    current = map.get(part);
                } else if (current instanceof List<?> list && part.chars().allMatch(Character::isDigit)) {
                    int i = Integer.parseInt(part);
                    current = i < list.size() ? list.get(i) : null;
                } else {
                    return null;
                }
            }
            return current;
        }

        public String s(String path) {
            Object value = v(path);
            return value == null ? "" : value.toString().trim();
        }

        public boolean blank(String path) { return s(path).isEmpty(); }

        public boolean missing(String path) {
            Object value = v(path);
            return value == null || (value instanceof List<?> l && l.isEmpty());
        }

        public boolean is(String path, String expected) { return s(path).equalsIgnoreCase(expected); }

        public boolean in(String path, String... values) {
            String actual = s(path);
            for (String candidate : values) {
                if (actual.equalsIgnoreCase(candidate)) return true;
            }
            return false;
        }

        /** The value as a number, or null when blank or not a number. */
        public Double num(String path) {
            try {
                return blank(path) ? null : Double.valueOf(s(path));
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }
}
