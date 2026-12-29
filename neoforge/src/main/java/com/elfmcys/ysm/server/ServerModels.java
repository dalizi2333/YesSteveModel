package com.elfmcys.ysm.server;

import dev.engine_room.flywheel.api.asset.ServerAssetPacks;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;

/** Common setup only. No client, graphics or native classes on a dedicated server. */
@Mod("ysm")
public final class ServerModels {
    public ServerModels() {
        if (ModList.get().isLoaded("flywheel")) {
            ServerAssetPacks.register("ysm", "ysm.json", "ysm-cubes-1", true,
                inputs -> new AvatarCompiler(inputs).compile());
        }
    }
}
