package io.gfeature.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

final class BoundedStreamsTest {
    @Test
    void handlesZeroLengthBulkReadWithoutSpinning() throws IOException {
        byte[] expected = "snapshot".getBytes(StandardCharsets.UTF_8);
        InputStream stream = new ByteArrayInputStream(expected) {
            private boolean returnedZero;

            @Override
            public synchronized int read(byte[] buffer, int offset, int length) {
                if (!returnedZero) {
                    returnedZero = true;
                    return 0;
                }
                return super.read(buffer, offset, length);
            }
        };

        assertArrayEquals(expected, BoundedStreams.read(stream, expected.length, "response"));
    }

    @Test
    void enforcesLimitAfterZeroLengthBulkRead() {
        byte[] payload = "ab".getBytes(StandardCharsets.UTF_8);
        InputStream stream = new ByteArrayInputStream(payload) {
            @Override
            public synchronized int read(byte[] buffer, int offset, int length) {
                return 0;
            }
        };

        assertThrows(IllegalArgumentException.class, () -> BoundedStreams.read(stream, 1, "response"));
    }
}
