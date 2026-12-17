package io.github.recrivenvi.minecraftprotocol.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.mojang.serialization.JsonOps;
import io.github.recrivenvi.minecraftprotocol.core.NativeSurface;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.ticks.SavedTick;

final class NativeWorldDiagnostics {
    private NativeWorldDiagnostics() {}

    static NativeSurface.Snapshot ticks(ServerLevel level, BlockPos at) {
        int chunkX = at.getX() >> 4, chunkZ = at.getZ() >> 4;
        var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null)
            throw NativeSurface.unsupported("The native scheduled tick chunk is not loaded");
        long now = level.getGameTime();
        var ticks = chunk.getTicksForSerialization(now);
        List<NativeObject> objects = new ArrayList<>();
        append(level, "minecraft:block", BuiltInRegistries.BLOCK, ticks.blocks(), objects);
        append(level, "minecraft:fluid", BuiltInRegistries.FLUID, ticks.fluids(), objects);
        return new NativeSurface.Snapshot(
                "ticks:" + level.dimension().identifier() + ":" + chunkX + ":" + chunkZ,
                lifetime(chunk),
                List.copyOf(objects),
                tickRevision(objects, now));
    }

    private static JsonArray tickRevision(List<NativeObject> objects, long now) {
        var revision = new JsonArray();
        for (var object : objects) {
            var packed = object.content().getAsJsonObject().deepCopy();
            packed.addProperty("t", now + packed.get("t").getAsLong());
            packed.addProperty("registry", object.identity().registry());
            revision.add(packed);
        }
        return revision;
    }

    private static <T> void append(
            ServerLevel level,
            String registry,
            Registry<T> types,
            List<SavedTick<T>> ticks,
            List<NativeObject> objects) {
        var codec = SavedTick.codec(types.byNameCodec());
        for (int i = 0; i < ticks.size(); i++) {
            var tick = ticks.get(i);
            String id = types.getKey(tick.type()).toString();
            var pos = tick.pos();
            var identity =
                    new NativeIdentity(
                            registry,
                            id,
                            null,
                            level.dimension().identifier().toString(),
                            new NativePosition(pos.getX(), pos.getY(), pos.getZ()),
                            registry + "/scheduled-tick/" + i);
            objects.add(
                    object(identity, id, codec.encodeStart(JsonOps.INSTANCE, tick).getOrThrow()));
        }
    }

    static NativeSurface.Snapshot brain(ServerLevel level, UUID uuid) {
        if (!(level.getEntity(uuid) instanceof LivingEntity living))
            throw NativeSurface.expired("The native living entity no longer exists");
        var brain = living.getBrain();
        var value =
                Brain.Packed.CODEC
                        .encodeStart(
                                level.registryAccess().createSerializationContext(JsonOps.INSTANCE),
                                brain.pack())
                        .result()
                        .orElseThrow(
                                () ->
                                        NativeSurface.unsupported(
                                                "The native Brain could not be serialized"));
        var identity =
                new NativeIdentity(
                        "minecraft:entity_type",
                        BuiltInRegistries.ENTITY_TYPE.getKey(living.getType()).toString(),
                        uuid.toString(),
                        level.dimension().identifier().toString(),
                        null,
                        null);
        return new NativeSurface.Snapshot(
                "brain:" + level.dimension().identifier() + ":" + uuid,
                lifetime(living),
                List.of(object(identity, brain.getClass().getName(), value)));
    }

    private static NativeObject object(NativeIdentity identity, String name, JsonElement value) {
        return new NativeObject(
                identity,
                new NativeName(null, null, name, null, List.of("display", "kind")),
                null,
                null,
                null,
                null,
                null,
                null,
                List.of(),
                value,
                null,
                null);
    }

    private static String lifetime(Object owner) {
        return Integer.toHexString(System.identityHashCode(owner));
    }
}
