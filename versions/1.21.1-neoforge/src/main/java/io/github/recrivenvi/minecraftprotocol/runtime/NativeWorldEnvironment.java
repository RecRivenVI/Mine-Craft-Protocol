package io.github.recrivenvi.minecraftprotocol.runtime;

import com.google.gson.JsonPrimitive;
import com.mojang.brigadier.context.CommandContext;
import io.github.recrivenvi.minecraftprotocol.core.EnvironmentControlRevisions;
import io.github.recrivenvi.minecraftprotocol.core.NativeSurface;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.NativeIdentity;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.NativeName;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.NativeObject;
import java.util.List;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.storage.ServerLevelData;

final class NativeWorldEnvironment {
    private NativeWorldEnvironment() {}

    static NativeSurface.Snapshot inspect(
            MinecraftServer server, ServerLevel level, NativeIdentity target) {
        String handle = target.handle();
        if (handle == null) throw NativeSurface.unsupported("An environment surface is required");
        return switch (handle) {
            case "time" -> {
                var clock = server.overworld();
                if (level != clock)
                    throw NativeSurface.unsupported("Time addresses the native server clock");
                yield snapshot(
                        "time",
                        null,
                        clock,
                        List.of(field("time", null, clock, new JsonPrimitive(clock.getDayTime()))),
                        new JsonPrimitive(EnvironmentControlRevisions.time(clock)));
            }
            case "weather" -> {
                var owner = server.overworld();
                if (level != owner)
                    throw NativeSurface.unsupported("Weather addresses the native server weather");
                var data = (ServerLevelData) owner.getLevelData();
                var fields =
                        List.of(
                                field(
                                        "weather",
                                        "raining",
                                        owner,
                                        new JsonPrimitive(data.isRaining())),
                                field(
                                        "weather",
                                        "thundering",
                                        owner,
                                        new JsonPrimitive(data.isThundering())),
                                field(
                                        "weather",
                                        "rainTime",
                                        owner,
                                        new JsonPrimitive(data.getRainTime())),
                                field(
                                        "weather",
                                        "thunderTime",
                                        owner,
                                        new JsonPrimitive(data.getThunderTime())),
                                field(
                                        "weather",
                                        "clearWeatherTime",
                                        owner,
                                        new JsonPrimitive(data.getClearWeatherTime())));
                var revision = new com.google.gson.JsonArray();
                revision.add(EnvironmentControlRevisions.weather(owner));
                revision.add(data.isRaining());
                revision.add(data.isThundering());
                yield snapshot("weather", null, owner, fields, revision);
            }
            case "gamerule" -> {
                var value = rule(level, target.id());
                yield snapshot(
                        "gamerule",
                        target.id(),
                        level,
                        List.of(field("gamerule", target.id(), level, value)),
                        value);
            }
            default -> throw NativeSurface.unsupported("Unknown native environment surface");
        };
    }

    private static JsonPrimitive rule(ServerLevel level, String id) {
        JsonPrimitive[] found = new JsonPrimitive[1];
        GameRules.visitGameRuleTypes(
                new GameRules.GameRuleTypeVisitor() {
                    @Override
                    public <T extends GameRules.Value<T>> void visit(
                            GameRules.Key<T> key, GameRules.Type<T> type) {
                        if (key.getId().equals(id)) {
                            var value = level.getGameRules().getRule(key);
                            found[0] =
                                    value instanceof GameRules.BooleanValue flag
                                            ? new JsonPrimitive(flag.get())
                                            : value instanceof GameRules.IntegerValue number
                                                    ? new JsonPrimitive(number.get())
                                                    : new JsonPrimitive(value.serialize());
                        }
                    }
                });
        if (found[0] == null) throw NativeSurface.unsupported("Unknown native game rule");
        return found[0];
    }

    static boolean matches(
            String root, CommandContext<CommandSourceStack> context, NativeIdentity target) {
        if (!root.equals(target.handle()) || context.getNodes().size() < 2) return false;
        String operation = context.getNodes().get(1).getNode().getName();
        return switch (root) {
            case "time" -> operation.equals("set") || operation.equals("add");
            case "weather" -> true;
            case "gamerule" -> operation.equals(target.id()) && context.getNodes().size() >= 3;
            default -> false;
        };
    }

    private static NativeObject field(
            String surface, String id, ServerLevel level, JsonPrimitive value) {
        var identity =
                new NativeIdentity(
                        null, id, null, level.dimension().location().toString(), null, surface);
        var name =
                new NativeName(
                        null, null, id == null ? surface : id, null, List.of("display", "kind"));
        return new NativeObject(
                identity, name, null, null, null, null, null, null, List.of(), value, null, null);
    }

    private static NativeSurface.Snapshot snapshot(
            String surface,
            String id,
            ServerLevel owner,
            List<NativeObject> objects,
            com.google.gson.JsonElement version) {
        return new NativeSurface.Snapshot(
                "environment:" + owner.dimension().location() + ":" + surface + ":" + id,
                Integer.toHexString(System.identityHashCode(owner)),
                objects,
                version);
    }
}
