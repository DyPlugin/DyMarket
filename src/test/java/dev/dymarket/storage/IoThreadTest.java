package dev.dymarket.storage;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class IoThreadTest {
    static final Logger LOGGER = Logger.getLogger("io-test");
    static { LOGGER.setLevel(Level.OFF); }

    @Test void aCallThatWasGivenUpNeverRunsLater() throws Exception {
        IoThread io = new IoThread(LOGGER, 1);
        CountDownLatch release = new CountDownLatch(1);
        io.execute(() -> await(release));
        AtomicBoolean ran = new AtomicBoolean();
        assertThrows(IllegalStateException.class, () -> io.call(() -> {
            ran.set(true);
            return null;
        }), "the caller is told that it failed");
        release.countDown();
        io.call(() -> null);
        assertFalse(ran.get(), "so it must not happen afterwards");
        io.shutdown();
    }

    @Test void queuedWorkRunsBeforeTheLastSaveAndLateWorkAfterTheQueue() throws Exception {
        IoThread io = new IoThread(LOGGER);
        List<String> order = new CopyOnWriteArrayList<>();
        CountDownLatch release = new CountDownLatch(1);
        io.execute(() -> {
            await(release);
            order.add("running");
            io.execute(() -> order.add("added by the running task"));
        });
        io.execute(() -> order.add("queued"));
        Thread stop = new Thread(() -> io.shutdown(() -> order.add("last save")));
        stop.start();
        Thread.sleep(100);
        release.countDown();
        stop.join(10_000);
        assertEquals("last save", order.get(order.size() - 1));
        assertEquals(4, order.size(), order.toString());
        assertEquals("answer", io.call(() -> "answer"), "a late call still gets an answer");
    }

    @Test void aFailingTaskDoesNotStopTheThread() throws Exception {
        IoThread io = new IoThread(LOGGER);
        io.execute(() -> { throw new IllegalStateException("one"); });
        assertThrows(java.io.IOException.class, () -> io.call(() -> { throw new java.io.IOException("two"); }));
        assertEquals(3, io.call(() -> 3));
        io.shutdown();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
