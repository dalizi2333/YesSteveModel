package com.elfmcys.ysm.client.render.gpu;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Catch layout changes when updating the upstream source without compiling its Forge runtime here. */
final class UpstreamLayoutTest {
    private static final Path SOURCE = Path.of(System.getProperty("ysm.upstream"));

    private static void checkField(String source, String name, int expected) {
        var pattern = Pattern.compile("\\b" + name + "\\s*=\\s*(\\d+)\\s*;");
        var found = pattern.matcher(source);
        assertTrue(found.find(), "Review the upstream declaration of " + name);
        assertEquals(expected, Integer.parseInt(found.group(1)), name);
    }

    @Test
    void animationLayout() throws IOException {
        var root = SOURCE.resolve("geckolib3/model");
        checkField(Files.readString(root.resolve("AnimatedGeoModel.java")), "BONE_ATTRIBUTE_COUNT", BoneAttributes.SIZE);
        var bone = Files.readString(root.resolve("AnimatedGeoBone.java"));
        checkField(bone, "ROTATION_OFFSET", 0);
        checkField(bone, "POSITION_OFFSET", 3);
        checkField(bone, "SCALE_OFFSET", 6);
        checkField(bone, "CUBES_HIDDEN_OFFSET", 9);
        checkField(bone, "CHILDREN_HIDDEN_OFFSET", 10);
        checkField(bone, "LOCATOR_SEQUENCE_OFFSET", 11);
        checkField(bone, "COLOR_OFFSET", 12);
        checkField(bone, "TRANSPARENCY_GLOW_OFFSET", 13);
    }

    @Test
    void playerLocatorOrder() throws IOException {
        var locator = Files.readString(SOURCE.resolve("client/model/locator/PlayerLocator.java"));
        var declarations = Pattern.compile("=\\s*register\\(\\s*\"(\\w+)\"\\s*\\)").matcher(locator);
        int seq = 0;
        while (declarations.find()) {
            var name = declarations.group(1);
            assertEquals(++seq, YsmModel.locatorId(name), name);
            assertEquals(seq, YsmModel.locatorId(name + "12"), name);
        }
        assertEquals(13, seq);
        assertEquals(0, YsmModel.locatorId("UnknownLocator"));
    }
}
