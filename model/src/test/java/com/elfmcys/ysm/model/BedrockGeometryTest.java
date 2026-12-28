package com.elfmcys.ysm.model;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class BedrockGeometryTest {
    private static final String MODEL = """
        {"minecraft:geometry":[{"bones":[
          {"name":"RightArm","parent":"Body","cubes":[{"size":[1,1,1],"uv":[0,0]}]},
          {"name":"Body"}
        ]}]}
        """;

    @Test
    void writesParentFirstIndicesWithoutAClient() {
        var mesh = BedrockGeometry.read(new StringReader(MODEL), 64, 64, (x,y) -> 255, null);
        assertEquals("Body", mesh.nodes().getFirst().name());
        assertEquals(0, mesh.nodes().get(1).parent());
        assertEquals(36, mesh.solidCount());
        assertEquals(0, mesh.translucentCount());
        var data = ByteBuffer.allocate(mesh.solidCount() * BedrockGeometry.VERTEX_STRIDE).order(ByteOrder.nativeOrder());
        mesh.write(data);
        assertEquals(data.capacity(), data.position());
        for (int i = 32; i < data.position(); i += BedrockGeometry.VERTEX_STRIDE)
            assertEquals(1, data.getInt(i) & 0xffff);
    }

    @Test
    void armSubtreeHasItsOwnPaletteAndAlphaPartition() {
        var mesh = BedrockGeometry.read(new StringReader(MODEL), 64, 64, (x,y) -> 128, "RightArm");
        assertEquals(1, mesh.nodes().size());
        assertEquals(-1, mesh.nodes().getFirst().parent());
        assertEquals(0, mesh.solidCount());
        assertEquals(36, mesh.translucentCount());
        assertNull(BedrockGeometry.read(new StringReader(MODEL), 64, 64, (x,y) -> 255, "LeftArm"));
    }

    @Test
    void brokenLinksAndCyclesAreRejected() {
        for (String parent : new String[]{"Missing", "RightArm"}) {
            String broken = MODEL.replace("\"parent\":\"Body\"", "\"parent\":\"" + parent + "\"");
            assertThrows(IllegalArgumentException.class, () ->
                BedrockGeometry.read(new StringReader(broken), 64, 64, (x,y) -> 255, null));
        }
    }
}
