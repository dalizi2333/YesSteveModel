package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.opengl.GlTexture;
import dev.engine_room.flywheel.api.skin.ClientSkins;
import dev.engine_room.flywheel.api.skin.SkinAsset;
import dev.engine_room.flywheel.api.skin.SkinPixels;
import dev.engine_room.flywheel.api.skin.SkinTextures;
import dev.engine_room.flywheel.api.skin.SkinUpdate;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

/** Owns one connection's avatar bindings. The local template is only borrowed. */
final class AvatarSkins implements ClientSkins.RemoteAvatarReceiver {
    static final Identifier ADAPTER = Identifier.fromNamespaceAndPath("ysm", "avatar");
    static final Identifier ACTIVE = Identifier.fromNamespaceAndPath("ysm", "active");
    final RemoteAvatars others = new RemoteAvatars();
    private final SkinTextures textures = new SkinTextures();
    private final SkinQueue<ModelPack.Prepared> bakes =
        new SkinQueue<>(Thread::startVirtualThread, ModelPack.Prepared::close);
    private ModelPack template;
    private ModelPack avatar;
    private SkinAsset requested;
    private SkinUpdate pending;
    private SkinUpdate installed;
    private int remote;
    boolean selected;

    @Override
    public boolean supportsEffects() { return true; }

    @Override
    public void replace(SkinUpdate update) {
        if (!ACTIVE.equals(update.target())) {
            others.clear(update);
            return;
        }
        clearSession();
        if (update.base() == null) return;
        if (template == null) pending = update;
        else apply(update);
    }

    @Override
    public void swapModel(SkinUpdate update, SkinAsset asset, long previousRevision, long deadline) {
        others.swap(update, asset, previousRevision, deadline);
    }

    @Override
    public void replaceModel(SkinUpdate update, SkinAsset asset) {
        if (!ACTIVE.equals(update.target())) {
            others.replace(update, asset);
            return;
        }
        if (!asset.isAvatar()) throw new IllegalArgumentException("Expected an active avatar");
        // A superseded grant cannot stay visible while the next model is baking.
        clearSession();
        requested = asset;
        pending = update;
        bakes.replace(() -> ModelPack.prepare(asset, true));
    }

    /** Frame start, after Flywheel has withdrawn revocations. No GL work on the worker. */
    void upload(PlayerModels owner) {
        if (requested == null) return;
        var asset = requested;
        var update = pending;
        try {
            if (!bakes.ready()) return;
            try (var data = bakes.take()) {
                avatar = owner.upload(data);
            }
            selected = true;
            installed = update;
            requested = null;
            pending = null;
        } catch (RuntimeException failure) {
            // Decoder failures may contain protected data. Report the revision only, over this connection.
            clearSession();
            ClientSkins.rejectModel(update, asset);
        }
    }

    void attach(ModelPack next, boolean sameTemplate) {
        template = next;
        // A local reload only replaces the fallback; it must not detach an independent model.
        if (requested != null || avatar != null) return;
        var update = pending != null ? pending : sameTemplate ? installed : null;
        boolean choose = pending != null || selected;
        disconnectMaterial();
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

    boolean hasModel() { return avatar != null; }
    ModelPack visible() { return selected && avatar != null ? avatar : template; }
    ModelPack session() { return avatar != null ? avatar : installed != null ? template : null; }

    net.minecraft.resources.Identifier textureName() {
        if (selected && avatar == null && remote != 0) return textures.get(ACTIVE).base();
        return visible().material.name;
    }

    int texture(boolean session) {
        if (session && avatar != null) return avatar.texture;
        return session && remote != 0 ? remote : template.texture;
    }

    long revision() { return installed == null ? 0 : installed.revision(); }

    private void clearSession() {
        bakes.clear();
        requested = null;
        var previous = avatar;
        avatar = null;
        disconnectMaterial();
        if (previous != null) previous.close();
    }

    private void disconnectMaterial() {
        pending = installed = null;
        selected = false;
        remote = 0;
        textures.disconnect();
    }

    @Override
    public void disconnect() {
        others.disconnect();
        clearSession();
        template = null;
    }
}
