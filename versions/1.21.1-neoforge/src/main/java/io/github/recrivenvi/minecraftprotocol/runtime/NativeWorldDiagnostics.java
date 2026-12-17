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
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;

final class NativeWorldDiagnostics {
    private NativeWorldDiagnostics() {}

    static NativeSurface.Snapshot ticks(ServerLevel level, BlockPos at) {
        int chunkX = at.getX() >> 4, chunkZ = at.getZ() >> 4;
        var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null)
            throw NativeSurface.unsupported("The native scheduled tick chunk is not loaded");
        var ticks = chunk.getTicksForSerialization();
        List<NativeObject> objects = new ArrayList<>();
        long now = level.getGameTime();
        append(
                level,
                "minecraft:block",
                (ListTag)
                        ticks.blocks()
                                .save(
                                        now,
                                        block -> BuiltInRegistries.BLOCK.getKey(block).toString()),
                objects);
        append(
                level,
                "minecraft:fluid",
                (ListTag)
                        ticks.fluids()
                                .save(
                                        now,
                                        fluid -> BuiltInRegistries.FLUID.getKey(fluid).toString()),
                objects);
        return new NativeSurface.Snapshot(
                "ticks:" + level.dimension().location() + ":" + chunkX + ":" + chunkZ,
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

    private static void append(
            ServerLevel level, String registry, ListTag ticks, List<NativeObject> objects) {
        for (int i = 0; i < ticks.size(); i++) {
            var tick = ticks.getCompound(i);
            String id = tick.getString("i");
            var position = new NativePosition(tick.getInt("x"), tick.getInt("y"), tick.getInt("z"));
            var identity =
                    new NativeIdentity(
                            registry,
                            id,
                            null,
                            level.dimension().location().toString(),
                            position,
                            registry + "/scheduled-tick/" + i);
            objects.add(object(identity, id, NbtOps.INSTANCE.convertTo(JsonOps.INSTANCE, tick)));
        }
    }

    static NativeSurface.Snapshot brain(ServerLevel level, UUID uuid) {
        if (!(level.getEntity(uuid) instanceof LivingEntity living))
            throw NativeSurface.expired("The native living entity no longer exists");
        var brain = living.getBrain();
        var value =
                brain.serializeStart(
                                level.registryAccess().createSerializationContext(JsonOps.INSTANCE))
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
                        level.dimension().location().toString(),
                        null,
                        null);
        return new NativeSurface.Snapshot(
                "brain:" + level.dimension().location() + ":" + uuid,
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
