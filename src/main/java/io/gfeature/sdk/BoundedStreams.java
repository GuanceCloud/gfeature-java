package io.gfeature.sdk;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

final class BoundedStreams {
    private BoundedStreams() {}

    static byte[] read(InputStream stream, long limit, String label) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int count;
        while ((count = stream.read(buffer)) >= 0) {
            if (count == 0) {
                int value = stream.read();
                if (value < 0) break;
                total++;
                if (total > limit) throw new IllegalArgumentException(label + " exceeds " + limit + " bytes");
                output.write(value);
                continue;
            }
            total += count;
            if (total > limit) throw new IllegalArgumentException(label + " exceeds " + limit + " bytes");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }
}
