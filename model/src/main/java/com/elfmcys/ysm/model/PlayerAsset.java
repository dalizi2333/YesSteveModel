package com.elfmcys.ysm.model;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Caller-owned local asset inputs. No image decoder, game registry, renderer or model selection. */
public record PlayerAsset(String bodyJson, byte[] arms, byte[] png, float widthScale, float heightScale,
                          JsonObject physics, boolean fromManifest) {
    private static final int MAX_JSON = 8 << 20;
    private static final int MAX_IMAGE = 32 << 20;
    private static final int PNG = 0x89504e47;

    public static PlayerAsset load(Path root) throws IOException {
        return load(java.util.Objects.requireNonNull(root), null);
    }

    /** Only use the supplied class for an explicitly selected packaged example. */
    public static PlayerAsset load(Path root, Class<?> exampleOwner) throws IOException {
        return load(root, exampleOwner, false, 0).asset();
    }

    /** Optional paired maps for a renderer that understands the local LabPBR texture set. */
    public record Surface(PlayerAsset asset, byte[] normal, byte[] specular) {}

    public static Surface loadSurface(Path root, Class<?> exampleOwner) throws IOException {
        return loadSurface(root, exampleOwner, 0);
    }

    /** Select one declared player texture set. Never interpret the caller's selection as a file path. */
    public static Surface loadSurface(Path root, Class<?> exampleOwner, int index) throws IOException {
        return load(root, exampleOwner, true, index);
    }

    /** Read labels independently of body geometry and image data, for a local model browser. */
    public static List<String> textureNames(Path root, Class<?> exampleOwner) throws IOException {
        if (root != null) root = root.toRealPath();
        var textures = manifest(root, exampleOwner).getAsJsonObject("files").getAsJsonObject("player")
            .getAsJsonArray("texture");
        var labels = new ArrayList<String>();
        for (var skin : textures) {
            String name;
            if (skin.isJsonObject()) {
                var set = skin.getAsJsonObject();
                var display = set.get("name");
                name = display != null && display.isJsonPrimitive()
                    ? display.getAsString() : set.get("uv").getAsString();
            } else name = skin.getAsString();
            name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1)
                .replaceFirst("(?i)\\.png$", "").replaceAll("[\\p{Cntrl}§]", "");
            labels.add(name.isBlank() ? Integer.toString(labels.size() + 1) : name);
        }
        if (labels.isEmpty()) throw new IOException("Expected at least one player texture");
        return List.copyOf(labels);
    }

    private static JsonObject manifest(Path root, Class<?> exampleOwner) throws IOException {
        return JsonParser.parseString(new String(read(root, exampleOwner, "ysm.json", MAX_JSON),
            StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static Surface load(Path root, Class<?> exampleOwner, boolean maps, int index) throws IOException {
        if (root != null) root = root.toRealPath();
        var manifest = manifest(root, exampleOwner);
        var player = manifest.getAsJsonObject("files").getAsJsonObject("player");
        var properties = manifest.getAsJsonObject("properties");
        float width = scale(properties, "width_scale");
        float height = scale(properties, "height_scale");
        var models = player.getAsJsonObject("model");
        String geometry = models.get("main").getAsString();
        byte[] arms = models.has("arm") ? read(root, exampleOwner, models.get("arm").getAsString(), MAX_JSON) : null;
        var textures = player.getAsJsonArray("texture");
        if (index < 0 || index >= textures.size()) throw new IOException("Unknown player texture set");
        var skin = textures.get(index);
        String diffuse = (skin.isJsonObject() ? skin.getAsJsonObject().get("uv") : skin).getAsString();
        byte[] png = read(root, exampleOwner, diffuse, MAX_IMAGE);
        var header = header(png);
        String bodyJson = new String(read(root, exampleOwner, geometry, MAX_JSON), StandardCharsets.UTF_8);
        JsonObject physics = null;
        boolean fromManifest = player.has("physics");
        if (fromManifest) {
            var path = player.get("physics");
            if (!path.isJsonPrimitive() || !path.getAsJsonPrimitive().isString())
                throw new IOException("Expected a relative physics file name");
            physics = JsonParser.parseString(new String(read(root, exampleOwner, path.getAsString(), MAX_JSON),
                StandardCharsets.UTF_8)).getAsJsonObject();
        } else if (root != null && Files.exists(root.resolve("flywheel.physics.json"))) {
            physics = JsonParser.parseString(new String(read(root, exampleOwner, "flywheel.physics.json", 64 << 10),
                StandardCharsets.UTF_8)).getAsJsonObject();
        }
        var asset = new PlayerAsset(bodyJson, arms, png, width, height, physics, fromManifest);
        if (!maps || !skin.isJsonObject()) return new Surface(asset, null, null);
        var set = skin.getAsJsonObject();
        if (!set.has("normal") || !set.has("specular")) return new Surface(asset, null, null);
        var normal = read(root, exampleOwner, set.get("normal").getAsString(), MAX_IMAGE);
        var specular = read(root, exampleOwner, set.get("specular").getAsString(), MAX_IMAGE);
        if (header(normal).getLong(16) != header.getLong(16) || header(specular).getLong(16) != header.getLong(16))
            throw new IOException("Expected matching LabPBR texture dimensions");
        return new Surface(asset, normal, specular);
    }

    private static ByteBuffer header(byte[] png) throws IOException {
        var header = ByteBuffer.wrap(png);
        if (png.length < 33 || header.getInt(0) != PNG || header.getInt(4) != 0x0d0a1a0a
            || header.getInt(8) != 13 || header.getInt(12) != 0x49484452 || header.getInt(16) < 1
            || header.getInt(20) < 1 || header.getInt(16) > 4096 || header.getInt(20) > 4096)
            throw new IOException("Expected a PNG texture up to 4096 x 4096");
        return header;
    }

    private static float scale(JsonObject properties, String field) throws IOException {
        if (properties == null || !properties.has(field)) return 1;
        float value = properties.get(field).getAsFloat();
        if (!(value > 0 && value <= 16)) throw new IOException("Unsupported model scale");
        return value;
    }

    public static byte[] readLocal(Path root, String file, int limit) throws IOException {
        if (limit < 0 || limit > MAX_IMAGE) throw new IllegalArgumentException("Invalid resource limit");
        return read(root.toRealPath(), null, file, limit);
    }

    private static byte[] read(Path root, Class<?> exampleOwner, String file, int limit) throws IOException {
        InputStream source;
        if (root == null) {
            source = exampleOwner.getResourceAsStream("/assets/ysm/example/" + file);
            if (source == null) throw new IOException("Missing example resource " + file);
        } else {
            Path relative = Path.of(file);
            if (relative.isAbsolute() || file.contains(":")) throw new IOException("Invalid local model path");
            Path input = root.resolve(relative).toRealPath();
            if (!input.startsWith(root) || !Files.isRegularFile(input))
                throw new IOException("Expected a regular file inside the model folder");
            source = Files.newInputStream(input);
        }
        try (source) {
            byte[] data = source.readNBytes(limit + 1);
            if (data.length > limit) throw new IOException("Model file exceeds size limit");
            return data;
        }
    }

}
