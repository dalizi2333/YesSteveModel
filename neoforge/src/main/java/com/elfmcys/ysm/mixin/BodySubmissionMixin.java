package com.elfmcys.ysm.mixin;

import com.elfmcys.ysm.client.render.gpu.PlayerModels;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LivingEntityRenderer.class)
abstract class BodySubmissionMixin {
    private static final String YSM_SUBMIT = "submit(Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;"
        + "Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;"
        + "Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V";

    @WrapOperation(method = YSM_SUBMIT, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/model/EntityModel;setupAnim(Ljava/lang/Object;)V"))
    private void ysm$capturePose(EntityModel<?> model, Object state, Operation<Void> original) {
        original.call(model, state);
        if (state instanceof AvatarRenderState avatar && model instanceof HumanoidModel<?> humanoid)
            PlayerModels.capturePose(avatar, humanoid);
    }

    // Suppress only the body. Let the host submit held items, equipment, labels and other layers as usual.
    @WrapWithCondition(method = YSM_SUBMIT,
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/SubmitNodeCollector;submitModel("
            + "Lnet/minecraft/client/model/Model;Ljava/lang/Object;Lcom/mojang/blaze3d/vertex/PoseStack;"
            + "Lnet/minecraft/client/renderer/rendertype/RenderType;IIILnet/minecraft/client/renderer/texture/"
            + "TextureAtlasSprite;ILnet/minecraft/client/renderer/feature/ModelFeatureRenderer$CrumblingOverlay;)V"))
    private boolean ysm$submitBody(SubmitNodeCollector collector, Model<?> model, Object state, PoseStack pose,
        RenderType type, int light, int overlay, int color, TextureAtlasSprite sprite, int outline,
        ModelFeatureRenderer.CrumblingOverlay crumbling) {
        return !(state instanceof AvatarRenderState avatar)
            || !PlayerModels.prepareBody(avatar, pose.last().pose(), light, overlay, color, collector);
    }
}
