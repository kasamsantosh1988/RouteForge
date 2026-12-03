package com.rsa.routeforge.jolt;

import com.rsa.routeforge.config.JoltTransformer;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Year;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JoltFunctionsTest {

    @Test
    @SuppressWarnings("unchecked")
    void customFunctionsWorkInsideModifySpecs() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("in", "12/31/2025");
        in.put("x", "1234.5");
        in.put("y", 0.123456);
        in.put("zero", "0");
        in.put("cf", "45");
        in.put("other", "99");
        in.put("blank", "");

        Map<String, Object> out = (Map<String, Object>) new JoltTransformer().transform("jolt-test/functions.jolt.json", in);

        assertEquals("31/12/2025", out.get("date"));
        assertFalse(out.containsKey("badDate"), "an unparseable date leaves the field unset");
        assertEquals(1235L, out.get("rounded"));
        assertEquals(0.12, out.get("twoDp"));
        assertEquals(12.3456, (Double) out.get("times100"), 1e-9);
        assertEquals(new BigDecimal("0.12346"), out.get("scaled"));
        assertEquals(0.0, out.get("gstPer"));
        assertEquals(9.0, out.get("gstPer2"));
        assertEquals("1234.5", out.get("first"));
        assertEquals("35", out.get("ncb"));
        assertFalse(out.containsKey("ncbOther"));
        assertEquals("NA", out.get("ncbDefault"));
        assertEquals("600001", out.get("pin"));
        assertEquals(String.valueOf(Year.now().getValue()), out.get("today"));
    }

    @Test
    void stockFunctionsStillWork() {
        assertTrue(JoltFunctions.all().containsKey("concat"));
        assertTrue(JoltFunctions.all().containsKey("divideAndRound"));
        assertTrue(JoltFunctions.all().keySet().containsAll(JoltFunctions.names()));
    }
}
