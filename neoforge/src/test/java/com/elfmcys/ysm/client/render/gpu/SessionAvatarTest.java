package com.elfmcys.ysm.client.render.gpu;

import dev.engine_room.flywheel.api.skin.SkinAsset;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import dev.engine_room.flywheel.api.asset.RenderAssets;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Synthetic FWY1 and FWY2. No model folders, local templates, GL context or third-party assets. */
final class SessionAvatarTest {
    private static final int COLOR = 0xff1852b3;

    private static SkinAsset avatar(int color) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeBytes("FWY1");
            out.writeShort(64);
            out.writeShort(32);
            for (int i = 0; i < 64 * 32; i++) out.writeInt(color);
            out.writeFloat(0.875f);
            out.writeFloat(1.25f);
            out.writeShort(1);
            bone(out, "Head");
            out.writeShort(2);
            bone(out, "LeftArm");
            bone(out, "RightArm");
        }
        return SkinAsset.decode(bytes.toByteArray());
    }

    private static SkinAsset animated(int trigger) throws IOException {
        byte[] base = avatar(COLOR).encoded();
        base[3] = '2';
        var bytes = new ByteArrayOutputStream();
        bytes.write(base);
        try (var out = new DataOutputStream(bytes)) {
            out.writeByte(6);
            out.writeByte(1);
            out.writeByte(4);
            out.writeBytes("Head");
            for (float v : new float[]{0, -4, 0, 16, 40, 15, 2}) out.writeFloat(v);
            out.writeByte(1);
            out.writeByte(4);
            out.writeBytes("Head");
            out.writeByte(trigger);
            out.writeShort(40);
            for (float v : new float[]{0, 0, 12, -10}) out.writeFloat(v);
        }
        return SkinAsset.decode(bytes.toByteArray());
    }

    @Test
    void bindsSpringsAndSamplesEachTriggerOnTopOfFreshHostAngles() throws IOException {
        var locals = ByteBuffer.allocateDirect(PoseRig.STRIDE).order(ByteOrder.nativeOrder());
        for (int trigger = 0; trigger <= 4; trigger++) {
            try (var data = BakedAvatar.session(animated(trigger), false)) {
                assertEquals(1, data.rig().springs());
                assertEquals(-.25f, data.rig().skeleton().getFloat(20));
                for (int state = 1; state <= 4; state++) {
                    float speed = state == 2 ? 1 : 0;
                    for (double tick : new double[]{10, 50, 30, 10}) {
                        data.body().locals(locals, .4f, 0, 0, speed, state == 3, null, null);
                        data.body().applyMotions(locals, tick, speed, state == 3, state == 4);
                        int sign = trigger == 0 || state == trigger ? (tick == 30 ? -1 : 1) : 0;
                        assertEquals(-.4 + sign * Math.toRadians(12), locals.getFloat(4), 1e-6);
                        assertEquals(-sign * Math.toRadians(10), locals.getFloat(8), 1e-6);
                    }
                }
            }
        }
    }

    private static void bone(DataOutputStream out, String name) throws IOException {
        out.writeByte(name.length());
        out.writeBytes(name);
        out.writeShort(0);
        for (int i = 0; i < 3; i++) out.writeFloat(0);
        out.writeShort(1);
        for (int i = 0; i < 3; i++) out.writeFloat(0);
        for (int i = 0; i < 3; i++) out.writeFloat(1);
        out.writeByte(1); // north face
        out.writeShort(0);
        out.writeShort(0);
        out.writeShort(1);
        out.writeShort(1);
    }

    @Test
    void decodesBodyArmsAndPaletteWithoutATemplate() throws IOException {
        var model = avatar(COLOR);
        try (var data = BakedAvatar.session(model, true)) {
            assertEquals(COLOR, model.palette().argb(0, 0));
            assertEquals(0.875f, data.width());
            assertEquals(1.25f, data.height());
            assertEquals(0, data.rig().springs());
            for (var part : new YsmModel[]{data.body(), data.left(), data.right()}) {
                assertEquals(1, part.boneCount());
                assertEquals(6, part.solidCount());
                assertEquals(0, part.translucentCount());
            }
        }
    }

    @Test
    void remoteBodyOmitsFirstPersonArmsAndBudgetsMeshTextureAndPose() throws IOException {
        try (var data = BakedAvatar.session(avatar(COLOR), false)) {
            assertNull(data.left());
            assertNull(data.right());
            assertEquals(6, data.body().solidCount());
            assertEquals(6 * 36 + 64 * 32 * 4, data.staticBytes(64, 32));
            assertEquals(3 * 48 + 128, data.poseBytes(BonePalette.SSBO));
            assertEquals(3 * 48 + 128 * 128, data.poseBytes(BonePalette.UBO));
        }
    }

    @Test
    void oneUploadSurvivesUntilTheLastIndependentRemotePoseIsReleased() throws IOException {
        var released = new ArrayList<YsmModel>();
        try (var data = BakedAvatar.session(avatar(COLOR), false)) {
            var pool = new RenderAssets<String, YsmModel>(64L << 20, released::add);
            long gpuBytes = data.staticBytes(64, 32), poseBytes = data.poseBytes(BonePalette.SSBO);
            var one = pool.acquire("a", gpuBytes, data::body, poseBytes,
                gpu -> ByteBuffer.allocateDirect(PoseRig.STRIDE).order(ByteOrder.nativeOrder()), ignored -> {});
            var two = pool.share("a", poseBytes,
                gpu -> ByteBuffer.allocateDirect(PoseRig.STRIDE).order(ByteOrder.nativeOrder()), ignored -> {});
            var shared = one.asset();
            assertEquals(2, shared.references());
            var first = one.state();
            var second = two.state();
            one.gpu().locals(first, 0.5f, 0, 0, 0, false, null, null);
            two.gpu().locals(second, -0.25f, 0, 0, 0, false, null, null);
            assertEquals(-0.5f, first.getFloat(4));
            assertEquals(0.25f, second.getFloat(4));
            one.close();
            assertEquals(1, shared.references());
            assertTrue(released.isEmpty());
            assertEquals(gpuBytes + poseBytes, pool.bytes());
            assertThrows(IllegalStateException.class, () -> pool.share("a", poseBytes, gpu -> {
                throw new IllegalStateException("failed pose");
            }, ignored -> {}));
            assertTrue(released.isEmpty());
            two.close();
            assertEquals(0, pool.bytes());
            assertEquals(0, shared.references());
            assertEquals(java.util.List.of(data.body()), released);
            assertThrows(IllegalStateException.class, shared::gpu);
            assertThrows(IllegalStateException.class, one::state);
        }
    }

    @Test
    void sharedDeliveryKeepsIndependentPlayerPosesAndVertexLifetimes() throws IOException {
        var asset = avatar(COLOR);
        var first = new PlayerModels.Body();
        var second = new PlayerModels.Body();
        first.leftArm.set(1, 2, 3);
        first.headYaw = 0.5f;
        second.headYaw = -0.25f;
        var a = ByteBuffer.allocateDirect(PoseRig.STRIDE).order(ByteOrder.nativeOrder());
        var b = ByteBuffer.allocateDirect(PoseRig.STRIDE).order(ByteOrder.nativeOrder());
        try (var local = BakedAvatar.session(asset, true)) {
            try (var other = BakedAvatar.session(asset, false)) {
                other.body().locals(a, first.headYaw, 0, 0, 0, false, first.leftArm, first.rightArm);
                local.body().locals(b, second.headYaw, 0, 0, 0, false, second.leftArm, second.rightArm);
                assertEquals(0, second.leftArm.lengthSquared());
                assertEquals(-0.5f, a.getFloat(4));
                assertEquals(0.25f, b.getFloat(4));
            }
            assertEquals(6 * 36, local.body().vertices().remaining());
            assertEquals(6 * 36, local.left().vertices().remaining());
        }
    }

    @Test
    void revokeDuringBakeAndDisconnectBeforeAdoptionDisposeAllCpuBuffers() throws IOException {
        var workers = new ArrayDeque<Runnable>();
        var discarded = new ArrayList<BakedAvatar>();
        var queue = new SkinQueue<BakedAvatar>(workers::add, prepared -> {
            prepared.close();
            discarded.add(prepared);
        });
        var first = avatar(COLOR);
        var second = avatar(0xff7ab3dc);
        queue.replace(() -> BakedAvatar.session(first, true));
        assertFalse(queue.ready());
        queue.clear();
        queue.replace(() -> BakedAvatar.session(second, false));
        assertFalse(queue.ready());
        workers.remove().run();
        assertFalse(queue.ready());
        workers.remove().run();
        assertTrue(queue.ready());
        queue.clear();
        assertFalse(queue.ready());
        assertEquals(2, discarded.size());
        for (var data : discarded) {
            for (var model : new YsmModel[]{data.body(), data.left(), data.right()})
                if (model != null) assertThrows(IllegalStateException.class, () -> model.vertices().get(0));
        }
    }
}
