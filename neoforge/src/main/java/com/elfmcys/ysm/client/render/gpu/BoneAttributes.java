package com.elfmcys.ysm.client.render.gpu;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * Short-lived input for one evaluated body pose. Like AnimatedGeoModel, each bone has
 * 14 floats: rotation XYZ (radians), displacement XYZ (model pixels), scale XYZ,
 * hide geometry, hide descendants, locator id, RGB (red in low byte), alpha | glow << 8.
 * The last two are numeric integers carried in floats. Never retain this object or its array.
 */
public final class BoneAttributes {
    public static final int SIZE = 14;
    static final int STRIDE = 64;
    private final Object installation = new Object();
    private final Map<String, Integer> indices = new HashMap<>();
    private final String[] names;
    private final float[] values;

    BoneAttributes(YsmModel model) {
        names = new String[model.boneCount()];
        values = new float[names.length * SIZE];
        for (int i = 0; i < names.length; i++) {
            names[i] = model.boneName(i);
            indices.put(names[i], i);
        }
    }

    public int count() { return names.length; }
    public String name(int slot) { return names[slot]; }

    /** Returns the record index, or -1. The baked traversal may differ from the author's order. */
    public int index(String name) {
        var index = indices.get(name);
        return index == null ? -1 : index;
    }

    /** Prepopulated with the current host animation. Offset of bone i is i * SIZE. */
    public float[] values() { return values; }

    /**
     * Resolve names once when an upstream installation changes. Binding the wrong order
     * silently puts the head pose on another bone, even when both hierarchies are valid.
     */
    public Binding bind(String[] sourceNames) {
        if (sourceNames.length != names.length) throw new IllegalArgumentException("Skeleton size mismatch");
        var order = new int[names.length];
        var seen = new boolean[names.length];
        for (int i = 0; i < order.length; i++) {
            int j = index(sourceNames[i]);
            if (j < 0 || seen[j]) throw new IllegalArgumentException("Unknown or repeated bone " + sourceNames[i]);
            seen[j] = true;
            order[i] = j;
        }
        return new Binding(installation, order);
    }

    /** Cacheable name mapping. The token deliberately keeps no model, frame or GPU data alive. */
    public static final class Binding {
        private final Object installation;
        private final int[] order;

        private Binding(Object installation, int[] order) {
            this.installation = installation;
            this.order = order;
        }

        public boolean matches(BoneAttributes current) {
            return installation == current.installation;
        }
    }

    /** Copy AnimatedGeoModel.getBoneAttributes() while its owner grants read access. */
    public void copyFrom(float[] source, Binding binding) {
        if (!binding.matches(this)) throw new IllegalArgumentException("Stale skeleton binding");
        int[] order = binding.order;
        if (source.length != values.length || source == values)
            throw new IllegalArgumentException("Expected a complete independent pose");
        for (int i = 0; i < order.length; i++)
            System.arraycopy(source, i * SIZE, values, order[i] * SIZE, SIZE);
    }

    void fromHost(ByteBuffer input) {
        for (int i = 0; i < names.length; i++) {
            int p = i * PoseRig.STRIDE, a = i * SIZE;
            values[a] = input.getFloat(p);
            values[a + 1] = input.getFloat(p + 4);
            values[a + 2] = input.getFloat(p + 8);
            values[a + 3] = -16 * input.getFloat(p + 16);
            values[a + 4] = 16 * input.getFloat(p + 20);
            values[a + 5] = 16 * input.getFloat(p + 24);
            values[a + 6] = values[a + 7] = values[a + 8] = 1;
            values[a + 9] = values[a + 10] = 0;
            values[a + 11] = input.getInt(p + 44);
            values[a + 12] = 0xffffff;
            values[a + 13] = input.getInt(p + 36) == -1 ? 0xffff : 0xfff;
        }
    }

    void pack(ByteBuffer out) {
        for (int i = 0; i < names.length; i++) {
            int p = i * STRIDE, a = i * SIZE;
            int color = packed(values[a + 12], 0xffffff);
            int material = packed(values[a + 13], 0xffff);
            int glow = material >>> 8;
            if (glow != 255 && glow > 15) throw new IllegalArgumentException("Invalid glow level");
            boolean valid = true;
            for (int k = 0; k < 12; k++) valid &= Float.isFinite(values[a + k]);
            int locator = valid ? packed(values[a + 11], 255) : 0;
            for (int k = 0; k < 3; k++) {
                out.putFloat(p + k * 4, valid ? values[a + k] : 0);
                out.putFloat(p + 16 + k * 4, valid ? values[a + 3 + k] / (k == 0 ? -16 : 16) : 0);
                // A zero local scale suppresses this entire subtree on both paths.
                out.putFloat(p + 48 + k * 4, valid ? values[a + 6 + k] : 0);
            }
            out.putInt(p + 32, color | (material << 24));
            out.putInt(p + 36, glow == 255 ? -1 : (glow << 4) | (glow << 20));
            out.putInt(p + 40, valid && values[a + 9] == 0 ? 1 : 0);
            out.putInt(p + 44, locator);
            out.putFloat(p + 60, values[a + 10] == 0 ? 0 : 1);
        }
    }

    private static int packed(float value, int maximum) {
        if (!(value >= 0 && value <= maximum && (int)value == value))
            throw new IllegalArgumentException("Invalid packed bone attribute");
        return (int)value;
    }
}
