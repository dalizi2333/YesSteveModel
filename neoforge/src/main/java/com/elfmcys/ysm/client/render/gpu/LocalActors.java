package com.elfmcys.ysm.client.render.gpu;

import com.mojang.logging.LogUtils;
import dev.engine_room.flywheel.api.asset.RenderAssets;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.LivingEntity;
import org.joml.Matrix4f;

/**
 * Client-thread world actors. Only exact local catalog keys enter the worker; the worker
 * neither holds entities nor sees the session store. Shared geometry is leased per local
 * selection. Each tracked entity has its own driver, spring history and frame guard.
 */
final class LocalActors {
    private static final long BUDGET = 64L << 20;
    private final RenderAssets<String, ModelPack.Body> uploads =
        new RenderAssets<>(BUDGET, ModelPack.Body::close);
    private final HashMap<UUID, Entry> actors = new HashMap<>();
    private final ArrayDeque<Entry> waiting = new ArrayDeque<>();
    private final ArrayDeque<Entry> retired = new ArrayDeque<>();
    private final SkinQueue<ModelPack.Prepared> bakes =
        new SkinQueue<>(Thread::startVirtualThread, ModelPack.Prepared::close);
    private Entry working;

    static final class Entry extends PlayerModels.Body {
        final UUID identity;
        final LocalSelection choice;
        final String key;
        ModelPack model;
        boolean disabled;
        long seen, prepared = -1, lastDraw = -1;

        Entry(int id, UUID identity, LocalSelection choice) {
            this.id = id;
            this.identity = identity;
            this.choice = choice;
            key = choice.texture() + "/" + choice.folder();
        }

        boolean tracked() {
            var level = Minecraft.getInstance().level;
            return level != null && level.getEntity(id) instanceof LivingEntity entity && !entity.isRemoved()
                && identity.equals(entity.getUUID());
        }
    }

    Entry request(LocalAvatars catalog, int id, UUID identity, String folder, int texture, long frame) {
        Entry entry = actors.get(identity);
        if (entry != null && (entry.id != id || !entry.choice.folder().equals(folder) || entry.choice.texture() != texture)) {
            actors.remove(identity);
            retired.addLast(entry);
            entry = null;
        }
        if (entry == null) {
            if (texture < 0 || !catalog.folders().contains(folder)) return null;
            entry = new Entry(id, identity, new LocalSelection(folder, texture));
            if (!entry.tracked()) return null;
            actors.put(identity, entry);
            waiting.addLast(entry);
        }
        entry.seen = frame;
        return entry.disabled || entry.model == null ? null : entry;
    }

    boolean hand(UUID id, boolean left, long frame, long pass, Matrix4f target) {
        var actor = actors.get(id);
        if (actor == null || actor.disabled || actor.model == null || actor.prepared != frame || actor.pass != pass) return false;
        var pack = actor.model;
        int slot = pack.driver.attributes.index(left ? "LeftHandLocator" : "RightHandLocator");
        target.translation(0, 1.501f, 0).scale(-pack.width, -pack.height, pack.width);
        if (!pack.driver.snapshot.appendHostAnchor(pack.driver.host, slot, target)) return false;
        // Return to host attachment axes. The model's authored offsets are already applied.
        target.scale(-1, -1, 1);
        return true;
    }

    boolean drawn(UUID id, long frame) {
        var actor = actors.get(id);
        return actor != null && actor.lastDraw == frame;
    }

    boolean owns(Entry entry) {
        return actors.get(entry.identity) == entry && !entry.disabled && entry.model != null;
    }

    boolean loaded() {
        return uploads.instances() != 0;
    }

    // No GL resources are closed while world draws can still hold a submission.
    void update(PlayerModels owner, long frame, boolean ready) {
        while (!retired.isEmpty()) release(retired.removeFirst());
        if (actors.isEmpty()) return;
        var iter = actors.values().iterator();
        while (iter.hasNext()) {
            var entry = iter.next();
            if (frame - entry.seen > 120 || !entry.tracked()) {
                iter.remove();
                release(entry);
            } else if (entry.disabled && entry.model != null) {
                reject(entry);
            }
        }
        if (!ready) return;
        var entry = working == null ? waiting.pollFirst() : working;
        if (entry == null) return;
        try {
            var key = entry.key;
            if (working == null) {
                var shared = uploads.find(key);
                if (shared != null) {
                    if (shared.mode() != owner.paletteMode(false)) throw new IllegalStateException("Actor palette changed");
                    entry.model = ModelPack.share(uploads, key, shared);
                    return;
                }
                var catalog = owner.localAvatars;
                var choice = entry.choice;
                working = entry;
                bakes.replace(() -> {
                    try {
                        return catalog.prepare(choice);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            }
            if (!bakes.ready()) return;
            try (var data = bakes.take()) {
                var mode = owner.paletteMode(false);
                if (data.normal() != null) owner.preparePbr();
                entry.model = ModelPack.create(uploads, key, data, mode);
                working = null;
            }
        } catch (RuntimeException failure) {
            reject(entry);
            LogUtils.getLogger().warn("Local actor unavailable, using host appearance ({})",
                failure.getClass().getSimpleName());
        }
    }

    // A previous view can still reference this driver's buffers until the next update.
    void disable(Entry entry) {
        entry.disabled = true;
    }

    private void reject(Entry entry) {
        if (entry == working) {
            bakes.clear();
            working = null;
        }
        if (entry.model != null) {
            entry.model.close();
            entry.model = null;
        }
    }

    private void release(Entry entry) {
        if (entry.model == null && entry != working) waiting.remove(entry);
        reject(entry);
    }

    void clear() {
        bakes.clear();
        working = null;
        waiting.clear();
        actors.values().forEach(this::reject);
        retired.forEach(this::reject);
        actors.clear();
        retired.clear();
        uploads.invalidate(false);
    }
}
