package io.gfeature.sdk;

import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.Metadata;
import dev.openfeature.sdk.TrackingEventDetails;
import dev.openfeature.sdk.exceptions.ProviderNotReadyError;
import dev.openfeature.sdk.multiprovider.FirstSuccessfulStrategy;
import dev.openfeature.sdk.multiprovider.MultiProvider;
import dev.openfeature.sdk.multiprovider.MultiProviderMetadata;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

/** Evaluates in priority order and forwards each tracking call to one ready child. */
public final class GFeatureMultiProvider extends MultiProvider {
    private final List<GFeatureProvider> children;
    private final MultiProviderMetadata metadata;

    public GFeatureMultiProvider(GFeatureConfig primary, GFeatureConfig... backups) {
        this(namedChildren(primary, backups));
    }

    // OpenFeature keys children by metadata name. Each position must be distinct,
    // even when primary and backup serve the same project and environment.
    private static List<GFeatureProvider> namedChildren(GFeatureConfig primary, GFeatureConfig[] backups) {
        var children = new ArrayList<GFeatureProvider>();
        children.add(new GFeatureProvider(primary, "gfeature-0"));
        for (var config : backups) children.add(new GFeatureProvider(config, "gfeature-" + children.size()));
        return List.copyOf(children);
    }

    private GFeatureMultiProvider(List<GFeatureProvider> providers) {
        super(List.copyOf(providers), new FirstSuccessfulStrategy());
        children = providers;
        var original = new LinkedHashMap<String, Metadata>();
        for (var child : children) original.put(child.getMetadata().getName(), child.getMetadata());
        metadata = MultiProviderMetadata.builder().name(MultiProvider.getNAME())
                .originalMetadata(Collections.unmodifiableMap(original)).build();
    }

    @Override
    public Metadata getMetadata() {
        return metadata;
    }

    @Override
    public void initialize(EvaluationContext context) {
        // OpenFeature's default initializer shuts every child down on the first failure.
        var failures = children.parallelStream().map(child -> {
            try {
                child.initialize(context);
                return null;
            } catch (ProviderNotReadyError error) {
                return error;
            }
        }).filter(Objects::nonNull).toList();
        if (failures.size() == children.size()) {
            var first = failures.get(0);
            failures.stream().skip(1).forEach(first::addSuppressed);
            throw first;
        }
    }

    @Override
    public void track(String name, EvaluationContext context, TrackingEventDetails details) {
        GFeatureProvider first = null;
        for (GFeatureProvider child : children) {
            if (!child.readyForTracking()) continue;
            if (first == null) first = child;
            if (child.hasTrackingHandler()) {
                child.track(name, context, details);
                return;
            }
        }
        if (first != null) first.track(name, context, details);
    }
}
