package io.github.recrivenvi.minecraftprotocol.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.serialization.JsonOps;
import io.github.recrivenvi.minecraftprotocol.core.NativeSurface;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.storage.TagValueOutput;

/** Native server owner-thread adapter for the protocol world sample. */
public final class NativeMinecraftWorld {
    private NativeMinecraftWorld() {}

    public static <T> CompletableFuture<T> onServer(MinecraftServer server, Supplier<T> body) {
        if (server == null)
            return CompletableFuture.failedFuture(
                    NativeSurface.unsupported("No owned Minecraft server is attached"));
        var result = new CompletableFuture<T>();
        server.execute(
                () -> {
                    if (result.isDone()) return;
                    try {
                        result.complete(body.get());
                    } catch (Throwable failure) {
                        result.completeExceptionally(failure);
                    }
                });
        return result;
    }

    public static NativeSurface.Snapshot inspect(
            MinecraftServer server, NativeReadKind kind, NativeIdentity target) {
        if (kind == NativeReadKind.SCREEN)
            throw NativeSurface.unsupported("A dedicated world cannot produce a client screen");
        ServerLevel level = level(server, target);
        String dimension = level.dimension().identifier().toString();
        if (kind == NativeReadKind.REGISTRY) return registry(level, target);
        if (kind == NativeReadKind.ENVIRONMENT)
            return NativeWorldEnvironment.inspect(server, level, target);
        if (kind == NativeReadKind.TICKS)
            return NativeWorldDiagnostics.ticks(level, position(target));
        if (kind == NativeReadKind.BRAIN) return NativeWorldDiagnostics.brain(level, uuid(target));
        NativeObject object;
        String key;
        switch (kind) {
            case BLOCK -> {
                BlockPos pos = position(target);
                return block(level, target, pos);
            }
            case BLOCK_ENTITY -> {
                BlockPos pos = position(target);
                if (!level.hasChunkAt(pos) || level.isOutsideBuildHeight(pos))
                    throw NativeSurface.unsupported(
                            "The selected block entity is outside the loaded world");
                var blockEntity = level.getBlockEntity(pos);
                if (blockEntity == null)
                    throw NativeSurface.expired("The selected block entity no longer exists");
                var id =
                        BuiltInRegistries.BLOCK_ENTITY_TYPE
                                .getKey(blockEntity.getType())
                                .toString();
                var identity =
                        new NativeIdentity(
                                "minecraft:block_entity_type",
                                id,
                                null,
                                dimension,
                                nativePosition(pos),
                                null);
                object =
                        object(
                                level,
                                identity,
                                level.getBlockState(pos).getBlock().getName(),
                                id,
                                NbtOps.INSTANCE.convertTo(
                                        JsonOps.INSTANCE,
                                        blockEntity.saveWithFullMetadata(level.registryAccess())),
                                null,
                                null);
                key = "block-entity:" + dimension + ":" + pos.asLong();
            }
            case ITEM -> {
                ItemStack stack;
                if (target.uuid() != null) {
                    var entity = level.getEntity(uuid(target));
                    if (!(entity instanceof LivingEntity living))
                        throw NativeSurface.expired("The item owner is no longer present");
                    stack = living.getMainHandItem();
                    key = "mainhand:" + dimension + ":" + entity.getUUID();
                } else {
                    Identifier id = location(target.id());
                    var item =
                            BuiltInRegistries.ITEM
                                    .getOptional(id)
                                    .orElseThrow(
                                            () ->
                                                    NativeSurface.unsupported(
                                                            "Unknown item registry ID"));
                    stack = item.getDefaultInstance();
                    key = "item:" + id;
                }
                var id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                var identity =
                        new NativeIdentity(
                                "minecraft:item",
                                id,
                                target.uuid(),
                                dimension,
                                null,
                                target.uuid() == null ? null : "mainhand");
                var content =
                        ItemStack.OPTIONAL_CODEC
                                .encodeStart(
                                        level.registryAccess()
                                                .createSerializationContext(JsonOps.INSTANCE),
                                        stack)
                                .getOrThrow();
                object =
                        object(
                                level,
                                identity,
                                stack.getHoverName(),
                                id,
                                content,
                                stack.getCount(),
                                stack.getDamageValue());
            }
            case ENTITY -> {
                var entity = level.getEntity(uuid(target));
                if (entity == null)
                    throw NativeSurface.expired("The selected entity is no longer present");
                var id = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
                var identity =
                        new NativeIdentity(
                                "minecraft:entity_type",
                                id,
                                entity.getUUID().toString(),
                                dimension,
                                nativePosition(entity.blockPosition()),
                                null);
                var output =
                        TagValueOutput.createWithContext(
                                ProblemReporter.DISCARDING, level.registryAccess());
                entity.saveWithoutId(output);
                var tag = output.buildResult();
                object =
                        object(
                                level,
                                identity,
                                entity.getDisplayName(),
                                id,
                                NbtOps.INSTANCE.convertTo(JsonOps.INSTANCE, tag),
                                null,
                                null);
                key = "entity:" + dimension + ":" + entity.getUUID();
            }
            default ->
                    throw NativeSurface.unsupported(
                            "A dedicated world cannot produce a client screen");
        }
        return new NativeSurface.Snapshot(
                key, Integer.toHexString(System.identityHashCode(level)), List.of(object));
    }

