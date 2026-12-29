package com.elfmcys.ysm.client.render.gpu;

import dev.engine_room.flywheel.backend.pose.SkinPass;
import java.nio.ByteBuffer;
import org.lwjgl.opengl.GL;

import static org.lwjgl.opengl.GL33C.*;

/**
 * Renders one pose into the currently bound single-sample draw target, sharing its depth attachment.
 * Only the designated render thread may create, use or release this pipeline.
 */
final class BonePipeline implements AutoCloseable {
    final BonePalette mode;
    private static final float[] ZERO = {0, 0, 0, 0};
    private static final float[] ONE = {1, 1, 1, 1};

    private final BoneProgram opaque;
    private final BoneProgram translucent;
    private final BoneProgram resolve;
    private BoneProgram pbrOpaque, pbrTranslucent;
    private final int sampler;
    private final int upload;
    private int uploadBytes;
    private final int fbo;
    private int accum;
    private int reveal;
    private int width, height;

    static boolean supported() {
        var caps = GL.getCapabilities();
        return caps.OpenGL33 && (caps.OpenGL40 || caps.GL_ARB_draw_buffers_blend);
    }

    BonePipeline(BonePalette mode) {
        this.mode = mode;
        if (!supported())
            throw new IllegalStateException("Independent blending is unavailable");
        int program = glGetInteger(GL_CURRENT_PROGRAM);
        BoneProgram solid = null, transparent = null;
        try {
            solid = new BoneProgram(false, false, mode);
            transparent = new BoneProgram(false, true, mode);
            resolve = new BoneProgram(true, false, mode);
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
        upload = glGenBuffers();
        fbo = glGenFramebuffers();
    }

    /** Compile once at upload time, before the first replacement can hide a vanilla player. */
    void preparePbr() {
        if (pbrOpaque != null) return;
        int program = glGetInteger(GL_CURRENT_PROGRAM);
        BoneProgram solid = null;
        try {
            solid = new BoneProgram(false, false, mode, true);
            pbrTranslucent = new BoneProgram(false, true, mode, true);
            pbrOpaque = solid;
        } catch (RuntimeException | Error failure) {
            if (solid != null) solid.close();
            throw failure;
        } finally {
            glUseProgram(program);
        }
    }

    void draw(StaticMesh mesh, ByteBuffer bones, DrawInputs d) {
        draw(mesh, bones, d, 0);
    }

    void draw(StaticMesh mesh, ByteBuffer bones, DrawInputs d, int gpuPalette) {
        if (!bones.isDirect() || bones.remaining() == 0 || bones.remaining() > mode.maxBones * YsmModel.BONE_STRIDE ||
            bones.remaining() % YsmModel.BONE_STRIDE != 0 || d.width() <= 0 || d.height() <= 0 || d.depthTexture() == 0)
            throw new IllegalArgumentException("Invalid GPU skinning inputs");
        boolean pbr = d.pbr();
        if (pbr) preparePbr();
        try (var state = new PassState(mode, pbr)) {
            // Validate both targets before the first write. Never replay a partially submitted mesh.
            boolean blend = mesh.translucentCount > 0 || d.argb() >>> 24 != 255;
            if (blend) {
                prepare(d);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, state.target);
            }
            glViewport(0, 0, d.width(), d.height());
            if (gpuPalette != 0) {
                glBindBufferBase(mode.target, 0, gpuPalette);
            } else {
                // CPU fallback, hands and thumbnails share this upload buffer. Keep its high-water
                // mark so alternating small arms and large bodies never reallocates every frame.
                if (bones.remaining() > uploadBytes) {
                    int bytes = mode == BonePalette.UBO ? mode.maxBones * YsmModel.BONE_STRIDE : bones.remaining();
                    glBindBuffer(mode.target, upload);
                    glBufferData(mode.target, bytes, GL_STREAM_DRAW);
                    if (glGetBufferParameteri(mode.target, GL_BUFFER_SIZE) != bytes)
                        throw new IllegalStateException("Cannot allocate " + mode + " pose upload");
                    uploadBytes = bytes;
                }
                glBindBufferBase(mode.target, 0, upload);
                glBufferSubData(mode.target, 0, bones);
            }
            mesh.bind();
            texture(0, d.baseTexture());
            texture(1, d.overlayTexture());
            texture(2, d.lightTexture());
            if (pbr) {
                texture(3, d.normalTexture());
                texture(4, d.specularTexture());
            }
            glEnable(GL_DEPTH_TEST);
            glDepthFunc(GL_LEQUAL);
            glDepthMask(true);
            glDisable(GL_CULL_FACE);
            glDisablei(GL_BLEND, 0);
            glColorMaski(0, true, true, true, true);
            (pbr ? pbrOpaque : opaque).bind(d);
            glDrawArrays(GL_TRIANGLES, 0, mesh.solidCount + mesh.translucentCount);
            if (!blend) return;

            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
            glColorMaski(1, true, true, true, true);
            glClearBufferfv(GL_COLOR, 0, ZERO);
            glClearBufferfv(GL_COLOR, 1, ONE);
            glDepthMask(false);
            PassState.blend(0, GL_ONE, GL_ONE, GL_ONE, GL_ONE);
            PassState.blend(1, GL_ZERO, GL_ONE_MINUS_SRC_COLOR, GL_ZERO, GL_ONE_MINUS_SRC_ALPHA);
            (pbr ? pbrTranslucent : translucent).bind(d);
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

    /**
     * Opt-in render-thread submission of one shared material. Only use a single OIT layer for
     * non-overlapping actors or when requested by the caller. Keep CPU, UBO and preview fallbacks.
     */
    void drawGroup(StaticMesh mesh, DrawInputs[] actors, int[] palettes) {
        if (mode != BonePalette.SSBO || actors.length == 0 || actors.length != palettes.length)
            throw new IllegalArgumentException("Expected GPU palettes for one group");
        var d = actors[0];
        boolean solid = d.argb() >>> 24 == 255;
        for (var actor : actors) {
            if (actor.depthTexture() == 0 || actor.depthTexture() != d.depthTexture() ||
                actor.width() != d.width() || actor.height() != d.height() ||
                actor.baseTexture() != d.baseTexture() || actor.overlayTexture() != d.overlayTexture() ||
                actor.lightTexture() != d.lightTexture() || actor.normalTexture() != d.normalTexture() ||
                actor.specularTexture() != d.specularTexture() || (actor.argb() >>> 24 == 255) != solid)
                throw new IllegalArgumentException("Mismatched group attachment or material");
        }
        boolean pbr = d.pbr();
        if (pbr) preparePbr();
        try (var state = new PassState(mode, pbr)) {
            boolean blend = mesh.translucentCount > 0 || !solid;
            if (blend) prepare(d);
            var target = new SkinPass.Target(state.target, d.width(), d.height(), blend ? fbo : 0, accum, reveal);
            var material = new SkinPass.Material(sampler, d.baseTexture(), d.overlayTexture(), d.lightTexture(),
                d.normalTexture(), d.specularTexture());
            SkinPass.draw(target, material, mesh.vertexArray(), mesh.solidCount + mesh.translucentCount,
                solid ? mesh.solidCount : 0, palettes, new SkinPass.Programs() {
                    public void bind(int slot, boolean oit) {
                        var program = oit ? (pbr ? pbrTranslucent : translucent) : (pbr ? pbrOpaque : opaque);
                        program.bind(actors[slot]);
                    }

                    public void resolve() {
                        resolve.bind();
                    }
                });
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
        glDeleteBuffers(upload);
        opaque.close();
        translucent.close();
        resolve.close();
        if (pbrOpaque != null) pbrOpaque.close();
        if (pbrTranslucent != null) pbrTranslucent.close();
    }
}
