package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import dev.engine_room.flywheel.api.internal.SessionMaterialLink;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.Identifier;

import java.util.ArrayDeque;

/**
 * The body, preview, hands and pack sample the same allocation. Never expose the artist's path
 * or a digest in the texture ID. No retained NativeImage or dumpable texture on this path.
 */
final class AvatarMaterial implements AutoCloseable {
    private static final ArrayDeque<Integer> FREE = new ArrayDeque<>();
    private static int allocated;
    private final int slot;
    final Identifier name;
    private MapTexture base, normal, specular;
    private Runnable detach;
    private boolean registered, closed;

    AvatarMaterial(NativeImage albedo, NativeImage normals, NativeImage spec) {
        slot = FREE.isEmpty() ? allocated++ : FREE.removeFirst();
        name = Identifier.fromNamespaceAndPath("ysm_aic", "actor/" + slot);
        try {
            base = new MapTexture(albedo);
            if (normals != null) normal = new MapTexture(normals);
            if (spec != null) specular = new MapTexture(spec);
            Minecraft.getInstance().getTextureManager().register(name, base);
            registered = true;
            if (normal != null && specular != null)
                detach = SessionMaterialLink.INSTANCE.attach(base, normal, specular);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    int base() { return base.id(); }
    int normal() { return normal == null ? 0 : normal.id(); }
    int specular() { return specular == null ? 0 : specular.id(); }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            if (detach != null) detach.run();
        } finally {
            if (registered) Minecraft.getInstance().getTextureManager().release(name);
            else if (base != null) base.close();
            if (normal != null) normal.close();
            if (specular != null) specular.close();
            FREE.addLast(slot);
        }
    }

    private static final class MapTexture extends AbstractTexture {
        MapTexture(NativeImage pixels) {
            var device = RenderSystem.getDevice();
            try {
                texture = device.createTexture("YSM actor", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                    TextureFormat.RGBA8, pixels.getWidth(), pixels.getHeight(), 1, 1);
                sampler = RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST);
                textureView = device.createTextureView(texture);
                device.createCommandEncoder().writeToTexture(texture, pixels);
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        int id() { return ((GlTexture)getTexture()).glId(); }
    }
}
