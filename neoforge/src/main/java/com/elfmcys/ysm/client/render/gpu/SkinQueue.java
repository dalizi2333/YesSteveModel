package com.elfmcys.ysm.client.render.gpu;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Single-client-thread mailbox for one CPU bake and one replaceable request. Superseded bakes
 * finish on their worker and relinquish all prepared resources even if no more frames arrive.
 * A successful take transfers ownership to the render thread.
 */
final class SkinQueue<T> {
    private final Executor executor;
    private final Consumer<T> discard;
    private Supplier<T> next;
    private CompletableFuture<T> running;
    private CompletableFuture<Void> retiring;

    SkinQueue(Executor executor, Consumer<T> discard) {
        this.executor = executor;
        this.discard = discard;
    }

    void replace(Supplier<T> bake) {
        clear();
        next = bake;
    }

    void clear() {
        next = null;
        if (running != null) {
            // Superseded failures have no consumer. Do not retain their exception on this mailbox.
            retiring = running.handle((data, ignored) -> {
                if (data != null) discard.accept(data);
                return null;
            });
            running = null;
        }
    }

    boolean ready() {
        if (next != null) {
            if (retiring != null && !retiring.isDone()) return false;
            retiring = null;
            var bake = next;
            next = null;
            running = CompletableFuture.supplyAsync(bake, executor);
        }
        return running != null && running.isDone();
    }

    T take() {
        var completed = running;
        if (completed == null || !completed.isDone()) throw new IllegalStateException("Skin not ready");
        running = null;
        return completed.join();
    }
}
