package io.github.recrivenvi.minecraftprotocol.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Retains approved extension projections as children without replacing vanilla listeners. */
public final class NativeExtensionProjection {
    private NativeExtensionProjection() {}

    public static List<NativeObject> entries(
            JsonObject projection, String rootHandle, Map<Long, String> nativeHandles) {
        List<NativeObject> result = new ArrayList<>();
        append(projection, rootHandle, nativeHandles, result);
        return List.copyOf(result);
    }

    public static List<NativeObject> worldParts(NativeIdentity parent, JsonObject captured) {
        List<NativeObject> result = new ArrayList<>();
        for (String field : List.of("extensionParts", "extensionLimitations")) {
            if (!captured.has(field) || !captured.get(field).isJsonArray()) continue;
            for (var element : captured.getAsJsonArray(field)) {
                if (!element.isJsonObject()) continue;
                var part = element.getAsJsonObject();
                String handle = string(part, "targetRef");
                String source = string(part, "capabilitySource");
                String label = string(part, "label");
                var identity =
                        new NativeIdentity(
                                parent.registry(),
                                parent.id(),
                                parent.uuid(),
                                parent.dimension(),
                                parent.position(),
                                handle);
                result.add(
                        new NativeObject(
                                identity,
                                new NativeName(
                                        null,
                                        label,
                                        source,
                                        null,
                                        label == null
                                                ? List.of("display", "kind")
                                                : List.of("component", "kind")),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                List.of(),
                                part.deepCopy(),
                                null,
                                null));
            }
        }
        return List.copyOf(result);
    }

    public static JsonArray worldPartsRevision(List<NativeObject> parts) {
        var revision = new JsonArray();
        for (var entry : parts) {
            var part = entry.content().getAsJsonObject().deepCopy();
            part.remove("targetRef");
            part.remove("targetTtlMs");
            revision.add(part);
        }
        return revision;
    }

    private static void append(
            JsonObject parent, String root, Map<Long, String> handles, List<NativeObject> result) {
        if (!parent.has("children") || !parent.get("children").isJsonArray()) return;
        for (var value : parent.getAsJsonArray("children")) {
            if (!value.isJsonObject()) continue;
            var node = value.getAsJsonObject();
            if ("installed_extension".equals(string(node, "acquisition"))) {
                String id = string(node, "nodeId");
                String source = string(node, "capabilitySource");
                if (id != null && source != null) {
                    long nativeId =
                            node.has("elementIdentity")
                                    ? node.get("elementIdentity").getAsLong()
                                    : 0;
                    String handle = handles.getOrDefault(nativeId, root);
                    var payload = new JsonObject();
                    payload.addProperty("adapter", source);
                    payload.addProperty("uiTreeNodeId", id);
                    for (String field : List.of("role", "resourceId", "actions")) {
                        if (node.has(field)) payload.add(field, node.get(field).deepCopy());
                    }
                    String label = string(node, "label");
                    result.add(
                            new NativeObject(
                                    new NativeIdentity(
                                            null, null, null, null, null, root + "/adapter/" + id),
                                    new NativeName(
                                            null,
                                            label,
                                            source,
                                            null,
                                            label == null
                                                    ? List.of("display", "kind")
                                                    : List.of("component", "kind")),
                                    handle,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    List.of(),
                                    payload,
                                    null,
                                    null));
                }
            }
            append(node, root, handles, result);
        }
    }

    private static String string(JsonObject node, String field) {
        var value = node.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : null;
    }
}
