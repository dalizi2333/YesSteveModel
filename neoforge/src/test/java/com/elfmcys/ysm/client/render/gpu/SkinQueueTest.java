package com.elfmcys.ysm.client.render.gpu;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class SkinQueueTest {
    // Control exactly when a worker finishes without sleeps or thread timing assumptions.
    private final ArrayDeque<Runnable> workers = new ArrayDeque<>();
    private final List<String> discarded = new ArrayList<>();
    private final SkinQueue<String> queue = new SkinQueue<>(workers::add, discarded::add);

    @Test
    void newestRequestWinsWithOneBakeInFlight() {
        queue.replace(() -> "first");
        assertFalse(queue.ready());
        queue.replace(() -> fail("Superseded request should never start"));
        queue.replace(() -> "last");
        assertFalse(queue.ready());
        assertEquals(1, workers.size());
        workers.remove().run();
        assertEquals(List.of("first"), discarded);
        assertFalse(queue.ready());
        workers.remove().run();
        assertTrue(queue.ready());
        assertEquals("last", queue.take());
        queue.clear();
        assertEquals(List.of("first"), discarded);
    }

    @Test
    void disconnectDisposesResultsBeforeOrAfterCompletionWithoutAnotherFrame() {
        queue.replace(() -> "ready");
        assertFalse(queue.ready());
        workers.remove().run();
        queue.clear();
        queue.replace(() -> "late");
        assertFalse(queue.ready());
        queue.clear();
        workers.remove().run();
        assertEquals(List.of("ready", "late"), discarded);
        assertFalse(queue.ready());
    }

    @Test
    void failedBakeDoesNotPreventRetryOrVanillaSelection() {
        queue.replace(() -> { throw new IllegalArgumentException("bad model"); });
        assertFalse(queue.ready());
        workers.remove().run();
        assertTrue(queue.ready());
        assertThrows(CompletionException.class, queue::take);
        queue.replace(() -> null);
        assertFalse(queue.ready());
        workers.remove().run();
        assertTrue(queue.ready());
        assertNull(queue.take());
        assertTrue(discarded.isEmpty());
    }
}
