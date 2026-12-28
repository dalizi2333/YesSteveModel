package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.opengl.GlTexture;
import dev.engine_room.flywheel.api.skin.ClientSkins;
import dev.engine_room.flywheel.api.skin.SkinPixels;
import dev.engine_room.flywheel.api.skin.SkinTextures;
import dev.engine_room.flywheel.api.skin.SkinUpdate;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

/** The remote may supply colors for the active local template. It cannot select a file or alter alpha coverage. */
final class AvatarSkins implements ClientSkins.Receiver {
    static final Identifier ADAPTER = Identifier.fromNamespaceAndPath("ysm", "avatar");
    static final Identifier ACTIVE = Identifier.fromNamespaceAndPath("ysm", "active");
    private final SkinTextures textures = new SkinTextures();
    private ModelPack template;
    private SkinUpdate pending;
    private SkinUpdate installed;
    private int remote;
    boolean selected;

    @Override
    public void replace(SkinUpdate update) {
        if (!ACTIVE.equals(update.target())) return;
        if (update.base() == null) {
            disconnectMaterial();
            return;
        }
        if (template == null) pending = update;
        else apply(update);
    }

    void attach(ModelPack next, boolean sameTemplate) {
        var update = pending != null ? pending : sameTemplate ? installed : null;
        boolean choose = pending != null || selected;
        disconnectMaterial();
        template = next;
        if (update != null && next != null) {
            try {
                apply(update);
                selected = choose && remote != 0;
            } catch (RuntimeException failed) {
                com.mojang.logging.LogUtils.getLogger().warn("Keeping local YSM texture", failed);
            }
        }
    }

    private void apply(SkinUpdate update) {
        var image = update.base();
        int w = template.textureWidth, h = template.textureHeight;
        if (template.coverage == null || image.width() != w || image.height() != h) return;
        int[] pixels = new int[w * h];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = (template.coverage[i] << 24) | (image.argb(i % w, i / w) & 0x00ffffff);
        }
        textures.replace(new SkinUpdate(ADAPTER, ACTIVE, update.revision(), new SkinPixels(w, h, pixels), null));
        var binding = textures.get(ACTIVE);
        remote = ((GlTexture)Minecraft.getInstance().getTextureManager().getTexture(binding.base()).getTextureView().texture()).glId();
        installed = update;
        selected = true;
    }

    int texture(boolean session) { return session && remote != 0 ? remote : template.texture; }
    long revision() { return installed == null ? 0 : installed.revision(); }

    private void disconnectMaterial() {
        pending = installed = null;
        selected = false;
        remote = 0;
        textures.disconnect();
    }

    @Override
    public void disconnect() {
        disconnectMaterial();
        template = null;
    }
}
