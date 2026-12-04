package io.gfeature.sdk;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

record SemVer(List<String> core, List<String> prerelease) implements Comparable<SemVer> {
    static final Set<String> OPERATORS = Set.of("semver_equals", "semver_not_equals",
            "semver_less_than", "semver_less_or_equal", "semver_greater_than", "semver_greater_or_equal");
    private static final Pattern VERSION = Pattern.compile(
            "([0-9]++(?:\\.[0-9]++)*+)(?:-([A-Za-z0-9-]++(?:\\.[A-Za-z0-9-]++)*+))?"
            + "(?:\\+[A-Za-z0-9-]++(?:\\.[A-Za-z0-9-]++)*+)?");
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");

    static SemVer parse(Object value) {
        if (!(value instanceof String text)) return null;
        var match = VERSION.matcher(text);
        if (!match.matches()) return null;
        var core = Arrays.asList(match.group(1).split("\\."));
        List<String> pre = match.group(2) == null ? List.of() : Arrays.asList(match.group(2).split("\\."));
        if (core.stream().anyMatch(SemVer::leadingZero)
                || pre.stream().anyMatch(id -> leadingZero(id) && DIGITS.matcher(id).matches())) return null;
        int count = core.size();
        while (count > 0 && core.get(count - 1).equals("0")) count--;
        return new SemVer(core.subList(0, count), pre);
    }

    private static boolean leadingZero(String id) {
        return id.length() > 1 && id.charAt(0) == '0';
    }

    private static int compareParts(List<String> left, List<String> right) {
        for (int i = 0; i < Math.min(left.size(), right.size()); i++) {
            String a = left.get(i);
            String b = right.get(i);
            boolean aNumeric = DIGITS.matcher(a).matches();
            boolean bNumeric = DIGITS.matcher(b).matches();
            if (aNumeric != bNumeric) return aNumeric ? -1 : 1;
            if (aNumeric && a.length() != b.length()) return Integer.compare(a.length(), b.length());
            int order = a.compareTo(b);
            if (order != 0) return order;
        }
        return Integer.compare(left.size(), right.size());
    }

    @Override
    public int compareTo(SemVer other) {
        int order = compareParts(core, other.core);
        if (order != 0) return order;
        if (prerelease.isEmpty() != other.prerelease.isEmpty()) return prerelease.isEmpty() ? 1 : -1;
        return compareParts(prerelease, other.prerelease);
    }

    static boolean matches(String operator, Object actual, Object expected) {
        SemVer left = parse(actual);
        SemVer right = parse(expected);
        if (left == null || right == null) return false;
        int order = left.compareTo(right);
        return switch (operator) {
            case "semver_equals" -> order == 0;
            case "semver_not_equals" -> order != 0;
            case "semver_less_than" -> order < 0;
            case "semver_less_or_equal" -> order <= 0;
            case "semver_greater_than" -> order > 0;
            case "semver_greater_or_equal" -> order >= 0;
            default -> false;
        };
    }
}
