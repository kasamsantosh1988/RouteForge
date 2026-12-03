package com.rsa.routeforge.jolt;

import com.bazaarvoice.jolt.JoltTransform;
import com.bazaarvoice.jolt.Modifier;
import com.bazaarvoice.jolt.chainr.instantiator.ChainrInstantiator;
import com.bazaarvoice.jolt.chainr.instantiator.DefaultChainrInstantiator;
import com.bazaarvoice.jolt.chainr.spec.ChainrEntry;
import com.bazaarvoice.jolt.modifier.function.Function;

import java.util.Map;

/**
 * Builds JOLT chains whose {@code modify-overwrite-beta}, {@code modify-default-beta} and
 * {@code modify-define-beta} operations know {@link JoltFunctions}. Every other operation is
 * built by JOLT as before.
 */
public final class RouteForgeChainrInstantiator implements ChainrInstantiator {

    private static final Map<String, Function> FUNCTIONS = JoltFunctions.all();
    private final DefaultChainrInstantiator fallback = new DefaultChainrInstantiator();

    @Override
    public JoltTransform hydrateTransform(ChainrEntry entry) {
        Class<? extends JoltTransform> type = entry.getJoltTransformClass();
        Object spec = entry.getSpec();
        if (type == Modifier.Overwritr.class) {
            return new Modifier.Overwritr(spec, FUNCTIONS);
        }
        if (type == Modifier.Defaultr.class) {
            return new Modifier.Defaultr(spec, FUNCTIONS);
        }
        if (type == Modifier.Definr.class) {
            return new Modifier.Definr(spec, FUNCTIONS);
        }
        return fallback.hydrateTransform(entry);
    }
}
