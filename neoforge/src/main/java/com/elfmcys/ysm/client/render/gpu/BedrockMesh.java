package com.elfmcys.ysm.client.render.gpu;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntBinaryOperator;
import org.joml.Matrix3f;
import org.joml.Vector3f;

/** Load-time Bedrock cuboids. The coordinate conversion and per-face ordering follow YSM's GeoBuilder. */
final class BedrockMesh {
    private static final int MAX_QUADS = 262144;
    private static final int[] TRIANGLES = {0, 1, 2, 2, 3, 0};
    private final List<Face> solid = new ArrayList<>();
    private final List<Face> translucent = new ArrayList<>();
    private final int width;
    private final int height;
    private final float textureWidth;
    private final float textureHeight;
    private final int[] alpha;
    private int cubes;

    BedrockMesh(JsonObject description, int width, int height, IntBinaryOperator alphaAt) {
        if (width <= 0 || height <= 0 || width > 4096 || height > 4096)
            throw new IllegalArgumentException("Unsupported albedo dimensions");
        this.width = width;
        this.height = height;
        textureWidth = number(description, "texture_width", 64);
        textureHeight = number(description, "texture_height", 64);
        if (textureWidth <= 0 || textureHeight <= 0)
            throw new IllegalArgumentException("Invalid Bedrock texture dimensions");

        // Summed alpha makes each face query constant-time even when many UVs cover the same pixels.
        // A 4096² rectangle fits unsigned 32 bits. Only equality with zero or the full sum is needed.
        alpha = new int[(width + 1) * (height + 1)];
        for (int y = 0; y < height; y++) {
            int row = 0;
            for (int x = 0; x < width; x++) {
                row += alphaAt.applyAsInt(x, y);
                int above = y * (width + 1) + x + 1;
                alpha[above + width + 1] = alpha[above] + row;
            }
        }
    }

    void addBone(JsonObject bone, int id) {
        var parts = bone.getAsJsonArray("cubes");
        if (parts == null)
            return;
        if (parts.size() > MAX_QUADS - cubes)
            throw new IllegalArgumentException("Too many cubes");
        cubes += parts.size();
        boolean mirror = flag(bone, "mirror");
        float inflate = number(bone, "inflate", 0);
        for (var part : parts)
            addCube(part.getAsJsonObject(), id, mirror, inflate);
    }

    private void addCube(JsonObject cube, int bone, boolean boneMirror, float inflate) {
        var uv = cube.get("uv");
        if (uv == null)
            return;
        var size = vector(cube, "size", 1);
        var origin = vector(cube, "origin", 0);
        origin.x = -origin.x - size.x;
        float grow = number(cube, "inflate", inflate);
        var min = origin.sub(grow, grow, grow);
        var span = new Vector3f(size).add(2 * grow, 2 * grow, 2 * grow);
        boolean inverted = span.x < 0 || span.y < 0 || span.z < 0;
        var angles = rotation(cube);
        var rotation = new Matrix3f().rotationZYX(angles.z, angles.y, angles.x);
        var pivot = pivot(cube);
        var points = new Vector3f[8];
        for (int i = 0; i < 8; i++) {
            var point = new Vector3f((i & 4) == 0 ? 0 : span.x, (i & 2) == 0 ? 0 : span.y, (i & 1) == 0 ? 0 : span.z);
            point.add(min).div(16).sub(pivot);
            points[i] = rotation.transform(point).add(pivot);
        }

        boolean mirror = flag(cube, "mirror");
        boolean perFace = uv.isJsonObject();
        int firstSolid = solid.size();
        for (var side : Side.values()) {
            var position = mirror || boneMirror ? side.mirrored(perFace) : side;
            if (position.degenerate(span))
                continue;
            var rect = perFace ? side.read(uv.getAsJsonObject()) : side.box(uv.getAsJsonArray(), size);
            if (rect == null)
                continue;
            int x0 = pixel(rect.u, textureWidth, width);
            int x1 = pixel(rect.u + rect.w, textureWidth, width);
            int y0 = pixel(rect.v, textureHeight, height);
            int y1 = pixel(rect.v + rect.h, textureHeight, height);
            // A collapsed UV samples one texel. YSM prefers the preceding row and the following column.
            if (x0 == x1) {
                x0 = Math.min(width - 1, x0);
                x1 = x0 + 1;
            }
            if (y0 == y1) {
                y0 = Math.max(0, y0 - 1);
                y1 = y0 + 1;
            }
            int sum = alphaAt(x1, y1) - alphaAt(x0, y1) - alphaAt(x1, y0) + alphaAt(x0, y0);
            if (sum == 0)
                continue;
            if (solid.size() + translucent.size() >= MAX_QUADS)
                throw new IllegalArgumentException("Too many visible faces");
            boolean opaque = sum == (x1 - x0) * (y1 - y0) * 255;
            var normal = rotation.transform(new Vector3f(position.x, position.y, position.z));
            int partition = opaque ? (inverted ? 0 : 1) : (inverted ? 3 : 2);
            float u0 = (float)(mirror ? x0 : x1) / width;
            float u1 = (float)(mirror ? x1 : x0) / width;
            var face = new Face(points, position, normal, u0, u1, (float)y0 / height, (float)y1 / height,
                rect.turns, bone | (partition << 16));
            (opaque ? solid : translucent).add(face);
        }
        // Only closed opaque boxes can discard their backs. A mixed or missing face exposes the interior.
        if (solid.size() - firstSolid == 6) {
            for (int i = firstSolid; i < solid.size(); i++)
                solid.get(i).meta = bone;
        }
    }

