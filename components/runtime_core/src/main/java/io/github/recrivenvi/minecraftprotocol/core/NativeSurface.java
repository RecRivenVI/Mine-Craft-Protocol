package io.github.recrivenvi.minecraftprotocol.core;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Wraps owner-thread Minecraft results without translating native content. */
public final class NativeSurface {
    private static final Gson GSON = new Gson();
    private static final int PAGE_OBJECTS = 128;
    private static final int PAGE_BYTES = 256 * 1024;
    private final ObservationRevisionTracker revisions = new ObservationRevisionTracker();
    private final String minecraft;

    public NativeSurface(String target) {
        int loader = target.lastIndexOf('-');
        minecraft = loader < 0 ? target : target.substring(0, loader);
    }

    public record Snapshot(
            String key, String lifetime, List<NativeObject> objects, JsonElement revisionBasis) {
        public Snapshot(String key, String lifetime, List<NativeObject> objects) {
            this(key, lifetime, objects, null);
        }
    }

    public static final class Failure extends RuntimeException {
        private final NativeErrorKind kind;
        private final JsonElement nativeMessage;

        public Failure(NativeErrorKind kind, String message) {
            this(kind, message, null);
        }

        public Failure(NativeErrorKind kind, String message, JsonElement nativeMessage) {
            super(message);
            this.kind = kind;
            this.nativeMessage = nativeMessage;
        }

        NativeErrorKind kind() {
            return kind;
        }

        JsonElement nativeMessage() {
            return nativeMessage;
        }
    }

    public static Failure unsupported(String reason) {
        return new Failure(NativeErrorKind.UNSUPPORTED, reason);
    }

    public static Failure expired(String reason) {
        return new Failure(NativeErrorKind.EXPIRED, reason);
    }

    public static NativeReadRequest validate(NativeReadRequest request) {
        if (request == null
                || request.kind() == null
                || request.kind() != NativeReadKind.SCREEN && request.target() == null
                || request.offset() != null && request.offset() < 0
                || request.limit() != null && request.limit() <= 0)
            throw unsupported("Read requires a kind, a target for world data and a valid page");
        return request;
    }

    public static NativeCommandRequest validate(NativeCommandRequest request) {
        if (request == null
                || (request.command() == null) == (request.direct() == null)
                || request.command() != null && request.command().isBlank()
                || request.kind() == null
                || request.kind() == NativeReadKind.SCREEN
                || request.kind() == NativeReadKind.WORLD_PARTS
                || request.kind() == NativeReadKind.EXTENSION_PROVIDER
                || request.resource() == null
                || request.expectedRevision() == null)
            throw unsupported("Command requires a world resource and its observed version");
        if (request.direct() != null) {
            var direct = request.direct();
            var velocity = direct.velocity();
            if (request.kind() != NativeReadKind.ENTITY
                    || direct.health() == null && direct.food() == null && velocity == null
                    || direct.health() != null
                            && (!Double.isFinite(direct.health()) || direct.health() < 0)
                    || direct.food() != null && (direct.food() < 0 || direct.food() > 20)
                    || velocity != null
                            && (!finite(velocity.x())
                                    || !finite(velocity.y())
                                    || !finite(velocity.z())))
                throw unsupported(
                        "Direct editing requires finite native entity fields and valid food/health");
        }
        return request;
    }

    private static boolean finite(Double value) {
        return value != null && Double.isFinite(value);
    }

    public NativeRevision revision(Snapshot snapshot) {
        JsonObject version =
                revisions.revision(
                        "native_object",
                        snapshot.key(),
                        snapshot.lifetime(),
                        snapshot.revisionBasis() == null
                                ? GSON.toJsonTree(snapshot.objects())
                                : snapshot.revisionBasis());
        return new NativeRevision(
                version.get("sessionEpoch").getAsString(), version.get("revision").getAsLong());
    }

    public void requireRevision(Snapshot snapshot, NativeRevision expected) {
        if (!Objects.equals(revision(snapshot), expected))
            throw expired("The selected Minecraft resource changed; read it again before acting");
    }

    public NativeReadPage page(NativeReadRequest request, Snapshot snapshot) {
        NativeRevision revision = revision(snapshot);
        int offset = request.offset() == null ? 0 : request.offset();
        if (!revision.equals(request.expectedRevision())) offset = 0;
        int limit =
                Math.min(PAGE_OBJECTS, request.limit() == null ? PAGE_OBJECTS : request.limit());
        List<NativeObject> page = new ArrayList<>();
        int bytes = 0;
        int next = offset;
        while (next < snapshot.objects().size() && page.size() < limit) {
            NativeObject object = snapshot.objects().get(next);
            int size = GSON.toJson(object).getBytes(StandardCharsets.UTF_8).length;
            if (size > PAGE_BYTES)
                throw new Failure(
                        NativeErrorKind.LIMIT_EXCEEDED,
                        "A native object exceeds the response byte budget");
            if (bytes + size > PAGE_BYTES) break;
            bytes += size;
            page.add(object);
            next++;
        }
        return new NativeReadPage(
                minecraft,
                request.kind(),
                revision,
                List.copyOf(page),
                offset,
                next < snapshot.objects().size() ? next : null);
    }
}
