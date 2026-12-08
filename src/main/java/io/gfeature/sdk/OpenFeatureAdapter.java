package io.gfeature.sdk;

import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.ImmutableMetadata;
import dev.openfeature.sdk.ProviderEvaluation;
import java.util.Map;

final class OpenFeatureAdapter {
    private OpenFeatureAdapter() {}

    static <T> ProviderEvaluation<T> evaluation(T value, Resolution resolution) {
        // A status error may also originate in the OpenFeature client before the provider runs.
        if (resolution.errorCode().equals("PROVIDER_NOT_READY") || resolution.errorCode().equals("PROVIDER_FATAL")) {
            resolution.metadata().put("gfeature.source", "provider");
        }
        return ProviderEvaluation.<T>builder()
                .value(value)
                .variant(resolution.variant())
                .reason(resolution.reason())
                .errorCode(errorCode(resolution.errorCode()))
                .errorMessage(resolution.errorMessage().isEmpty() ? null : resolution.errorMessage())
                .flagMetadata(metadata(resolution.metadata()))
                .build();
    }

    static ImmutableMetadata metadata(Map<String, Object> values) {
        ImmutableMetadata.ImmutableMetadataBuilder builder = ImmutableMetadata.builder();
        values.forEach((key, value) -> {
            if (value instanceof Boolean item) builder.addBoolean(key, item);
            else if (value instanceof String item) builder.addString(key, item);
            else if (value instanceof Integer item) builder.addInteger(key, item);
            else if (value instanceof Long item) builder.addLong(key, item);
            else if (value instanceof Float item) builder.addFloat(key, item);
            else if (value instanceof Number item) builder.addDouble(key, item.doubleValue());
        });
        return builder.build();
    }

    private static ErrorCode errorCode(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            return ErrorCode.valueOf(value);
        } catch (IllegalArgumentException ignored) {
            return ErrorCode.GENERAL;
        }
    }
}
