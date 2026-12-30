package com.elfmcys.ysm.client.render.gpu;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.logging.LogUtils;
import dev.engine_room.flywheel.backend.actor.SkinnedEntityPass;
import dev.engine_room.flywheel.lib.util.ShadersModHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.client.renderer.texture.OverlayTexture;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

/** Defer the GPU draw until the host runs the corresponding opaque, translucent or shadow stage. */
final class PackBodies implements AutoCloseable {
    private final PoseStack identity = new PoseStack();
    private SkinnedEntityPass gpu;
    private boolean disabled;
    long world, shadows, transparent, solved, fallback, hands;

    boolean submit(PlayerModels owner, PlayerModels.Body body, ModelPack pack, Identifier material,
                   SubmitNodeCollector collector, boolean shadow) {
        if (disabled || collector == null || !SkinnedEntityPass.inWorld()) return false;
        try {
            if (gpu == null) gpu = new SkinnedEntityPass();
            var cutout = RenderTypes.entityCutout(material, false);
            var blend = RenderTypes.entityTranslucent(material, false);
            int solid = body.tint >>> 24 == 255 ? pack.mesh.solidCount : 0;
            int alpha = pack.mesh.solidCount + pack.mesh.translucentCount - solid;
            if (solid != 0 && !gpu.fits(solid) || alpha != 0 && !gpu.fits(alpha)) return false;
            if (solid != 0 && !SkinnedEntityPass.accepts(cutout.pipeline().getVertexFormat())
                || alpha != 0 && !SkinnedEntityPass.accepts(blend.pipeline().getVertexFormat())) {
                disable("unrecognized Iris entity layout " + cutout.pipeline().getVertexFormat());
                return false;
            }
            long ids = SkinnedEntityPass.entityIds();
            if (solid != 0) queue(owner, body, pack, material, collector, shadow, cutout, ids, 0, solid, false);
            if (alpha != 0) queue(owner, body, pack, material, collector, shadow, blend, ids, solid, alpha, true);
            return true;
        } catch (RuntimeException | LinkageError failure) {
            disable(failure.toString());
            return false;
        }
    }

    private void queue(PlayerModels owner, PlayerModels.Body body, ModelPack pack, Identifier material,
                       SubmitNodeCollector collector, boolean shadow, RenderType type, long ids,
                       int first, int count, boolean alpha) {
        long pass = body.pass;
        collector.submitCustomGeometry(identity, type, (matrix, ignored) -> {
            if (disabled || pass != body.pass || !owner.current(body, pack)
                || shadow != ShadersModHelper.isRenderingShadowPass()) return;
            try {
                if (owner.solve(body, pack, false)) ++solved;
                var texture = Minecraft.getInstance().getTextureManager().getTexture(material);
                gpu.draw(type.pipeline(), texture, ids, pack.mesh.sourceBuffer(), first, count, pack.driver.palette(),
                    pack.palette, body.pose, body.normal, body.tint, body.light, body.overlay);
                if (alpha) ++transparent;
                if (shadow) ++shadows;
                else {
                    ++world;
                    owner.drew(body);
                }
            } catch (RuntimeException | LinkageError failure) {
                disable(failure.toString());
            }
        });
    }

    boolean arm(PlayerModels owner, ModelPack model, ModelPack.Arm part, Identifier material, SubmitNodeCollector collector,
                Matrix4f pose, int light) {
        if (disabled || collector == null || !SkinnedEntityPass.inHand()) return false;
        try {
            if (gpu == null) gpu = new SkinnedEntityPass();
            var mesh = part.mesh();
            var cutout = RenderTypes.entityCutout(material, false);
            var blend = RenderTypes.entityTranslucent(material, false);
            if (mesh.solidCount != 0 && (!gpu.fits(mesh.solidCount) || !SkinnedEntityPass.accepts(cutout.pipeline().getVertexFormat()))
                || mesh.translucentCount != 0 && (!gpu.fits(mesh.translucentCount) || !SkinnedEntityPass.accepts(blend.pipeline().getVertexFormat())))
                return false;
            long ids = SkinnedEntityPass.entityIds();
            if (mesh.solidCount != 0) queueArm(owner, model, part, material, collector, cutout, ids, pose, light, 0, mesh.solidCount);
            if (mesh.translucentCount != 0) queueArm(owner, model, part, material, collector, blend, ids, pose, light, mesh.solidCount, mesh.translucentCount);
            return true;
        } catch (RuntimeException | LinkageError failure) {
            disable(failure.toString());
            return false;
        }
    }

    private void queueArm(PlayerModels owner, ModelPack model, ModelPack.Arm part, Identifier material,
                          SubmitNodeCollector collector, RenderType type, long ids, Matrix4f pose, int light,
                          int first, int count) {
        var normal = pose.normal(new Matrix3f());
        collector.submitCustomGeometry(identity, type, (matrix, ignored) -> {
            if (disabled || !owner.currentArm(model, material) || !SkinnedEntityPass.inHand()) return;
            try {
                var texture = Minecraft.getInstance().getTextureManager().getTexture(material);
                var mesh = part.mesh();
                gpu.draw(type.pipeline(), texture, ids, mesh.sourceBuffer(), first, count,
                    mesh.armBuffer(part.palette()), part.palette(), pose, normal, -1, light, OverlayTexture.NO_OVERLAY);
                hands++;
            } catch (RuntimeException | LinkageError failure) {
                disable(failure.toString());
            }
        });
    }

    private void disable(String reason) {
        disabled = true;
        LogUtils.getLogger().warn("YSM shader pack entity pass unavailable until reload; using composite fallback ({})", reason);
    }

    @Override
    public void close() {
        if (gpu != null) gpu.close();
        gpu = null;
        disabled = false;
    }
}
