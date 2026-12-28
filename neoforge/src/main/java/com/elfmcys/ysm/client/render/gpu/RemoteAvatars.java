package com.elfmcys.ysm.client.render.gpu;

import dev.engine_room.flywheel.api.skin.ClientSkins;
import dev.engine_room.flywheel.api.skin.SkinAsset;
import dev.engine_room.flywheel.api.skin.SkinRegistry;
import dev.engine_room.flywheel.api.skin.SkinRemoteAvatarUpdate;
import dev.engine_room.flywheel.api.skin.SkinUpdate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.world.entity.Entity;

/** Render-thread bindings to exact tracked entities. One serial CPU mailbox for all remote players. */
final class RemoteAvatars {
    // Match Flywheel's connection residency allowance, charging expanded geometry separately.
    private static final long BUDGET = 64L << 20;
    private final Map<UUID, Entry> entries = new HashMap<>();
    private final Map<String, SharedBody<ModelPack.Body>> uploads = new HashMap<>();
    private final LinkedHashMap<UUID, Entry> waiting = new LinkedHashMap<>();
    private final SkinQueue<ModelPack.Prepared> bakes =
        new SkinQueue<>(Thread::startVirtualThread, ModelPack.Prepared::close);
    private Entry working;
    // Only the single in-flight bake may have a bridge. While it does, entries still points
    // to the authorized old body, and working owns just the incoming replacement.
    private AvatarSwapWindow bridge;
    private long resident;
    private boolean prune;

    static final class Entry extends PlayerModels.Body {
        final RemotePlayer player;
        SkinUpdate update;
        SkinAsset asset;
        ModelPack model;
        long lastDraw = -1;

        Entry(RemotePlayer player, SkinUpdate update, SkinAsset asset) {
            this.player = player;
            this.update = update;
            this.asset = asset;
        }
    }

    private static RemotePlayer tracked(UUID id) {
        var level = Minecraft.getInstance().level;
        if (level != null && level.getEntity(id) instanceof RemotePlayer player
            && !player.isRemoved() && player.level() == level && level.getEntity(player.getId()) == player)
            return player;
        return null;
    }

    Entry visible(UUID id) {
        var entry = entries.get(id);
        return entry != null && entry.model != null && entry.player == tracked(id) ? entry : null;
    }

    Entry resolve(Entity entity) {
        if (!(entity instanceof RemotePlayer player)) return null;
        var entry = visible(player.getUUID());
        return entry != null && entry.player == player ? entry : null;
    }

    boolean hasModel() { return resident != 0; }

    // Terrain can take the remainder of the time budget. Decide before vanilla is suppressed.
    void beforeBodies() {
        if (bridge != null && bridge.expired(System.nanoTime())) retirePrevious();
    }

    void clear(SkinUpdate update) {
        var id = SkinRemoteAvatarUpdate.player(update.target());
        if (id != null) remove(id);
    }

    void swap(SkinUpdate update, SkinAsset asset, long previousRevision, long deadline) {
        var id = SkinRemoteAvatarUpdate.player(update.target());
        var previous = entries.get(id);
        if (previous == null || previous.model == null || previous.update.revision() != previousRevision
            || previous.player != tracked(id) || !asset.isAvatar() || working != null || !waiting.isEmpty()
            || uploads.containsKey(asset.digest()) || System.nanoTime() - deadline >= 0) {
            replace(update, asset);
            return;
        }
        working = new Entry(previous.player, update, asset);
        bridge = new AvatarSwapWindow(deadline);
        bakes.replace(() -> ModelPack.prepare(asset, false));
    }

