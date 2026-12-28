package com.elfmcys.ysm.client.render.gpu;

import dev.engine_room.flywheel.api.skin.SkinAsset;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Synthetic FWY1. No model folders, local templates, GL context or third-party assets. */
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
        try (var data = BakedAvatar.session(model)) {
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
    void revokeDuringBakeAndDisconnectBeforeAdoptionDisposeAllCpuBuffers() throws IOException {
        var workers = new ArrayDeque<Runnable>();
        var discarded = new ArrayList<BakedAvatar>();
        var queue = new SkinQueue<BakedAvatar>(workers::add, prepared -> {
            prepared.close();
            discarded.add(prepared);
        });
        var first = avatar(COLOR);
        var second = avatar(0xff7ab3dc);
        queue.replace(() -> BakedAvatar.session(first));
        assertFalse(queue.ready());
        queue.clear();
        queue.replace(() -> BakedAvatar.session(second));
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
                assertThrows(IllegalStateException.class, () -> model.vertices().get(0));
        }
    }
}
