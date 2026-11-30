package io.gfeature.sdk;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

final class TestData {
    private TestData() {}

    static ObjectNode read(String relative) throws IOException {
        return JsonSupport.parseObject(bytes(relative));
    }

    static byte[] bytes(String relative) throws IOException {
        Path root = Path.of(System.getProperty("gfeature.root", "."));
        return Files.readAllBytes(root.resolve(relative));
    }

    static Snapshot evaluatorSnapshot() throws IOException {
        return Snapshot.fromNode((ObjectNode) read("testdata/evaluator-v1/vectors.json").path("snapshot"));
    }
}