    static NativeSurface.Snapshot block(Level level, NativeIdentity target) {
        return block(level, target, position(target));
    }

    private static NativeSurface.Snapshot block(Level level, NativeIdentity target, BlockPos pos) {
        String dimension = level.dimension().identifier().toString();
        if (target.dimension() != null && !dimension.equals(target.dimension()))
            throw NativeSurface.expired("The selected dimension is no longer current");
        if (!level.hasChunkAt(pos) || level.isOutsideBuildHeight(pos))
            throw NativeSurface.unsupported("The selected block is outside the loaded world");
        var state = level.getBlockState(pos);
        var id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        var identity =
                new NativeIdentity(
                        "minecraft:block", id, null, dimension, nativePosition(pos), null);
        var object =
                object(
                        level,
                        identity,
                        state.getBlock().getName(),
                        id,
                        new JsonPrimitive(BlockStateParser.serialize(state)),
                        null,
                        null);
        return new NativeSurface.Snapshot(
                "block:" + dimension + ":" + pos.asLong(),
                Integer.toHexString(System.identityHashCode(level)),
                List.of(object));
    }

    static NativeSurface.Snapshot registry(Level level, NativeIdentity target) {
        Identifier id = location(target.registry());
        Registry<?> values =
                level.registryAccess().lookup(ResourceKey.createRegistryKey(id)).orElse(null);
        if (values == null) values = BuiltInRegistries.REGISTRY.getOptional(id).orElse(null);
        if (values == null) throw NativeSurface.unsupported("Unknown native registry");
        var ordered =
                registryKeys(values, target.id()).stream()
                        .sorted(java.util.Comparator.comparing(entry -> entry.getKey().toString()))
                        .toList();
        List<NativeObject> objects = new ArrayList<>(ordered.size());
        for (var entry : ordered) {
            String key = entry.getKey().toString();
            Object value = entry.getValue();
            Component text =
                    value instanceof Block block
                            ? block.getName()
                            : value instanceof Item item
                                    ? item.getDefaultInstance().getHoverName()
                                    : value instanceof EntityType<?> entity
                                            ? entity.getDescription()
                                            : null;
            var name =
                    new NativeName(
                            text == null ? null : component(level.registryAccess(), text),
                            text == null ? null : text.getString(),
                            key,
                            id.toString(),
                            text == null ? List.of("display") : List.of());
            var identity = new NativeIdentity(id.toString(), key, null, null, null, null);
            objects.add(
                    new NativeObject(
                            identity,
                            name,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            List.of(),
                            new JsonPrimitive(key),
                            null,
                            null));
        }
        return new NativeSurface.Snapshot(
                "registry:" + id + ":" + target.id(),
                Integer.toHexString(System.identityHashCode(values)),
                List.copyOf(objects));
    }

    private static <T> List<java.util.Map.Entry<Identifier, T>> registryKeys(
            Registry<T> registry, String query) {
        if (query != null && query.startsWith("#")) {
            var tag = TagKey.create(registry.key(), location(query.substring(1)));
            var members =
                    registry.get(tag)
                            .orElseThrow(
                                    () -> NativeSurface.unsupported("Unknown native registry tag"));
            return members.stream()
                    .map(
                            holder ->
                                    java.util.Map.entry(
                                            holder.unwrapKey().orElseThrow().identifier(),
                                            holder.value()))
                    .toList();
        }
        if (query != null) {
            Identifier id = location(query);
            var value =
                    registry.getOptional(id)
                            .orElseThrow(
                                    () -> NativeSurface.unsupported("Unknown native registry ID"));
            return List.of(java.util.Map.entry(id, value));
        }
        return registry.entrySet().stream()
                .map(entry -> java.util.Map.entry(entry.getKey().identifier(), entry.getValue()))
                .toList();
    }

