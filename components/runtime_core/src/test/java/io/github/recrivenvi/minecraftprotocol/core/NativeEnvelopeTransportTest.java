package io.github.recrivenvi.minecraftprotocol.core;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.*;
import io.github.recrivenvi.minecraftprotocol.safety.AgentControlSession;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class NativeEnvelopeTransportTest {
    @Test
    void nativeRoutesPreserveContentAndRecheckWorldAndFocusBeforeSideEffects() throws Exception {
        String previous = System.getProperty("minecraft.protocol.scopes");
        System.setProperty(
                "minecraft.protocol.scopes",
                "read,ui,control,debug.world.read,debug.world,command");
        var state = new AtomicReference<>("minecraft:stone");
        var focused = new AtomicInteger();
        var mutations = new AtomicInteger();
        var implementation =
                (RuntimeService)
                        Proxy.newProxyInstance(
                                RuntimeService.class.getClassLoader(),
                                new Class<?>[] {RuntimeService.class},
                                (proxy, method, args) -> {
                                    switch (method.getName()) {
                                        case "nativeRead" -> {
                                            NativeReadRequest request = (NativeReadRequest) args[0];
                                            return CompletableFuture.completedFuture(
                                                    request.kind() == NativeReadKind.SCREEN
                                                            ? screen()
                                                            : block(state.get()));
                                        }
                                        case "nativeCommand" -> {
                                            @SuppressWarnings("unchecked")
                                            var verify = (Consumer<NativeSurface.Snapshot>) args[1];
                                            var work = (AgentControlSession.OperateWork) args[2];
                                            return CompletableFuture.completedFuture(
                                                    work.call(
                                                            () -> {
                                                                verify.accept(block(state.get()));
                                                                mutations.incrementAndGet();
                                                                state.set("minecraft:dirt");
                                                                return new NativeCommandReceipt(
                                                                        "Agent",
                                                                        null,
                                                                        "executed",
                                                                        1,
                                                                        List.of(
                                                                                JsonParser
                                                                                        .parseString(
                                                                                                """
                                                        {"translate":"commands.setblock.success","with":[1,2,3]}
                                                        """)),
                                                                        "1.21.1");
                                                            }));
                                        }
                                        case "nativeFocus" -> {
                                            @SuppressWarnings("unchecked")
                                            var verify = (Consumer<NativeSurface.Snapshot>) args[1];
                                            var work = (AgentControlSession.OperateWork) args[2];
                                            return CompletableFuture.completedFuture(
                                                    work.call(
                                                            () -> {
                                                                verify.accept(screen());
                                                                focused.incrementAndGet();
                                                                return new NativeFocusReceipt(
                                                                        "slot", true, "1.21.1");
                                                            }));
                                        }
                                        default -> {
                                            if (method.isDefault())
                                                return InvocationHandler.invokeDefault(
                                                        proxy, method, args);
                                            return CompletableFuture.completedFuture(
                                                    new JsonObject());
                                        }
                                    }
                                });
        try (var transport =
                new RuntimeTransport(implementation, "native-test", 0, "1.21.1-neoforge")) {
            transport.startAsync();
            int port = transport.boundPort().get(5, TimeUnit.SECONDS);
            var http = HttpClient.newHttpClient();
            var query =
                    json(
                            """
                    {"kind":"block","target":{"dimension":"minecraft:overworld","position":{"x":1,"y":2,"z":3}}}
                    """);
            var inspected = call(http, port, "/v0/native/read", query, "native-test", 200);
            assertEquals(
                    "minecraft:stone",
                    inspected
                            .getAsJsonArray("objects")
                            .get(0)
                            .getAsJsonObject()
                            .get("content")
                            .getAsString());
            assertEquals(
                    "permission_denied",
                    call(http, port, "/v0/native/read", query, "wrong", 403)
                            .get("error")
                            .getAsString());
            assertEquals(
                    "unsupported",
                    call(
                                    http,
                                    port,
                                    "/v0/native/read",
                                    json("{\"kind\":\"unknown\"}"),
                                    "native-test",
                                    422)
                            .get("error")
                            .getAsString());
            var screenQuery = json("{\"kind\":\"screen\",\"limit\":1}");
            var page = call(http, port, "/v0/native/read", screenQuery, "native-test", 200);
            assertEquals(1, page.get("nextOffset").getAsInt());
            screenQuery.addProperty("offset", 1);
            screenQuery.add("expectedRevision", page.get("revision"));
            page = call(http, port, "/v0/native/read", screenQuery, "native-test", 200);
            assertEquals(1, page.get("offset").getAsInt());
            var offscreen = page.getAsJsonArray("objects").get(0).getAsJsonObject();
            assertFalse(offscreen.get("onScreen").getAsBoolean());
            assertEquals(
                    "menu.singleplayer",
                    offscreen
                            .getAsJsonObject("name")
                            .getAsJsonObject("component")
                            .get("translate")
                            .getAsString());
            assertEquals(0, focused.get());

            var command = json("{\"command\":\"setblock 1 2 3 dirt\",\"kind\":\"block\"}");
            command.add("resource", query.get("target"));
            command.add("expectedRevision", inspected.get("revision"));
            assertEquals(
                    "permission_denied",
                    call(http, port, "/v0/native/command", command, "native-test", 403)
                            .get("error")
                            .getAsString());
            assertEquals(0, mutations.get());
            var control = call(http, port, "/v0/control/mode", null, "native-test", 200);
            var request = json("{\"mode\":\"OPERATE\"}");
            request.add("expectedModeVersion", control.get("modeVersion"));
            call(http, port, "/v0/control/mode", request, "native-test", 200);
            var result = call(http, port, "/v0/native/command", command, "native-test", 200);
            assertEquals("Agent", result.get("actor").getAsString());
            assertEquals("executed", result.get("outcome").getAsString());
            assertFalse(result.has("evidenceAuthority"));
            assertEquals(1, result.get("successCount").getAsInt());
            assertEquals(
                    "commands.setblock.success",
                    result.getAsJsonArray("feedback")
                            .get(0)
                            .getAsJsonObject()
                            .get("translate")
                            .getAsString());
            assertEquals(
                    "expired",
                    call(http, port, "/v0/native/command", command, "native-test", 409)
                            .get("error")
                            .getAsString());
            assertEquals(1, mutations.get());
            command.addProperty("includeEvidence", true);
            command.add(
                    "expectedRevision",
                    call(http, port, "/v0/native/read", query, "native-test", 200).get("revision"));
            assertEquals(
                    "DEBUG_PRIVILEGED",
                    call(http, port, "/v0/native/command", command, "native-test", 200)
                            .get("evidenceAuthority")
                            .getAsString());
            var both = command.deepCopy();
            both.add("direct", json("{\"food\":10}"));
            call(http, port, "/v0/native/command", both, "native-test", 422);
            assertEquals(2, mutations.get());
            var focus =
                    json(
                            "{\"handle\":\"slot\",\"expectedRevision\":{\"epoch\":\"unrelated\",\"sequence\":1}}");
            call(http, port, "/v0/native/focus", focus, "native-test", 409);
            assertEquals(0, focused.get());
            focus.add("expectedRevision", page.get("revision"));
            assertTrue(
                    call(http, port, "/v0/native/focus", focus, "native-test", 200)
                            .get("focused")
                            .getAsBoolean());
            assertEquals(1, focused.get());
        } finally {
            if (previous == null) System.clearProperty("minecraft.protocol.scopes");
            else System.setProperty("minecraft.protocol.scopes", previous);
        }
    }

    @Test
    void extensionWorldPageIgnoresFreshOpaqueTokensButRestartsOnActualPartChanges() {
        var surface = new NativeSurface("1.21.1-neoforge");
        var identity =
                new NativeIdentity(
                        "minecraft:block",
                        "test:block",
                        null,
                        "minecraft:overworld",
                        new NativePosition(1, 2, 3),
                        null);
        var captured =
                json(
                        """
                {"extensionParts":[{"capabilitySource":"example:parts","label":"door",
                  "targetRef":"world:old","targetTtlMs":15000,"revision":"one"}]}
                """);
        var first = NativeExtensionProjection.worldParts(identity, captured);
        var before =
                surface.revision(
                        new NativeSurface.Snapshot(
                                "parts",
                                "world",
                                first,
                                NativeExtensionProjection.worldPartsRevision(first)));
        var part = captured.getAsJsonArray("extensionParts").get(0).getAsJsonObject();
        part.addProperty("targetRef", "world:new");
        var second = NativeExtensionProjection.worldParts(identity, captured);
        assertEquals("world:new", second.get(0).identity().handle());
        assertEquals(
                before,
                surface.revision(
                        new NativeSurface.Snapshot(
                                "parts",
                                "world",
                                second,
                                NativeExtensionProjection.worldPartsRevision(second))));
        part.addProperty("revision", "two");
        var changed = NativeExtensionProjection.worldParts(identity, captured);
        assertNotEquals(
                before,
                surface.revision(
                        new NativeSurface.Snapshot(
                                "parts",
                                "world",
                                changed,
                                NativeExtensionProjection.worldPartsRevision(changed))));
    }

    @Test
    void extensionUiPreservesNativeOwnershipAndPublishesOnlyProjectedPublicFields() {
        var capture =
                json(
                        """
                {"children":[{"nodeId":"vanilla","children":[{"nodeId":"extension:button",
                  "elementIdentity":7,"acquisition":"installed_extension","capabilitySource":"example:ui",
                  "label":"Native adapter label","role":"button","semanticState":{"internal":true}}]}]}
                """);
        var projected =
                NativeExtensionProjection.entries(
                        capture, "root", java.util.Map.of(7L, "root/control"));
        assertEquals(1, projected.size());
        var entry = projected.get(0);
        assertEquals("root/control", entry.parentHandle());
        assertEquals("Native adapter label", entry.name().rendered());
        assertTrue(entry.actions().isEmpty());
        assertFalse(entry.content().getAsJsonObject().has("semanticState"));
        assertEquals(
                "extension:button",
                entry.content().getAsJsonObject().get("uiTreeNodeId").getAsString());
    }

    @Test
    void changedPaginationRestartsWithoutCombiningRevisionsAndOversizedObjectsAreExplicit() {
        var nativeSurface = new NativeSurface("1.21.1-neoforge");
        var first =
                nativeSurface.page(
                        new NativeReadRequest(NativeReadKind.SCREEN, null, null, null, 1, null),
                        screen());
        var changed = new NativeSurface.Snapshot("screen", "next-screen", screen().objects());
        var restarted =
                nativeSurface.page(
                        new NativeReadRequest(
                                NativeReadKind.SCREEN, null, null, 1, 1, first.revision()),
                        changed);
        assertEquals(0, restarted.offset());
        assertNotEquals(first.revision(), restarted.revision());
        assertEquals(
                NativeErrorKind.LIMIT_EXCEEDED,
                assertThrows(
                                NativeSurface.Failure.class,
                                () ->
                                        nativeSurface.page(
                                                new NativeReadRequest(
                                                        NativeReadKind.BLOCK,
                                                        null,
                                                        null,
                                                        null,
                                                        null,
                                                        null),
                                                block("a".repeat(300_000))))
                        .kind());
    }

    private static NativeSurface.Snapshot block(String state) {
        return new NativeSurface.Snapshot(
                "block:1:2:3",
                "test-world",
                List.of(
                        new NativeObject(
                                new NativeIdentity(
                                        "minecraft:block",
                                        "minecraft:stone",
                                        null,
                                        "minecraft:overworld",
                                        new NativePosition(1, 2, 3),
                                        null),
                                new NativeName(
                                        new JsonPrimitive("Stone"),
                                        "Stone",
                                        "minecraft:stone",
                                        "minecraft:block",
                                        List.of()),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                List.of(),
                                new JsonPrimitive(state),
                                null,
                                null)));
    }

    private static NativeSurface.Snapshot screen() {
        return new NativeSurface.Snapshot(
                "screen", "test-screen", List.of(node("root", true), node("slot", false)));
    }

    private static NativeObject node(String id, boolean visible) {
        return new NativeObject(
                new NativeIdentity(null, null, null, null, null, id),
                new NativeName(
                        json("{\"translate\":\"menu.singleplayer\"}"),
                        "Singleplayer",
                        "net.minecraft.client.gui.components.Button",
                        "gui.narrate.button",
                        List.of()),
                null,
                null,
                visible,
                !visible,
                List.of(),
                false,
                List.of("focus"),
                null,
                null,
                null);
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }

    private static JsonObject call(
            HttpClient http, int port, String path, JsonObject body, String token, int status)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(5))
                        .method(
                                body == null ? "GET" : "POST",
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return json(response.body());
    }
}
