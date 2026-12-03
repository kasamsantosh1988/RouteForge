package com.rsa.routeforge.jolt;

import com.bazaarvoice.jolt.Modifier;
import com.bazaarvoice.jolt.common.Optional;
import com.bazaarvoice.jolt.modifier.function.Function;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Extra functions for JOLT {@code modify-*} operations, on top of JOLT's own.
 *
 * <table>
 *   <caption>Functions</caption>
 *   <tr><td>{@code =dateFormat(@(1,date),'MM/dd/yyyy','dd/MM/yyyy')}</td><td>reformat a date; not set when blank or not a date</td></tr>
 *   <tr><td>{@code =now('dd/MM/yyyy')}</td><td>current time in a pattern</td></tr>
 *   <tr><td>{@code =round(@(1,x))}</td><td>Math.round to a whole number (long)</td></tr>
 *   <tr><td>{@code =decimal(@(1,x),'#.##')}</td><td>DecimalFormat then back to a number (half-even), like {@code Double.parseDouble(df.format(x))}</td></tr>
 *   <tr><td>{@code =scale(@(1,x),5)}</td><td>BigDecimal with that many decimals (half-up)</td></tr>
 *   <tr><td>{@code =multiply(@(1,a),@(1,b),...)}</td><td>product as a double</td></tr>
 *   <tr><td>{@code =nonZero(@(1,x),'then','else')}</td><td>{@code then} when x is a non-zero number, else {@code else} (not set if no {@code else})</td></tr>
 *   <tr><td>{@code =firstNonZero(@(1,a),@(1,b),0.0)}</td><td>first argument that is a non-zero number, else the last argument</td></tr>
 *   <tr><td>{@code =lookup(@(1,x),'k1','v1','k2','v2','default')}</td><td>value map; the optional last argument is the default</td></tr>
 *   <tr><td>{@code =orElse(@(1,x),'fallback')}</td><td>x when not null or blank, else the fallback</td></tr>
 * </table>
 *
 * A function that cannot produce a value returns nothing, and JOLT then leaves the field unset.
 * Text literals containing a comma cannot be passed: JOLT splits arguments on commas.
 */
public final class JoltFunctions {

    private JoltFunctions() {}

    /** JOLT's stock functions plus ours. */
    public static Map<String, Function> all() {
        Map<String, Function> functions = new HashMap<>(stockFunctions());
        functions.put("dateFormat", JoltFunctions::dateFormat);
        functions.put("now", JoltFunctions::now);
        functions.put("round", JoltFunctions::round);
        functions.put("decimal", JoltFunctions::decimal);
        functions.put("scale", JoltFunctions::scale);
        functions.put("multiply", JoltFunctions::multiply);
        functions.put("nonZero", JoltFunctions::nonZero);
        functions.put("firstNonZero", JoltFunctions::firstNonZero);
        functions.put("lookup", JoltFunctions::lookup);
        functions.put("orElse", JoltFunctions::orElse);
        return Collections.unmodifiableMap(functions);
    }

    /**
     * JOLT keeps its stock functions in a private map and replaces (does not extend) it when a
     * custom map is given, so the stock map is read once here.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Function> stockFunctions() {
        try {
            Field field = Modifier.class.getDeclaredField("STOCK_FUNCTIONS");
            field.setAccessible(true);
            return (Map<String, Function>) field.get(null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("Cannot read JOLT's stock functions", e);
        }
    }

    // ------------------------------------------------------------------ arguments

    /** JOLT passes one argument unwrapped and several as an array; a single list argument stays a list. */
    private static Object[] args(Object... args) {
        return args == null ? new Object[0] : args;
    }

    private static Object arg(Object[] args, int i) {
        return i < args.length ? args[i] : null;
    }

    private static boolean blank(Object value) {
        return value == null || value.toString().trim().isEmpty();
    }

