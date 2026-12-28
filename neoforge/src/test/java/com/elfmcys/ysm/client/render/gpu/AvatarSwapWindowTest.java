package com.elfmcys.ysm.client.render.gpu;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class AvatarSwapWindowTest {
    @Test
    void fastRendererCanNeverKeepAFourthFrame() {
        var window = new AvatarSwapWindow(100_000_000L);
        for (int i = 0; i < 3; i++) assertTrue(window.allowFrame(i));
        assertFalse(window.allowFrame(3));
        assertFalse(window.allowFrame(4));
    }

    @Test
    void inboxAndSlowFramesSpendTheSameDeadline() {
        assertFalse(new AvatarSwapWindow(100).allowFrame(100));
        var slow = new AvatarSwapWindow(100);
        assertTrue(slow.allowFrame(99));
        assertFalse(slow.allowFrame(101));
        var wrapped = new AvatarSwapWindow(Long.MIN_VALUE + 5);
        assertTrue(wrapped.allowFrame(Long.MAX_VALUE));
        assertFalse(wrapped.allowFrame(Long.MIN_VALUE + 5));
    }
}
