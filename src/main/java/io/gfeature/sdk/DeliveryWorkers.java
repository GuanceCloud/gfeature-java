package io.gfeature.sdk;

import io.opentelemetry.context.Scope;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

final class DeliveryWorkers {
    private final SnapshotRuntime runtime;
    private final CountDownLatch stopped = new CountDownLatch(1);
    private volatile List<Thread> threads = List.of();

    DeliveryWorkers(SnapshotRuntime runtime) {
        this.runtime = runtime;
    }

    void start() {
        Thread poll = daemon("gfeature-poll", this::pollLoop);
        if (runtime.config().disableSse()) {
            threads = List.of(poll);
        } else {
            threads = List.of(poll, daemon("gfeature-sse", this::sseLoop));
        }
        threads.forEach(Thread::start);
    }

    void stop() {
        stopped.countDown();
        runtime.closeActiveStream();
        threads.forEach(Thread::interrupt);
        long timeoutMillis = Math.max(runtime.config().timeout().toMillis(), 1000) + 1000;
        for (Thread thread : threads) {
            try {
                thread.join(timeoutMillis);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return;
            }
            if (thread.isAlive()) {
                runtime.logger.warning("gfeature background worker did not stop: " + thread.getName());
            }
        }
        threads = List.of();
    }

    private void pollLoop() {
        Duration retry = runtime.config().retryInitial();
        Duration delay = runtime.stale() ? retry : runtime.config().refreshInterval();
        while (!await(jitter(delay))) {
            try {
                runtime.refresh();
                retry = runtime.config().retryInitial();
                delay = runtime.config().refreshInterval();
            } catch (RuntimeException ignored) {
                delay = retry;
                retry = doubled(retry);
            }
        }
    }

    private void sseLoop() {
        Duration retry = runtime.config().retryInitial();
        while (stopped.getCount() != 0) {
            Throwable failure = null;
            TelemetryRuntime.Operation operation = runtime.telemetry().startOperation("gfeature.sse.connect");
            try (Scope ignored = operation.makeCurrent()) {
                SseConsumer.consume(runtime, stopped);
                retry = runtime.config().retryInitial();
            } catch (RuntimeException error) {
                failure = error;
                if (stopped.getCount() != 0) runtime.recordError("sse", error);
            } finally {
                operation.finish(stopped.getCount() == 0 ? null : failure);
            }
            Instant connectedAt = runtime.lastSseConnect();
            if (connectedAt != null
                    && Duration.between(connectedAt, Instant.now()).compareTo(runtime.config().retryMax()) >= 0) {
                retry = runtime.config().retryInitial();
            }
            if (await(jitter(retry))) return;
            retry = doubled(retry);
        }
    }

    private Duration doubled(Duration value) {
        Duration doubled;
        try {
            doubled = value.multipliedBy(2);
        } catch (ArithmeticException error) {
            return runtime.config().retryMax();
        }
        return doubled.compareTo(runtime.config().retryMax()) > 0 ? runtime.config().retryMax() : doubled;
    }

    private Duration jitter(Duration value) {
        double ratio = runtime.config().jitterRatio();
        if (ratio == 0) return value;
        double factor = ThreadLocalRandom.current().nextDouble(1 - ratio, 1 + ratio);
        return Duration.ofNanos(Math.max(0, (long) (value.toNanos() * factor)));
    }

    private boolean await(Duration duration) {
        try {
            return stopped.await(Math.max(0, duration.toNanos()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    private static Thread daemon(String name, Runnable target) {
        Thread thread = new Thread(target, name);
        thread.setDaemon(true);
        return thread;
    }
}
