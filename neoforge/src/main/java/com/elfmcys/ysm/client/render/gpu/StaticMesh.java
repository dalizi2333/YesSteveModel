package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.opengl.GlStateManager;
import dev.engine_room.flywheel.backend.gl.buffer.GlBuffer;
import dev.engine_room.flywheel.backend.gl.buffer.GlBufferUsage;
import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.opengl.GL33C.*;

/** One Flywheel allocation per shared baked mesh. Vertices contain a bone index, never a posed position. */
final class StaticMesh implements AutoCloseable {
    private final GlBuffer vertices;
    private final int vao;
    private GlBuffer armBones;
    final int solidCount;
    final int translucentCount;

    int sourceBuffer() { return vertices.handle(); }

    /** Authored arm transforms are immutable. Upload once if an Iris hand pass actually needs them. */
    int armBuffer(ByteBuffer data) {
        if (armBones == null) {
            int oldCopy = glGetInteger(GL_COPY_WRITE_BUFFER);
            var buffer = new GlBuffer(GlBufferUsage.STATIC_DRAW);
            try {
                buffer.upload(MemoryUtil.memAddress(data), data.remaining());
                armBones = buffer;
            } catch (RuntimeException | Error failure) {
                buffer.delete();
                throw failure;
            } finally {
                if (glGetInteger(GL_COPY_WRITE_BUFFER) != oldCopy)
                    GlStateManager._glBindBuffer(GL_COPY_WRITE_BUFFER, oldCopy);
            }
        }
        return armBones.handle();
    }

    StaticMesh(ByteBuffer data, int solidCount, int translucentCount) {
        this.solidCount = solidCount;
        this.translucentCount = translucentCount;
        if (!data.isDirect() || solidCount < 0 || translucentCount < 0 ||
            data.remaining() != (solidCount + (long)translucentCount) * 36)
            throw new IllegalArgumentException("Invalid static vertex range");
        int oldVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int oldArray = glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int oldCopy = glGetInteger(GL_COPY_WRITE_BUFFER);
        vertices = new GlBuffer(GlBufferUsage.STATIC_DRAW);
        vao = glGenVertexArrays();
        try {
            vertices.upload(MemoryUtil.memAddress(data), data.remaining());
            glBindVertexArray(vao);
            glBindBuffer(GL_ARRAY_BUFFER, vertices.handle());
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 36, 0L);
            glVertexAttribPointer(1, 2, GL_FLOAT, false, 36, 12L);
            glVertexAttribPointer(2, 3, GL_FLOAT, false, 36, 20L);
            glVertexAttribIPointer(3, 1, GL_UNSIGNED_INT, 36, 32L);
            for (int i = 0; i < 4; ++i)
                glEnableVertexAttribArray(i);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        } finally {
            glBindVertexArray(oldVao);
            glBindBuffer(GL_ARRAY_BUFFER, oldArray);
            // Flywheel's non-DSA upload path uses the copy target.
            if (glGetInteger(GL_COPY_WRITE_BUFFER) != oldCopy)
                GlStateManager._glBindBuffer(GL_COPY_WRITE_BUFFER, oldCopy);
        }
    }

    long bytes() {
        return vertices.size();
    }

    int vertexArray() {
        return vao;
    }

    void bind() {
        glBindVertexArray(vao);
    }

    @Override
    public void close() {
        if (armBones != null) armBones.delete();
        glDeleteVertexArrays(vao);
        vertices.delete();
    }
}
