package com.elfmcys.ysm.client.render.gpu;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

/** Render-thread borrows for one synchronous submission. Never retained by the pipeline. */
record DrawInputs(Matrix4f modelView, Matrix4f projection, Matrix4f pose, Matrix3f normal,
    Vector3f light0, Vector3f light1, int argb, int packedLight, int packedOverlay, Vector4f fogColor,
    float fogStart, float fogEnd, int fogShape, int baseTexture, int overlayTexture, int lightTexture,
    int depthTexture, int width, int height, int normalTexture, int specularTexture) {
    DrawInputs(Matrix4f modelView, Matrix4f projection, Matrix4f pose, Matrix3f normal,
        Vector3f light0, Vector3f light1, int argb, int packedLight, int packedOverlay, Vector4f fogColor,
        float fogStart, float fogEnd, int fogShape, int baseTexture, int overlayTexture, int lightTexture,
        int depthTexture, int width, int height) {
        this(modelView, projection, pose, normal, light0, light1, argb, packedLight, packedOverlay, fogColor,
            fogStart, fogEnd, fogShape, baseTexture, overlayTexture, lightTexture, depthTexture, width, height, 0, 0);
    }

    boolean pbr() {
        return normalTexture != 0 && specularTexture != 0;
    }
}