    private int alphaAt(int x, int y) {
        return alpha[y * (width + 1) + x];
    }

    private static int pixel(float value, float logicalSize, int pixels) {
        return Math.clamp(Math.round(value / logicalSize * pixels), 0, pixels);
    }

    int solidCount() {
        return solid.size() * 6;
    }

    int translucentCount() {
        return translucent.size() * 6;
    }

    void write(ByteBuffer target) {
        for (var face : solid)
            face.write(target);
        for (var face : translucent)
            face.write(target);
    }

    static Vector3f pivot(JsonObject object) {
        return vector(object, "pivot", 0).mul(-1, 1, 1).div(16);
    }

    static Vector3f rotation(JsonObject object) {
        return vector(object, "rotation", 0).mul(-1, -1, 1).mul((float)(Math.PI / 180));
    }

    private static Vector3f vector(JsonObject object, String key, float fallback) {
        var values = object.getAsJsonArray(key);
        return values == null ? new Vector3f(fallback) : new Vector3f(at(values, 0), at(values, 1), at(values, 2));
    }

    private static float number(JsonObject object, String key, float fallback) {
        return object != null && object.has(key) ? finite(object.get(key).getAsFloat()) : fallback;
    }

    private static float at(JsonArray values, int index) {
        return finite(values.get(index).getAsFloat());
    }

    private static float finite(float value) {
        if (!Float.isFinite(value))
            throw new IllegalArgumentException("Non-finite geometry value");
        return value;
    }

    private static boolean flag(JsonObject object, String key) {
        return object.has(key) && object.get(key).getAsBoolean();
    }

    private record Rect(float u, float v, float w, float h, int turns) {}

    private enum Side {
        WEST("west", -1, 0, 0, 3, 2, 0, 1),
        EAST("east", 1, 0, 0, 6, 7, 5, 4),
        NORTH("north", 0, 0, -1, 2, 6, 4, 0),
        SOUTH("south", 0, 0, 1, 7, 3, 1, 5),
        UP("up", 0, 1, 0, 3, 7, 6, 2),
        DOWN("down", 0, -1, 0, 0, 4, 5, 1);

        final String key;
        final int x, y, z;
        final int[] corners;

        Side(String key, int x, int y, int z, int... corners) {
            this.key = key;
            this.x = x;
            this.y = y;
            this.z = z;
            this.corners = corners;
        }

        boolean degenerate(Vector3f span) {
            return (x == 0 && span.x == 0) || (y == 0 && span.y == 0) || (z == 0 && span.z == 0);
        }

        Side mirrored(boolean perFace) {
            return switch (this) {
                case EAST -> WEST;
                case WEST -> EAST;
                case UP -> perFace ? DOWN : UP;
                case DOWN -> perFace ? UP : DOWN;
                default -> this;
            };
        }

        Rect read(JsonObject faces) {
            var face = faces.getAsJsonObject(key);
            if (face == null || !face.has("uv") || !face.has("uv_size"))
                return null;
            var uv = face.getAsJsonArray("uv");
            var size = face.getAsJsonArray("uv_size");
            int turns = (int)number(face, "uv_rotation", 0) / 90;
            return new Rect(at(uv, 0), at(uv, 1), at(size, 0), at(size, 1), turns);
        }

        Rect box(JsonArray uv, Vector3f size) {
            float u = at(uv, 0);
            float v = at(uv, 1);
            float w = (float)Math.floor(size.x);
            float h = (float)Math.floor(size.y);
            float d = (float)Math.floor(size.z);
            return switch (this) {
                case WEST -> new Rect(u + d + w, v + d, d, h, 0);
                case EAST -> new Rect(u, v + d, d, h, 0);
                case NORTH -> new Rect(u + d, v + d, w, h, 0);
                case SOUTH -> new Rect(u + 2 * d + w, v + d, w, h, 0);
                case UP -> new Rect(u + d, v, w, d, 0);
                case DOWN -> new Rect(u + d + w, v + d, w, -d, 0);
            };
        }
    }

    private static final class Face {
        private final Vector3f[] points;
        private final Side side;
        private final Vector3f normal;
        private final float u0, u1, v0, v1;
        private final int turns;
        private int meta;

        Face(Vector3f[] points, Side side, Vector3f normal, float u0, float u1, float v0, float v1,
            int turns, int meta) {
            this.points = points;
            this.side = side;
            this.normal = normal;
            this.u0 = u0;
            this.u1 = u1;
            this.v0 = v0;
            this.v1 = v1;
            this.turns = turns;
            this.meta = meta;
        }

        void write(ByteBuffer target) {
            for (int corner : TRIANGLES) {
                var point = points[side.corners[corner]];
                int uv = (corner + turns) & 3;
                target.putFloat(point.x).putFloat(point.y).putFloat(point.z);
                target.putFloat(uv == 0 || uv == 3 ? u0 : u1).putFloat(uv < 2 ? v0 : v1);
                target.putFloat(normal.x).putFloat(normal.y).putFloat(normal.z).putInt(meta);
            }
        }
    }
}
