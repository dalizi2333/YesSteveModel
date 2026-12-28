package com.elfmcys.ysm.client.render.gpu;

import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.opengl.ARBDrawBuffersBlend.*;
import static org.lwjgl.opengl.GL43C.*;

/** Saves the GL slots touched by a synchronous pass. Restores the actual state behind Blaze3D's cached bindings. */
final class PassState implements AutoCloseable {
    private final int program = glGetInteger(GL_CURRENT_PROGRAM);
    private final int vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
    private final int active = glGetInteger(GL_ACTIVE_TEXTURE);
    private final BonePalette mode;
    private final int buffer, palette;
    private final long start, size;
    private final int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    final int target = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    private final boolean depth = glIsEnabled(GL_DEPTH_TEST);
    private final int func = glGetInteger(GL_DEPTH_FUNC);
    private final boolean write = glGetBoolean(GL_DEPTH_WRITEMASK);
    private final boolean cull = glIsEnabled(GL_CULL_FACE);
    private final int[] textures, samplers;
    private final Blend[] blend = {new Blend(0), new Blend(1)};
    private final int[] viewport = new int[4];

    PassState(BonePalette mode, boolean pbr) {
        this.mode = mode;
        textures = new int[pbr ? 5 : 3];
        samplers = new int[textures.length];
        buffer = glGetInteger(mode.binding);
        palette = glGetIntegeri(mode.binding, 0);
        start = glGetInteger64i(mode.start, 0);
        size = glGetInteger64i(mode.size, 0);
        glGetIntegerv(GL_VIEWPORT, viewport);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
        for (int i = 0; i < textures.length; i++) {
            glActiveTexture(GL_TEXTURE0 + i);
            textures[i] = glGetInteger(GL_TEXTURE_BINDING_2D);
            samplers[i] = glGetInteger(GL_SAMPLER_BINDING);
        }
    }

    private static void enable(int capability, boolean value) {
        if (value) glEnable(capability);
        else glDisable(capability);
    }

    @Override
    public void close() {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
        glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        glBindVertexArray(vao);
        glUseProgram(program);
        if (palette != 0 && size > 0)
            glBindBufferRange(mode.target, 0, palette, start, size);
        else
            glBindBufferBase(mode.target, 0, palette);
        glBindBuffer(mode.target, buffer);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        for (int i = 0; i < textures.length; i++) {
            glActiveTexture(GL_TEXTURE0 + i);
            glBindTexture(GL_TEXTURE_2D, textures[i]);
            glBindSampler(i, samplers[i]);
        }
        glActiveTexture(active);
        glDepthFunc(func);
        glDepthMask(write);
        enable(GL_DEPTH_TEST, depth);
        enable(GL_CULL_FACE, cull);
        for (var slot : blend)
            slot.restore();
    }

    static void blend(int i, int src, int dst, int srcAlpha, int dstAlpha) {
        glEnablei(GL_BLEND, i);
        set(i, GL_FUNC_ADD, GL_FUNC_ADD, src, dst, srcAlpha, dstAlpha);
    }

    private static void set(int i, int rgb, int alpha, int src, int dst, int srcAlpha, int dstAlpha) {
        if (GL.getCapabilities().OpenGL40) {
            glBlendEquationSeparatei(i, rgb, alpha);
            glBlendFuncSeparatei(i, src, dst, srcAlpha, dstAlpha);
        } else {
            glBlendEquationSeparateiARB(i, rgb, alpha);
            glBlendFuncSeparateiARB(i, src, dst, srcAlpha, dstAlpha);
        }
    }

    private record Blend(int slot, boolean enabled, int rgb, int alpha, int src, int dst, int srcAlpha, int dstAlpha,
        int mask) {
        Blend(int i) {
            this(i, glIsEnabledi(GL_BLEND, i), glGetIntegeri(GL_BLEND_EQUATION_RGB, i),
                glGetIntegeri(GL_BLEND_EQUATION_ALPHA, i), glGetIntegeri(GL_BLEND_SRC_RGB, i),
                glGetIntegeri(GL_BLEND_DST_RGB, i), glGetIntegeri(GL_BLEND_SRC_ALPHA, i),
                glGetIntegeri(GL_BLEND_DST_ALPHA, i), mask(i));
        }

        private static int mask(int i) {
            try (var stack = MemoryStack.stackPush()) {
                var b = stack.malloc(4);
                glGetBooleani_v(GL_COLOR_WRITEMASK, i, b);
                return b.get(0) | b.get(1) << 1 | b.get(2) << 2 | b.get(3) << 3;
            }
        }

        void restore() {
            set(slot, rgb, alpha, src, dst, srcAlpha, dstAlpha);
            if (enabled) glEnablei(GL_BLEND, slot);
            else glDisablei(GL_BLEND, slot);
            glColorMaski(slot, (mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0, (mask & 8) != 0);
        }
    }
}
