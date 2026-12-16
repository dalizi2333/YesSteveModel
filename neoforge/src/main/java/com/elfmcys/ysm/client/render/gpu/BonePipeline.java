package com.elfmcys.ysm.client.render.gpu;

import java.nio.ByteBuffer;
import org.lwjgl.opengl.GL;

import static org.lwjgl.opengl.GL33C.*;

/**
 * Renders one pose into the currently bound single-sample draw target, sharing its depth attachment.
 * Only the designated render thread may create, use or release this pipeline.
 */
final class BonePipeline implements AutoCloseable {
    static final int PALETTE_BYTES = 128 * 128;
    private static final float[] ZERO = {0, 0, 0, 0};
    private static final float[] ONE = {1, 1, 1, 1};

    private final BoneProgram opaque;
    private final BoneProgram translucent;
    private final BoneProgram resolve;
    private final int sampler;
    private final int ubo;
    private final int fbo;
    private int accum;
    private int reveal;
    private int width, height;

    static boolean supported() {
        var caps = GL.getCapabilities();
        return caps.OpenGL33 && (caps.OpenGL40 || caps.GL_ARB_draw_buffers_blend);
    }

    BonePipeline() {
        if (!supported())
            throw new IllegalStateException("Independent blending is unavailable");
        int program = glGetInteger(GL_CURRENT_PROGRAM);
        int oldUniform = glGetInteger(GL_UNIFORM_BUFFER_BINDING);
        BoneProgram solid = null, transparent = null;
        try {
            solid = new BoneProgram(false, false);
            transparent = new BoneProgram(false, true);
            resolve = new BoneProgram(true, false);
        } catch (RuntimeException | Error failure) {
            if (solid != null) solid.close();
            if (transparent != null) transparent.close();
            throw failure;
        } finally {
            glUseProgram(program);
        }
        opaque = solid;
        translucent = transparent;
        sampler = glGenSamplers();
        glSamplerParameteri(sampler, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glSamplerParameteri(sampler, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glSamplerParameteri(sampler, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glSamplerParameteri(sampler, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        ubo = glGenBuffers();
        glBindBuffer(GL_UNIFORM_BUFFER, ubo);
        glBufferData(GL_UNIFORM_BUFFER, PALETTE_BYTES, GL_STREAM_DRAW);
        glBindBuffer(GL_UNIFORM_BUFFER, oldUniform);
        fbo = glGenFramebuffers();
    }

    void draw(StaticMesh mesh, ByteBuffer bones, DrawInputs d) {
        if (!bones.isDirect() || bones.remaining() == 0 || bones.remaining() > PALETTE_BYTES ||
            bones.remaining() % 128 != 0 || d.width() <= 0 || d.height() <= 0 || d.depthTexture() == 0)
            throw new IllegalArgumentException("Invalid GPU skinning inputs");
        try (var state = new PassState()) {
            // Validate both targets before the first write. Never replay a partially submitted mesh.
            boolean blend = mesh.translucentCount > 0 || d.argb() >>> 24 != 255;
            if (blend) {
                prepare(d);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, state.target);
            }
            glViewport(0, 0, d.width(), d.height());
            glBindBufferBase(GL_UNIFORM_BUFFER, 0, ubo);
            glBufferSubData(GL_UNIFORM_BUFFER, 0, bones);
            mesh.bind();
            texture(0, d.baseTexture());
            texture(1, d.overlayTexture());
            texture(2, d.lightTexture());
            glEnable(GL_DEPTH_TEST);
            glDepthFunc(GL_LEQUAL);
            glDepthMask(true);
            glDisable(GL_CULL_FACE);
            glDisablei(GL_BLEND, 0);
            glColorMaski(0, true, true, true, true);
            opaque.bind(d);
            glDrawArrays(GL_TRIANGLES, 0, mesh.solidCount + mesh.translucentCount);
            if (!blend) return;

            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
            glColorMaski(1, true, true, true, true);
            glClearBufferfv(GL_COLOR, 0, ZERO);
            glClearBufferfv(GL_COLOR, 1, ONE);
            glDepthMask(false);
            PassState.blend(0, GL_ONE, GL_ONE, GL_ONE, GL_ONE);
            PassState.blend(1, GL_ZERO, GL_ONE_MINUS_SRC_COLOR, GL_ZERO, GL_ONE_MINUS_SRC_ALPHA);
            translucent.bind(d);
            int first = d.argb() >>> 24 == 255 ? mesh.solidCount : 0;
            glDrawArrays(GL_TRIANGLES, first, mesh.solidCount + mesh.translucentCount - first);

            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, state.target);
            glDisable(GL_DEPTH_TEST);
            PassState.blend(0, GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            texture(0, accum);
            texture(1, reveal);
            resolve.bind();
            glDrawArrays(GL_TRIANGLES, 0, 3);
        }
    }

    private void texture(int unit, int id) {
        glActiveTexture(GL_TEXTURE0 + unit);
        glBindTexture(GL_TEXTURE_2D, id);
        glBindSampler(unit, sampler);
    }

    private void prepare(DrawInputs d) {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
        if (width != d.width() || height != d.height()) {
            glDeleteTextures(accum);
            glDeleteTextures(reveal);
            width = d.width();
            height = d.height();
            accum = attachment(GL_COLOR_ATTACHMENT0, GL_RGBA16F, GL_RGBA);
            reveal = attachment(GL_COLOR_ATTACHMENT1, GL_R16F, GL_RED);
            glDrawBuffers(new int[] {GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1});
        }
        // Texture names can be recycled by the host. Reattach even if the dimensions did not change.
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, d.depthTexture(), 0);
        if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
            throw new IllegalStateException("Incomplete transparency framebuffer");
    }

    private int attachment(int attachment, int format, int components) {
        int id = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, id);
        glTexImage2D(GL_TEXTURE_2D, 0, format, width, height, 0, components, GL_HALF_FLOAT, 0L);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 0);
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, attachment, GL_TEXTURE_2D, id, 0);
        return id;
    }

    @Override
    public void close() {
        glDeleteFramebuffers(fbo);
        glDeleteTextures(accum);
        glDeleteTextures(reveal);
        glDeleteSamplers(sampler);
        glDeleteBuffers(ubo);
        opaque.close();
        translucent.close();
        resolve.close();
    }
}