    public static NativeCommandReceipt command(
            MinecraftServer server,
            NativeCommandRequest request,
            Consumer<NativeSurface.Snapshot> check) {
        ServerLevel level = level(server, request.resource());
        if (request.direct() != null) return direct(server, level, request, check);
        CommandSourceStack base = server.createCommandSourceStack().withLevel(level);
        List<JsonElement> feedback = new ArrayList<>();
        var source =
                new CommandSource() {
                    @Override
                    public void sendSystemMessage(Component text) {
                        feedback.add(component(level.registryAccess(), text));
                    }

                    @Override
                    public boolean acceptsSuccess() {
                        return true;
                    }

                    @Override
                    public boolean acceptsFailure() {
                        return true;
                    }

                    @Override
                    public boolean shouldInformAdmins() {
                        return true;
                    }
                };
        int[] count = {0};
        boolean[] success = {false};
        var agent =
                new CommandSourceStack(
                                source,
                                base.getPosition(),
                                base.getRotation(),
                                level,
                                base.permissions(),
                                "Agent",
                                Component.literal("Agent"),
                                server,
                                null)
                        .withCallback(
                                (ok, value) -> {
                                    if (ok) {
                                        count[0] += value;
                                        success[0] = true;
                                    }
                                });
        String command =
                request.command().startsWith("/")
                        ? request.command().substring(1)
                        : request.command();
        var commands = server.getCommands();
        var parsed = commands.getDispatcher().parse(command, agent);
        try {
            var invalid = Commands.getParseException(parsed);
            if (invalid != null) throw invalid;
            var context = parsed.getContext().build(command);
            if (context.getNodes().isEmpty())
                throw NativeSurface.unsupported("Empty native command");
            String root = context.getNodes().getFirst().getNode().getName();
            boolean matches =
                    switch (root) {
                        case "setblock" ->
                                request.kind() == NativeReadKind.BLOCK
                                        && BlockPosArgument.getBlockPos(context, "pos")
                                                .equals(position(request.resource()));
                        case "summon" ->
                                request.kind() == NativeReadKind.BLOCK
                                        && BlockPos.containing(Vec3Argument.getVec3(context, "pos"))
                                                .equals(position(request.resource()));
                        case "give" -> {
                            var players = EntityArgument.getPlayers(context, "targets");
                            yield request.kind() == NativeReadKind.ENTITY
                                    && players.size() == 1
                                    && players.iterator()
                                            .next()
                                            .getUUID()
                                            .equals(uuid(request.resource()));
                        }
                        case "effect", "kill", "tp", "teleport" ->
                                request.kind() == NativeReadKind.ENTITY
                                        && singleEntity(
                                                EntityArgument.getEntities(context, "targets"),
                                                uuid(request.resource()));
                        case "attribute" ->
                                request.kind() == NativeReadKind.ENTITY
                                        && EntityArgument.getEntity(context, "target")
                                                .getUUID()
                                                .equals(uuid(request.resource()));
                        case "ride" ->
                                request.kind() == NativeReadKind.ENTITY
                                        && EntityArgument.getEntity(context, "target")
                                                .getUUID()
                                                .equals(uuid(request.resource()));
                        case "experience", "xp" ->
                                request.kind() == NativeReadKind.ENTITY
                                        && context.getNodes().size() >= 2
                                        && !context.getNodes()
                                                .get(1)
                                                .getNode()
                                                .getName()
                                                .equals("query")
                                        && singleEntity(
                                                EntityArgument.getPlayers(context, "targets"),
                                                uuid(request.resource()));
                        case "time", "weather", "gamerule" ->
                                request.kind() == NativeReadKind.ENVIRONMENT
                                        && NativeWorldEnvironment.matches(
                                                root, context, request.resource());
                        default -> false;
                    };
            if (!matches)
                throw NativeSurface.unsupported(
                        "The command does not match the revision-checked world resource");
            check.accept(inspect(server, request.kind(), request.resource()));
            commands.performCommand(parsed, command);
        } catch (CommandSyntaxException failure) {
            Component message = ComponentUtils.fromMessage(failure.getRawMessage());
            throw new NativeSurface.Failure(
                    NativeErrorKind.UNSUPPORTED,
                    message.getString(),
                    component(level.registryAccess(), message));
        } catch (IllegalArgumentException missingArgument) {
            throw NativeSurface.unsupported(
                    "The native command does not explicitly address the observed resource");
        }
        if (!success[0] && !feedback.isEmpty())
            throw new NativeSurface.Failure(
                    NativeErrorKind.UNSUPPORTED,
                    "Minecraft rejected the command",
                    feedback.getFirst());
        return new NativeCommandReceipt(
                "Agent",
                null,
                "executed",
                count[0],
                List.copyOf(feedback),
                server.getServerVersion());
    }

