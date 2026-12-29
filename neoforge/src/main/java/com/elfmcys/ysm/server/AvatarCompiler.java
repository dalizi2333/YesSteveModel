// Adapted from Flywheel-AIC's MIT-licensed PackAvatar. See NOTICE.md and META-INF/licenses/flywheel-aic.
package com.elfmcys.ysm.server;

import dev.engine_room.flywheel.api.database.PackSource;
import dev.engine_room.flywheel.api.skin.AvatarEffects;
import dev.engine_room.flywheel.api.skin.SkinAsset;
import dev.engine_room.flywheel.api.skin.SkinPixels;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

/** A restricted FWY1/FWY2 server exporter for a single local YSM pack. */
final class AvatarCompiler {
    private static final List<String> FACES = List.of("north", "south", "west", "east", "up", "down");
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final DataOutputStream out = new DataOutputStream(bytes);
    private int width, height, cubes;

    private final Map<String, PackSource.Input> sources;

    AvatarCompiler(Map<String, PackSource.Input> sources) {
        this.sources = sources;
    }

    byte[] compile() throws IOException {
        var manifest = json("ysm.json");
        require(integer(manifest.get("spec")) == 2, "Expected a spec 2 manifest");
        var properties = manifest.getAsJsonObject("properties");
        var player = manifest.getAsJsonObject("files").getAsJsonObject("player");
        only(player, "model", "texture");
        var model = player.getAsJsonObject("model");
        only(model, "main", "arm");
        var textures = player.getAsJsonArray("texture");
        require(textures.size() == 1, "Expected exactly one texture set");
        var material = textures.get(0).getAsJsonObject();
        require(material.has("normal") == material.has("specular"), "PBR needs both normal and specular");
        int flags = (material.has("normal") ? 1 : 0)
                | (sources.containsKey("flywheel.physics.json") ? 2 : 0)
                | (sources.containsKey("flywheel.motion.json") ? 4 : 0);
        out.writeInt(flags == 0 ? 0x46575931 : 0x46575932);
        image(material.get("uv").getAsString(), true);
        for (String scale : List.of("width_scale", "height_scale"))
            out.writeFloat(properties != null && properties.has(scale) ? number(properties.get(scale)) : 1);
        skeleton(model.get("main").getAsString());
        skeleton(model.get("arm").getAsString());
        if (flags != 0) {
            out.writeByte(flags);
            if ((flags & 1) != 0) {
                image(material.get("normal").getAsString(), false);
                image(material.get("specular").getAsString(), false);
            }
            if ((flags & 2) != 0) tracks("flywheel.physics.json", "springs");
            if ((flags & 4) != 0) tracks("flywheel.motion.json", "motions");
        }
        return bytes.toByteArray();
    }

    private PackSource.Input local(String file, String suffix) throws IOException {
        var input = sources.get(file);
        if (input == null || file.startsWith("/") || !file.endsWith(suffix) || file.contains(":")
                || List.of(file.split("/")).contains(".."))
            throw new IOException("Missing local YSM input or unsupported path");
        return input;
    }

    private void image(String file, boolean base) throws IOException {
        try (var raw = local(file, ".png").open(); var source = new MemoryCacheImageInputStream(raw)) {
            var reader = ImageIO.getImageReadersByFormatName("PNG").next();
            try {
                reader.setInput(source, true, true);
                if (base) {
                    width = reader.getWidth(0);
                    height = reader.getHeight(0);
                    out.writeShort(width);
                    out.writeShort(height);
                }
                require(reader.getWidth(0) == width && reader.getHeight(0) == height, "Mismatched material size");
                require(bytes.size() + 4L * SkinPixels.pixelCount(width, height) <= SkinAsset.MAX_BYTES, "Oversized texture");
                var image = reader.read(0);
                for (int y = 0; y < height; y++)
                    for (int x = 0; x < width; x++) out.writeInt(image.getRGB(x, y));
            } finally {
                reader.dispose();
            }
        }
    }

    private void tracks(String file, String key) throws IOException {
        var config = json(file);
        only(config, "version", key);
        var entries = config.getAsJsonArray(key);
        require(integer(config.get("version")) == 1 && entries.size() >= 1 && entries.size() <= 32,
                "Expected version 1 with 1..32 " + key);
        out.writeByte(entries.size());
        for (var entry : entries) {
            var track = entry.getAsJsonObject();
            String bone = name(track.get("bone"));
            out.writeByte(bone.length());
            out.write(bone.getBytes(StandardCharsets.US_ASCII));
            if (key.equals("springs")) {
                only(track, "bone", "tip", "limit", "stiffness", "drag", "gravity");
                vector(track, "tip");
                for (String field : List.of("limit", "stiffness", "drag", "gravity"))
                    out.writeFloat(number(track.get(field)));
            } else {
                only(track, "bone", "trigger", "period_ticks", "phase", "degrees");
                out.writeByte(AvatarEffects.Trigger.valueOf(track.get("trigger").getAsString()).ordinal());
                out.writeShort(integer(track.get("period_ticks")));
                out.writeFloat(number(track.get("phase")));
                vector(track, "degrees");
            }
        }
    }

