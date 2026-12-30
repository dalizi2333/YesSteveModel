package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonParser;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class PoseSnapshotTest {
    private static final float EPSILON = 1e-5f;
    private static final int HEAD = BoneAttributes.SIZE;
    private static final int TIP = 2 * BoneAttributes.SIZE;

    private static YsmModel model() {
        var geometry = """
            {"minecraft:geometry":[{"bones":[
              {"name":"ysmGlowTip","parent":"Head","pivot":[4,24,8]},
              {"name":"Root","pivot":[0,0,0]},
              {"name":"Head","parent":"Root","pivot":[4,16,0],
               "cubes":[{"origin":[3,16,0],"size":[2,2,2],"uv":[0,0]}]}
            ]}]}
            """;
        return YsmModel.read(new StringReader(geometry), 16, 16, (x, y) -> 255);
    }

    private static ByteBuffer buffer(int stride) {
        return ByteBuffer.allocateDirect(3 * stride).order(ByteOrder.nativeOrder());
    }

    private static BoneAttributes defaults(YsmModel model) {
        var host = buffer(PoseRig.STRIDE);
        model.locals(host, 0, 0, 0, 0, false, null, null);
        var attributes = new BoneAttributes(model);
        attributes.fromHost(host);
        return attributes;
    }

    private static void begin(PoseSnapshot snapshot, BoneAttributes attributes) {
        var input = buffer(BoneAttributes.STRIDE);
        attributes.pack(input);
        snapshot.begin(input, true, false, 0, 0, 0, 0, false);
    }

    @Test
    void rejectNonInvertibleSubtreeBeforeWritingTheNormalPalette() {
        try (var model = model()) {
            var attributes = defaults(model);
            var snapshot = new PoseSnapshot(model.rig(null));
            var palette = buffer(YsmModel.BONE_STRIDE);
            for (float scale : new float[]{0f, 1e-18f, Float.NaN, Float.POSITIVE_INFINITY}) {
                for (int k = 6; k < 9; k++) attributes.values()[HEAD + k] = scale;
                begin(snapshot, attributes);
                snapshot.write(palette);
                assertFalse(snapshot.copy(2, new Matrix4f(), false));
                assertFalse(snapshot.locator(1, 0, new Matrix4f()));
                for (int i = 1; i <= 2; i++) {
                    int base = i * YsmModel.BONE_STRIDE;
                    assertEquals(0, palette.getInt(base + 120));
                    assertTrue(Float.isFinite(palette.getFloat(base + 64)));
                }
            }
        }
    }

    @Test
    void bindsUpstreamRecordsByNameAndConvertsCoordinatesAndMaterial() {
        try (var model = model()) {
            var attributes = defaults(model);
            var order = attributes.bind(new String[] {"ysmGlowTip", "Root", "Head"});
            assertTrue(order.matches(attributes));
            var replacement = defaults(model);
            assertFalse(order.matches(replacement));
            assertThrows(IllegalArgumentException.class, () -> replacement.copyFrom(attributes.values(), order));
            assertEquals(1, attributes.values()[HEAD + 11]);
            assertEquals(-1, attributes.index("absent"));
            assertThrows(IllegalArgumentException.class, () -> attributes.bind(new String[] {"Root"}));
            assertThrows(IllegalArgumentException.class, () -> attributes.bind(new String[] {"Root", "Head", "Head"}));
            assertThrows(IllegalArgumentException.class, () -> attributes.bind(new String[] {"Root", "Head", "Other"}));
            assertThrows(IllegalArgumentException.class, () -> attributes.copyFrom(new float[14], order));
            var records = new float[] {
                0, 0, 0, 0, 0, 0, 1, 1, 1, 0, 0, 7, 0xffffff, 0x0fff,
                0, 0, 0, 0, 0, 0, 2, 1, -1, 0, 0, 0, 0xffffff, 0xffff,
                0.1f, 0.2f, -0.3f, 8, 4, -2, 1, 2, 0.5f, 0, 0, 7, 0x654321, 0x0780
            };
            attributes.copyFrom(records, order);
            records[TIP + 3] = 0; // The owner can recycle the source immediately.
            var snapshot = new PoseSnapshot(model.rig(null));
            begin(snapshot, attributes);
            var result = new Matrix4f();
            var expected = new Matrix4f().scale(2, 1, -1).translate(-0.75f, 1.25f, -0.125f)
                .rotateZYX(-0.3f, 0.2f, 0.1f).scale(1, 2, 0.5f).translate(0.25f, -1, 0);
            assertTrue(snapshot.copy(1, result, false));
            assertTrue(expected.equals(result, EPSILON));
            assertTrue(snapshot.locator(7, 0, result));
            assertTrue(new Matrix4f(expected).translate(-0.25f, 1, 0).equals(result, EPSILON));
            assertTrue(snapshot.locator(7, 1, result));
            assertTrue(new Matrix4f(expected).translate(-0.25f, 1.5f, 0.5f).equals(result, EPSILON));
            assertFalse(snapshot.locator(7, 2, result));
            assertFalse(snapshot.locator(0, 0, result));

            var palette = buffer(YsmModel.BONE_STRIDE);
            snapshot.write(palette);
            int p = YsmModel.BONE_STRIDE;
            var normal = new Matrix3f(expected).invert().transpose();
            for (int col = 0; col < 3; col++)
                for (int row = 0; row < 3; row++)
                    assertEquals(normal.get(col, row), palette.getFloat(p + 64 + col * 16 + row * 4), EPSILON);
            assertEquals(0x80654321, palette.getInt(p + 112));
            assertEquals(0x00700070, palette.getInt(p + 116));
            assertEquals(7, palette.getInt(p + 124));
        }
    }

    @Test
    void rigidAttachmentUsesTheSubmittedLocalsWithoutAdvancingTheSnapshot() {
        try (var model = model()) {
            var snapshot = new PoseSnapshot(model.rig(null));
            var host = buffer(PoseRig.STRIDE);
            model.locals(host, 0.36f, 0.25f, 0, 0, true, null, null);
            var root = new Matrix4f().translation(0, 1.501f, 0).scale(-0.75f, -0.9f, 0.75f);
            var grip = new Matrix4f(root);
            assertFalse(snapshot.appendHostAnchor(host, -1, grip));
            assertTrue(snapshot.appendHostAnchor(host, 2, grip));
            assertFalse(snapshot.copy(2, new Matrix4f(), true));
            snapshot.begin(host, false, false, 0, 0, 0, 0, false);
            var pivot = new Matrix4f();
            assertTrue(snapshot.copy(2, pivot, true));
            assertTrue(grip.equals(root.mul(pivot), EPSILON));
            host.putInt(PoseRig.STRIDE + 40, 0);
            assertFalse(snapshot.appendHostAnchor(host, 2, grip));
        }
    }

    @Test
    void hostPoseMatchesCompactAndExtendedSnapshotsIncludingGlow() {
        try (var model = model()) {
            var host = buffer(PoseRig.STRIDE);
            var extended = buffer(BoneAttributes.STRIDE);
            var expected = buffer(YsmModel.BONE_STRIDE);
            var result = buffer(YsmModel.BONE_STRIDE);
            var attrs = defaults(model);
            var snapshot = new PoseSnapshot(model.rig(null));
            for (boolean crouching : new boolean[] {true, false}) {
                model.locals(host, 0.4f, -0.2f, 0, 0, crouching, null, null);
                model.pose(expected, 0.4f, -0.2f, 0, 0, crouching);
                attrs.values()[HEAD + 9] = 1;
                attrs.fromHost(host);
                attrs.pack(extended);
                for (var input : new ByteBuffer[] {host, extended}) {
                    snapshot.begin(input, input == extended, false, 0, 0, 0, 0, false);
                    snapshot.write(result);
                    for (int p = 0; p < result.capacity(); p += YsmModel.BONE_STRIDE) {
                        for (int k = 0; k < 112; k += 4)
                            if (k < 64 || k % 16 != 12)
                                assertEquals(expected.getFloat(p + k), result.getFloat(p + k), EPSILON);
                        for (int k = 112; k < 128; k += 4)
                            assertEquals(expected.getInt(p + k), result.getInt(p + k));
                    }
                }
            }
        }
    }

    @Test
    void separatesHidingSelfFromHidingDescendantsAndInvalidatesCachedPoses() {
        try (var model = model()) {
            var attrs = defaults(model);
            var a = attrs.values();
            var snapshot = new PoseSnapshot(model.rig(null));
            var result = new Matrix4f();
            assertFalse(snapshot.copy(2, result, false));
            a[HEAD + 11] = a[TIP + 11] = 9;
            a[HEAD + 3] = 8;
            a[HEAD + 9] = 1;
            begin(snapshot, attrs);
            assertFalse(snapshot.copy(1, result, false));
            assertTrue(snapshot.locator(9, 0, result));
            assertTrue(new Matrix4f().translation(-0.75f, 1.5f, 0.5f).equals(result, EPSILON));
            a[HEAD + 9] = 0;
            a[HEAD + 10] = 1;
            begin(snapshot, attrs);
            assertTrue(snapshot.copy(1, result, false));
            assertFalse(snapshot.copy(2, result, false));
            assertFalse(snapshot.locator(9, 1, result));
            a[HEAD + 10] = 0;
            for (float scale : new float[] {0, Float.NaN, Float.POSITIVE_INFINITY}) {
                a[HEAD + 7] = scale;
                begin(snapshot, attrs);
                assertFalse(snapshot.locator(9, 0, result));
                var palette = buffer(YsmModel.BONE_STRIDE);
                snapshot.write(palette);
                assertEquals(1, palette.getInt(120));
                assertEquals(0, palette.getInt(YsmModel.BONE_STRIDE + 120));
                assertEquals(0, palette.getInt(2 * YsmModel.BONE_STRIDE + 120));
            }
            a[HEAD + 7] = 1;
            begin(snapshot, attrs);
            assertTrue(snapshot.locator(9, 1, result));
        }
    }

    @Test
    void onlyPublishesPhysicalAttachmentsWithMatchingSimulationHistory() {
        try (var model = model()) {
            var physics = JsonParser.parseString("""
                {"version":1,"springs":[{"bone":"Head","tip":[4,24,8],"limit":25,
                "stiffness":80,"drag":14,"gravity":2.5}]}
                """).getAsJsonObject();
            var snapshot = new PoseSnapshot(model.rig(physics));
            var host = buffer(PoseRig.STRIDE);
            model.locals(host, 0, 0, 0, 0, false, null, null);
            assertTrue(snapshot.appendHostAnchor(host, 0, new Matrix4f()));
            assertFalse(snapshot.appendHostAnchor(host, 1, new Matrix4f()));
            assertFalse(snapshot.appendHostAnchor(host, 2, new Matrix4f()));
            var attrs = defaults(model);
            attrs.values()[TIP + 11] = 6;
            var input = buffer(BoneAttributes.STRIDE);
            attrs.pack(input);
            var result = new Matrix4f();
            snapshot.begin(input, true, true, 0, 0, 0, 0, true);
            snapshot.begin(input, true, true, 0.05f, 0.2f, 0, 0, false);
            assertTrue(snapshot.copy(2, result, false));
            assertFalse(new Matrix4f().equals(result, EPSILON));
            attrs.values()[HEAD + 9] = attrs.values()[HEAD + 10] = 1;
            attrs.pack(input);
            snapshot.begin(input, true, true, 0.05f, 0.2f, 0, 0, false);
            assertFalse(snapshot.copy(2, result, false));
            attrs.values()[HEAD + 9] = attrs.values()[HEAD + 10] = 0;
            attrs.pack(input);
            snapshot.begin(input, true, true, 0.05f, 0, 0, 0, false);
            assertTrue(snapshot.copy(2, result, false));
            assertTrue(new Matrix4f().equals(result, EPSILON));
            snapshot.begin(input, true, false, 0, 0, 0, 0, false);
            assertTrue(snapshot.copy(0, result, false));
            assertFalse(snapshot.copy(1, result, false));
            assertFalse(snapshot.locator(6, 0, result));
            snapshot.begin(input, true, true, 0.05f, 0, 0, 0, false);
            assertTrue(snapshot.copy(2, result, false));
            assertTrue(new Matrix4f().equals(result, EPSILON));
        }
    }
}