    private static NativeCommandReceipt direct(
            MinecraftServer server,
            ServerLevel level,
            NativeCommandRequest request,
            Consumer<NativeSurface.Snapshot> check) {
        var edit = request.direct();
        var entity = level.getEntity(uuid(request.resource()));
        if (entity == null) throw NativeSurface.expired("The selected entity is no longer present");
        if (edit.health() != null
                && (!(entity instanceof LivingEntity living)
                        || edit.health() > living.getMaxHealth()))
            throw NativeSurface.unsupported("Health exceeds the entity's native range");
        if (edit.food() != null && !(entity instanceof net.minecraft.server.level.ServerPlayer))
            throw NativeSurface.unsupported("The native entity has no player food state");
        var velocity = edit.velocity();
        if (velocity != null
                && (Math.abs(velocity.x()) > 3.9
                        || Math.abs(velocity.y()) > 3.9
                        || Math.abs(velocity.z()) > 3.9))
            throw new NativeSurface.Failure(
                    NativeErrorKind.LIMIT_EXCEEDED,
                    "Velocity would exceed the native motion packet range");
        check.accept(inspect(server, NativeReadKind.ENTITY, request.resource()));
        if (edit.health() != null) ((LivingEntity) entity).setHealth(edit.health().floatValue());
        if (edit.food() != null)
            ((net.minecraft.server.level.ServerPlayer) entity)
                    .getFoodData()
                    .setFoodLevel(edit.food());
        if (velocity != null) {
            entity.setDeltaMovement(velocity.x(), velocity.y(), velocity.z());
            if (entity instanceof net.minecraft.server.level.ServerPlayer player)
                player.connection.send(
                        new net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket(
                                player));
        }
        return new NativeCommandReceipt(
                "Agent", null, "applied", null, List.of(), server.getServerVersion());
    }

    private static boolean singleEntity(
            java.util.Collection<? extends net.minecraft.world.entity.Entity> entities, UUID uuid) {
        return entities.size() == 1 && entities.iterator().next().getUUID().equals(uuid);
    }

    public static JsonElement component(HolderLookup.Provider registries, Component text) {
        return ComponentSerialization.CODEC
                .encodeStart(registries.createSerializationContext(JsonOps.INSTANCE), text)
                .getOrThrow();
    }

    private static NativeObject object(
            Level level,
            NativeIdentity identity,
            Component text,
            String internal,
            JsonElement content,
            Integer count,
            Integer damage) {
        NativeName name =
                new NativeName(
                        component(level.registryAccess(), text),
                        text.getString(),
                        internal,
                        identity.registry(),
                        List.of());
        return new NativeObject(
                identity, name, null, null, null, null, null, null, List.of(), content, count,
                damage);
    }

    private static ServerLevel level(MinecraftServer server, NativeIdentity target) {
        if (target.dimension() == null) return server.overworld();
        ServerLevel level =
                server.getLevel(
                        ResourceKey.create(Registries.DIMENSION, location(target.dimension())));
        if (level == null) throw NativeSurface.unsupported("Unknown loaded dimension");
        return level;
    }

    private static BlockPos position(NativeIdentity target) {
        NativePosition p = target.position();
        if (p == null || p.x() == null || p.y() == null || p.z() == null)
            throw NativeSurface.unsupported("Native block lookup requires x, y and z");
        return new BlockPos(p.x(), p.y(), p.z());
    }

    private static NativePosition nativePosition(BlockPos pos) {
        return new NativePosition(pos.getX(), pos.getY(), pos.getZ());
    }

    private static UUID uuid(NativeIdentity target) {
        if (target.uuid() == null) throw NativeSurface.unsupported("Entity lookup requires a UUID");
        return UUID.fromString(target.uuid());
    }

    private static Identifier location(String value) {
        if (value == null) throw NativeSurface.unsupported("Missing native registry ID");
        return Identifier.parse(value);
    }
}
