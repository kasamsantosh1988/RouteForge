package com.rsa.routeforge.validation;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RuleValidatorTest {

    private final RuleValidator validator = new RuleValidator();

    private boolean valid(String rule, Map<String, Object> input) {
        return validator.isValid(input, Map.of("failWhen", rule), Map.of("input", input));
    }

    @Test
    void ruleFailsWhenItsConditionHolds() {
        Map<String, Object> input = Map.of("Vehicle", Map.of("VehicleClass", "c", "VehicleType", "PCV",
                "NoOfWheels", "3", "SeatingCapacity", "7"));
        String rule = "is('Vehicle.VehicleClass','C') and is('Vehicle.VehicleType','PCV')"
                + " and num('Vehicle.NoOfWheels') == 3 and num('Vehicle.SeatingCapacity') > 6";
        assertFalse(valid(rule, input));
        assertTrue(valid(rule, Map.of("Vehicle", Map.of("VehicleClass", "C", "VehicleType", "PCV",
                "NoOfWheels", "3", "SeatingCapacity", "6"))));
    }

    @Test
    void missingValuesAreBlankAndListIndexesWork() {
        Map<String, Object> input = Map.of("IDV", List.of(Map.of("VehicleIDV", "500000")), "Policy", Map.of());
        assertTrue(valid("missing('Quote') and blank('Policy.InsCoverType')", input) == false);
        assertTrue(valid("num('IDV.0.VehicleIDV') > 1000", input) == false);
        assertTrue(valid("!in('Policy.InsCoverType','P','O','L')", input) == false);
        assertTrue(valid("num('Liability.NoOfPaidDriverLL') > 2", input));
    }

    @Test
    void typeReferencesAreRefused() {
        assertThrows(Exception.class, () -> valid("T(java.lang.System).exit(0) == null", Map.of()));
    }
}
