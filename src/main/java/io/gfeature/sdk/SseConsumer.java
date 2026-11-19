package io.gfeature.sdk;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

final class SseConsumer {
    private SseConsumer() {}

    static void consume(SnapshotRuntime runtime, CountDownLatch stop) {
        Snapshot current = runtime.currentSnapshot();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "text/event-stream");
        if (current != null) headers.put("Last-Event-ID", Long.toString(current.revision()));
        URI uri = !runtime.config().clientToken().isEmpty() ? UriPaths.append(runtime.config().endpoint(), "/events")
                : UriPaths.append(runtime.config().endpoint(), "/api/v1/runtime/projects/"
                + UriPaths.segment(runtime.config().project()) + "/environments/"
                + UriPaths.segment(runtime.config().environment()) + "/events");
        try (StreamResponse response = runtime.transport.openStream(uri, headers);
                InputStream body = new BufferedInputStream(response.body())) {
            if (response.status() != 200) {
                throw new IllegalStateException("SSE endpoint returned HTTP " + response.status());
            }
            runtime.setActiveStream(body);
            runtime.setSseConnected(true);
            String eventType = "";
            StringBuilder data = new StringBuilder();
            boolean hasData = false;
            int dataBytes = 0;
            while (stop.getCount() != 0) {
                String line = readLine(body, runtime.config().maxSseEventBytes());
                if (line == null) throw new IllegalStateException("SSE stream closed");
                if (line.isEmpty()) {
                    dispatch(runtime, eventType, data.toString());
                    eventType = "";
                    data.setLength(0);
                    hasData = false;
                    dataBytes = 0;
                    continue;
                }
                if (line.charAt(0) == ':') continue;
                int separator = line.indexOf(':');
                String field = separator < 0 ? line : line.substring(0, separator);
                String value = separator < 0 ? "" : line.substring(separator + 1);
                if (value.startsWith(" ")) value = value.substring(1);
                if (field.equals("event")) {
                    eventType = value;
                } else if (field.equals("data")) {
                    int additional = value.getBytes(StandardCharsets.UTF_8).length + 1;
                    dataBytes += additional;
                    if (dataBytes > runtime.config().maxSseEventBytes()) {
                        throw new IllegalArgumentException("SSE event exceeds configured limit");
                    }
                    if (hasData) data.append('\n');
                    data.append(value);
                    hasData = true;
                }
            }
        } catch (IOException error) {
            if (stop.getCount() == 0) return;
            throw new IllegalStateException("SSE stream failed", error);
        } finally {
            runtime.setSseConnected(false);
            runtime.setActiveStream(null);
        }
    }

    private static void dispatch(SnapshotRuntime runtime, String eventType, String data) {
        if (data.isEmpty()) return;
        runtime.recordSseEvent(eventType);
        if (!eventType.equals("snapshot")) return;
        ObjectNode event;
        try {
            event = JsonSupport.parseObject(data.getBytes(StandardCharsets.UTF_8));
            if (!event.path("revision").isIntegralNumber() || event.path("revision").asLong() < 1) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException error) {
            runtime.logger.warning("gfeature ignored malformed SSE event: " + error.getMessage());
            return;
        }
        long revision = event.path("revision").asLong();
        String etag = event.path("etag").asText("");
        Snapshot current = runtime.currentSnapshot();
        if (current != null) {
            if (revision < current.revision()) return;
            if (revision == current.revision() && (etag.isEmpty() || etag.equals(current.etag()))) return;
        }
        runtime.refresh();
    }

    private static String readLine(InputStream stream, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        while (true) {
            int value = stream.read();
            if (value < 0) return output.size() == 0 ? null : decode(output.toByteArray());
            if (value == '\n') break;
            if (output.size() >= limit) throw new IllegalArgumentException("SSE event exceeds configured limit");
            output.write(value);
        }
        byte[] bytes = output.toByteArray();
        int length = bytes.length;
        if (length > 0 && bytes[length - 1] == '\r') length--;
        return decode(length == bytes.length ? bytes : java.util.Arrays.copyOf(bytes, length));
    }

    private static String decode(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException error) {
            throw new IllegalArgumentException("SSE event is not valid UTF-8", error);
        }
    }
}
