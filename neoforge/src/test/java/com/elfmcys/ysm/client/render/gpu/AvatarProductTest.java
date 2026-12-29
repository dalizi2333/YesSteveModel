package com.elfmcys.ysm.client.render.gpu;

import com.elfmcys.ysm.model.PlayerAsset;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class AvatarProductTest {
    private static byte[] encode(BakedAvatar baked) throws IOException {
        var output = new ByteArrayOutputStream();
        AvatarProduct.writeGeometry(new DataOutputStream(output), baked);
        return output.toByteArray();
    }

    private static BakedAvatar decode(byte[] bytes) throws IOException {
        return AvatarProduct.readGeometry(new DataInputStream(new ByteArrayInputStream(bytes)));
    }

    @Test
    void cachedBodyAndHandsKeepExactStaticMeshAndPoseAfterSourceIsReleased() throws IOException {
        var root = Path.of(System.getProperty("ysm.builtin"), "misc", "2_steve");
        var asset = PlayerAsset.load(root);
        var image = ImageIO.read(new ByteArrayInputStream(asset.png()));
        String arms = new String(asset.arms(), StandardCharsets.UTF_8);
        byte[] product;
        var expected = ByteBuffer.allocateDirect(61 * YsmModel.BONE_STRIDE).order(ByteOrder.nativeOrder());
        try (var baked = BakedAvatar.bake(asset.bodyJson(), arms, asset.widthScale(), asset.heightScale(),
                null, false, image.getWidth(), image.getHeight(), (x, y) -> image.getRGB(x, y) >>> 24)) {
            product = encode(baked);
            baked.body().pose(expected, .48f, -.2f, 2f, .6f, true);
        }
        try (var copy = decode(product)) {
            assertEquals(61, copy.body().boneCount());
            assertEquals(7, copy.left().boneCount());
            assertEquals(7, copy.right().boneCount());
            assertArrayEquals(product, encode(copy));
            var actual = ByteBuffer.allocateDirect(expected.capacity()).order(ByteOrder.nativeOrder());
            copy.body().discardVertices();
            copy.body().pose(actual, .48f, -.2f, 2f, .6f, true);
            assertEquals(expected, actual);
        }
        assertThrows(IOException.class, () -> decode(java.util.Arrays.copyOf(product, product.length - 1)));
        assertThrows(IOException.class, () -> decode(java.util.Arrays.copyOf(product, product.length + 1)));
        ByteBuffer.wrap(product).putInt(8, Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> decode(product));
    }

    @Test
    void compiledSpringsSurviveWithoutJsonOrAReparse() throws IOException {
        var root = Path.of(System.getProperty("ysm.builtin"), "misc", "2_steve");
        var asset = PlayerAsset.load(root);
        var image = ImageIO.read(new ByteArrayInputStream(asset.png()));
        var physics = JsonParser.parseString("""
            {"version":1,"springs":[{"bone":"Head","tip":[0,40,1],"limit":30,"stiffness":40,"drag":2,"gravity":1}]}
            """).getAsJsonObject();
        try (var source = BakedAvatar.bake(asset.bodyJson(), null, .9f, 1.1f, physics, false,
                image.getWidth(), image.getHeight(), (x, y) -> image.getRGB(x, y) >>> 24);
             var copy = decode(encode(source))) {
            assertEquals(1, copy.rig().springs());
            assertEquals(source.rig().skeleton(), copy.rig().skeleton());
            assertNull(copy.left());
            assertNull(copy.right());
            assertEquals(.9f, copy.width());
        }
    }

    @Test
    void surfaceOptInValidatesPairedDimensionsAndLeavesDiffuseOnlyReaderAlone(@TempDir Path root) throws IOException {
        byte[] png = PlayerAsset.load(Path.of(System.getProperty("ysm.builtin"), "misc", "2_steve")).png();
        Files.write(root.resolve("a.png"), png);
        Files.write(root.resolve("n.png"), png);
        Files.write(root.resolve("s.png"), png);
        Files.writeString(root.resolve("body.json"), "{}");
        Files.writeString(root.resolve("ysm.json"), """
            {"files":{"player":{"model":{"main":"body.json"},"texture":[{"uv":"a.png","normal":"n.png","specular":"s.png"}]}}}
            """);
        var surface = PlayerAsset.loadSurface(root, null);
        assertArrayEquals(png, surface.asset().png());
        assertArrayEquals(png, surface.normal());
        assertArrayEquals(png, surface.specular());
        var different = png.clone();
        ByteBuffer.wrap(different).putInt(16, 1);
        Files.write(root.resolve("n.png"), different);
        assertThrows(IOException.class, () -> PlayerAsset.loadSurface(root, null));
        Files.write(root.resolve("s.png"), new byte[30]);
        Files.write(root.resolve("n.png"), png);
        assertThrows(IOException.class, () -> PlayerAsset.loadSurface(root, null));
        assertArrayEquals(png, PlayerAsset.load(root).png());
    }

    @Test
    void preferencesNeverPersistServerKeysAndSupportOneLineFiles(@TempDir Path game) throws Exception {
        Path local = game.resolve("config/yes_steve_model");
        assertEquals(LocalSelection.VANILLA, LocalSelection.read(local));
        new LocalSelection("@example", 0).write(local);
        assertEquals("@example", Files.readString(local.resolve("active.txt")).strip());
        assertThrows(IllegalArgumentException.class, () -> new LocalSelection("@session", 0));
        assertThrows(IllegalArgumentException.class, () -> new LocalSelection("../escape", 0));
        var library = new LocalAvatars(game, local);
        var target = new LocalSelection("荧 02", 1);
        library.remember(new LocalSelection("abc", 0));
        library.remember(target).get();
        assertEquals(target, LocalSelection.read(local));
        LocalSelection.VANILLA.write(local);
        assertEquals(LocalSelection.VANILLA, LocalSelection.read(local));
        Files.writeString(local.resolve("active.txt"), "@session");
        assertThrows(IOException.class, () -> LocalSelection.read(local));
    }

    @Test
    void textureSetsChooseTheirOwnColorAndMaterialPair(@TempDir Path root) throws IOException {
        byte[] png = PlayerAsset.load(Path.of(System.getProperty("ysm.builtin"), "misc", "2_steve")).png();
        Files.write(root.resolve("day.png"), png);
        Files.write(root.resolve("night.png"), png);
        Files.writeString(root.resolve("body.json"), "{}");
        Files.writeString(root.resolve("ysm.json"), """
            {"files":{"player":{"model":{"main":"body.json"},"texture":["day.png",
            {"name":"Night","uv":"night.png","normal":"night.png","specular":"day.png"}]}}}
            """);
        assertEquals(java.util.List.of("day", "Night"), PlayerAsset.textureNames(root, null));
        assertNull(PlayerAsset.loadSurface(root, null, 0).normal());
        var night = PlayerAsset.loadSurface(root, null, 1);
        assertArrayEquals(png, night.normal());
        assertArrayEquals(png, night.specular());
        assertThrows(IOException.class, () -> PlayerAsset.loadSurface(root, null, 2));
        assertThrows(IOException.class, () -> PlayerAsset.loadSurface(root, null, -1));
    }

    @Test
    void localDiscoveryDoesNotTouchOtherStores(@TempDir Path game) throws IOException {
        Path local = game.resolve("config/yes_steve_model");
        var folder = Files.createDirectories(local.resolve("custom/demo/textures"));
        Files.writeString(folder.resolve("example.png"), "fixture");
        Files.writeString(folder.getParent().resolve("ysm.json"), "{}");
        Files.writeString(game.resolve("session.ysm"), "must not be included");
        var sources = new LocalAvatars(game, local).discover();
        assertEquals(2, sources.size());
        assertEquals("@example", sources.getFirst().id());
        assertEquals("demo", sources.getLast().id());
        assertEquals(java.util.Set.of("textures/example.png", "ysm.json"), sources.getLast().files().keySet());
    }
}
