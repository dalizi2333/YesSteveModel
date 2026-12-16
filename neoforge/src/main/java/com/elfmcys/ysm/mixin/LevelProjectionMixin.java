package com.elfmcys.ysm.mixin;

import com.elfmcys.ysm.client.render.gpu.PlayerModels;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.Projection;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(GameRenderer.class)
abstract class LevelProjectionMixin {
    // The camera snapshot precedes hurt, bob and portal transforms. Borrow the actual level projection.
    @ModifyArg(method = "renderLevel", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;"),
        index = 0)
    private Matrix4f ysm$captureProjection(Matrix4f matrix) {
        PlayerModels.captureProjection(matrix);
        return matrix;
    }

    @ModifyArg(method = "renderLevel", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lnet/minecraft/client/renderer/Projection;)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;"),
        index = 0)
    private Projection ysm$captureHandProjection(Projection projection) {
        PlayerModels.captureHandProjection(projection);
        return projection;
    }
}
