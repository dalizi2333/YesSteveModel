package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonObject;
import dev.engine_room.flywheel.api.skin.SkinAsset;
import java.io.StringReader;
import java.util.function.IntBinaryOperator;

/** Worker-owned geometry. Closing it after upload releases the vertices but keeps the pose rig usable. */
record BakedAvatar(YsmModel body, YsmModel left, YsmModel right, float width, float height, PoseRig rig)
    implements AutoCloseable {
    static BakedAvatar session(SkinAsset asset, boolean arms) {
        var avatar = asset.avatar();
        if (avatar == null) throw new IllegalArgumentException("Expected an avatar asset");
        var pixels = asset.palette();
        var effects = SessionFeatures.effects(asset);
        var baked = bake(avatar.bodyJson(), arms ? avatar.armJson() : null, avatar.widthScale(), avatar.heightScale(),
            SessionFeatures.physics(effects), false,
            pixels.width(), pixels.height(), (x, y) -> pixels.argb(x, y) >>> 24);
        try {
            if (effects != null) baked.body.motions = SessionFeatures.bind(baked.body, effects);
            return baked;
        } catch (RuntimeException | Error failure) {
            baked.close();
            throw failure;
        }
    }

    /** Body-only vertex and RGBA8 storage. Each pose solver owns its own buffers. */
    long staticBytes(int pixelWidth, int pixelHeight) {
        long vertices = (long)body.solidCount() + body.translucentCount();
        return vertices * YsmModel.VERTEX_STRIDE + 4L * pixelWidth * pixelHeight;
    }

    long poseBytes(BonePalette mode) {
        long bones = body.boneCount();
        long palette = mode == BonePalette.UBO ? mode.maxBones : bones;
        long schedule = bones > BonePalette.UBO.maxBones ? bones * Integer.BYTES : 0;
        return bones * 3L * PoseRig.STRIDE + schedule + palette * YsmModel.BONE_STRIDE;
    }

    static BakedAvatar bake(String main, String arms, float width, float height, JsonObject physics,
                            boolean fromManifest, int w, int h, IntBinaryOperator alpha) {
        YsmModel body = null, left = null, right = null;
        try {
            body = YsmModel.readBody(new StringReader(main), w, h, alpha, fromManifest ? physics : null);
            if (arms != null) {
                left = YsmModel.readArm(new StringReader(arms), w, h, alpha, true);
                right = YsmModel.readArm(new StringReader(arms), w, h, alpha, false);
            }
            return new BakedAvatar(body, left, right, width, height, body.rig(physics, fromManifest));
        } catch (RuntimeException | Error failure) {
            if (right != null) right.close();
            if (left != null) left.close();
            if (body != null) body.close();
            throw failure;
        }
    }

    @Override
    public void close() {
        if (right != null) right.close();
        if (left != null) left.close();
        body.discardVertices();
    }
}
