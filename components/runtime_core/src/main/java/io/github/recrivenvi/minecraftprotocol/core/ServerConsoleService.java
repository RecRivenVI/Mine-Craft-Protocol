package io.github.recrivenvi.minecraftprotocol.core;

import com.google.gson.JsonObject;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.*;
import io.github.recrivenvi.minecraftprotocol.safety.AgentControlSession;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Dedicated operator surfaces; graphical/player input capabilities remain explicitly absent. */
public final class ServerConsoleService extends HeadlessRuntimeService implements AutoCloseable {
    @Override
    public CompletableFuture<NativeSurface.Snapshot> nativeRead(NativeReadRequest request) {
        return worldDebug == null ? super.nativeRead(request) : worldDebug.nativeRead(request);
    }

    @Override
    public CompletableFuture<NativeCommandReceipt> nativeCommand(
            NativeCommandRequest request,
            Consumer<NativeSurface.Snapshot> check,
            AgentControlSession.OperateWork work) {
        return worldDebug == null
                ? super.nativeCommand(request, check, work)
                : worldDebug.nativeCommand(request, check, work);
    }

    @Override
    public io.github.recrivenvi.minecraftprotocol.api.extension.LifetimeContexts
            extensionLifetimeContexts() {
        return worldDebug == null
                ? io.github.recrivenvi.minecraftprotocol.api.extension.LifetimeContexts.empty()
                : worldDebug.extensionLifetimeContexts();
    }

    private final String target;
    private final ServerConsole console;
    private final ConsoleLogCapture capture;
    private final ServerWorldDebug worldDebug;

    public ServerConsoleService(Path directory, String target, ServerConsole.Host host) {
        this(directory, target, host, null);
    }

    public ServerConsoleService(
            Path directory,
            String target,
            ServerConsole.Host host,
            ServerWorldDebug.Host worldHost) {
        super(directory);
        this.target = target;
        this.console = new ServerConsole(host);
        this.capture = new ConsoleLogCapture(console);
        this.worldDebug = worldHost == null ? null : new ServerWorldDebug(worldHost);
    }

    @Override
    public io.github.recrivenvi.minecraftprotocol.core.extension.ExtensionPlatform.Environment
            extensionEnvironment(String target) {
        return worldDebug == null ? null : worldDebug.extensionEnvironment(target);
    }

    @Override
    public java.util.Map<
                    String,
                    io.github.recrivenvi.minecraftprotocol.api.extension.ExtensionResources
                            .ThreadOwner>
            extensionThreadOwners() {
        return worldDebug == null ? java.util.Map.of() : worldDebug.extensionThreadOwners();
    }

    @Override
    public java.util.Map<String, java.util.function.Supplier<Object>> extensionNativeContexts() {
        return worldDebug == null ? java.util.Map.of() : worldDebug.extensionNativeContexts();
    }

    @Override
    public io.github.recrivenvi.minecraftprotocol.core.extension.ExtensionPlatform.EarlyHooks
            extensionEarlyHooks() {
        return worldDebug == null
                ? (manifest, environment) -> false
                : worldDebug.extensionEarlyHooks();
    }

    @Override
    public void attachExtensionProviders(
            io.github.recrivenvi.minecraftprotocol.api.ProviderSource source) {
        if (worldDebug == null) throw new UnsupportedOperationException("No world dispatcher");
        worldDebug.attachExtensionProviders(source);
    }

    public ServerConsole console() {
        return console;
    }

    @Override
    public CompletableFuture<Boolean> peerAuthorityAvailable() {
        return CompletableFuture.completedFuture(worldDebug != null);
    }

    @Override
    public CompletableFuture<JsonObject> session() {
        JsonObject value = ServerConsole.identity();
        value.addProperty("target", target);
        value.addProperty("minecraft", target.substring(0, target.lastIndexOf('-')));
        value.addProperty("loader", target.substring(target.lastIndexOf('-') + 1));
        value.addProperty("deploymentRole", "DEDICATED_SERVER");
        value.addProperty("type", "session");
        value.addProperty("protocolVersion", "v0");
        value.addProperty("inputSurfaceAvailable", false);
        value.addProperty("graphicalSurfaceAvailable", false);
        value.addProperty("worldDebugImplemented", worldDebug != null);
        value.addProperty("persistentReadImplemented", worldDebug != null);
        value.addProperty("serverReady", true);
        return CompletableFuture.completedFuture(value);
    }

    @Override
    public CompletableFuture<JsonObject> capabilities() {
        return session()
                .thenApply(
                        value -> {
                            value.addProperty("type", "capabilities");
                            value.add("serverConsole", ServerConsole.contract());
                            JsonObject supported = new JsonObject();
                            supported.addProperty("server.console", true);
                            supported.addProperty("input", false);
                            supported.addProperty("capture", false);
                            supported.addProperty("world.debug", worldDebug != null);
                            supported.addProperty("storage.read", worldDebug != null);
                            supported.addProperty("recording", true);
                            supported.addProperty("recording.framebuffer", false);
                            if (worldDebug != null)
                                value.add("worldDebug", worldDebug.capabilities());
                            value.add("capabilities", supported);
                            return value;
                        });
    }

    @Override
    public CompletableFuture<JsonObject> readiness() {
        return session()
                .thenApply(
                        value -> {
                            value.addProperty("ready", true);
                            return value;
                        });
    }

    @Override
    public CompletableFuture<JsonObject> playerState() {
        JsonObject result = ServerConsole.identity();
        result.addProperty("available", false);
        result.addProperty("reason", "no_player_input_surface");
        return CompletableFuture.completedFuture(result);
    }

    @Override
    public void close() {
        if (worldDebug != null) worldDebug.close();
        console.close();
        capture.close();
    }

    @Override
    public CompletableFuture<JsonObject> worldFingerprint() {
        return worldDebug == null
                ? unavailable()
                : CompletableFuture.completedFuture(worldDebug.fingerprint());
    }

    @Override
    public CompletableFuture<JsonObject> formalObservationCapabilities() {
        return worldDebug == null
                ? unavailable()
                : CompletableFuture.completedFuture(worldDebug.observationCapabilities());
    }

    @Override
    public CompletableFuture<JsonObject> formalDeepObservation(
            JsonObject request, DeepObservationRequestContext context) {
        return worldDebug == null ? unavailable() : worldDebug.observe(request, context);
    }

    @Override
    public CompletableFuture<JsonObject> phase9cDebugCapabilities() {
        return worldDebug == null
                ? unavailable()
                : CompletableFuture.completedFuture(worldDebug.capabilities());
    }

    @Override
    public CompletableFuture<JsonObject> phase9cDebugMutation(
            JsonObject request, DebugMutationAuthorization authorization) {
        return worldDebug == null ? unavailable() : worldDebug.mutate(request, authorization);
    }

    @Override
    public CompletableFuture<JsonObject> phase9aStorageRead(JsonObject request) {
        return worldDebug == null ? unavailable() : worldDebug.storageRead(request);
    }

    public JsonObject consoleSnapshot() {
        return console.read(0, 128);
    }
}