    void replace(SkinUpdate update, SkinAsset asset) {
        var id = SkinRemoteAvatarUpdate.player(update.target());
        var player = id == null ? null : tracked(id);
        var previous = entries.get(id);
        if (previous != null && previous.player == player && previous.asset.digest().equals(asset.digest())) {
            cancelBridge(previous);
            previous.asset = asset;
            previous.update = update;
            return;
        }
        if (previous != null) remove(id);
        if (player == null || !asset.isAvatar() || waiting.size() + (working == null ? 0 : 1) >= SkinRegistry.PAGE) {
            ClientSkins.rejectModel(update, asset);
            return;
        }
        var entry = new Entry(player, update, asset);
        entries.put(id, entry);
        waiting.put(id, entry);
    }

    // Ticks may change tracking or replace an entity with the same numeric ID. Retire GL objects at Pre.
    void trackingChanged() { prune = !entries.isEmpty(); }

    void update(PlayerModels owner, boolean canUpload) {
        if (prune) {
            prune = false;
            var it = entries.entrySet().iterator();
            while (it.hasNext()) {
                var slot = it.next();
                if (tracked(slot.getKey()) == slot.getValue().player) continue;
                release(slot.getKey(), slot.getValue());
                it.remove();
            }
        }
        // Expiration also runs under loading overlays, where no installation can progress.
        if (bridge != null && !bridge.allowFrame(System.nanoTime())) retirePrevious();
        if (!canUpload) return;
        if (working == null && waiting.isEmpty()) return;
        var entry = working == null ? waiting.pollFirstEntry().getValue() : working;
        if (entry.player != tracked(entry.player.getUUID())) {
            remove(entry.player.getUUID());
            return;
        }
        try {
            var asset = entry.asset;
            if (working == null) {
                var shared = uploads.get(asset.digest());
                if (shared != null) {
                    if (shared.poseBytes > BUDGET - resident || owner.paletteMode(true) != shared.data.mode()) {
                        reject(entry);
                        return;
                    }
                    entry.model = new ModelPack(shared);
                    resident += shared.poseBytes;
                    return;
                }
                working = entry;
                // The worker only captures the verified asset, never a player or world.
                bakes.replace(() -> ModelPack.prepare(asset, false));
            }
            if (!bakes.ready()) return;
            // Do not charge two uploads, or let any draw borrow both versions in this frame.
            if (bridge != null) retirePrevious();
            try (var data = bakes.take()) {
                var mode = owner.paletteMode(true);
                long bytes = data.geometry().staticBytes(data.image().getWidth(), data.image().getHeight())
                    + data.geometry().poseBytes(mode);
                if (bytes > BUDGET - resident) {
                    reject(entry);
                    return;
                }
                entry.model = new ModelPack(data, mode);
                uploads.put(asset.digest(), entry.model.shared);
                resident += bytes;
                working = null;
            }
        } catch (RuntimeException failed) {
            if (bridge != null) retirePrevious();
            reject(entry);
        }
    }

    private void retirePrevious() {
        var id = working.player.getUUID();
        bridge = null;
        release(id, entries.put(id, working));
    }

    private void cancelBridge(Entry entry) {
        if (bridge == null || working.player != entry.player) return;
        bridge = null;
        working = null;
        bakes.clear();
    }

    void reject(Entry entry) {
        var id = entry.player.getUUID();
        if (entries.get(id) != entry) return;
        // A failed draw of the outgoing body must not reject or cancel the new grant.
        if (bridge != null && working.player == entry.player) {
            retirePrevious();
            return;
        }
        remove(id);
        ClientSkins.rejectModel(entry.update, entry.asset);
    }

    private void remove(UUID id) {
        var entry = entries.remove(id);
        if (entry != null) release(id, entry);
    }

    private void release(UUID id, Entry entry) {
        cancelBridge(entry);
        waiting.remove(id);
        if (entry == working) {
            working = null;
            bakes.clear();
        }
        if (entry.model != null) {
            var model = entry.model;
            entry.model = null;
            resident -= model.shared.releaseBytes();
            if (model.shared.references == 1) uploads.remove(entry.asset.digest(), model.shared);
            model.close();
        }
    }

    void disconnect() {
        entries.forEach(this::release);
        entries.clear();
        prune = false;
    }
}
