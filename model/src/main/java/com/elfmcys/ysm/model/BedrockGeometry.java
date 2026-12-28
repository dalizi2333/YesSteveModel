package com.elfmcys.ysm.model;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.IntBinaryOperator;
import org.joml.Vector3fc;

/** Load-time geometry shared between the Minecraft adapter and desktop consumers. */
public final class BedrockGeometry {
    /** Low 16 bits of vertex metadata store the index. The host may impose a smaller draw limit. */
    public static final int MAX_BONES = 1 << 16;
    public static final int VERTEX_STRIDE = 36;
    public record Node(int index, int parent, int depth, String name, Vector3fc pivot, Vector3fc rotation) {}

    private final List<Node> nodes;
    private final BedrockMesh mesh;

    private BedrockGeometry(List<Node> nodes, BedrockMesh mesh) {
        this.nodes = List.copyOf(nodes);
        this.mesh = mesh;
    }

    public List<Node> nodes() { return nodes; }
    public int solidCount() { return mesh.solidCount(); }
    public int translucentCount() { return mesh.translucentCount(); }
    public void write(ByteBuffer target) { mesh.write(target); }

    /** Whole geometry when armRoot is null. An absent requested subtree returns null. */
    public static BedrockGeometry read(Reader geometry, int imageWidth, int imageHeight,
        IntBinaryOperator alphaAt, String armRoot) {
        JsonObject root;
        try {
            root = JsonParser.parseReader(geometry).getAsJsonObject();
        } catch (JsonParseException | IllegalStateException failure) {
            throw new IllegalArgumentException("Invalid Bedrock geometry", failure);
        }
        var entries = root.getAsJsonArray("minecraft:geometry");
        if (entries == null || entries.isEmpty() || !entries.get(0).isJsonObject())
            throw new IllegalArgumentException("Missing minecraft:geometry");
        var source = entries.get(0).getAsJsonObject();
        var groups = source.getAsJsonArray("bones");
        if (groups == null || (armRoot == null && (groups.isEmpty() || groups.size() > MAX_BONES)))
            throw new IllegalArgumentException("Expected 1 to " + MAX_BONES + " bones");
        var byName = new LinkedHashMap<String, JsonObject>();
        for (var group : groups) {
            if (!group.isJsonObject() || !group.getAsJsonObject().has("name"))
                throw new IllegalArgumentException("Missing bone name");
            var bone = group.getAsJsonObject();
            var name = bone.get("name").getAsString();
            if (name.isBlank() || byName.putIfAbsent(name, bone) != null)
                throw new IllegalArgumentException("Invalid or duplicate bone: " + name);
        }
        if (armRoot != null) {
            if (!byName.containsKey(armRoot))
                return null;
            byName = subtree(byName, armRoot);
        }
        // Resolve parents before children, including files whose declaration order differs from traversal order.
        var mesh = new BedrockMesh(source.getAsJsonObject("description"), imageWidth, imageHeight, alphaAt);
        var ordered = new ArrayList<Node>();
        // Keep the old stable scan order without rescanning all remaining bones for each reversed link.
        // A child declared before its parent becomes eligible on the next pass of the source list.
        var names = new ArrayList<>(byName.keySet());
        var children = new HashMap<String, List<Integer>>();
        var current = new PriorityQueue<Integer>();
        var later = new PriorityQueue<Integer>();
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            var json = byName.get(name);
            String parent = !name.equals(armRoot) && json.has("parent") ? json.get("parent").getAsString() : "";
            if (parent.isEmpty()) current.add(i);
            else children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(i);
        }
        var resolved = new HashMap<String, Node>();
        while (!current.isEmpty()) {
            int index = current.remove();
            String name = names.get(index);
            var json = byName.get(name);
            var parent = !name.equals(armRoot) && json.has("parent") ? resolved.get(json.get("parent").getAsString()) : null;
            var bone = new Node(ordered.size(), parent == null ? -1 : parent.index,
                parent == null ? 0 : parent.depth + 1, name, BedrockMesh.pivot(json), BedrockMesh.rotation(json));
            mesh.addBone(json, ordered.size());
            resolved.put(name, bone);
            ordered.add(bone);
            for (int child : children.getOrDefault(name, List.of()))
                (child > index ? current : later).add(child);
            if (current.isEmpty()) {
                var tmp = current;
                current = later;
                later = tmp;
            }
        }
        if (ordered.size() != names.size())
            throw new IllegalArgumentException("Missing or cyclic parent in skeleton");
        if (mesh.solidCount() + mesh.translucentCount() == 0)
            throw new IllegalArgumentException("Model contains no visible geometry");
        return new BedrockGeometry(ordered, mesh);
    }

    /** Reindex only the requested branch. A large unselected sibling must not consume palette slots. */
    private static LinkedHashMap<String, JsonObject> subtree(LinkedHashMap<String, JsonObject> source, String root) {
        var children = new HashMap<String, List<String>>();
        source.forEach((name, bone) -> {
            if (bone.has("parent"))
                children.computeIfAbsent(bone.get("parent").getAsString(), ignored -> new ArrayList<>()).add(name);
        });
        var branch = new LinkedHashMap<String, JsonObject>();
        var queue = new ArrayList<String>();
        queue.add(root);
        for (int i = 0; i < queue.size(); i++) {
            var name = queue.get(i);
            if (branch.put(name, source.get(name)) != null)
                throw new IllegalArgumentException("Cyclic arm hierarchy: " + root);
            var next = children.getOrDefault(name, List.of());
            if (next.size() > MAX_BONES - queue.size())
                throw new IllegalArgumentException("Too many bones in " + root);
            queue.addAll(next);
        }
        return branch;
    }

}
