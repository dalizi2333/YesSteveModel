package com.elfmcys.ysm.client.render.gpu;

import com.mojang.logging.LogUtils;
import dev.engine_room.flywheel.api.database.PackIndex;
import dev.engine_room.flywheel.api.database.PackSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.neoforged.fml.loading.FMLPaths;

/** Index only the packaged example and the user's plaintext folders, never a server-selected skin. */
final class LocalAvatars {
    private static final List<String> EXAMPLE = List.of("ysm.json", "models/main.json", "models/arm.json",
        "textures/tartaric_acid.png");
    private final Path local;
    private final PackIndex index;
    private volatile Map<String, PackIndex.Handle> handles = Map.of();

    LocalAvatars() {
        this(FMLPaths.GAMEDIR.get(), FMLPaths.CONFIGDIR.get().resolve("yes_steve_model"));
    }

    LocalAvatars(Path game, Path local) {
        this.local = local;
        index = new PackIndex(game, "ysm_local", "client");
    }

    /** Reload prepare phase. A broken optional pack must not prevent joining a world. */
    void refresh() {
        try {
            var snapshot = index.synchronize(discover());
            handles = snapshot.handles();
            if (Boolean.getBoolean("ysm.gpu.probe"))
                LogUtils.getLogger().info("YSM local render index {}", snapshot.summary());
        } catch (PackIndex.EntryFailure badModel) {
            handles = badModel.verified();
            LogUtils.getLogger().warn("YSM local model index rolled back at {}. Reusing {} verified products ({})",
                badModel.id().replaceAll("\\p{Cntrl}", "?"), handles.size(), badModel.getCause().getClass().getSimpleName());
        } catch (IOException | RuntimeException failure) {
            handles = Map.of();
            LogUtils.getLogger().warn("YSM local index unavailable, preparing selected folders directly", failure);
        }
    }

    ModelPack.Prepared prepare(String override) throws IOException {
        String name = ModelPack.selection(local, override);
        if (name == null) return null;
        var handle = handles.get(name);
        if (handle != null) {
            try {
                return AvatarProduct.decode(name, index.read(handle));
            } catch (IOException | RuntimeException failure) {
                LogUtils.getLogger().warn("YSM cached avatar unavailable, preparing the selected folder directly", failure);
            }
        }
        return ModelPack.bakeLocal(local, name);
    }

    List<PackSource> discover() throws IOException {
        var sources = new ArrayList<PackSource>();
        var packaged = new HashMap<String, PackSource.Input>();
        for (String path : EXAMPLE)
            packaged.put(path, () -> ModelPack.class.getResourceAsStream("/assets/ysm/example/" + path));
        sources.add(source("@example", packaged));
        var custom = local.resolve("custom");
        if (Files.notExists(custom)) return sources;
        Path base = custom.toRealPath();
        try (var folders = Files.list(base)) {
            for (var it = folders.iterator(); it.hasNext();) {
                Path root = it.next();
                String name = root.getFileName().toString();
                if (name.startsWith("@") || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(root.resolve("ysm.json"), LinkOption.NOFOLLOW_LINKS)) continue;
                var files = new HashMap<String, PackSource.Input>();
                try (var contents = Files.walk(root)) {
                    for (var paths = contents.iterator(); paths.hasNext();) {
                        var path = paths.next();
                        if (Files.isSymbolicLink(path)) throw new IOException("Cannot index a redirected model file");
                        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                        String key = root.relativize(path).toString().replace('\\', '/');
                        if (files.size() >= 4096) throw new IOException("Too many local model files");
                        files.put(key, () -> {
                            Path file = path.toRealPath();
                            if (!file.startsWith(root)) throw new IOException("Model input escapes the catalog");
                            return Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
                        });
                    }
                }
                sources.add(source(name, files));
            }
        }
        return sources;
    }

    private PackSource source(String name, Map<String, PackSource.Input> files) {
        return new PackSource(name, "ysm-bedrock-1", AvatarProduct.FORMAT, files, () -> {
            try (var localModel = ModelPack.bakeLocal(local, name)) {
                return AvatarProduct.encode(localModel);
            }
        });
    }
}
