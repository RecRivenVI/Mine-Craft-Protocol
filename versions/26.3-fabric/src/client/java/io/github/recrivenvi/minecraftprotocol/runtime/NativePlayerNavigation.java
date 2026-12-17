package io.github.recrivenvi.minecraftprotocol.runtime;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import io.github.recrivenvi.minecraftprotocol.core.NativeSurface;
import io.github.recrivenvi.minecraftprotocol.core.PlayerWalk;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.NativePosition;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.HitResult;

/** Supplies the loaded terrain and effective bindings used by the routed walking skill. */
final class NativePlayerNavigation extends WalkNodeEvaluator {
    private NativePlayerNavigation() {}

    static PlayerWalk.Terrain terrain(Minecraft client) {
        requireMovementSurface(client);
        var origin = client.player.blockPosition();
        Set<NativePosition> walkable = new HashSet<>();
        for (int x = -PlayerWalk.RADIUS; x <= PlayerWalk.RADIUS; x++) {
            for (int z = -PlayerWalk.RADIUS; z <= PlayerWalk.RADIUS; z++) {
                for (int y = -PlayerWalk.HEIGHT; y <= PlayerWalk.HEIGHT; y++) {
                    var candidate = origin.offset(x, y, z);
                    if (standable(client.level, candidate)) walkable.add(coordinates(candidate));
                }
            }
        }
        return new PlayerWalk.Terrain(coordinates(origin), Set.copyOf(walkable), context(client));
    }

    static NativePosition entity(Minecraft client, UUID uuid) {
        requireMovementSurface(client);
        var nearby =
                client.level.getEntities(
                        client.player,
                        client.player
                                .getBoundingBox()
                                .inflate(PlayerWalk.RADIUS, PlayerWalk.HEIGHT, PlayerWalk.RADIUS),
                        entity -> entity.getUUID().equals(uuid) && entity.isAlive());
        if (nearby.isEmpty())
            throw NativeSurface.expired("The entity left the loaded navigation sample");
        return coordinates(nearby.getFirst().blockPosition());
    }

