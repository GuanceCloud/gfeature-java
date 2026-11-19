package io.gfeature.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class RevisionUtils {
    private RevisionUtils() {}

    static boolean sameRevision(Snapshot current, Snapshot candidate) {
        if (!current.etag().isEmpty() && !current.etag().equals(candidate.etag())) return false;
        ObjectNode left = current.root().deepCopy();
        ObjectNode right = candidate.root().deepCopy();
        left.remove("integrity");
        right.remove("integrity");
        if (current.etag().isEmpty()) {
            left.remove("etag");
            right.remove("etag");
        }
        return left.equals(right);
    }

    static List<String> changedFlags(Snapshot current, Snapshot candidate) {
        ObjectNode left = current.root();
        ObjectNode right = candidate.root();
        Set<String> segmentKeys = union(left.path("segments"), right.path("segments"));
        Set<String> changedSegments = new HashSet<>();
        for (String key : segmentKeys) {
            if (!same(left.path("segments").get(key), right.path("segments").get(key))) changedSegments.add(key);
        }
        Set<String> changed = new HashSet<>();
        for (String key : union(left.path("flags"), right.path("flags"))) {
            JsonNode before = left.path("flags").get(key);
            JsonNode after = right.path("flags").get(key);
            if (!same(before, after)) {
                changed.add(key);
                continue;
            }
            if (after != null) {
                for (JsonNode rule : after.path("rules")) {
                    if (changedSegments.contains(rule.path("segment").asText())) {
                        changed.add(key);
                        break;
                    }
                }
            }
        }
        addPrerequisiteDependents(changed, left.path("flags"), right.path("flags"));
        List<String> result = new ArrayList<>(changed);
        result.sort(String::compareTo);
        return result;
    }

    private static void addPrerequisiteDependents(Set<String> changed, JsonNode... flagSets) {
        Map<String, Set<String>> reverse = new HashMap<>();
        for (JsonNode flags : flagSets) {
            flags.fields().forEachRemaining(entry -> {
                for (JsonNode prerequisite : entry.getValue().path("prerequisites")) {
                    reverse.computeIfAbsent(prerequisite.path("flagKey").asText(), ignored -> new HashSet<>())
                            .add(entry.getKey());
                }
            });
        }
        ArrayDeque<String> queue = new ArrayDeque<>(changed);
        while (!queue.isEmpty()) {
            for (String dependent : reverse.getOrDefault(queue.removeFirst(), Set.of())) {
                if (changed.add(dependent)) queue.addLast(dependent);
            }
        }
    }

    private static Set<String> union(JsonNode left, JsonNode right) {
        Set<String> keys = new HashSet<>();
        left.fieldNames().forEachRemaining(keys::add);
        right.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    private static boolean same(JsonNode left, JsonNode right) {
        return left == null ? right == null : left.equals(right);
    }
}
