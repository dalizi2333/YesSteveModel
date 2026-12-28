package com.elfmcys.ysm.client.render.gpu;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class BonePaletteTest {
    @Test
    void preferStorageAndKeepExplicitUniformPath() {
        assertSame(BonePalette.SSBO, BonePalette.choose("ssbo", true));
        assertSame(BonePalette.SSBO, BonePalette.choose("auto", true));
        assertSame(BonePalette.UBO, BonePalette.choose("ubo", true));
        assertSame(BonePalette.UBO, BonePalette.choose("ssbo", false));
        assertThrows(IllegalArgumentException.class, () -> BonePalette.choose("typo", true));
        BonePalette.UBO.requireCapacity(128);
        assertThrows(IllegalArgumentException.class, () -> BonePalette.UBO.requireCapacity(129));
        BonePalette.SSBO.requireCapacity(573);
        BonePalette.SSBO.requireCapacity(65536);
        assertThrows(IllegalArgumentException.class, () -> BonePalette.SSBO.requireCapacity(65537));
    }

    @Test
    void largeBodyAndArmUseFullBoneIndex() {
        String geometry = reversedChain(573);
        try (var body = YsmModel.read(new StringReader(geometry), 16, 16, (x, y) -> 255);
             var arm = YsmModel.readArm(new StringReader(geometry), 16, 16, (x, y) -> 255, false)) {
            assertEquals(573, body.boneCount());
            assertEquals(572, body.vertices().getInt(32) & 65535);
            assertNotNull(arm);
            assertEquals(573, arm.boneCount());
            assertEquals(572, arm.vertices().getInt(32) & 65535);
            var palette = direct(573 * YsmModel.BONE_STRIDE);
            arm.armPose(palette);
            assertEquals(1, palette.getInt(572 * YsmModel.BONE_STRIDE + 120));
        }
    }

    @Test
    void queryDeepLeafBeforeWritingCpuPalette() {
        int count = 12000;
        try (var model = YsmModel.read(new StringReader(reversedChain(count)), 16, 16, (x, y) -> 255)) {
            var rig = model.rig(null);
            var locals = direct(count * PoseRig.STRIDE);
            model.locals(locals, 0, 0, 0, 0, false, null, null);
            locals.putFloat(16, .25f);
            var pose = new PoseSnapshot(rig);
            pose.begin(locals, false, false, 0, 0, 0, 0, true);
            var result = new Matrix4f();
            assertTrue(pose.copy(count - 1, result, false));
            assertEquals(.25f, result.m30(), 1e-5f);
            var palette = direct(count * YsmModel.BONE_STRIDE);
            pose.write(palette);
            assertEquals(.25f, result.set((count - 1) * YsmModel.BONE_STRIDE, palette).m30(), 1e-5f);
        }
    }

    private static ByteBuffer direct(int size) {
        return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
    }

    private static String reversedChain(int count) {
        var json = new StringBuilder("""
            {"minecraft:geometry":[{"description":{"texture_width":16,"texture_height":16},"bones":[
            """);
        for (int i = count - 1; i > 0; i--) {
            json.append("{\"name\":\"b").append(i).append("\",\"parent\":\"")
                .append(i == 1 ? "RightArm" : "b" + (i - 1)).append('"');
            if (i == count - 1)
                json.append(",\"cubes\":[{\"origin\":[0,0,0],\"size\":[1,1,1],\"uv\":[0,0]}]");
            json.append("},");
        }
        return json.append("{\"name\":\"RightArm\"}]}]}").toString();
    }
}