    private void skeleton(String file) throws IOException {
        var root = json(file);
        var geometries = root.getAsJsonArray("minecraft:geometry");
        require("1.12.0".equals(root.get("format_version").getAsString()) && geometries.size() == 1,
                "Expected one Bedrock 1.12.0 geometry");
        var model = geometries.get(0).getAsJsonObject();
        only(model, "description", "bones");
        var desc = model.getAsJsonObject("description");
        require(integer(desc.get("texture_width")) == width && integer(desc.get("texture_height")) == height,
                "Geometry and texture dimensions differ");
        var bones = model.getAsJsonArray("bones");
        require(bones.size() <= 256, "Too many bones");
        out.writeShort(bones.size());
        var names = new HashMap<String, Integer>();
        for (var entry : bones) {
            var bone = entry.getAsJsonObject();
            only(bone, "name", "parent", "pivot", "cubes");
            String name = name(bone.get("name"));
            int parent = bone.has("parent") ? names.getOrDefault(name(bone.get("parent")), -1) : 0;
            require(parent >= 0 && names.put(name, names.size() + 1) == null, "Invalid bone order or duplicate: " + name);
            out.writeByte(name.length());
            out.write(name.getBytes(StandardCharsets.US_ASCII));
            out.writeShort(parent);
            vector(bone, "pivot");
            var boxes = bone.getAsJsonArray("cubes");
            if (boxes == null) {
                out.writeShort(0);
                continue;
            }
            cubes += boxes.size();
            require(cubes <= 680, "Too many cubes");
            out.writeShort(boxes.size());
            for (var box : boxes) cube(box.getAsJsonObject());
        }
    }

    private void cube(JsonObject cube) throws IOException {
        only(cube, "origin", "size", "uv", "pivot", "rotation");
        vector(cube, "origin");
        vector(cube, "size");
        boolean rotated = cube.has("rotation");
        require(rotated == cube.has("pivot"), "Cube rotation requires a pivot");
        var uv = cube.getAsJsonObject("uv");
        require(FACES.containsAll(uv.keySet()), "Unknown cube face");
        int flags = rotated ? 64 : 0;
        for (int i = 0; i < FACES.size(); i++) if (uv.has(FACES.get(i))) flags |= 1 << i;
        out.writeByte(flags);
        if (rotated) {
            vector(cube, "pivot");
            vector(cube, "rotation");
        }
        for (var face : FACES) {
            if (!uv.has(face)) continue;
            var rect = uv.getAsJsonObject(face);
            only(rect, "uv", "uv_size");
            for (String pair : List.of("uv", "uv_size")) {
                var values = rect.getAsJsonArray(pair);
                require(values.size() == 2, "Expected two UV components");
                for (var value : values) out.writeShort(integer(value));
            }
        }
    }

    private void vector(JsonObject parent, String key) throws IOException {
        var values = parent.getAsJsonArray(key);
        require(values.size() == 3, "Expected three components for " + key);
        for (var value : values) out.writeFloat(number(value));
    }

    private JsonObject json(String file) throws IOException {
        try (var stream = local(file, ".json").open()) {
            var data = stream.readNBytes((4 << 20) + 1);
            require(data.length <= 4 << 20, "YSM JSON exceeds server compiler budget");
            return JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static String name(JsonElement element) {
        require(element.getAsJsonPrimitive().isString(), "Expected a bone name");
        String name = element.getAsString();
        require(name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}"), "Invalid bone name");
        return name;
    }

    private static float number(JsonElement element) {
        require(element.getAsJsonPrimitive().isNumber(), "Expected a number");
        return element.getAsFloat();
    }

    private static int integer(JsonElement element) {
        require(element.getAsJsonPrimitive().isNumber(), "Expected an integer");
        int n = element.getAsBigDecimal().intValueExact();
        require(n >= 0 && n <= 65535, "Expected unsigned 16-bit value");
        return n;
    }

    private static void only(JsonObject object, String... keys) {
        require(Set.of(keys).containsAll(object.keySet()), "Unsupported fields: " + object.keySet());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
