package io.gfeature.sdk;

import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.BodySubscribers;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

final class BoundedBodySubscriber implements BodySubscriber<byte[]> {
    private final BodySubscriber<byte[]> delegate = BodySubscribers.ofByteArray();
    private long remaining;
    private Flow.Subscription subscription;
    private boolean failed;

    BoundedBodySubscriber(long limit) {
        remaining = limit;
    }

    @Override public CompletionStage<byte[]> getBody() { return delegate.getBody(); }

    @Override public void onSubscribe(Flow.Subscription value) {
        subscription = value;
        delegate.onSubscribe(value);
    }

    @Override public void onNext(List<ByteBuffer> buffers) {
        if (failed) return;
        for (ByteBuffer buffer : buffers) {
            remaining -= buffer.remaining();
            if (remaining < 0) {
                failed = true;
                subscription.cancel();
                delegate.onError(new IllegalArgumentException("response exceeds configured payload limit"));
                return;
            }
        }
        delegate.onNext(buffers);
    }

    @Override public void onError(Throwable error) {
        if (failed) return;
        failed = true;
        delegate.onError(error);
    }

    @Override public void onComplete() {
        if (failed) return;
        delegate.onComplete();
    }
}
