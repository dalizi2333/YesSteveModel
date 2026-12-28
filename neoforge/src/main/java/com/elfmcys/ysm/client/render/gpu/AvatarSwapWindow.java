package com.elfmcys.ysm.client.render.gpu;

/** One explicit server grant for the current view. Time spent in Flywheel's inbox counts. */
final class AvatarSwapWindow {
    private final long deadline;
    private int remaining = 3;

    AvatarSwapWindow(long deadline) {
        this.deadline = deadline;
    }

    boolean expired(long now) {
        return now - deadline >= 0;
    }

    boolean allowFrame(long now) {
        if (remaining == 0 || expired(now)) return false;
        remaining--;
        return true;
    }
}