    private static Double number(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (blank(value)) {
            return null;
        }
        try {
            return Double.valueOf(value.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isNonZero(Object value) {
        Double d = number(value);
        return d != null && d != 0d;
    }

    // ------------------------------------------------------------------ functions

    static Optional<Object> dateFormat(Object... raw) {
        Object[] a = args(raw);
        Object value = arg(a, 0);
        if (blank(value) || blank(arg(a, 1)) || blank(arg(a, 2))) {
            return Optional.empty();
        }
        try {
            // SimpleDateFormat, lenient, as the services this replaces parse dates.
            Date date = new SimpleDateFormat(arg(a, 1).toString()).parse(value.toString().trim());
            return Optional.of(new SimpleDateFormat(arg(a, 2).toString()).format(date));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    static Optional<Object> now(Object... raw) {
        Object[] a = args(raw);
        Object pattern = arg(a, 0);
        if (blank(pattern)) {
            return Optional.empty();
        }
        return Optional.of(new SimpleDateFormat(pattern.toString()).format(new Date()));
    }

    static Optional<Object> round(Object... raw) {
        Double d = number(arg(args(raw), 0));
        return d == null ? Optional.empty() : Optional.of(Math.round(d));
    }

    static Optional<Object> decimal(Object... raw) {
        Object[] a = args(raw);
        Double d = number(arg(a, 0));
        Object pattern = arg(a, 1);
        if (d == null || blank(pattern)) {
            return Optional.empty();
        }
        return Optional.of(Double.parseDouble(new DecimalFormat(pattern.toString()).format(d)));
    }

    static Optional<Object> scale(Object... raw) {
        Object[] a = args(raw);
        Double d = number(arg(a, 0));
        Double places = number(arg(a, 1));
        if (d == null || places == null) {
            return Optional.empty();
        }
        return Optional.of(BigDecimal.valueOf(d).setScale(places.intValue(), RoundingMode.HALF_UP));
    }

    static Optional<Object> multiply(Object... raw) {
        Object[] a = args(raw);
        if (a.length == 0) {
            return Optional.empty();
        }
        double product = 1d;
        for (Object value : a) {
            Double d = number(value);
            if (d == null) {
                return Optional.empty();
            }
            product *= d;
        }
        return Optional.of(product);
    }

    static Optional<Object> nonZero(Object... raw) {
        Object[] a = args(raw);
        if (isNonZero(arg(a, 0))) {
            return a.length > 1 ? Optional.of(a[1]) : Optional.empty();
        }
        return a.length > 2 ? Optional.of(a[2]) : Optional.empty();
    }

    static Optional<Object> firstNonZero(Object... raw) {
        Object[] a = args(raw);
        if (a.length == 0) {
            return Optional.empty();
        }
        for (int i = 0; i < a.length - 1; i++) {
            if (isNonZero(a[i])) {
                return Optional.of(a[i]);
            }
        }
        return Optional.of(a[a.length - 1]);
    }

    static Optional<Object> lookup(Object... raw) {
        Object[] a = args(raw);
        if (a.length == 0) {
            return Optional.empty();
        }
        String value = a[0] == null ? null : a[0].toString();
        int pairs = (a.length - 1) / 2;
        for (int p = 0; p < pairs; p++) {
            Object key = a[1 + 2 * p];
            if (value != null && key != null && value.equalsIgnoreCase(key.toString())) {
                return Optional.of(a[2 + 2 * p]);
            }
        }
        boolean hasDefault = (a.length - 1) % 2 == 1;
        return hasDefault ? Optional.of(a[a.length - 1]) : Optional.empty();
    }

    static Optional<Object> orElse(Object... raw) {
        Object[] a = args(raw);
        Object value = arg(a, 0);
        if (!blank(value)) {
            return Optional.of(value);
        }
        return a.length > 1 ? Optional.of(a[1]) : Optional.empty();
    }

    /** Used by the unit tests to call a function the way JOLT does. */
    static List<String> names() {
        return List.of("dateFormat", "now", "round", "decimal", "scale", "multiply", "nonZero",
                "firstNonZero", "lookup", "orElse");
    }
}