    static PlayerWalk.Pickup pickup(Minecraft client, UUID uuid, String item) {
        requireMovementSurface(client);
        var player = client.player;
        var candidates =
                client.level.getEntitiesOfClass(
                        ItemEntity.class,
                        player.getBoundingBox()
                                .inflate(PlayerWalk.RADIUS, PlayerWalk.HEIGHT, PlayerWalk.RADIUS),
                        candidate -> candidate.isAlive() && candidate.getUUID().equals(uuid));
        var drop = candidates.isEmpty() ? null : candidates.get(0);
        if (item == null && drop == null)
            throw NativeSurface.expired("The item entity is not loaded");
        String id =
                item == null
                        ? BuiltInRegistries.ITEM.getKey(drop.getItem().getItem()).toString()
                        : item;
        int remaining = drop == null ? 0 : drop.getItem().getCount();
        if (drop != null
                && !BuiltInRegistries.ITEM.getKey(drop.getItem().getItem()).toString().equals(id))
            throw NativeSurface.expired("The native dropped stack changed");
        var inventory = player.getInventory();
        int count = 0;
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            var stack = inventory.getItem(i);
            if (BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(id))
                count += stack.getCount();
        }
        return new PlayerWalk.Pickup(context(client), id, count, remaining);
    }

    static JsonObject find(Minecraft client, String blockId, String entityType) {
        requireMovementSurface(client);
        if ((blockId == null) == (entityType == null))
            throw NativeSurface.unsupported(
                    "Specify exactly one native block or entity registry ID");
        var id = Identifier.tryParse(blockId == null ? entityType : blockId);
        if (id == null) throw NativeSurface.unsupported("Invalid native registry ID");
        BlockPos origin = client.player.blockPosition();
        BlockPos found;
        String uuid = null;
        if (blockId != null) {
            var block =
                    BuiltInRegistries.BLOCK
                            .getOptional(id)
                            .orElseThrow(
                                    () -> NativeSurface.unsupported("Unknown block registry ID"));
            var min = origin.offset(-PlayerWalk.RADIUS, -PlayerWalk.HEIGHT, -PlayerWalk.RADIUS);
            var max = origin.offset(PlayerWalk.RADIUS, PlayerWalk.HEIGHT, PlayerWalk.RADIUS);
            found =
                    BlockPos.betweenClosedStream(min, max)
                            .filter(
                                    pos ->
                                            client.level.hasChunkAt(pos)
                                                    && client.level.getBlockState(pos).is(block))
                            .map(BlockPos::immutable)
                            .min(java.util.Comparator.comparingInt(origin::distManhattan))
                            .orElseThrow(
                                    () ->
                                            NativeSurface.expired(
                                                    "No matching block in the loaded sample"));
        } else {
            var type =
                    BuiltInRegistries.ENTITY_TYPE
                            .getOptional(id)
                            .orElseThrow(
                                    () ->
                                            NativeSurface.unsupported(
                                                    "Unknown entity type registry ID"));
            var entity =
                    client
                            .level
                            .getEntities(
                                    client.player,
                                    client.player
                                            .getBoundingBox()
                                            .inflate(
                                                    PlayerWalk.RADIUS,
                                                    PlayerWalk.HEIGHT,
                                                    PlayerWalk.RADIUS),
                                    candidate -> candidate.isAlive() && candidate.getType() == type)
                            .stream()
                            .min(java.util.Comparator.comparingDouble(client.player::distanceToSqr))
                            .orElseThrow(
                                    () ->
                                            NativeSurface.expired(
                                                    "No matching entity in the loaded sample"));
            found = entity.blockPosition();
            uuid = entity.getUUID().toString();
        }
        var result = new JsonObject();
        result.addProperty("id", id.toString());
        if (uuid != null) result.addProperty("uuid", uuid);
        result.addProperty("dimension", client.level.dimension().identifier().toString());
        result.addProperty("x", found.getX());
        result.addProperty("y", found.getY());
        result.addProperty("z", found.getZ());
        return result;
    }

    static PlayerWalk.FoodUse foodUse(Minecraft client) {
        requireMovementSurface(client);
        var player = client.player;
        var stack = player.getMainHandItem();
        var binding =
                ((io.github.recrivenvi.minecraftprotocol.mixin.KeyBindingUiAccessor)
                                client.options.keyUse)
                        .mineCraftProtocol$key();
        boolean mouse = binding.getType() == InputConstants.Type.MOUSE;
        boolean ready =
                (mouse || binding.getType() == InputConstants.Type.KEYBOARD)
                        && binding.getValue() >= 0
                        && !player.isUsingItem()
                        && client.hitResult != null
                        && client.hitResult.getType() == HitResult.Type.MISS
                        && stack.has(DataComponents.FOOD);
        return new PlayerWalk.FoodUse(
                context(client),
                BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(),
                stack.getCount(),
                player.getFoodData().getFoodLevel(),
                ready,
                player.isUsingItem(),
                mouse,
                binding.getValue());
    }

    static PlayerWalk.Pose pose(Minecraft client, NativePosition next) {
        requireMovementSurface(client);
        var player = client.player;
        boolean safe = standable(client.level, new BlockPos(next.x(), next.y(), next.z()));
        return new PlayerWalk.Pose(
                player.getX(),
                player.getY(),
                player.getZ(),
                player.getYRot(),
                client.options.sensitivity().get(),
                keyboard(client.options.keyUp),
                keyboard(client.options.keyJump),
                player.onGround(),
                safe,
                context(client));
    }

    private static int keyboard(KeyMapping mapping) {
        var binding =
                ((io.github.recrivenvi.minecraftprotocol.mixin.KeyBindingUiAccessor) mapping)
                        .mineCraftProtocol$key();
        if (binding.getType() != InputConstants.Type.KEYBOARD || binding.getValue() < 0)
            throw NativeSurface.unsupported(
                    "Navigation requires a keyboard binding for " + mapping.getName());
        return binding.getValue();
    }

    private static String context(Minecraft client) {
        return System.identityHashCode(client.level) + ":" + System.identityHashCode(client.player);
    }

    private static void requireMovementSurface(Minecraft client) {
        if (client.player == null
                || client.level == null
                || client.gui.screen() != null
                || client.player.isPassenger()
                || client.player.getAbilities().flying
                || client.player.isInWater()
                || client.player.isFallFlying())
            throw NativeSurface.unsupported(
                    "Walk requires a player on the loaded ground movement surface");
    }

    private static boolean standable(ClientLevel level, BlockPos foot) {
        if (!level.hasChunkAt(foot)
                || level.isOutsideBuildHeight(foot.below())
                || level.isOutsideBuildHeight(foot.above())) return false;
        return getPathTypeFromState(level, foot) == PathType.OPEN
                && getPathTypeFromState(level, foot.above()) == PathType.OPEN
                && level.getBlockState(foot.below()).isFaceSturdy(level, foot.below(), Direction.UP)
                && getPathTypeFromState(level, foot.below()) == PathType.BLOCKED;
    }

    private static NativePosition coordinates(BlockPos pos) {
        return new NativePosition(pos.getX(), pos.getY(), pos.getZ());
    }
}
