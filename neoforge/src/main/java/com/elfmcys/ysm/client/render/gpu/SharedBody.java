package com.elfmcys.ysm.client.render.gpu;

import java.util.function.Consumer;

/** One render-thread upload. Only installed poses hold references, never the lookup table. */
final class SharedBody<T> {
    final T data;
    final long staticBytes;
    final long poseBytes;
    private final Consumer<T> dispose;
    int references = 1;

    SharedBody(T data, long staticBytes, long poseBytes, Consumer<T> dispose) {
        this.data = data;
        this.staticBytes = staticBytes;
        this.poseBytes = poseBytes;
        this.dispose = dispose;
    }

    void retain() {
        if (references == 0) throw new IllegalStateException("Retired body");
        references++;
    }

    long releaseBytes() {
        return poseBytes + (references == 1 ? staticBytes : 0);
    }

    void release() {
        if (references == 0) throw new IllegalStateException("Body already released");
        if (--references == 0) dispose.accept(data);
    }
}
