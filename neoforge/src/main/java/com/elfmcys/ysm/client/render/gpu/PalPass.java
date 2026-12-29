package com.elfmcys.ysm.client.render.gpu;

import com.mojang.logging.LogUtils;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.neoforged.fml.ModList;

/** Optional PAL bridge. No animation evaluation, tick or sampled skeleton crosses the module boundary. */
final class PalPass {
    enum Mode { VANILLA, ANIMATED, FIRST_PERSON }

    private static final String MOD = "player_animation_library";
    private static PalPass bridge = link();

    private final Class<?> state;
    private final MethodHandle firstPerson, manager, active;

    private PalPass() throws ReflectiveOperationException {
        var lookup = MethodHandles.publicLookup();
        var loader = PalPass.class.getClassLoader();
        state = Class.forName("com.zigythebird.playeranim.accessors.IAvatarAnimationState", false, loader);
        var type = Class.forName("com.zigythebird.playeranim.animation.AvatarAnimManager", false, loader);
        firstPerson = lookup.findVirtual(state, "playerAnimLib$isFirstPersonPass", MethodType.methodType(boolean.class))
            .asType(MethodType.methodType(boolean.class, AvatarRenderState.class));
        manager = lookup.findVirtual(state, "playerAnimLib$getAnimManager", MethodType.methodType(type))
            .asType(MethodType.methodType(Object.class, AvatarRenderState.class));
        active = lookup.findVirtual(type, "isActive", MethodType.methodType(boolean.class))
            .asType(MethodType.methodType(boolean.class, Object.class));
    }

    private static PalPass link() {
        if (!ModList.get().isLoaded(MOD)) return null;
        try {
            return new PalPass();
        } catch (ReflectiveOperationException | LinkageError | RuntimeException failure) {
            LogUtils.getLogger().warn("Unable to link PAL player state. Keeping normal player rendering", failure);
            return null;
        }
    }

    static Mode mode(AvatarRenderState avatar) {
        var access = bridge;
        if (access == null || !access.state.isInstance(avatar)) return Mode.VANILLA;
        try {
            // PAL can render a first-person pass even while fading out. Never replace it with a complete body.
            if ((boolean)access.firstPerson.invokeExact(avatar)) return Mode.FIRST_PERSON;
            var controller = (Object)access.manager.invokeExact(avatar);
            return controller != null && (boolean)access.active.invokeExact(controller) ? Mode.ANIMATED : Mode.VANILLA;
        } catch (Throwable failure) {
            if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
            bridge = null;
            LogUtils.getLogger().warn("PAL state unavailable. Disabling PAL pose capture for this run", failure);
            return Mode.VANILLA;
        }
    }
}
