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

final class NativeWorldEnvironment {
    private NativeWorldEnvironment() {}

    static NativeSurface.Snapshot inspect(
            MinecraftServer server, ServerLevel level, NativeIdentity target) {
        String handle = target.handle();
        if (handle == null) throw NativeSurface.unsupported("An environment surface is required");
        return switch (handle) {
            case "time" -> {
                var clock =
                        level.dimensionType()
                                .defaultClock()
                                .orElseThrow(
                                        () ->
                                                NativeSurface.unsupported(
                                                        "The native dimension has no default clock"));
                String id = clock.unwrapKey().orElseThrow().identifier().toString();
                if (target.id() != null && !id.equals(target.id()))
                    throw NativeSurface.unsupported(
                            "Time addresses the native default clock in this dimension");
                var instance =
                        ((io.github.recrivenvi.minecraftprotocol.mixin.ClockManagerAccessor)
                                        server.clockManager())
                                .minecraftProtocol$clocks()
                                .get(clock);
                yield snapshot(
                        "time",
                        id,
                        level,
                        List.of(
                                field(
                                        "time",
                                        id,
                                        level,
                                        new JsonPrimitive(
                                                server.clockManager().getTotalTicks(clock)))),
                        new JsonPrimitive(EnvironmentControlRevisions.time(instance)));
            }
            case "weather" -> {
                var owner = server.overworld();
                if (level != owner)
                    throw NativeSurface.unsupported("Weather addresses the native server weather");
                var data = server.getWeatherData();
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
                revision.add(EnvironmentControlRevisions.weather(server));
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
        var rules = level.getGameRules();
        var rule =
                rules.availableRules()
                        .filter(candidate -> candidate.getIdentifier().toString().equals(id))
                        .findFirst()
                        .orElseThrow(() -> NativeSurface.unsupported("Unknown native game rule"));
        Object value = rules.get(rule);
        if (value instanceof Boolean flag) return new JsonPrimitive(flag);
        if (value instanceof Number number) return new JsonPrimitive(number);
        return new JsonPrimitive(rules.getAsString(rule));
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
                        null, id, null, level.dimension().identifier().toString(), null, surface);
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
                "environment:" + owner.dimension().identifier() + ":" + surface + ":" + id,
                Integer.toHexString(System.identityHashCode(owner)),
                objects,
                version);
    }
}
