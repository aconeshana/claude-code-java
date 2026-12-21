package com.claudecode.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The lane contract: producers never block, a slow client that falls behind
 * the bounded queue is disconnected, and write failures close the lane. This
 * mirrors the guarantee {@code SessionLinkOutboundWriter} gives the IM link —
 * the hub calls observers under its own lock, so offer() must stay lock-free.
 */
class SseConnectionTest {

    @Test
    @Timeout(10)
    void writesQueuedFramesInOrderToTheStream() throws Exception {
        RecordingOutput output = new RecordingOutput();
        AtomicBoolean closed = new AtomicBoolean();
        SseConnection connection = SseConnection.start(
            output, 16, Duration.ofSeconds(30), () -> closed.set(true));

        connection.offer(SseFrameWriter.event("a", "1", "one"));
        connection.offer(SseFrameWriter.event("b", "2", "two"));
        String expected = "event: a\nid: 1\ndata: one\n\nevent: b\nid: 2\ndata: two\n\n";
        awaitCondition(() ->
            expected.equals(new String(output.bytes(), StandardCharsets.UTF_8)));
        connection.close();
        assertThat(closed.get()).isTrue();
    }

    @Test
    @Timeout(10)
    void fullQueueDisconnectsTheLaggingClientWithoutBlockingTheProducer() throws Exception {
        // An output that never drains: the writer thread stays stuck on the
        // first frame while the queue fills up.
        BlockedOutput output = new BlockedOutput();
        List<Object> closeListeners = new CopyOnWriteArrayList<>();
        SseConnection connection = SseConnection.start(
            output, 2, Duration.ofSeconds(30), () -> closeListeners.add(new Object()));

        long startNanos = System.nanoTime();
        // Keep offering past capacity: every offer must return promptly.
        int accepted = 0;
        for (int i = 0; i < 10; i++) {
            if (connection.offer(SseFrameWriter.event("e", null, "x"))) {
                accepted++;
            }
            assertThat(System.nanoTime() - startNanos)
                .as("offer must not block on a stuck writer")
                .isLessThan(Duration.ofSeconds(2).toNanos());
        }
        // Capacity 2 accepts at most 2 queued frames plus one already dequeued
        // by the stuck writer; the overflow disconnect then fails every offer.
        assertThat(accepted).isLessThanOrEqualTo(3);
        awaitCondition(connection::isClosed);
        connection.close();
    }

    @Test
    @Timeout(10)
    void writeFailureClosesTheLane() throws Exception {
        FailingOutput output = new FailingOutput();
        AtomicBoolean closed = new AtomicBoolean();
        SseConnection connection = SseConnection.start(
            output, 8, Duration.ofSeconds(30), () -> closed.set(true));

        connection.offer(SseFrameWriter.event("e", null, "x"));

        // The onClose callback runs last inside close(); waiting on the flag
        // (not just isClosed) covers the window where close() has flipped its
        // state but has not yet reached the listener.
        awaitCondition(closed::get);
        assertThat(connection.isClosed()).isTrue();
    }

    @Test
    @Timeout(10)
    void finishWritesEveryQueuedFrameBeforeClosingTheStream() throws Exception {
        RecordingOutput output = new RecordingOutput();
        AtomicBoolean closed = new AtomicBoolean();
        SseConnection connection = SseConnection.start(
            output, 16, Duration.ofSeconds(30), () -> closed.set(true));

        connection.offer(SseFrameWriter.event("a", null, "one"));
        connection.offer(SseFrameWriter.event("b", null, "two"));
        connection.finish();

        awaitCondition(closed::get);
        assertThat(new String(output.bytes(), StandardCharsets.UTF_8))
            .isEqualTo("event: a\ndata: one\n\nevent: b\ndata: two\n\n");
        assertThat(output.closed()).isTrue();
        assertThat(connection.offer(SseFrameWriter.event("c", null, "late")))
            .as("a finished lane accepts nothing further").isFalse();
    }

    @Test
    @Timeout(10)
    void producerOfferNeverLosesWakeupBetweenPollAndWait() throws Exception {
        // Reproduces the lost-wakeup race in awaitFrame(): the writer finishes a
        // frame, calls queue.poll() (empty), and is preempted before lock.lock()
        // while a producer thread calls offer() + signalAll(). Without re-polling
        // inside lock, the writer sleeps for the entire 30s keepAlive interval.
        byte[] ping = SseFrameWriter.event("ping", null, "1");
        int rounds = 500;
        AtomicBoolean flushed = new AtomicBoolean();
        OutputStream output = new OutputStream() {
            @Override public void write(int b) {}
            @Override public void write(byte[] b, int off, int len) {}
            @Override public void flush() {
                flushed.set(true);
            }
        };
        SseConnection connection = SseConnection.start(
            output, 16, Duration.ofSeconds(30), () -> {});
        try {
            for (int i = 0; i < rounds; i++) {
                flushed.set(false);
                assertThat(connection.offer(ping)).isTrue();
                long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
                while (!flushed.get()) {
                    if (System.nanoTime() > deadline) {
                        throw new AssertionError(
                            "SSE writer lost wakeup and stalled on keepAlive at round " + i);
                    }
                    Thread.onSpinWait();
                }
            }
        } finally {
            connection.close();
        }
    }

    @Test
    @Timeout(10)
    void offerDoesNotBlockWhileHeartbeatWriteIsStuck() throws Exception {
        OutputStream slowOutput = new OutputStream() {
            @Override public void write(int b) throws IOException {
                try {
                    Thread.sleep(3_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", e);
                }
            }
        };
        SseConnection connection = SseConnection.start(
            slowOutput, 2, Duration.ofMillis(20), () -> {});
        try {
            // Let the writer enter the heartbeat write against the slow stream.
            Thread.sleep(80);
            long startNanos = System.nanoTime();
            connection.offer(SseFrameWriter.event("e", null, "x"));
            assertThat(System.nanoTime() - startNanos)
                .as("offer must not block on a slow heartbeat write")
                .isLessThan(Duration.ofSeconds(1).toNanos());
        } finally {
            connection.close();
        }
    }

    private static void awaitCondition(BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 5 seconds");
            }
            Thread.sleep(20);
        }
    }

    private static final class RecordingOutput extends OutputStream {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final AtomicBoolean closed = new AtomicBoolean();

        byte[] bytes() {
            synchronized (buffer) {
                return buffer.toByteArray();
            }
        }

        boolean closed() {
            return closed.get();
        }

        @Override public void write(int b) {
            synchronized (buffer) {
                buffer.write(b);
            }
        }

        @Override public void close() {
            closed.set(true);
        }
    }

    private static final class BlockedOutput extends OutputStream {
        @Override public void write(int b) throws IOException {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
        }

        @Override public void flush() throws IOException {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
        }
    }

    private static final class FailingOutput extends FilterOutputStream {
        private FailingOutput() {
            super(null);
        }

        @Override public void write(int b) throws IOException {
            throw new IOException("client gone");
        }
    }
}
