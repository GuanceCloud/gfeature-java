package io.gfeature.sdk;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Durations {
    private static final Pattern SIMPLE = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)(ms|s|m|h)");

    private Durations() {}

    static Duration parse(String value) {
        if (value.startsWith("P")) {
            return Duration.parse(value);
        }
        Matcher matcher = SIMPLE.matcher(value);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("invalid duration " + value);
        }
        BigDecimal amount = new BigDecimal(matcher.group(1));
        BigDecimal nanos = switch (matcher.group(2)) {
            case "ms" -> amount.multiply(BigDecimal.valueOf(1_000_000));
            case "s" -> amount.multiply(BigDecimal.valueOf(1_000_000_000));
            case "m" -> amount.multiply(BigDecimal.valueOf(60_000_000_000L));
            case "h" -> amount.multiply(BigDecimal.valueOf(3_600_000_000_000L));
            default -> throw new IllegalStateException();
        };
        return Duration.ofNanos(nanos.longValueExact());
    }
}
