package io.github.recrivenvi.minecraftprotocol.core;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.recrivenvi.minecraftprotocol.nativeprotocol.*;
import io.github.recrivenvi.minecraftprotocol.safety.AgentControlSession;
import io.github.recrivenvi.minecraftprotocol.safety.CancellableWork;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpChunkedInput;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.stream.ChunkedNioFile;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.util.AttributeKey;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.DefaultThreadFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

public final class RuntimeTransport implements AutoCloseable {
    private static final Gson GSON = new Gson();
    private static final Set<String> NATIVE_ENVELOPE_PATHS =
            Set.of("/v0/native/read", "/v0/native/command", "/v0/native/focus");
    private final NativeSurface nativeSurface;
    private static final int MAX_BODY_BYTES = 1024 * 1024;
    private static final AttributeKey<String> CONTROL_LEASE_CHANNEL =
            AttributeKey.valueOf("mine_craft_protocol-control-lease");
    private static final AttributeKey<String> EVENT_REQUEST_URI =
            AttributeKey.valueOf("mine_craft_protocol-event-request-uri");
    private static final AttributeKey<String> EVENT_READ_CATEGORY =
            AttributeKey.valueOf("mine_craft_protocol-event-read-category");

    private final RuntimeService service;
    private final String token;
    private final int port;
    private final RuntimeEndpoint endpoint;
    private final String runtimeInstanceId;
    private final Object transportLifecycle = new Object();
    private final CompletableFuture<Integer> ready = new CompletableFuture<>();
    private final SecurityGate securityGate;
    private final ProtocolState protocolState;
    private final AutomationEngine automation;
    private final ObservationEngine observation;
    private final WorldReadEngine worldReads;
    private final PlayerStateStream playerStates = new PlayerStateStream();
    private String lastTargetBlock = "";
    private volatile io.github.recrivenvi.minecraftprotocol.safety.InputContextEpoch.Snapshot
            nativeContext;
    private final RecordingEngine recording;
    private final PlayerCommandGate commandGate;
    private final EventHub eventHub;
    private final EventHub debugEventHub;
    private final ConditionEngine conditions;
    private final DebugBatchEngine debugBatches;
    private final PeerDelegations peerDelegations;
    private io.github.recrivenvi.minecraftprotocol.core.extension.ExtensionPlatform extensions;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile CompletableFuture<JsonObject> closingInputRelease =
            CompletableFuture.completedFuture(new JsonObject());
    private final java.util.Set<String> presenceWebSockets =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicInteger activeResponses =
            new java.util.concurrent.atomic.AtomicInteger();
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    public RuntimeTransport(RuntimeService service, String token, int port, String targetId) {
        this(service, token, port, targetId, null);
    }

    public static RuntimeTransport forInstance(
            RuntimeService service, Path gameDirectory, String targetId) {
        int port = RuntimeEndpoint.configuredPort();
        RuntimeEndpoint endpoint =
                RuntimeEndpoint.acquire(
                        gameDirectory,
                        targetId,
                        (service instanceof HeadlessRuntimeService)
                                ? "DEDICATED_SERVER"
                                : "CLIENT");
        try {
            RuntimeTransport transport =
                    new RuntimeTransport(
                            service, RuntimeToken.resolve(gameDirectory), port, targetId, endpoint);
            try {
                transport.installExtensions(gameDirectory, targetId);
                return transport;
            } catch (Throwable failure) {
                transport.close();
                throw failure;
            }
        } catch (Throwable failure) {
            endpoint.close();
            throw failure;
        }
    }

    private void installExtensions(Path gameDirectory, String targetId) {
        var environment = service.extensionEnvironment(targetId);
        if (environment == null) return;
        try {
            io.github.recrivenvi.minecraftprotocol.core.extension.ExtensionDiscoveryLibrary.install(
                    gameDirectory, targetId, service.getClass().getClassLoader());
        } catch (io.github.recrivenvi.minecraftprotocol.core.extension.ExtensionFailure failed) {
            System.getLogger(getClass().getName())
                    .log(
                            System.Logger.Level.ERROR,
                            failed.code() + ": " + failed.getMessage(),
                            failed);
        }

        var platform =
                new io.github.recrivenvi.minecraftprotocol.core.extension.ExtensionPlatform(
                        new io.github.recrivenvi.minecraftprotocol.core.extension.ExtensionStore(
                                gameDirectory),
                        environment,
                        service.extensionEarlyHooks(),
                        this.runtimeInstanceId,
                        service.extensionThreadOwners(),
                        protocolState::controlPresence,
                        service.extensionNativeContexts(),
                        service::extensionLifetimeContexts);
        this.extensions = platform;
        service.attachExtensionProviders(platform);
        service.attachExtensionUi(platform.uiEngine());
        service.attachExtensionWorld(platform.worldEngine());
        service.attachExtensionInputReset(platform::resetInput);
    }

    private JsonObject extensionCatalog() {
        if (this.extensions != null) return this.extensions.catalog();
        throw new ProtocolState.ProtocolException(
                "CAPABILITY_UNAVAILABLE", 409, "Runtime has no extension environment");
    }

    private JsonObject extensionDocument(QueryStringDecoder query) {
        if (extensions == null)
            throw new ProtocolState.ProtocolException(
                    "CAPABILITY_UNAVAILABLE", 409, "Runtime has no extension environment");
        if (query.parameters().entrySet().stream()
                        .anyMatch(
                                entry ->
                                        !Set.of("packageId", "documentId", "kind")
                                                        .contains(entry.getKey())
                                                || entry.getValue().size() != 1)
                || !Set.of("document", "test").contains(stringQuery(query, "kind", "document")))
            throw new ProtocolState.ProtocolException(
                    "INVALID_EXTENSION_DOCUMENT_QUERY", 400, "Use fixed document/test IDs");
        try {
            return extensions.document(
                    stringQuery(query, "packageId", ""),
                    stringQuery(query, "documentId", ""),
                    "test".equals(stringQuery(query, "kind", "document")));
        } catch (io.github.recrivenvi.minecraftprotocol.core.extension.ExtensionFailure failure) {
            throw new ProtocolState.ProtocolException(failure.code(), 409, failure.getMessage());
        }
    }

    private RuntimeTransport(
            RuntimeService service,
            String token,
            int port,
            String targetId,
            RuntimeEndpoint endpoint) {
        this.nativeSurface = new NativeSurface(targetId);
        this.service = service;
        this.token = token;
        this.port = RuntimeEndpoint.requireHttpBindPort(port);
        this.endpoint = endpoint;
        this.runtimeInstanceId =
                endpoint == null ? UUID.randomUUID().toString() : endpoint.instanceId();
        this.securityGate =
                new SecurityGate(
                        "token:" + UUID.nameUUIDFromBytes(token.getBytes(StandardCharsets.UTF_8)));
        this.automation = new AutomationEngine(service, this::authorizeInputStep);
        this.protocolState =
                new ProtocolState(
                        ProtocolState.configuredScopes((service instanceof HeadlessRuntimeService)),
                        this.securityGate.principalId(),
                        reason ->
                                this.automation
                                        .cancelControlWorkAndWait(reason)
                                        .thenCombine(
                                                this.closingInputRelease,
                                                (cleanup, early) -> cleanup),
                        this::controlPresenceChanged,
                        !(service instanceof HeadlessRuntimeService));
        this.service.attachControlSession(this.protocolState.controlSession());
        this.worldReads = new WorldReadEngine(service, this.protocolState);
        this.observation = new ObservationEngine(service, this.worldReads);
        this.recording = new RecordingEngine(service, this.observation, this.protocolState);
        this.peerDelegations =
                new PeerDelegations(protocolState, service, this::delegatedMutation, securityGate);
        this.commandGate =
                new PlayerCommandGate(
                        this.protocolState.controlSession(),
                        (gestureId, routed) -> {
                            this.protocolState.requireScope("command");
                            this.protocolState.requireScope("control");
                            if (routed) this.protocolState.requireScope("input");
                            this.protocolState.requireCommandLease();
                            this.automation.requireCommandDispatch(gestureId);
                        },
                        receipt -> {
                            if (!receipt.has("route")
                                    || !receipt.get("route").getAsString().equals("NATIVE"))
                                this.automation.noteCommandSubmission(receipt);
                            String event =
                                    receipt.has("configurationKind")
                                            ? "command.player.configuration"
                                            : "command.player";
                            if (receipt.get("evidenceContaminated").getAsBoolean())
                                this.recording.contaminate(
                                        receipt.get("mode").getAsString(),
                                        event + ".submission_attempt",
                                        receipt);
                            this.recording.recordEvent(event + ".submitted", receipt);
                        });
        this.service.attachPlayerCommandGate(this.commandGate);
        this.eventHub =
                new EventHub(
                        targetId,
                        () -> resyncSnapshot("USER"),
                        () -> {
                            protocolState.requireScope("event");
                            worldReads.authorize("USER");
                        },
                        this::currentUserEvent);
        this.debugEventHub =
                new EventHub(
                        targetId,
                        () -> resyncSnapshot("DEBUG"),
                        () -> {
                            protocolState.requireScope("event");
                            worldReads.authorize("DEBUG");
                        },
                        this::currentConsoleEvent);
        if (service instanceof ServerConsoleService console)
            console.console()
                    .listener(
                            record -> {
                                if (closed.get()
                                        || !protocolState.hasScope("server_console")
                                        || !protocolState.hasScope("event")) return;
                                record.addProperty("type", "server.console.output");
                                record.addProperty("category", "console");
                                record.add("consoleSequence", record.get("sequence"));
                                try {
                                    eventHub.publish(record);
                                } catch (ProtocolState.ProtocolException denied) {
                                    /* Observation cannot interrupt native logging. */
                                }
                            });
        this.conditions =
                new ConditionEngine(
                        service,
                        this.protocolState,
                        this.eventHub,
                        this.debugEventHub,
                        this.recording,
                        this.observation);
        this.automation.setConditionEngine(this.conditions);
        this.automation.setObservationEngine(this.observation);
        this.debugBatches =
                new DebugBatchEngine(service, this.protocolState, this::observeDebugMutation);
        this.protocolState.taskListener(this::broadcast);
    }

    public void startAsync() {
        if (!this.started.compareAndSet(false, true)) return;
        Thread starter = new Thread(this::start, "mine_craft_protocol-starter");
        starter.setDaemon(true);
        starter.start();
    }

    private ServerConsole serverConsole() {
        return service instanceof ServerConsoleService server ? server.console() : null;
    }

    private void start() {
        synchronized (this.transportLifecycle) {
            if (this.closed.get()) {
                this.ready.completeExceptionally(
                        new IllegalStateException("Runtime closed before startup"));
                return;
            }
            this.bossGroup = new NioEventLoopGroup(1, new DefaultThreadFactory("mcp-boss", true));
            this.workerGroup =
                    new NioEventLoopGroup(1, new DefaultThreadFactory("mcp-worker", true));
            try {
                var bootstrap =
                        new ServerBootstrap()
                                .group(this.bossGroup, this.workerGroup)
                                .channel(NioServerSocketChannel.class)
                                .childOption(ChannelOption.TCP_NODELAY, true)
                                .childHandler(
                                        new ChannelInitializer<SocketChannel>() {
                                            @Override
                                            protected void initChannel(SocketChannel channel) {
                                                channel.pipeline().addLast(new HttpServerCodec());
                                                channel.pipeline()
                                                        .addLast(
                                                                new ChannelOutboundHandlerAdapter() {
                                                                    @Override
                                                                    public void write(
                                                                            ChannelHandlerContext
                                                                                    context,
                                                                            Object message,
                                                                            ChannelPromise promise)
                                                                            throws Exception {
                                                                        if (message
                                                                                instanceof
                                                                                HttpResponse
                                                                                        response)
                                                                            response.headers()
                                                                                    .set(
                                                                                            RuntimeEndpoint
                                                                                                    .INSTANCE_HEADER,
                                                                                            runtimeInstanceId);
                                                                        super.write(
                                                                                context, message,
                                                                                promise);
                                                                    }
                                                                });
                                                channel.pipeline()
                                                        .addLast(
                                                                new HttpObjectAggregator(
                                                                        MAX_BODY_BYTES));
                                                channel.pipeline()
                                                        .addLast(new ChunkedWriteHandler());
                                                channel.pipeline()
                                                        .addLast(new AuthorizationHandler());
                                                channel.pipeline()
                                                        .addLast(
                                                                new WebSocketServerProtocolHandler(
                                                                        "/v0/events", null, true));
                                                channel.pipeline().addLast(new RequestHandler());
                                            }
                                        });
                int actualPort =
                        RuntimeEndpoint.bindHttpCompatiblePort(
                                this.port,
                                () -> {
                                    this.serverChannel =
                                            bootstrap
                                                    .bind(
                                                            new InetSocketAddress(
                                                                    "127.0.0.1", this.port))
                                                    .syncUninterruptibly()
                                                    .channel();
                                    return ((InetSocketAddress) this.serverChannel.localAddress())
                                            .getPort();
                                },
                                () -> {
                                    this.serverChannel.close().syncUninterruptibly();
                                    this.serverChannel = null;
                                });
                if (this.endpoint != null) this.endpoint.publish(actualPort);
                this.ready.complete(actualPort);
            } catch (Throwable throwable) {
                this.ready.completeExceptionally(throwable);
                this.close();
                throw new IllegalStateException(
                        "Minecraft Protocol Runtime startup failed", throwable);
            }
        }
    }

    public CompletableFuture<Integer> boundPort() {
        return this.ready.copy();
    }

    public boolean agentPresent() {
        return !this.closed.get()
                && (this.recording.hasActiveSessions()
                        || !this.presenceWebSockets.isEmpty()
                        || this.protocolState.taskPresent()
                        || !this.protocolState.explicitTaskLifecycle()
                                && this.activeResponses.get() > 0);
    }

    public void broadcast(JsonObject event) {
        if (this.closed.get()) return;
        JsonObject internal = event.deepCopy();
        internal.addProperty("dataCategory", "DEBUG");
        if (internal.has("operation")
                && ProtocolState.uiDiagnosticOperation(internal.get("operation").getAsString())) {
            try {
                protocolState.requireUiCategory("DEBUG");
                this.debugEventHub.publish(internal);
            } catch (ProtocolState.ProtocolException denied) {
                // A world event subscription is not authority to read a UI mutation receipt.
            }
        } else {
            try {
                this.debugEventHub.publish(internal);
            } catch (ProtocolState.ProtocolException denied) {
                // Event read authority never controls whether the original action can finish.
            }
        }
        JsonObject user =
                io.github.recrivenvi.minecraftprotocol.safety.WorldDataView.userEvent(event);
        if (user != null) {
            try {
                this.eventHub.publish(user);
            } catch (ProtocolState.ProtocolException denied) {
                // An observer losing read/event scope must not interrupt mandatory cleanup.
            }
        }
        this.recording.recordEvent("runtime.event", internal);
    }

    private void controlPresenceChanged(
            io.github.recrivenvi.minecraftprotocol.safety.AgentControlSession.Snapshot snapshot) {
        this.service.controlPresenceChanged(snapshot);
        if (this.closed.get()) return;
        JsonObject event = new JsonObject();
        event.addProperty("type", "control.presence");
        event.addProperty("category", "control");
        event.addProperty("controlState", snapshot.state().name());
        event.addProperty("reason", snapshot.reason());
        event.addProperty("reconsentRequired", snapshot.reconsentRequired());
        event.addProperty("principalId", this.securityGate.principalId());
        event.addProperty("controlTransitionSequence", snapshot.transitionSequence());
        event.addProperty("mode", snapshot.mode().name());
        event.addProperty("controlSessionId", snapshot.controlSessionId());
        event.addProperty("modeGeneration", snapshot.transitionSequence());
        this.broadcast(event);
    }

    public boolean revokeHumanControl() {
        JsonObject result = this.protocolState.revokeHumanControl();
        return result.has("status")
                && "manually_revoked".equals(result.get("status").getAsString());
    }

    /** Native owner thread only; never called while holding the ControlSession dispatch guard. */
    public void nativeInputContextChanged(
            io.github.recrivenvi.minecraftprotocol.safety.InputContextEpoch.Snapshot context) {
        if (this.closed.get()) return;
        if (context == this.nativeContext) return;
        this.peerDelegations.invalidate();
        this.nativeContext = context;
        this.lastTargetBlock = "";
        this.protocolState.nativeInputContextChanged(context);
        try {
            this.playerStates.setContext(
                    context.worldAvailable()
                            ? new PlayerStateStream.Context(
                                    context.generation(), context.opaqueId())
                            : null);
        } catch (IllegalStateException closing) {
            if (!this.closed.get()) throw closing;
        }
    }

    /**
     * Owner client tick, never a render callback or DEBUG snapshot. No input authority is granted.
     */
    public void publishPlayerState(
            io.github.recrivenvi.minecraftprotocol.safety.InputContextEpoch.Snapshot context,
            PlayerStateStream.Sample sample) {
        if (closed.get()
                || !context.worldAvailable()
                || context != nativeContext
                || !eventHub.wantsPlayerState()) return;
        try {
            playerStates
                    .sample(
                            new PlayerStateStream.Context(context.generation(), context.opaqueId()),
                            sample,
                            () -> {
                                protocolState.requireScope("event");
                                worldReads.authorize("USER");
                            })
                    .ifPresent(eventHub::publish);
        } catch (ProtocolState.ProtocolException denied) {
            // Read/event revocation stops observations; it must not crash the native client tick.
        }
    }

    public boolean wantsTargetBlock(
            io.github.recrivenvi.minecraftprotocol.safety.InputContextEpoch.Snapshot context) {
        return !closed.get()
                && context == nativeContext
                && context.worldAvailable()
                && eventHub.wantsWorldEvent("world.target.block");
    }

    /** Owner client tick, only the current native target; never scans or loads a region. */
    public void publishTargetBlock(
            io.github.recrivenvi.minecraftprotocol.safety.InputContextEpoch.Snapshot context,
            long tick,
            JsonObject block) {
        if (!wantsTargetBlock(context)) return;
        String signature = block.toString();
        if (signature.equals(lastTargetBlock)) return;
        try {
            protocolState.requireScope("event");
            worldReads.authorize("USER");
            JsonObject value = new JsonObject();
            value.addProperty("type", "world.target.block");
            value.addProperty("category", "world");
            value.addProperty("domain", "WORLD");
            value.addProperty("dataCategory", "USER");
            value.addProperty("authority", "CLIENT_KNOWN");
            value.addProperty("source", "native_client_target_loaded_block");
            value.addProperty("stateStream", "client_target_block");
            JsonObject identity = new JsonObject();
            identity.addProperty("generation", context.generation());
            identity.addProperty("opaqueId", context.opaqueId());
            value.add("streamContext", identity);
            value.addProperty("sourceTick", tick);
            value.addProperty("sampledAtMillis", System.currentTimeMillis());
            value.addProperty("chunkLoadRequested", false);
            value.addProperty("storageAccessed", false);
            value.add("block", block.deepCopy());
            if (context != nativeContext || closed.get()) return;
            lastTargetBlock = signature;
            eventHub.publish(value);
        } catch (ProtocolState.ProtocolException denied) {
            // Read authority is independent from mandatory native client lifecycle work.
        }
    }

    /** Read-only attribution for an actual native consumption callback, not an input permit. */
    public boolean nativeInputLeaseActive(
            io.github.recrivenvi.minecraftprotocol.safety.InputContextEpoch.Snapshot expected) {
        return !this.closed.get()
                && expected == this.nativeContext
                && this.protocolState.nativeInputLeaseActive(expected);
    }

    private boolean currentUserEvent(JsonObject event) {
        if (!currentConsoleEvent(event)) return false;
        if (event.has("stateStream")
                && "client_target_block".equals(event.get("stateStream").getAsString())) {
            var context = nativeContext;
            return !closed.get()
                    && context != null
                    && context.worldAvailable()
                    && event.has("streamContext")
                    && event.get("streamContext").isJsonObject()
                    && context.opaqueId()
                            .equals(
                                    event.getAsJsonObject("streamContext")
                                            .get("opaqueId")
                                            .getAsString())
                    && context.generation()
                            == event.getAsJsonObject("streamContext").get("generation").getAsLong();
        }
        if (!playerStates.current(event)) return false;
        if (PlayerStateStream.isStateEvent(event)) {
            var context = nativeContext;
            return !closed.get()
                    && context != null
                    && context.worldAvailable()
                    && context.opaqueId()
                            .equals(
                                    event.getAsJsonObject("streamContext")
                                            .get("opaqueId")
                                            .getAsString());
        }
        if (!event.has("type") || !"event.resync.snapshot".equals(event.get("type").getAsString()))
            return true;
        if (!event.has("snapshot") || !event.get("snapshot").isJsonObject()) return false;
        JsonObject snapshot = event.getAsJsonObject("snapshot");
        var context = nativeContext;
        return !closed.get()
                && (context == null
                        ? !snapshot.has("inputContextId")
                        : snapshot.has("inputContextId")
                                && context.opaqueId()
                                        .equals(snapshot.get("inputContextId").getAsString()));
    }

    private boolean currentConsoleEvent(JsonObject event) {
        return !event.has("type")
                || !"server.console.output".equals(event.get("type").getAsString())
                || !closed.get() && protocolState.hasScope("server_console");
    }

    @Override
    public void close() {
        synchronized (this.transportLifecycle) {
            if (!this.closed.compareAndSet(false, true)) return;
            // Owner-thread shutdown releases native held state before cancellation publishes
            // its unconfirmed HTTP outcome. Non-owner shutdown still awaits native drain below.
            try {
                this.closingInputRelease = this.service.releaseAllInput("transport_closing");
            } catch (Throwable error) {
                this.closingInputRelease = CompletableFuture.failedFuture(error);
            }
            this.ready.completeExceptionally(new IllegalStateException("Runtime closed"));
            this.eventHub.close();
            this.playerStates.close();
            this.debugEventHub.close();
            this.conditions.close();
            this.debugBatches.close();
            this.automation.close();
            this.commandGate.close();
            this.protocolState.close();
            if (this.extensions != null) this.extensions.close();
            this.peerDelegations.close();
            this.recording.close();
            if (this.serverChannel != null) this.serverChannel.close();
            // Vanilla may terminate the JVM before Netty's asynchronous close listener runs.
            // Withdraw discovery synchronously after the Runtime rejects new work.
            if (this.endpoint != null) this.endpoint.close();
            if (this.workerGroup != null) this.workerGroup.shutdownGracefully();
            if (this.bossGroup != null) this.bossGroup.shutdownGracefully();
        }
    }

    private final class AuthorizationHandler extends ChannelInboundHandlerAdapter {
        private final byte[] expected = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);

        @Override
        public void channelRead(ChannelHandlerContext context, Object message) {
            if (!(message instanceof FullHttpRequest request)) {
                context.fireChannelRead(message);
                return;
            }

            String requestId = UUID.randomUUID().toString();
            try {
                requestId = requestId(request);
                validateHostAndOrigin(request);
                String authorization = request.headers().get(HttpHeaderNames.AUTHORIZATION);
                if (authorization == null
                        || !MessageDigest.isEqual(
                                this.expected, authorization.getBytes(StandardCharsets.UTF_8))) {
                    throw new ProtocolState.ProtocolException(
                            "UNAUTHORIZED", 401, "Missing or invalid Bearer token");
                }
                String expectedInstance = boundedHeader(request, RuntimeEndpoint.INSTANCE_HEADER);
                if (expectedInstance != null && !runtimeInstanceId.equals(expectedInstance)) {
                    throw new ProtocolState.ProtocolException(
                            "RUNTIME_INSTANCE_MISMATCH",
                            409,
                            "Runtime instance changed; explicitly reconnect to the intended instance");
                }
                securityGate.admit(
                        context.channel(),
                        request.method().name(),
                        new QueryStringDecoder(request.uri()).path());
                protocolState.agentActivity();
                if (new QueryStringDecoder(request.uri()).path().equals("/v0/events")) {
                    protocolState.requireScope("event");
                    String category =
                            stringQuery(new QueryStringDecoder(request.uri()), "category", "USER");
                    worldReads.authorize(category);
                    context.channel().attr(EVENT_READ_CATEGORY).set(category);
                    context.channel().attr(EVENT_REQUEST_URI).set(request.uri());
                    request.setUri("/v0/events");
                    String leaseId = boundedHeader(request, ProtocolState.LEASE_HEADER);
                    if (leaseId != null) {
                        protocolState.requireLease(leaseId);
                        context.channel().attr(CONTROL_LEASE_CHANNEL).set(leaseId);
                    }
                }
                context.fireChannelRead(message);
            } catch (Throwable throwable) {
                protocolState.audit(
                        requestId,
                        auditConnectionId(context.channel()),
                        new QueryStringDecoder(request.uri()).path(),
                        "rejected");
                if (NATIVE_ENVELOPE_PATHS.contains(new QueryStringDecoder(request.uri()).path()))
                    sendNativeError(context, requestId, throwable);
                else sendError(context, requestId, throwable);
                ReferenceCountUtil.release(message);
            }
        }
    }

    private final class RequestHandler extends SimpleChannelInboundHandler<Object> {
        @Override
        protected void channelRead0(ChannelHandlerContext context, Object message) {
            if (message instanceof FullHttpRequest request) {
                this.handleHttp(context, request);
            } else if (message instanceof TextWebSocketFrame frame) {
                eventHub(context.channel()).accept(context.channel(), frame.text());
            } else if (message instanceof WebSocketFrame frame
                    && !(frame instanceof TextWebSocketFrame)) {
                frame.retain();
                context.fireChannelRead(frame);
            }
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext context, Object event)
                throws Exception {
            if (event
                    == WebSocketServerProtocolHandler.ServerHandshakeStateEvent
                            .HANDSHAKE_COMPLETE) {
                presenceWebSockets.add(context.channel().id().asLongText());
                String requestUri = context.channel().attr(EVENT_REQUEST_URI).get();
                eventHub(context.channel())
                        .register(
                                context.channel(),
                                new QueryStringDecoder(
                                        requestUri == null ? "/v0/events" : requestUri));
            }
            super.userEventTriggered(context, event);
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) throws Exception {
            presenceWebSockets.remove(context.channel().id().asLongText());
            eventHub.unregister(context.channel());
            debugEventHub.unregister(context.channel());
            securityGate.remove(context.channel());
            protocolState.releaseLeaseIfMatches(
                    context.channel().attr(CONTROL_LEASE_CHANNEL).get(),
                    "control_channel_disconnected");
            super.channelInactive(context);
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext context) throws Exception {
            eventHub(context.channel()).channelWritable(context.channel());
            super.channelWritabilityChanged(context);
        }

        private void handleHttp(ChannelHandlerContext context, FullHttpRequest request) {
            QueryStringDecoder uri = new QueryStringDecoder(request.uri());
            String path = uri.path();
            ProtocolState.RequestMetadata metadata;
            try {
                metadata = metadata(request);
                this.dispatch(context, request, uri, path, metadata);
            } catch (Throwable throwable) {
                String requestId = safeRequestId(request);
                protocolState.audit(
                        requestId, auditConnectionId(context.channel()), path, "rejected");
                if (NATIVE_ENVELOPE_PATHS.contains(path))
                    sendNativeError(context, requestId, throwable);
                else sendError(context, requestId, throwable);
            }
        }

        private void dispatch(
                ChannelHandlerContext context,
                FullHttpRequest request,
                QueryStringDecoder uri,
                String path,
                ProtocolState.RequestMetadata metadata) {
            if (NATIVE_ENVELOPE_PATHS.contains(path)) {
                if (request.method() != HttpMethod.POST)
                    throw NativeSurface.unsupported("This native route requires POST");
                JsonObject body = jsonBody(request);
                var future =
                        switch (path) {
                            case "/v0/native/read" -> {
                                protocolState.requireScope("read");
                                var query =
                                        NativeSurface.validate(
                                                GSON.fromJson(body, NativeReadRequest.class));
                                protocolState.requireScope(
                                        query.kind() == NativeReadKind.SCREEN
                                                ? "ui"
                                                : "debug.world.read");
                                var capture =
                                        query.kind() == NativeReadKind.EXTENSION_PROVIDER
                                                ? nativeExtensionProvider(query)
                                                : service.nativeRead(query);
                                yield capture.thenApply(
                                        snapshot ->
                                                GSON.toJsonTree(nativeSurface.page(query, snapshot))
                                                        .getAsJsonObject());
                            }
                            case "/v0/native/command" -> {
                                protocolState.requireScope("debug.world");
                                var command =
                                        NativeSurface.validate(
                                                GSON.fromJson(body, NativeCommandRequest.class));
                                if (command.direct() == null) protocolState.requireScope("command");
                                var admitted = new java.util.concurrent.atomic.AtomicBoolean();
                                yield protocolState.operate(
                                        work ->
                                                service.nativeCommand(
                                                                command,
                                                                snapshot -> {
                                                                    nativeSurface.requireRevision(
                                                                            snapshot,
                                                                            command
                                                                                    .expectedRevision());
                                                                    if (!admitted.compareAndSet(
                                                                            false, true)) return;
                                                                    var evidence = new JsonObject();
                                                                    evidence.addProperty(
                                                                            "requestId",
                                                                            metadata.requestId());
                                                                    evidence.addProperty(
                                                                            "nativeEffectConfirmed",
                                                                            false);
                                                                    recording.contaminate(
                                                                            "DEBUG_PRIVILEGED",
                                                                            "native.command.admitted",
                                                                            evidence);
                                                                },
                                                                work)
                                                        .thenApply(
                                                                value -> {
                                                                    var response =
                                                                            GSON.toJsonTree(value)
                                                                                    .getAsJsonObject();
                                                                    if (Boolean.TRUE.equals(
                                                                            command
                                                                                    .includeEvidence()))
                                                                        response.addProperty(
                                                                                "evidenceAuthority",
                                                                                "DEBUG_PRIVILEGED");
                                                                    return response;
                                                                }));
                            }
                            default -> {
                                protocolState.requireScope("ui");
                                protocolState.requireScope("control");
                                var focus = GSON.fromJson(body, NativeFocusRequest.class);
                                if (focus.handle() == null
                                        || focus.handle().isBlank()
                                        || focus.expectedRevision() == null)
                                    throw NativeSurface.unsupported(
                                            "Focus requires an observed handle and revision");
                                yield protocolState.operate(
                                        work ->
                                                service.nativeFocus(
                                                                focus,
                                                                snapshot ->
                                                                        nativeSurface
                                                                                .requireRevision(
                                                                                        snapshot,
                                                                                        focus
                                                                                                .expectedRevision()),
                                                                work)
                                                        .thenApply(
                                                                value ->
                                                                        GSON.toJsonTree(value)
                                                                                .getAsJsonObject()));
                            }
                        };
                sendNativeFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(future, metadata.deadlineAtMillis()));
                return;
            }
            if ((service instanceof HeadlessRuntimeService)) {
                if (path.equals("/v0/control/acquire") || path.equals("/v0/control/renew")) {
                    protocolState.requireScope("control");
                    throw new ProtocolState.ProtocolException(
                            "TAKEOVER_NOT_APPLICABLE",
                            409,
                            "Dedicated server has no player input surface");
                }
                boolean available =
                        Set.of(
                                                "/v0/session",
                                                "/v0/capabilities",
                                                "/v0/readiness",
                                                "/v0/control/status",
                                                "/v0/control/mode",
                                                "/v0/control/task",
                                                "/v0/audit",
                                                "/v0/world/fingerprint",
                                                "/v0/observe/deep",
                                                "/v0/observe/deep/capabilities",
                                                "/v0/debug/status",
                                                "/v0/debug/capabilities",
                                                "/v0/debug/arm",
                                                "/v0/debug/renew",
                                                "/v0/debug/disarm",
                                                "/v0/debug/mutations",
                                                "/v0/debug/batches",
                                                "/v0/debug/evidence",
                                                "/v0/extensions",
                                                "/v0/extensions/document",
                                                "/v0/extensions/resources",
                                                "/v0/providers",
                                                "/v0/providers/read",
                                                "/v0/state/frames",
                                                "/v0/wait/until",
                                                "/v0/assert",
                                                "/v0/events/resync",
                                                "/v0/diagnostics/phase9a/storage/read",
                                                "/v0/recordings",
                                                "/v0/server/console",
                                                "/v0/server/peer/delegations",
                                                "/v0/server/console/suggestions",
                                                "/v0/server/console/commands")
                                        .contains(path)
                                || path.startsWith("/v0/operations/")
                                || path.startsWith("/v0/recordings/")
                                || path.startsWith("/v0/server/peer/delegations/")
                                || path.startsWith("/v0/requests/");
                if (!available)
                    throw new ProtocolState.ProtocolException(
                            "CAPABILITY_UNAVAILABLE",
                            409,
                            "This surface is unavailable on the dedicated server Runtime");
                if (path.startsWith("/v0/operations/")
                        && protocolState
                                .operationDiagnosticDomains(
                                        path.substring("/v0/operations/".length())
                                                .replace("/wait", ""))
                                .isEmpty()) protocolState.requireScope("server_console");
            }
            if (request.method() == HttpMethod.GET && path.equals("/v0/session")) {
                read(
                        context,
                        metadata,
                        path,
                        "read",
                        () -> connectionSnapshot(service.session(), false));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/capabilities")) {
                read(
                        context,
                        metadata,
                        path,
                        "read",
                        () -> connectionSnapshot(service.capabilities(), true));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/extensions")) {
                read(
                        context,
                        metadata,
                        path,
                        "read",
                        () -> CompletableFuture.completedFuture(extensionCatalog()));
            } else if (request.method() == HttpMethod.GET
                    && path.equals("/v0/extensions/resources")) {
                protocolState.requireScope("debug");
                read(
                        context,
                        metadata,
                        path,
                        "read",
                        () -> {
                            if (extensions == null)
                                throw new ProtocolState.ProtocolException(
                                        "CAPABILITY_UNAVAILABLE", 409, "No extension environment");
                            return CompletableFuture.completedFuture(
                                    extensions.resourceDiagnostics());
                        });
            } else if (request.method() == HttpMethod.GET
                    && path.equals("/v0/extensions/document")) {
                read(
                        context,
                        metadata,
                        path,
                        "read",
                        () -> CompletableFuture.completedFuture(extensionDocument(uri)));
            } else if (path.equals("/v0/server/peer/delegations")
                    || path.startsWith("/v0/server/peer/delegations/")) {
                protocolState.requireScope("server_peer");
                if (request.method() == HttpMethod.GET
                        && path.equals("/v0/server/peer/delegations"))
                    sendImmediate(context, metadata, path, peerDelegations.list());
                else if (request.method() == HttpMethod.POST
                        && path.equals("/v0/server/peer/delegations"))
                    sendJsonFuture(
                            context, metadata, path, peerDelegations.issue(jsonBody(request)));
                else if (request.method() == HttpMethod.DELETE
                        && path.startsWith("/v0/server/peer/delegations/"))
                    sendImmediate(
                            context,
                            metadata,
                            path,
                            peerDelegations.revoke(
                                    path.substring("/v0/server/peer/delegations/".length())));
                else
                    throw new ProtocolState.ProtocolException(
                            "METHOD_NOT_ALLOWED", 405, "Unsupported delegation method");
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/server/peer/delegation")) {
                protocolState.requireScope("read");
                protocolState.requireScope("debug");
                sendJsonFuture(
                        context, metadata, path, service.attachPeerDelegation(jsonBody(request)));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/server/console")) {
                protocolState.requireScope("read");
                protocolState.requireScope("server_console");
                if (serverConsole() == null)
                    throw new ProtocolState.ProtocolException(
                            "CAPABILITY_UNAVAILABLE",
                            409,
                            "No independent server console on this Runtime");
                for (String name : uri.parameters().keySet())
                    if (!Set.of("after", "limit").contains(name)
                            || uri.parameters().get(name).size() != 1)
                        throw new ProtocolState.ProtocolException(
                                "INVALID_CONSOLE_QUERY", 400, "Only one after/limit is allowed");
                long after;
                int limit;
                try {
                    after = Long.parseLong(stringQuery(uri, "after", "0"));
                    limit = Integer.parseInt(stringQuery(uri, "limit", "64"));
                } catch (NumberFormatException invalid) {
                    throw new ProtocolState.ProtocolException(
                            "INVALID_CONSOLE_QUERY", 400, "Integer console cursor/limit required");
                }
                sendImmediate(context, metadata, path, serverConsole().read(after, limit));
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/server/console/suggestions")) {
                protocolState.requireScope("read");
                protocolState.requireScope("server_console");
                if (serverConsole() == null)
                    throw new ProtocolState.ProtocolException(
                            "CAPABILITY_UNAVAILABLE",
                            409,
                            "No independent server console on this Runtime");
                JsonObject body = jsonBody(request);
                if (!Set.of("input", "cursor").containsAll(body.keySet()) || !body.has("input"))
                    throw new ProtocolState.ProtocolException(
                            "INVALID_CONSOLE_QUERY", 400, "input and optional cursor required");
                if (!body.get("input").isJsonPrimitive()
                        || !body.getAsJsonPrimitive("input").isString())
                    throw new ProtocolState.ProtocolException(
                            "INVALID_CONSOLE_QUERY", 400, "input must be a string");
                String input = body.get("input").getAsString();
                int cursor;
                try {
                    if (body.has("cursor")
                            && (!body.get("cursor").isJsonPrimitive()
                                    || !body.getAsJsonPrimitive("cursor").isNumber()))
                        throw new IllegalArgumentException();
                    cursor =
                            body.has("cursor")
                                    ? body.get("cursor").getAsBigDecimal().intValueExact()
                                    : input.length();
                } catch (RuntimeException invalid) {
                    throw new ProtocolState.ProtocolException(
                            "INVALID_CONSOLE_QUERY", 400, "cursor must be an integer");
                }
                long deadline =
                        Math.min(
                                System.currentTimeMillis() + 1500,
                                metadata.deadlineAtMillis() > 0
                                        ? metadata.deadlineAtMillis()
                                        : Long.MAX_VALUE);
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(
                                serverConsole()
                                        .complete(
                                                input,
                                                cursor,
                                                () -> {
                                                    protocolState.requireScope("read");
                                                    protocolState.requireScope("server_console");
                                                    if (System.currentTimeMillis() >= deadline)
                                                        throw new ProtocolState.ProtocolException(
                                                                "DEADLINE_EXCEEDED",
                                                                408,
                                                                "Console completion expired");
                                                }),
                                deadline));
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/server/console/commands")) {
                protocolState.requireScope("server_console");
                protocolState.requireScope("command");
                protocolState.requireScope("control");
                protocolState.requireOperateIntent();
                if (serverConsole() == null)
                    throw new ProtocolState.ProtocolException(
                            "CAPABILITY_UNAVAILABLE",
                            409,
                            "No independent server console on this Runtime");
                JsonObject body = jsonBody(request);
                if (!body.keySet().equals(Set.of("command")))
                    throw new ProtocolState.ProtocolException(
                            "INVALID_CONSOLE_COMMAND", 400, "A single command field is required");
                String command = requiredString(body, "command");
                long deadline =
                        Math.min(
                                System.currentTimeMillis() + 5000,
                                metadata.deadlineAtMillis() > 0
                                        ? metadata.deadlineAtMillis()
                                        : Long.MAX_VALUE);
                String idempotency =
                        metadata.idempotencyKey() == null
                                ? null
                                : path + ":" + metadata.idempotencyKey() + ":" + body;
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.idempotent(
                                idempotency,
                                () ->
                                        CompletableFuture.completedFuture(
                                                protocolState.startOperation(
                                                        id ->
                                                                protocolState.applyDeadline(
                                                                        protocolState.operate(
                                                                                work ->
                                                                                        serverConsole()
                                                                                                .execute(
                                                                                                        command,
                                                                                                        id,
                                                                                                        work,
                                                                                                        () -> {
                                                                                                            protocolState
                                                                                                                    .requireScope(
                                                                                                                            "server_console");
                                                                                                            protocolState
                                                                                                                    .requireScope(
                                                                                                                            "command");
                                                                                                            protocolState
                                                                                                                    .requireScope(
                                                                                                                            "control");
                                                                                                            if (System
                                                                                                                            .currentTimeMillis()
                                                                                                                    >= deadline)
                                                                                                                throw new ProtocolState
                                                                                                                        .ProtocolException(
                                                                                                                        "DEADLINE_EXCEEDED",
                                                                                                                        408,
                                                                                                                        "Console dispatch deadline expired");
                                                                                                        })),
                                                                        deadline),
                                                        false))));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/readiness")) {
                read(context, metadata, path, "read", service::readiness);
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/diagnostics/hooks")) {
                read(context, metadata, path, "diagnostics", service::hookManifest);
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/diagnostics/events/stress")) {
                protocolState.requireScope("diagnostics");
                protocolState.requireOperateIntent();
                JsonObject body = jsonBody(request);
                int count = body.has("count") ? body.get("count").getAsInt() : 1;
                int payloadBytes =
                        body.has("payloadBytes") ? body.get("payloadBytes").getAsInt() : 0;
                if (count < 1 || count > 8192 || payloadBytes < 0 || payloadBytes > 4096) {
                    throw new ProtocolState.ProtocolException(
                            "INVALID_EVENT_STRESS",
                            400,
                            "count must be 1..8192 and payloadBytes 0..4096");
                }
                try (AgentControlSession.OperateWork work = protocolState.beginOperate();
                        AgentControlSession.Guard modeGuard = work.enter()) {
                    String filler = "x".repeat(payloadBytes);
                    for (int index = 0; index < count; index++) {
                        JsonObject event = new JsonObject();
                        event.addProperty("type", "diagnostics.event.self_test");
                        event.addProperty("category", "diagnostics");
                        event.addProperty("index", index);
                        if (!filler.isEmpty()) event.addProperty("payload", filler);
                        broadcast(event);
                    }
                    JsonObject result = new JsonObject();
                    result.addProperty("type", "diagnostics.event_stress");
                    result.addProperty("published", count);
                    result.addProperty("payloadBytes", payloadBytes);
                    result.addProperty("resumeCursor", eventHub.currentSequence());
                    sendImmediate(context, metadata, path, result);
                }
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/server/peer")) {
                read(context, metadata, path, "read", service::peerStatus);
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/server/peer/probe")) {
                read(context, metadata, path, "read", service::peerProbe);
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/trace")) {
                read(context, metadata, path, "diagnostics", service::trace);
            } else if (request.method() == HttpMethod.GET
                    && path.equals("/v0/diagnostics/thread")) {
                read(
                        context,
                        metadata,
                        path,
                        "diagnostics",
                        () -> service.threadProbe(stringQuery(uri, "affinity", "client")));
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/diagnostics/ui/test-screen")) {
                protocolState.requireScope("diagnostics");
                protocolState.requireScope("control");
                protocolState.requireScope("fixture");
                CompletableFuture<JsonObject> fixture =
                        protocolState.operate(service::openAutomationProbeScreen);
                fixture = observeFixture(fixture, metadata.requestId(), "fixture.ui.test_screen");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(fixture, metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/audit")) {
                protocolState.requireScope("diagnostics");
                sendImmediate(
                        context,
                        metadata,
                        path,
                        protocolState.auditSnapshot(intQuery(uri, "limit", 64)));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/operations")) {
                protocolState.requireScope("read");
                sendImmediate(context, metadata, path, protocolState.descriptors());
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/security/context")) {
                protocolState.requireScope("diagnostics");
                sendImmediate(context, metadata, path, protocolState.securityContext());
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/events/resync")) {
                protocolState.requireScope("event");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        resyncSnapshot(stringQuery(uri, "category", "USER")));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/ui/tree")) {
                var category = uiCategory(stringQuery(uri, "category", "USER"));
                read(context, metadata, path, "ui", () -> uiRead(category));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/ui/resolve")) {
                protocolState.requireScope("ui");
                JsonObject selector = jsonBody(request);
                if (selector.has("category")
                        && (!selector.get("category").isJsonPrimitive()
                                || !selector.get("category").getAsJsonPrimitive().isString())) {
                    throw new ProtocolState.ProtocolException(
                            "INVALID_UI_CATEGORY", 400, "UI category must be USER or DEBUG");
                }
                var category =
                        uiCategory(
                                selector.has("category")
                                        ? selector.get("category").getAsString()
                                        : "USER");
                selector.remove("category");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(
                                guardedUiRead(
                                        category.name(),
                                        () -> automation.resolve(selector, category)),
                                metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/ui/action")) {
                protocolState.requireScope("ui");
                protocolState.requireScope("input");
                ProtocolState.InputGuard inputGuard =
                        protocolState.captureInputGuard(metadata.leaseId());
                JsonObject body = jsonBody(request);
                Supplier<CompletableFuture<JsonObject>> action =
                        () ->
                                service.validatePreconditions(
                                                metadata.expectedScreenRevision(),
                                                metadata.expectedMenuRevision())
                                        .thenCompose(
                                                ignored ->
                                                        automation.uiAction(
                                                                body,
                                                                inputGuard,
                                                                supplier ->
                                                                        protocolState.admitInput(
                                                                                inputGuard,
                                                                                supplier),
                                                                metadata.expectedMenuRevision()
                                                                        != null,
                                                                inputPreflight(metadata)));
                String idempotencyKey =
                        metadata.idempotencyKey() == null
                                ? null
                                : inputIdempotencyKey(path, metadata.idempotencyKey(), inputGuard);
                CompletableFuture<JsonObject> future =
                        protocolState.idempotent(idempotencyKey, action);
                future.thenAccept(result -> recording.recordEvent("ui.action", result));
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(future, metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/ui/vision/context")) {
                protocolState.requireScope("ui");
                protocolState.requireScope("capture");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(
                                automation.visionContext(), metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/render/facts")) {
                read(context, metadata, path, "read", service::renderFacts);
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/player")) {
                worldRead(context, metadata, uri, path, true, service::playerState);
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/command/player")) {
                protocolState.requireScope("command");
                JsonObject body = jsonBody(request);
                String action = body.has("action") ? requiredString(body, "action") : "execute";
                if (!Set.of("execute", "discover", "batch").contains(action))
                    throw new ProtocolState.ProtocolException(
                            "INVALID_PLAYER_COMMAND",
                            400,
                            "Command action must be execute, discover or batch");
                Set<String> fields =
                        switch (action) {
                            case "discover" ->
                                    Set.of(
                                            "action",
                                            "input",
                                            "cursor",
                                            "maxResults",
                                            "completionSource");
                            case "batch" -> Set.of("action", "commands");
                            default -> Set.of("action", "command", "route");
                        };
                for (String field : body.keySet())
                    if (!fields.contains(field))
                        throw new ProtocolState.ProtocolException(
                                "INVALID_PLAYER_COMMAND",
                                400,
                                "Unexpected command field: " + field);
                if (action.equals("discover")) {
                    protocolState.requireScope("read");
                    if (body.has("input")
                            && (!body.get("input").isJsonPrimitive()
                                    || !body.getAsJsonPrimitive("input").isString()))
                        throw new ProtocolState.ProtocolException(
                                "INVALID_COMMAND_DISCOVERY", 400, "input must be text");
                    String input = body.has("input") ? body.get("input").getAsString() : "";
                    int cursor = commandInteger(body, "cursor", input.length());
                    int maxResults = commandInteger(body, "maxResults", 32);
                    new PlayerCommandDiscovery.Query(input, cursor, maxResults);
                    String completionSource =
                            body.has("completionSource")
                                    ? requiredString(body, "completionSource")
                                    : "CLIENT_LOCAL";
                    if (!Set.of("CLIENT_LOCAL", "SERVER").contains(completionSource))
                        throw new ProtocolState.ProtocolException(
                                "INVALID_COMMAND_DISCOVERY",
                                400,
                                "completionSource must be CLIENT_LOCAL or SERVER");
                    Runnable authorization = commandAuthorization(metadata, true);
                    sendJsonFuture(
                            context,
                            metadata,
                            path,
                            protocolState.applyDeadline(
                                    completionSource.equals("SERVER")
                                            ? service.completePlayerCommands(
                                                    input, cursor, maxResults, authorization)
                                            : service.discoverPlayerCommands(
                                                    input, cursor, maxResults, authorization),
                                    metadata.deadlineAtMillis()));
                    return;
                }
                if (action.equals("batch")) {
                    if (!body.has("commands")
                            || !body.get("commands").isJsonArray()
                            || body.getAsJsonArray("commands").isEmpty()
                            || body.getAsJsonArray("commands").size() > 32)
                        throw new ProtocolState.ProtocolException(
                                "PLAYER_COMMAND_BATCH_BUDGET_EXCEEDED",
                                413,
                                "Batch requires 1..32 commands");
                    List<String> commands = new java.util.ArrayList<>();
                    for (var item : body.getAsJsonArray("commands")) {
                        if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString())
                            throw new ProtocolState.ProtocolException(
                                    "INVALID_PLAYER_COMMAND_BATCH",
                                    400,
                                    "Every command must be text");
                        commands.add(PlayerCommandPolicy.normalize(item.getAsString()));
                    }
                    sendJsonFuture(
                            context,
                            metadata,
                            path,
                            protocolState.applyDeadline(
                                    protocolState.operate(
                                            work ->
                                                    service.nativePlayerCommandBatch(
                                                            commands,
                                                            work,
                                                            commandAuthorization(metadata, false),
                                                            metadata.requestId())),
                                    metadata.deadlineAtMillis()));
                    return;
                }
                if (!body.has("command")
                        || !body.get("command").isJsonPrimitive()
                        || !body.getAsJsonPrimitive("command").isString()) {
                    throw new ProtocolState.ProtocolException(
                            "INVALID_PLAYER_COMMAND", 400, "Missing command");
                }
                String route = body.has("route") ? requiredString(body, "route") : "AUTO";
                if (!Set.of("AUTO", "CHAT", "NATIVE").contains(route))
                    throw new ProtocolState.ProtocolException(
                            "INVALID_COMMAND_ROUTE",
                            400,
                            "Command route must be AUTO, CHAT or NATIVE");
                boolean nativeRoute =
                        route.equals("NATIVE")
                                || route.equals("AUTO")
                                        && protocolState.controlPresence().mode()
                                                == AgentControlSession.Mode.OPERATE;
                CompletableFuture<JsonObject> command;
                if (nativeRoute) {
                    String normalized =
                            PlayerCommandPolicy.normalize(body.get("command").getAsString());
                    Runnable authorization =
                            () -> {
                                protocolState.requireScope("command");
                                if (metadata.deadlineAtMillis() > 0
                                        && System.currentTimeMillis()
                                                >= metadata.deadlineAtMillis())
                                    throw new ProtocolState.ProtocolException(
                                            "DEADLINE_EXCEEDED",
                                            408,
                                            "Command deadline exceeded before native submission");
                            };
                    command =
                            protocolState.operate(
                                    work ->
                                            service.nativePlayerCommand(
                                                    normalized,
                                                    work,
                                                    authorization,
                                                    metadata.requestId()));
                } else {
                    protocolState.requireScope("control");
                    protocolState.requireScope("input");
                    ProtocolState.InputGuard inputGuard =
                            protocolState.captureInputGuard(metadata.leaseId());
                    command =
                            automation.playerCommand(
                                    body.get("command").getAsString(),
                                    inputGuard,
                                    supplier -> protocolState.admitInput(inputGuard, supplier));
                }
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(command, metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/server/player")) {
                worldRead(context, metadata, uri, path, false, service::serverPlayerState);
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/world/block")) {
                worldRead(
                        context,
                        metadata,
                        uri,
                        path,
                        false,
                        () ->
                                service.blockState(
                                        intQuery(uri, "x", 0),
                                        intQuery(uri, "y", 0),
                                        intQuery(uri, "z", 0)));
            } else if (request.method() == HttpMethod.GET
                    && path.equals("/v0/server/world/block")) {
                worldRead(
                        context,
                        metadata,
                        uri,
                        path,
                        false,
                        () ->
                                service.serverBlockState(
                                        intQuery(uri, "x", 0),
                                        intQuery(uri, "y", 0),
                                        intQuery(uri, "z", 0)));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/world/entities")) {
                worldRead(
                        context,
                        metadata,
                        uri,
                        path,
                        false,
                        () -> service.entities(doubleQuery(uri, "radius", 16.0)));
            } else if (request.method() == HttpMethod.GET
                    && path.equals("/v0/server/world/entities")) {
                worldRead(
                        context,
                        metadata,
                        uri,
                        path,
                        false,
                        () -> service.serverEntities(doubleQuery(uri, "radius", 16.0)));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/providers")) {
                protocolState.requireScope("read");
                sendImmediate(context, metadata, path, observation.descriptors());
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/providers/read")) {
                protocolState.requireScope("read");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(
                                observation.read(jsonBody(request)), metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/state/frames")) {
                protocolState.requireScope("read");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(
                                observation.stateFrame(jsonBody(request)),
                                metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/capture/info")) {
                read(context, metadata, path, "capture", service::captureInfo);
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/world/fingerprint")) {
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        worldReads.internal(
                                stringQuery(uri, "category", "USER"), service::worldFingerprint));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/world/scene")) {
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(
                                worldReads.scene(
                                        stringQuery(uri, "category", "USER"), worldQuery(uri)),
                                metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/world/region")) {
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(
                                worldReads.region(jsonBody(request)), metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/debug/status")) {
                protocolState.requireScope("debug");
                sendImmediate(context, metadata, path, protocolState.debugStatus());
            } else if (request.method() == HttpMethod.GET
                    && path.equals("/v0/debug/capabilities")) {
                protocolState.requireScope("debug");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        service.phase9cDebugCapabilities()
                                .thenApply(
                                        capabilities -> {
                                            capabilities.add("batch", debugBatches.capabilities());
                                            capabilities.add(
                                                    "evidence",
                                                    protocolState.debugEvidenceStatus());
                                            return capabilities;
                                        }));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/debug/arm")) {
                protocolState.requireScope("debug");
                JsonObject body = jsonBody(request);
                if (body.has("uiContextId")) {
                    if (!stringSet(body, "namespaces").equals(Set.of("ui"))
                            || body.has("worldFingerprint"))
                        throw new ProtocolState.ProtocolException(
                                "INVALID_DEBUG_ARM",
                                400,
                                "UI Arm requires only namespace ui and uiContextId, never a world context");
                    protocolState.requireDebugScope("ui");
                    sendJsonFuture(
                            context,
                            metadata,
                            path,
                            service.uiDebugContext()
                                    .thenApply(
                                            current ->
                                                    protocolState.armDebug(
                                                            requiredString(body, "uiContextId"),
                                                            current.get("uiContextId")
                                                                    .getAsString(),
                                                            current.get("sessionEpoch")
                                                                    .getAsString(),
                                                            Set.of("ui"),
                                                            optionalLong(body, "ttlMs", 15_000L))));
                    return;
                }
                if (stringSet(body, "namespaces").contains("ui"))
                    throw new ProtocolState.ProtocolException(
                            "INVALID_DEBUG_ARM", 400, "UI namespace requires uiContextId");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        service.worldFingerprint()
                                .thenCombine(
                                        service.phase9cDebugCapabilities(),
                                        (fingerprint, capabilities) ->
                                                protocolState.armDebug(
                                                        body.get("worldFingerprint").getAsString(),
                                                        fingerprint
                                                                .get("worldFingerprint")
                                                                .getAsString(),
                                                        capabilities
                                                                .get("sessionEpoch")
                                                                .getAsString(),
                                                        stringSet(body, "namespaces"),
                                                        optionalLong(body, "ttlMs", 15_000L))));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/debug/renew")) {
                protocolState.requireScope("debug");
                JsonObject body = jsonBody(request);
                if (protocolState.debugStatus().has("uiContextId")) {
                    sendJsonFuture(
                            context,
                            metadata,
                            path,
                            service.uiDebugContext()
                                    .thenApply(
                                            current ->
                                                    protocolState.renewDebug(
                                                            metadata.debugArmId(),
                                                            current.get("uiContextId")
                                                                    .getAsString(),
                                                            current.get("sessionEpoch")
                                                                    .getAsString(),
                                                            optionalLong(body, "ttlMs", 15_000L))));
                    return;
                }
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        service.worldFingerprint()
                                .thenCombine(
                                        service.phase9cDebugCapabilities(),
                                        (fingerprint, capabilities) ->
                                                protocolState.renewDebug(
                                                        metadata.debugArmId(),
                                                        fingerprint
                                                                .get("worldFingerprint")
                                                                .getAsString(),
                                                        capabilities
                                                                .get("sessionEpoch")
                                                                .getAsString(),
                                                        optionalLong(body, "ttlMs", 15_000L))));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/debug/disarm")) {
                protocolState.requireScope("debug");
                sendImmediate(context, metadata, path, protocolState.disarmDebug("client_disarm"));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/debug/mutations")) {
                JsonObject body = jsonBody(request);
                String operation = requiredString(body, "operation");
                String domain = debugDomain(operation);
                protocolState.requireDebugScope(domain);
                protocolState.requireDebugCredential(metadata.debugArmId());
                protocolState.requireOperateIntent();
                body.addProperty("debugOperationId", metadata.requestId());
                JsonObject started =
                        debugEvent("debug.operation.started", body, metadata.requestId());
                broadcast(started);
                CompletableFuture<JsonObject> mutation =
                        protocolState.operate(
                                work ->
                                        service.phase9cDebugMutation(
                                                body, singleDebugAuthorization(metadata, work)));
                mutation.whenComplete(
                        (result, error) -> {
                            if (error == null) {
                                observeDebugMutation(result);
                            } else {
                                JsonObject failed =
                                        debugEvent(
                                                "debug.operation.failed",
                                                body,
                                                metadata.requestId());
                                Throwable cause = unwrap(error);
                                JsonObject partial = PartialDebugMutation.result(cause);
                                if (partial != null) observeDebugMutation(partial);
                                failed.addProperty(
                                        "error",
                                        cause
                                                        instanceof
                                                        ProtocolState.ProtocolException
                                                                protocolException
                                                ? protocolException.code()
                                                : cause.getClass().getSimpleName());
                                broadcast(failed);
                            }
                        });
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(mutation, metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/debug/batches")) {
                JsonObject body = jsonBody(request);
                if (!body.has("items") || !body.get("items").isJsonArray()) {
                    throw new ProtocolState.ProtocolException(
                            "INVALID_DEBUG_BATCH", 400, "Debug batch requires items");
                }
                for (com.google.gson.JsonElement item : body.getAsJsonArray("items")) {
                    if (!item.isJsonObject())
                        throw new ProtocolState.ProtocolException(
                                "INVALID_DEBUG_BATCH",
                                400,
                                "Every Debug batch item must be an object");
                    protocolState.requireDebugScope(
                            debugDomain(requiredString(item.getAsJsonObject(), "operation")));
                }
                protocolState.requireDebugCredential(metadata.debugArmId());
                protocolState.requireOperateIntent();
                Set<String> diagnosticDomains = new java.util.HashSet<>();
                for (var item : body.getAsJsonArray("items")) {
                    diagnosticDomains.add(
                            requiredString(item.getAsJsonObject(), "operation").startsWith("ui.")
                                    ? "UI"
                                    : "WORLD");
                }
                JsonObject operation =
                        protocolState.startOperation(
                                operationId ->
                                        protocolState.operate(
                                                work ->
                                                        debugBatches.start(
                                                                operationId, body, metadata, work)),
                                false,
                                diagnosticDomains);
                sendImmediate(context, metadata, path, operation);
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/debug/evidence")) {
                protocolState.requireScope("debug");
                sendImmediate(context, metadata, path, protocolState.debugEvidenceStatus());
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/debug/evidence/act/start")) {
                protocolState.requireScope("debug");
                sendImmediate(context, metadata, path, protocolState.startGameplayAct());
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/debug/evidence/act/finish")) {
                protocolState.requireScope("debug");
                JsonObject body = jsonBody(request);
                sendImmediate(
                        context,
                        metadata,
                        path,
                        protocolState.finishGameplayAct(requiredString(body, "actId")));
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/fixture/player/teleport")) {
                protocolState.requireScope("fixture");
                JsonObject body = jsonBody(request);
                CompletableFuture<JsonObject> mutation =
                        protocolState.operate(
                                work ->
                                        service.fixtureTeleport(
                                                body.get("x").getAsDouble(),
                                                body.get("y").getAsDouble(),
                                                body.get("z").getAsDouble(),
                                                work));
                mutation =
                        observeFixture(mutation, metadata.requestId(), "fixture.player.teleport");
                sendJsonFuture(context, metadata, path, mutation);
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/debug/player/health")) {
                protocolState.requireScope("debug");
                protocolState.requireDebugCredential(metadata.debugArmId());
                JsonObject body = jsonBody(request);
                CompletableFuture<JsonObject> mutation =
                        protocolState.operate(
                                work ->
                                        service.worldFingerprint()
                                                .thenCompose(
                                                        fingerprint -> {
                                                            protocolState.requireDebugArm(
                                                                    metadata.debugArmId(),
                                                                    fingerprint
                                                                            .get("worldFingerprint")
                                                                            .getAsString());
                                                            return service.debugSetHealth(
                                                                    body.get("health").getAsFloat(),
                                                                    work);
                                                        }));
                mutation.thenAccept(
                        result ->
                                recording.contaminate(
                                        "DEBUG_PRIVILEGED", "debug.player.health", result));
                sendJsonFuture(context, metadata, path, mutation);
            } else if (request.method() == HttpMethod.POST
                    && service instanceof Phase9AExperimentalService
                    && path.equals("/v0/debug/player/attribute")) {
                protocolState.requireScope("debug");
                protocolState.requireDebugCredential(metadata.debugArmId());
                JsonObject body = jsonBody(request);
                CompletableFuture<JsonObject> mutation =
                        protocolState.operate(
                                work ->
                                        service.worldFingerprint()
                                                .thenCompose(
                                                        fingerprint -> {
                                                            protocolState.requireDebugArm(
                                                                    metadata.debugArmId(),
                                                                    fingerprint
                                                                            .get("worldFingerprint")
                                                                            .getAsString());
                                                            return ((Phase9AExperimentalService)
                                                                            service)
                                                                    .phase9aDebugAttribute(
                                                                            body.get("attributeId")
                                                                                    .getAsString(),
                                                                            body.get("value")
                                                                                    .getAsDouble(),
                                                                            work);
                                                        }));
                mutation.thenAccept(
                        result ->
                                recording.contaminate(
                                        "DEBUG_PRIVILEGED", "debug.player.attribute.set", result));
                sendJsonFuture(context, metadata, path, mutation);
            } else if (request.method() == HttpMethod.POST
                    && service instanceof Phase9AExperimentalService
                    && path.equals("/v0/debug/entity/state")) {
                protocolState.requireScope("debug");
                protocolState.requireDebugCredential(metadata.debugArmId());
                JsonObject body = jsonBody(request);
                CompletableFuture<JsonObject> mutation =
                        protocolState.operate(
                                work ->
                                        service.worldFingerprint()
                                                .thenCompose(
                                                        fingerprint -> {
                                                            protocolState.requireDebugArm(
                                                                    metadata.debugArmId(),
                                                                    fingerprint
                                                                            .get("worldFingerprint")
                                                                            .getAsString());
                                                            return ((Phase9AExperimentalService)
                                                                            service)
                                                                    .phase9aDebugEntityState(
                                                                            body.get("entityUuid")
                                                                                    .getAsString(),
                                                                            body.get("state")
                                                                                    .getAsString(),
                                                                            body.get("value")
                                                                                    .getAsBoolean(),
                                                                            work);
                                                        }));
                mutation.thenAccept(
                        result ->
                                recording.contaminate(
                                        "DEBUG_PRIVILEGED", "debug.entity.state.set", result));
                sendJsonFuture(context, metadata, path, mutation);
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/debug/phase9a/scenario")) {
                protocolState.requireScope("debug");
                protocolState.requireDebugCredential(metadata.debugArmId());
                JsonObject body = jsonBody(request);
                CompletableFuture<JsonObject> mutation =
                        protocolState.operate(
                                work ->
                                        service.worldFingerprint()
                                                .thenCompose(
                                                        fingerprint -> {
                                                            protocolState.requireDebugArm(
                                                                    metadata.debugArmId(),
                                                                    fingerprint
                                                                            .get("worldFingerprint")
                                                                            .getAsString());
                                                            return service.phase9aDebugScenario(
                                                                    body, work);
                                                        }));
                mutation.thenAccept(
                        result ->
                                recording.contaminate(
                                        "DEBUG_PRIVILEGED", "debug.phase9a.scenario", result));
                sendJsonFuture(context, metadata, path, mutation);
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/debug/world/block")) {
                protocolState.requireScope("debug");
                protocolState.requireDebugCredential(metadata.debugArmId());
                JsonObject body = jsonBody(request);
                CompletableFuture<JsonObject> mutation =
                        protocolState.operate(
                                work ->
                                        service.worldFingerprint()
                                                .thenCompose(
                                                        fingerprint -> {
                                                            protocolState.requireDebugArm(
                                                                    metadata.debugArmId(),
                                                                    fingerprint
                                                                            .get("worldFingerprint")
                                                                            .getAsString());
                                                            return service.debugSetBlock(
                                                                    body.get("x").getAsInt(),
                                                                    body.get("y").getAsInt(),
                                                                    body.get("z").getAsInt(),
                                                                    body.get("blockId")
                                                                            .getAsString(),
                                                                    nullableString(
                                                                            body,
                                                                            "expectedBlockId"),
                                                                    work);
                                                        }));
                mutation.thenAccept(
                        result ->
                                recording.contaminate(
                                        "DEBUG_PRIVILEGED", "debug.world.block", result));
                sendJsonFuture(context, metadata, path, mutation);
            } else if (request.method() == HttpMethod.GET
                    && service instanceof Phase9AExperimentalService
                    && path.equals("/v0/diagnostics/phase9a/inventory")) {
                protocolState.requireScope("read");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        worldReads.internal(
                                stringQuery(uri, "category", "USER"), service::phase9aInventory));
            } else if (request.method() == HttpMethod.POST
                    && service instanceof Phase9AExperimentalService
                    && path.equals("/v0/diagnostics/phase9a/observe")) {
                protocolState.requireScope("read");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        worldReads.internal(
                                worldReads.category(jsonBody(request)).name(),
                                () ->
                                        ((Phase9AExperimentalService) service)
                                                .phase9aObserve(jsonBody(request))));
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/diagnostics/phase9a/storage/read")) {
                protocolState.requireScope("storage.read");
                sendJsonFuture(
                        context, metadata, path, service.phase9aStorageRead(jsonBody(request)));
            } else if (request.method() == HttpMethod.POST
                    && service instanceof Phase9AExperimentalService
                    && path.equals("/v0/diagnostics/phase9a/keyframe")) {
                protocolState.requireScope("read");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        worldReads.internal(
                                worldReads.category(jsonBody(request)).name(),
                                () ->
                                        ((Phase9AExperimentalService) service)
                                                .phase9aKeyframe(jsonBody(request))));
            } else if (request.method() == HttpMethod.POST
                    && service instanceof Phase9AExperimentalService
                    && path.equals("/v0/diagnostics/phase9a/delta")) {
                protocolState.requireScope("read");
                JsonObject body = jsonBody(request);
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        worldReads.internal(
                                worldReads.category(body).name(),
                                () ->
                                        ((Phase9AExperimentalService) service)
                                                .phase9aDelta(
                                                        body.get("baseSnapshotId").getAsString())));
            } else if (request.method() == HttpMethod.POST
                    && service instanceof Phase9AExperimentalService
                    && path.equals("/v0/diagnostics/phase9a/reconstruct")) {
                protocolState.requireScope("read");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        worldReads.internal(
                                worldReads.category(jsonBody(request)).name(),
                                () ->
                                        ((Phase9AExperimentalService) service)
                                                .phase9aReconstruct(jsonBody(request))));

            } else if (request.method() == HttpMethod.GET
                    && path.equals("/v0/observe/deep/capabilities")) {
                protocolState.requireScope("read");
                sendJsonFuture(context, metadata, path, service.formalObservationCapabilities());
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/observe/deep")) {
                protocolState.requireScope("read");
                JsonObject deepRequest = jsonBody(request);
                String deepCategory = worldReads.category(deepRequest).name();
                if (!deepCategory.equals("DEBUG")) {
                    throw new ProtocolState.ProtocolException(
                            "WORLD_USER_PERCEPTION_UNAVAILABLE",
                            409,
                            "Deep internal state requires DEBUG; use world/scene or the USER player projection");
                }
                DeepObservationRequestContext observationContext =
                        protocolState.deepObservationContext(
                                metadata, auditConnectionId(context.channel()));
                protocolState.registerDeepObservation(metadata.requestId(), observationContext);
                CompletableFuture<JsonObject> source =
                        worldReads.internal(
                                deepCategory,
                                () ->
                                        service.formalDeepObservation(
                                                deepRequest, observationContext));
                CompletableFuture<JsonObject> guarded =
                        protocolState.applyDeadline(source, metadata.deadlineAtMillis());
                context.channel()
                        .closeFuture()
                        .addListener(ignored -> observationContext.cancel("client_disconnect"));
                guarded.whenComplete(
                        (value, error) -> {
                            if (error != null)
                                observationContext.cancel(
                                        error instanceof TimeoutException
                                                ? "request_deadline"
                                                : "request_cancelled");
                            protocolState.unregisterDeepObservation(
                                    metadata.requestId(), observationContext);
                        });
                sendJsonFuture(context, metadata, path, guarded);
            } else if (request.method() == HttpMethod.DELETE && path.startsWith("/v0/requests/")) {
                protocolState.requireScope("read");
                String cancelledRequestId = path.substring("/v0/requests/".length());
                if (cancelledRequestId.isBlank()) {
                    throw new ProtocolState.ProtocolException(
                            "INVALID_REQUEST_ID", 400, "Missing request ID to cancel");
                }
                sendImmediate(
                        context,
                        metadata,
                        path,
                        protocolState.cancelDeepObservation(cancelledRequestId));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/recordings")) {
                protocolState.requireScope("read");
                sendImmediate(
                        context,
                        metadata,
                        path,
                        recording.list(stringQuery(uri, "category", "USER")));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/recordings")) {
                protocolState.requireScope("read");
                if (!(service instanceof HeadlessRuntimeService))
                    protocolState.requireScope("capture");
                sendImmediate(context, metadata, path, recording.start(jsonBody(request)));
            } else if (path.startsWith("/v0/recordings/")) {
                protocolState.requireScope("read");
                String recordingCategory = stringQuery(uri, "category", "USER");
                String tail = path.substring("/v0/recordings/".length());
                if (request.method() == HttpMethod.GET && tail.endsWith("/artifact")) {
                    String recordingId = tail.substring(0, tail.length() - "/artifact".length());
                    Runnable publication = worldReads.publicationGuard(recordingCategory);
                    sendArtifactFuture(
                            context,
                            metadata,
                            path,
                            worldReads.guarded(
                                    recordingCategory,
                                    () -> recording.artifact(recordingId, recordingCategory)),
                            publication);
                } else if (request.method() == HttpMethod.GET) {
                    sendImmediate(
                            context, metadata, path, recording.status(tail, recordingCategory));
                } else if (request.method() == HttpMethod.DELETE) {
                    sendImmediate(
                            context,
                            metadata,
                            path,
                            recording.stop(tail, "client_stop", recordingCategory));
                } else {
                    throw new ProtocolState.ProtocolException(
                            "METHOD_NOT_ALLOWED", 405, "Unsupported recording method");
                }
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/capture")) {
                protocolState.requireScope("capture");
                sendBytesFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(
                                service.capturePng(), metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/wait/screen")) {
                read(
                        context,
                        metadata,
                        path,
                        "read",
                        () ->
                                service.waitForScreen(
                                        stringQuery(uri, "classContains", ""),
                                        longQuery(uri, "timeoutMs", 5_000L)));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/wait/until")) {
                protocolState.requireScope("read");
                JsonObject body = jsonBody(request);
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(
                                conditions.waitUntil(
                                        body.getAsJsonObject("condition"),
                                        optionalLong(body, "timeoutMs", 5_000L)),
                                metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/assert")) {
                protocolState.requireScope("read");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(
                                conditions.assertThat(
                                        jsonBody(request).getAsJsonObject("condition")),
                                metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/pipelines")) {
                protocolState.requireScope("input");
                ProtocolState.InputGuard inputGuard =
                        protocolState.captureInputGuard(metadata.leaseId());
                JsonObject body = jsonBody(request);
                CompletableFuture<JsonObject> pipeline =
                        automation.executePipeline(
                                body,
                                inputGuard,
                                supplier -> protocolState.admitInput(inputGuard, supplier),
                                metadata.expectedMenuRevision() != null,
                                inputPreflight(metadata));
                JsonObject operation = protocolState.startOperation(pipeline, true);
                JsonObject startedEvent = operation.deepCopy();
                startedEvent.addProperty("type", "event.pipeline.started");
                broadcast(startedEvent);
                protocolState.onOperationTerminal(
                        operation.get("operationId").getAsString(),
                        terminal -> {
                            JsonObject event = terminal.deepCopy();
                            event.addProperty("type", "event.pipeline.terminal");
                            broadcast(event);
                        });
                sendImmediate(context, metadata, path, operation);
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/operations/wait/screen")) {
                protocolState.requireScope("read");
                JsonObject body = jsonBody(request);
                CompletableFuture<JsonObject> future =
                        protocolState.applyDeadline(
                                service.waitForScreen(
                                        body.get("classContains").getAsString(),
                                        optionalLong(body, "timeoutMs", 5_000L)),
                                metadata.deadlineAtMillis());
                sendImmediate(context, metadata, path, protocolState.startOperation(future));
            } else if (path.startsWith("/v0/operations/")) {
                String operationPath = path.substring("/v0/operations/".length());
                boolean waitRequest = operationPath.endsWith("/wait");
                String operationId =
                        waitRequest
                                ? operationPath.substring(
                                        0, operationPath.length() - "/wait".length())
                                : operationPath;
                protocolState.requireScope("read");
                if (request.method() == HttpMethod.DELETE) {
                    boolean diagnostic =
                            !protocolState.operationDiagnosticDomains(operationId).isEmpty();
                    JsonObject cancelled = protocolState.cancelOperation(operationId);
                    if (diagnostic) {
                        cancelled.remove("result");
                        cancelled.remove("error");
                        cancelled.remove("errorCode");
                        cancelled.remove("errorDetails");
                    }
                    sendImmediate(context, metadata, path, cancelled);
                    return;
                }
                String operationCategory = stringQuery(uri, "category", "USER");
                if (request.method() == HttpMethod.GET) {
                    sendJsonFuture(
                            context,
                            metadata,
                            path,
                            operationRead(
                                    operationId,
                                    operationCategory,
                                    () ->
                                            CompletableFuture.completedFuture(
                                                    protocolState.operationStatus(operationId))));
                } else if (request.method() == HttpMethod.POST && waitRequest) {
                    JsonObject body = jsonBody(request);
                    sendJsonFuture(
                            context,
                            metadata,
                            path,
                            operationRead(
                                    operationId,
                                    operationCategory,
                                    () ->
                                            protocolState.waitOperation(
                                                    operationId,
                                                    optionalLong(body, "timeoutMs", 60_000L))));
                } else {
                    throw new ProtocolState.ProtocolException(
                            "METHOD_NOT_ALLOWED", 405, "Unsupported operation method");
                }
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/control/task")) {
                protocolState.requireScope("read");
                sendImmediate(context, metadata, path, protocolState.taskStatus());
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/control/task")) {
                protocolState.requireScope("read");
                JsonObject body = jsonBody(request);
                for (String key : body.keySet())
                    if (!java.util.Set.of("action", "taskId", "ttlMs", "budgetMs").contains(key))
                        throw new ProtocolState.ProtocolException(
                                "INVALID_AGENT_TASK_REQUEST", 400, "Unknown task field");
                switch (requiredString(body, "action")) {
                    case "begin" ->
                            sendImmediate(
                                    context,
                                    metadata,
                                    path,
                                    protocolState.beginTask(
                                            optionalLong(body, "ttlMs", 60_000),
                                            optionalLong(body, "budgetMs", 300_000)));
                    case "heartbeat" ->
                            sendImmediate(
                                    context,
                                    metadata,
                                    path,
                                    protocolState.heartbeatTask(
                                            requiredString(body, "taskId"),
                                            optionalLong(body, "ttlMs", 60_000)));
                    case "end" ->
                            sendJsonFuture(
                                    context,
                                    metadata,
                                    path,
                                    protocolState.endTask(requiredString(body, "taskId")));
                    default ->
                            throw new ProtocolState.ProtocolException(
                                    "INVALID_AGENT_TASK_REQUEST",
                                    400,
                                    "Task action must be begin, heartbeat or end");
                }
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/control/mode")) {
                protocolState.requireScope("read");
                sendImmediate(context, metadata, path, protocolState.modeStatus());
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/control/mode")) {
                protocolState.requireScope("control");
                JsonObject body = jsonBody(request);
                for (String key : body.keySet())
                    if (!java.util.Set.of("mode", "expectedModeVersion").contains(key))
                        throw new ProtocolState.ProtocolException(
                                "INVALID_MODE_REQUEST", 400, "Unknown mode request field");
                AgentControlSession.Mode mode;
                try {
                    mode = AgentControlSession.Mode.valueOf(requiredString(body, "mode"));
                } catch (IllegalArgumentException invalid) {
                    throw new ProtocolState.ProtocolException(
                            "INVALID_MODE", 400, "Mode must be READ, OPERATE or TAKEOVER");
                }
                String key =
                        metadata.idempotencyKey() == null
                                ? null
                                : path + ":" + metadata.idempotencyKey() + ":" + body;
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.idempotent(
                                key,
                                () ->
                                        protocolState.selectMode(
                                                mode,
                                                body.getAsJsonObject("expectedModeVersion"),
                                                metadata.leaseId(),
                                                metadata.requestId(),
                                                auditConnectionId(context.channel()))));
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/control/status")) {
                protocolState.requireScope("control");
                sendImmediate(context, metadata, path, protocolState.leaseStatus());
            } else if (request.method() == HttpMethod.GET && path.equals("/v0/input/state")) {
                read(
                        context,
                        metadata,
                        path,
                        "diagnostics",
                        () ->
                                CancellableWork.map(
                                        service.inputState(),
                                        snapshot -> {
                                            var result = protocolState.inputStateMetadata(snapshot);
                                            automation.addQueueState(result);
                                            return result;
                                        }));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/control/acquire")) {
                protocolState.requireScope("control");
                JsonObject body = jsonBody(request);
                for (String key : body.keySet())
                    if (!java.util.Set.of("ttlMs", "expectedModeVersion", "taskId").contains(key))
                        throw new ProtocolState.ProtocolException(
                                "INVALID_CONTROL_REQUEST", 400, "Unknown acquire request field");
                sendImmediate(
                        context,
                        metadata,
                        path,
                        protocolState.acquireLease(
                                optionalLong(
                                        body, "ttlMs", ProtocolState.DEFAULT_CONTROL_LEASE_MILLIS),
                                body.has("expectedModeVersion")
                                        ? body.getAsJsonObject("expectedModeVersion")
                                        : null,
                                body.has("taskId") ? requiredString(body, "taskId") : null));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/control/renew")) {
                protocolState.requireScope("control");
                JsonObject body = jsonBody(request);
                sendImmediate(
                        context,
                        metadata,
                        path,
                        protocolState.renewLease(
                                metadata.leaseId(),
                                optionalLong(
                                        body,
                                        "ttlMs",
                                        ProtocolState.DEFAULT_CONTROL_LEASE_MILLIS)));
            } else if (request.method() == HttpMethod.POST && path.equals("/v0/control/release")) {
                protocolState.requireScope("control");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.releaseLeaseAndWait(metadata.leaseId(), "client_release"));
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/input/release-all")) {
                protocolState.requireScope("input");
                protocolState.requireScope("control");
                JsonObject body = jsonBody(request);
                if (body.size() != 0)
                    throw new ProtocolState.ProtocolException(
                            "INVALID_INPUT_RELEASE_REQUEST",
                            400,
                            "release-all requires an empty object");
                CompletableFuture<JsonObject> cleanup =
                        protocolState.releaseAllInputAndWait(metadata.leaseId());
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.applyDeadline(cleanup, metadata.deadlineAtMillis()));
            } else if (request.method() == HttpMethod.POST
                    && path.equals("/v0/control/emergency-release")) {
                protocolState.requireScope("control");
                sendJsonFuture(
                        context,
                        metadata,
                        path,
                        protocolState.emergencyReleaseAndWait("emergency_release"));
            } else if (request.method() == HttpMethod.POST && path.startsWith("/v0/input/")) {
                this.handleInput(context, path, metadata, jsonBody(request));
            } else {
                throw new ProtocolState.ProtocolException(
                        "NOT_FOUND", 404, "Unknown endpoint: " + path);
            }
        }

        private void handleInput(
                ChannelHandlerContext context,
                String path,
                ProtocolState.RequestMetadata metadata,
                JsonObject body) {
            protocolState.requireScope("input");
            ProtocolState.InputGuard inputGuard =
                    protocolState.captureInputGuard(metadata.leaseId());

            Supplier<CompletableFuture<JsonObject>> action =
                    () ->
                            service.validatePreconditions(
                                            metadata.expectedScreenRevision(),
                                            metadata.expectedMenuRevision())
                                    .thenCompose(
                                            ignored -> {
                                                JsonObject step = body.deepCopy();
                                                String type =
                                                        switch (path) {
                                                            case "/v0/input/mouse/move" ->
                                                                    "mouse.move";
                                                            case "/v0/input/mouse/delta" ->
                                                                    "mouse.delta";
                                                            case "/v0/input/mouse/button" ->
                                                                    "mouse.button";
                                                            case "/v0/input/mouse/scroll" ->
                                                                    "mouse.scroll";
                                                            case "/v0/input/key" -> "key";
                                                            default ->
                                                                    throw new ProtocolState
                                                                            .ProtocolException(
                                                                            "NOT_FOUND",
                                                                            404,
                                                                            "Unknown input endpoint");
                                                        };
                                                step.addProperty("type", type);
                                                return automation.rawInput(
                                                        step,
                                                        inputGuard,
                                                        supplier ->
                                                                protocolState.admitInput(
                                                                        inputGuard, supplier),
                                                        metadata.expectedMenuRevision() != null,
                                                        inputPreflight(metadata));
                                            });

            String idempotencyKey =
                    metadata.idempotencyKey() == null
                            ? null
                            : inputIdempotencyKey(path, metadata.idempotencyKey(), inputGuard);
            CompletableFuture<JsonObject> future = protocolState.idempotent(idempotencyKey, action);
            future.thenAccept(
                    result -> {
                        JsonObject event = result.deepCopy();
                        event.addProperty("type", "event.input.dispatched");
                        broadcast(event);
                    });
            sendJsonFuture(
                    context,
                    metadata,
                    path,
                    protocolState.applyDeadline(future, metadata.deadlineAtMillis()));
        }

        private JsonObject worldQuery(QueryStringDecoder uri) {
            JsonObject query = new JsonObject();
            uri.parameters()
                    .forEach(
                            (key, values) -> {
                                if (key.equals("category")) return;
                                if (values.size() != 1)
                                    throw new ProtocolState.ProtocolException(
                                            "INVALID_WORLD_USER_QUERY",
                                            400,
                                            "Repeated query parameter");
                                try {
                                    query.addProperty(key, new java.math.BigDecimal(values.get(0)));
                                } catch (NumberFormatException invalid) {
                                    throw new ProtocolState.ProtocolException(
                                            "INVALID_WORLD_USER_QUERY",
                                            400,
                                            "Numeric world query required");
                                }
                            });
            return query;
        }

        private void worldRead(
                ChannelHandlerContext context,
                ProtocolState.RequestMetadata metadata,
                QueryStringDecoder uri,
                String path,
                boolean userPlayer,
                Supplier<CompletableFuture<JsonObject>> action) {
            sendJsonFuture(
                    context,
                    metadata,
                    path,
                    protocolState.applyDeadline(
                            worldReads.read(
                                    stringQuery(uri, "category", "USER"),
                                    path.startsWith("/v0/server/")
                                            ? "server/internal"
                                            : "client/" + path.substring(path.lastIndexOf('/') + 1),
                                    worldQuery(uri),
                                    action),
                            metadata.deadlineAtMillis()));
        }

        private void read(
                ChannelHandlerContext context,
                ProtocolState.RequestMetadata metadata,
                String path,
                String scope,
                Supplier<CompletableFuture<JsonObject>> action) {
            protocolState.requireScope(scope);
            sendJsonFuture(
                    context,
                    metadata,
                    path,
                    protocolState.applyDeadline(action.get(), metadata.deadlineAtMillis()));
        }
    }

    private EventHub eventHub(Channel channel) {
        return "DEBUG".equals(channel.attr(EVENT_READ_CATEGORY).get()) ? debugEventHub : eventHub;
    }

    private CompletableFuture<JsonObject> connectionSnapshot(
            CompletableFuture<JsonObject> source, boolean capabilities) {
        return CancellableWork.map(
                source,
                value -> {
                    JsonObject result = value.deepCopy();
                    JsonObject connection =
                            this.endpoint == null ? new JsonObject() : this.endpoint.snapshot();
                    connection.addProperty("runtimeInstanceId", this.runtimeInstanceId);
                    result.add("runtimeConnection", connection);
                    result.add("control", this.protocolState.modeStatus());
                    if (service instanceof HeadlessRuntimeService) {
                        JsonObject mode = this.protocolState.modeStatus();
                        for (String name :
                                List.of(
                                        "mode",
                                        "modeVersion",
                                        "takeoverActive",
                                        "reconsentRequired"))
                            if (mode.has(name)) result.add(name, mode.get(name));
                    }
                    if (capabilities) {
                        JsonObject extensionContract = new JsonObject();
                        extensionContract.addProperty("available", this.extensions != null);
                        extensionContract.addProperty("catalogPath", "/v0/extensions");
                        extensionContract.addProperty("documentPath", "/v0/extensions/document");
                        extensionContract.addProperty(
                                "sdkApi",
                                io.github.recrivenvi.minecraftprotocol.api.extension
                                        .ExtensionContext.SDK_API);
                        extensionContract.addProperty("trustedLocalCode", true);
                        extensionContract.addProperty("codeChangesRequireRestart", true);
                        extensionContract.addProperty("remoteUpload", false);
                        extensionContract.addProperty("catalogScope", "read");
                        result.add("extensions", extensionContract);
                        JsonObject streams = new JsonObject();
                        streams.addProperty("path", "/v0/events");
                        streams.addProperty(
                                "playerPose", !(service instanceof HeadlessRuntimeService));
                        streams.addProperty(
                                "targetBlockChanges", !(service instanceof HeadlessRuntimeService));
                        streams.addProperty("targetBlockEvent", "world.target.block");
                        streams.addProperty(
                                "targetBlockSource", "native_client_target_loaded_block");
                        streams.addProperty("targetBlockChangeDriven", true);
                        streams.addProperty("automaticChunkLoading", false);
                        streams.addProperty(
                                "serverConsoleOutput", service instanceof ServerConsoleService);
                        streams.addProperty("consoleRequiresScope", "server_console");
                        result.add("stateStreams", streams);
                        JsonObject delegation = new JsonObject();
                        delegation.addProperty("serverIssued", true);
                        delegation.addProperty("inputLeaseGranted", false);
                        delegation.addProperty("requiresActualPlayerPermission", true);
                        delegation.addProperty("scope", "server_peer");
                        delegation.addProperty("maxDelegations", 32);
                        delegation.addProperty("maxTtlMs", 60000);
                        delegation.addProperty("maxPeerResponseBytes", 30 * 1024);
                        delegation.addProperty("independentServerArmRequiredForWrites", true);
                        result.add("peerDelegationContract", delegation);
                        result.add("playerCommandContract", PlayerCommandDiscovery.contract());
                        JsonObject contract = new JsonObject();
                        contract.addProperty("automaticPort", true);
                        contract.addProperty("instanceDiscovery", this.endpoint != null);
                        contract.addProperty("instancePinning", RuntimeEndpoint.INSTANCE_HEADER);
                        contract.addProperty(
                                "discoveryRecord", "mine_craft_protocol/endpoint.json");
                        contract.addProperty("fixedPortSupported", true);
                        contract.addProperty("grantsAuthority", false);
                        result.add("transportContract", contract);
                    }
                    return result;
                });
    }

    private CompletableFuture<JsonObject> resyncSnapshot(String category) {
        return worldReads.guarded(category, () -> captureResync(category));
    }

    private CompletableFuture<JsonObject> captureResync(String category) {
        var capturedContext = nativeContext;
        java.util.List<CompletableFuture<?>> owned = new java.util.ArrayList<>();
        try {
            CompletableFuture<JsonObject> player =
                    service instanceof HeadlessRuntimeService
                            ? this.service.playerState()
                            : this.worldReads.read(
                                    category,
                                    "client/player",
                                    new JsonObject(),
                                    this.service::playerState);
            owned.add(player);
            CompletableFuture<JsonObject> session = this.service.session();
            owned.add(session);
            CompletableFuture<JsonObject> capabilities = this.service.capabilities();
            owned.add(capabilities);
            JsonObject unavailableUi = new JsonObject();
            unavailableUi.addProperty("available", false);
            unavailableUi.addProperty("reason", "ui_scope_or_mode_unavailable");
            boolean userUi =
                    !(service instanceof HeadlessRuntimeService)
                            && protocolState.hasScope("ui")
                            && io.github.recrivenvi.minecraftprotocol.safety.UiDataView.allowsRead(
                                    protocolState.controlSession().snapshot().mode().name(),
                                    io.github.recrivenvi.minecraftprotocol.safety.UiDataView
                                            .Category.USER);
            CompletableFuture<JsonObject> ui =
                    userUi
                            ? guardedUiRead("USER", this.service::uiTree)
                            : CompletableFuture.completedFuture(unavailableUi);
            owned.add(ui);
            return CancellableWork.map(
                    CancellableWork.all(owned),
                    ignored -> {
                        if (capturedContext != nativeContext)
                            throw new ProtocolState.ProtocolException(
                                    "EVENT_CONTEXT_CHANGED",
                                    409,
                                    "Client context changed during resync; request a current snapshot");
                        JsonObject snapshot = new JsonObject();
                        if (capturedContext != null)
                            snapshot.addProperty("inputContextId", capturedContext.opaqueId());
                        snapshot.addProperty("type", "event.resync");
                        snapshot.addProperty(
                                "domain",
                                service instanceof HeadlessRuntimeService ? "UI" : "WORLD");
                        snapshot.addProperty("dataCategory", category);
                        EventHub hub = category.equals("DEBUG") ? debugEventHub : eventHub;
                        snapshot.addProperty("resumeCursor", hub.currentSequence());
                        snapshot.addProperty("subscriptionCount", hub.subscriptionCount());
                        snapshot.add("session", session.join());
                        snapshot.add("capabilities", capabilities.join());
                        snapshot.add("ui", ui.join());
                        snapshot.add("player", player.join());
                        return snapshot;
                    });
        } catch (Throwable failure) {
            owned.forEach(future -> future.cancel(false));
            return CompletableFuture.failedFuture(failure);
        }
    }

    private static String inputIdempotencyKey(
            String path, String callerKey, ProtocolState.InputGuard guard) {
        return path + ":" + guard.leaseId() + ":" + guard.generation() + ":" + callerKey;
    }

    private InputDispatchContext.Preconditions inputPreflight(
            ProtocolState.RequestMetadata metadata) {
        if (metadata.expectedScreenRevision() == null && metadata.expectedMenuRevision() == null)
            return null;
        return new InputDispatchContext.Preconditions(
                metadata.expectedScreenRevision(),
                metadata.expectedMenuRevision(),
                () ->
                        service.validatePreconditions(
                                metadata.expectedScreenRevision(),
                                metadata.expectedMenuRevision()));
    }

    private Runnable commandAuthorization(ProtocolState.RequestMetadata metadata, boolean reading) {
        return () -> {
            protocolState.requireScope("command");
            if (reading) protocolState.requireScope("read");
            if (metadata.deadlineAtMillis() > 0
                    && System.currentTimeMillis() >= metadata.deadlineAtMillis())
                throw new ProtocolState.ProtocolException(
                        "DEADLINE_EXCEEDED", 408, "Command request deadline exceeded");
        };
    }

    private static int commandInteger(JsonObject body, String field, int fallback) {
        if (!body.has(field)) return fallback;
        try {
            if (body.get(field).isJsonPrimitive() && body.getAsJsonPrimitive(field).isNumber())
                return body.get(field).getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException invalid) {
            // All malformed typed numbers use the same bounded public error.
        }
        throw new ProtocolState.ProtocolException(
                "INVALID_COMMAND_DISCOVERY", 400, field + " must be an integer");
    }

    private ProtocolState.RequestMetadata metadata(FullHttpRequest request) {
        String requestId = requestId(request);
        String protocolVersion = boundedHeader(request, ProtocolState.PROTOCOL_HEADER);
        if (protocolVersion == null) protocolVersion = ProtocolState.PROTOCOL_VERSION;
        if (!ProtocolState.PROTOCOL_VERSION.equals(protocolVersion)) {
            throw new ProtocolState.ProtocolException(
                    "PROTOCOL_VERSION_UNSUPPORTED", 426, "Supported protocol version is v0");
        }
        long deadlineAt = 0L;
        String deadline = request.headers().get(ProtocolState.DEADLINE_HEADER);
        if (deadline != null) {
            long relative = Long.parseLong(deadline);
            deadlineAt = System.currentTimeMillis() + relative;
        }
        String idempotency = boundedHeader(request, ProtocolState.IDEMPOTENCY_HEADER);
        return new ProtocolState.RequestMetadata(
                requestId,
                protocolVersion,
                deadlineAt,
                boundedHeader(request, ProtocolState.LEASE_HEADER),
                idempotency,
                longHeader(request, ProtocolState.EXPECTED_SCREEN_HEADER),
                longHeader(request, ProtocolState.EXPECTED_MENU_HEADER),
                boundedHeader(request, ProtocolState.DEBUG_ARM_HEADER));
    }

    private void sendImmediate(
            ChannelHandlerContext context,
            ProtocolState.RequestMetadata metadata,
            String path,
            JsonObject json) {
        if (service instanceof HeadlessRuntimeService
                && json.has("operationId")
                && protocolState
                        .operationDiagnosticDomains(json.get("operationId").getAsString())
                        .isEmpty()) {
            json.addProperty("actor", "server_operator");
            json.addProperty("worldEffectConfirmed", false);
            if (json.has("state")
                    && Set.of("cancelled", "failed", "timed_out")
                            .contains(json.get("state").getAsString())) {
                json.addProperty("executionOutcome", "not_confirmed");
                json.addProperty("retrySafe", false);
            }
        }
        if (json.has("condition") && json.get("condition").isJsonObject()) {
            JsonObject condition = json.getAsJsonObject("condition");
            if ("event".equals(nullableString(condition, "type"))) {
                try {
                    ("DEBUG".equals(nullableString(condition, "category"))
                                    ? debugEventHub
                                    : eventHub)
                            .validateConditionEvidence(json);
                } catch (Throwable denied) {
                    sendError(context, metadata.requestId(), denied);
                    return;
                }
            }
        }
        if (json.has("domain")
                && "WORLD".equals(json.get("domain").getAsString())
                && json.has("dataCategory")) {
            try {
                worldReads.authorize(json.get("dataCategory").getAsString());
            } catch (Throwable denied) {
                sendError(context, metadata.requestId(), denied);
                return;
            }
        }
        json.addProperty("requestId", metadata.requestId());
        json.addProperty("protocolVersion", metadata.protocolVersion());
        protocolState.audit(
                metadata.requestId(), auditConnectionId(context.channel()), path, "completed");
        sendBytes(
                context,
                metadata.requestId(),
                GSON.toJson(json).getBytes(CharsetUtil.UTF_8),
                "application/json; charset=utf-8",
                HttpResponseStatus.OK);
    }

    private void sendJsonFuture(
            ChannelHandlerContext context,
            ProtocolState.RequestMetadata metadata,
            String path,
            CompletableFuture<JsonObject> future) {
        this.activeResponses.incrementAndGet();
        future.whenComplete((ignored, error) -> this.activeResponses.decrementAndGet());
        future.whenComplete(
                (json, error) -> {
                    if (error != null) {
                        protocolState.audit(
                                metadata.requestId(),
                                auditConnectionId(context.channel()),
                                path,
                                "failed");
                        sendError(context, metadata.requestId(), error);
                    } else {
                        sendImmediate(context, metadata, path, json);
                    }
                });
    }

    private void sendBytesFuture(
            ChannelHandlerContext context,
            ProtocolState.RequestMetadata metadata,
            String path,
            CompletableFuture<byte[]> future) {
        future.whenComplete(
                (bytes, error) -> {
                    if (error != null) {
                        protocolState.audit(
                                metadata.requestId(),
                                auditConnectionId(context.channel()),
                                path,
                                "failed");
                        sendError(context, metadata.requestId(), error);
                    } else {
                        protocolState.audit(
                                metadata.requestId(),
                                auditConnectionId(context.channel()),
                                path,
                                "completed");
                        sendBytes(
                                context,
                                metadata.requestId(),
                                bytes,
                                "image/png",
                                HttpResponseStatus.OK);
                    }
                });
    }

    private void sendArtifactFuture(
            ChannelHandlerContext context,
            ProtocolState.RequestMetadata metadata,
            String path,
            CompletableFuture<Path> future,
            Runnable publication) {
        future.whenComplete(
                (artifact, error) -> {
                    if (error != null) {
                        protocolState.audit(
                                metadata.requestId(),
                                auditConnectionId(context.channel()),
                                path,
                                "failed");
                        sendError(context, metadata.requestId(), error);
                    } else {
                        try {
                            publication.run();
                            long length = Files.size(artifact);
                            FileChannel file = FileChannel.open(artifact, StandardOpenOption.READ);
                            DefaultHttpResponse response =
                                    new DefaultHttpResponse(
                                            HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
                            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/zip");
                            response.headers()
                                    .set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
                            response.headers()
                                    .set(ProtocolState.REQUEST_ID_HEADER, metadata.requestId());
                            response.headers()
                                    .set(
                                            ProtocolState.PROTOCOL_HEADER,
                                            ProtocolState.PROTOCOL_VERSION);
                            HttpUtil.setContentLength(response, length);
                            protocolState.audit(
                                    metadata.requestId(),
                                    auditConnectionId(context.channel()),
                                    path,
                                    "completed");
                            context.write(response);
                            context.writeAndFlush(
                                    new HttpChunkedInput(
                                            new ChunkedNioFile(file, 0L, length, 8192) {
                                                @Override
                                                public ByteBuf readChunk(ByteBufAllocator allocator)
                                                        throws Exception {
                                                    publication.run();
                                                    return super.readChunk(allocator);
                                                }
                                            }));
                        } catch (Throwable throwable) {
                            protocolState.audit(
                                    metadata.requestId(),
                                    auditConnectionId(context.channel()),
                                    path,
                                    "failed");
                            sendError(context, metadata.requestId(), throwable);
                        }
                    }
                });
    }

    private static JsonObject jsonBody(FullHttpRequest request) {
        if (!request.content().isReadable()) return new JsonObject();
        return JsonParser.parseString(request.content().toString(CharsetUtil.UTF_8))
                .getAsJsonObject();
    }

    private static String auditConnectionId(Channel channel) {
        String connectionId = channel.attr(SecurityGate.CONNECTION_ID).get();
        return connectionId == null ? "unauthenticated" : connectionId;
    }

    private static void validateHostAndOrigin(FullHttpRequest request) {
        String host = request.headers().get(HttpHeaderNames.HOST);
        String hostName = host == null ? "" : host.trim();
        int separator = hostName.lastIndexOf(':');
        if (separator > 0 && hostName.indexOf(':') == separator)
            hostName = hostName.substring(0, separator);
        if (!(hostName.equals("127.0.0.1") || hostName.equalsIgnoreCase("localhost"))) {
            throw new ProtocolState.ProtocolException(
                    "HOST_REJECTED", 403, "Host must be loopback");
        }
        String origin = request.headers().get(HttpHeaderNames.ORIGIN);
        if (origin != null && !origin.isBlank()) {
            try {
                String originHost = URI.create(origin).getHost();
                if (!"127.0.0.1".equals(originHost) && !"localhost".equalsIgnoreCase(originHost)) {
                    throw new ProtocolState.ProtocolException(
                            "ORIGIN_REJECTED", 403, "Origin must be loopback");
                }
            } catch (IllegalArgumentException exception) {
                throw new ProtocolState.ProtocolException(
                        "ORIGIN_REJECTED", 403, "Origin is invalid");
            }
        }
    }

    private static String requestId(FullHttpRequest request) {
        String value = request.headers().get(ProtocolState.REQUEST_ID_HEADER);
        if (value == null || value.isBlank()) return UUID.randomUUID().toString();
        if (value.length() > 128) {
            throw new ProtocolState.ProtocolException(
                    "INVALID_REQUEST_ID", 400, "Request ID is too long");
        }
        return value;
    }

    private static String safeRequestId(FullHttpRequest request) {
        try {
            return requestId(request);
        } catch (RuntimeException ignored) {
            return UUID.randomUUID().toString();
        }
    }

    private static String boundedHeader(FullHttpRequest request, String name) {
        String value = request.headers().get(name);
        if (value == null || value.isBlank()) return null;
        if (value.length() > 128) {
            throw new ProtocolState.ProtocolException("INVALID_HEADER", 400, name + " is too long");
        }
        return value;
    }

    private static Long longHeader(FullHttpRequest request, String name) {
        String value = request.headers().get(name);
        return value == null || value.isBlank() ? null : Long.parseLong(value);
    }

    private static int optionalInt(JsonObject body, String name) {
        return body.has(name) ? body.get(name).getAsInt() : 0;
    }

    private static long optionalLong(JsonObject body, String name, long fallback) {
        return body.has(name) ? body.get(name).getAsLong() : fallback;
    }

    private static double optionalDouble(JsonObject body, String name) {
        return body.has(name) ? body.get(name).getAsDouble() : 0.0;
    }

    private io.github.recrivenvi.minecraftprotocol.safety.UiDataView.Category uiCategory(
            String value) {
        return protocolState.requireUiCategory(value);
    }

    private void authorizeInputStep(JsonObject step) {
        String type = step.get("type").getAsString();
        AutomationEngine.STEP_ADDITIONAL_SCOPES
                .getOrDefault(type, List.of())
                .forEach(protocolState::requireScope);
        switch (type) {
            case "state.read" -> {
                JsonObject read = step.getAsJsonObject("read");
                if (read == null || !worldReads.category(read).name().equals("USER"))
                    throw new ProtocolState.ProtocolException(
                            "WORLD_CATEGORY_MIXED",
                            409,
                            "Input pipeline readback is USER; independently authorized DEBUG reads use State Frames");
                observation.validateRead(read);
            }
            case "wait.until", "assert.that" ->
                    conditions.authorize(step.getAsJsonObject("condition"));
            default -> {}
        }
    }

    private CompletableFuture<JsonObject> uiRead(
            io.github.recrivenvi.minecraftprotocol.safety.UiDataView.Category category) {
        return guardedUiRead(
                category.name(),
                category == io.github.recrivenvi.minecraftprotocol.safety.UiDataView.Category.DEBUG
                        ? service::debugUiTree
                        : service::uiTree);
    }

    private CompletableFuture<JsonObject> guardedUiRead(
            String category, Supplier<CompletableFuture<JsonObject>> capture) {
        Runnable publication = protocolState.uiReadGuard(category);
        return CancellableWork.handle(
                capture.get(),
                (value, failure) -> {
                    publication.run();
                    if (failure != null)
                        throw new java.util.concurrent.CompletionException(failure);
                    return value;
                });
    }

    private CompletableFuture<JsonObject> operationRead(
            String id, String category, Supplier<CompletableFuture<JsonObject>> capture) {
        Runnable publication =
                protocolState.operationReadGuard(id, category, worldReads::authorize);
        return CancellableWork.handle(
                capture.get(),
                (value, failure) -> {
                    publication.run();
                    if (failure != null)
                        throw new java.util.concurrent.CompletionException(failure);
                    return value;
                });
    }

    private static String stringQuery(QueryStringDecoder decoder, String name, String fallback) {
        List<String> values = decoder.parameters().get(name);
        return values == null || values.isEmpty() ? fallback : values.get(0);
    }

    private static String nullableString(JsonObject body, String name) {
        return body.has(name) && !body.get(name).isJsonNull() ? body.get(name).getAsString() : null;
    }

    private DebugMutationAuthorization singleDebugAuthorization(
            ProtocolState.RequestMetadata metadata, AgentControlSession.OperateWork work) {
        return new DebugMutationAuthorization() {
            @Override
            public io.github.recrivenvi.minecraftprotocol.api.extension.ExtensionResources.Scope
                    resources(String providerId) {
                if (work.isCancelled() || extensions == null)
                    throw new java.util.concurrent.CancellationException();
                protocolState.requireDebugCredential(metadata.debugArmId());
                var grant = protocolState.debugGrantValidity(metadata.debugArmId());
                var context = nativeContext;
                return extensions.providerResources(
                        providerId,
                        metadata.debugArmId(),
                        () -> !closed.get() && grant.getAsBoolean() && context == nativeContext);
            }

            @Override
            public Permit authorize(
                    String currentWorldFingerprint,
                    String sessionEpoch,
                    String domain,
                    String namespace) {
                return authorizeAll(
                        currentWorldFingerprint,
                        sessionEpoch,
                        java.util.Collections.singletonMap(domain, namespace));
            }

            @Override
            public Permit authorizeAll(
                    String currentWorldFingerprint,
                    String sessionEpoch,
                    java.util.Map<String, String> domains) {
                if (metadata.deadlineAtMillis() > 0
                        && System.currentTimeMillis() >= metadata.deadlineAtMillis())
                    throw new ProtocolState.ProtocolException(
                            "DEADLINE_EXCEEDED", 408, "Debug deadline exceeded before mutation");
                if (domains.isEmpty())
                    throw new ProtocolState.ProtocolException(
                            "DEBUG_SCOPE_DENIED", 403, "No mutation namespace authorized");
                synchronized (protocolState) {
                    domains.forEach(
                            (domain, namespace) ->
                                    protocolState.requireDebugAuthorization(
                                            metadata.debugArmId(),
                                            currentWorldFingerprint,
                                            sessionEpoch,
                                            domain,
                                            namespace));
                }
                AgentControlSession.Guard modeGuard = work.enter();
                return modeGuard::close;
            }

            @Override
            public boolean hasScope(String scope) {
                return protocolState.hasScope(scope);
            }

            @Override
            public String principalId() {
                return protocolState.principalId();
            }

            @Override
            public String debugArmId() {
                return metadata.debugArmId();
            }

            @Override
            public boolean isCancelled() {
                return work.isCancelled();
            }
        };
    }

    public void invalidatePeerDelegations() {
        peerDelegations.invalidate();
    }

    public void notePeerPrivilegedSubmission(String operation, String requestId) {
        if (closed.get() || !(operation.equals("debug.mutate") || operation.startsWith("fixture.")))
            return;
        JsonObject evidence = new JsonObject();
        evidence.addProperty("peerRequestId", requestId);
        evidence.addProperty("operation", operation);
        evidence.addProperty("nativeEffectConfirmed", false);
        evidence.addProperty("basis", "privileged_peer_payload_submitted_not_world_mutation_count");
        protocolState.notePeerPrivilegedSubmission(requestId);
        recording.contaminate(
                operation.startsWith("fixture.") ? "FIXTURE" : "DEBUG_PRIVILEGED",
                operation + ".peer_submitted",
                evidence);
    }

    public void requirePeerPublication(
            String player,
            String connection,
            java.util.function.BooleanSupplier operator,
            JsonObject params) {
        try {
            peerDelegations.requirePublication(player, connection, operator, params);
        } catch (RuntimeException denied) {
            protocolState.audit(
                    params.has("peerRequestId")
                            ? params.get("peerRequestId").getAsString()
                            : "peer",
                    connection,
                    "peer/publication",
                    "peer_publication_denied");
            throw denied;
        }
    }

    public CompletableFuture<JsonObject> receivePeer(
            String player,
            String connection,
            java.util.function.BooleanSupplier operator,
            String operation,
            JsonObject params,
            ServerPeerReceiver.NativeAction nativeRead) {
        if (closed.get())
            return CompletableFuture.failedFuture(new CancellationException("server_peer_closed"));
        try {
            var result =
                    peerDelegations.execute(
                            player, connection, operator, operation, params.deepCopy(), nativeRead);
            result.whenComplete(
                    (value, error) -> {
                        if (error != null)
                            protocolState.audit(
                                    params.has("peerRequestId")
                                            ? params.get("peerRequestId").getAsString()
                                            : "peer",
                                    connection,
                                    "peer/" + operation,
                                    "peer_request_failed");
                    });
            if (operation.startsWith("fixture."))
                return observeFixture(result, UUID.randomUUID().toString(), operation);
            return result;
        } catch (Throwable failure) {
            protocolState.audit(
                    params.has("peerRequestId")
                            ? params.get("peerRequestId").getAsString()
                            : "peer",
                    connection,
                    "peer/" + operation,
                    "peer_request_rejected");
            return CompletableFuture.failedFuture(failure);
        }
    }

    private CompletableFuture<JsonObject> delegatedMutation(
            JsonObject request,
            String armId,
            Runnable guard,
            String requestId,
            Set<String> scopes) {
        return protocolState.operate(
                work -> {
                    guard.run();
                    var metadata =
                            new ProtocolState.RequestMetadata(
                                    requestId,
                                    "v0",
                                    System.currentTimeMillis() + 1500,
                                    null,
                                    null,
                                    null,
                                    null,
                                    armId);
                    var base = singleDebugAuthorization(metadata, work);
                    DebugMutationAuthorization authority =
                            new DebugMutationAuthorization() {
                                @Override
                                public Permit authorize(
                                        String fp, String epoch, String domain, String namespace) {
                                    return authorizeAll(
                                            fp, epoch, java.util.Map.of(domain, namespace));
                                }

                                @Override
                                public Permit authorizeAll(
                                        String fp,
                                        String epoch,
                                        java.util.Map<String, String> domains) {
                                    guard.run();
                                    for (String domain : domains.keySet())
                                        if (!scopes.containsAll(
                                                Set.of("debug", "debug.write", "debug." + domain)))
                                            throw new ProtocolState.ProtocolException(
                                                    "DEBUG_SCOPE_DENIED",
                                                    403,
                                                    "Namespace is not delegated: " + domain);
                                    return base.authorizeAll(fp, epoch, domains);
                                }

                                @Override
                                public boolean hasScope(String scope) {
                                    guard.run();
                                    return scopes.contains(scope) && base.hasScope(scope);
                                }

                                @Override
                                public String principalId() {
                                    return base.principalId();
                                }

                                @Override
                                public String debugArmId() {
                                    return base.debugArmId();
                                }

                                @Override
                                public boolean isCancelled() {
                                    try {
                                        guard.run();
                                        return base.isCancelled();
                                    } catch (RuntimeException revoked) {
                                        return true;
                                    }
                                }
                            };
                    CompletableFuture<JsonObject> source =
                            service.peerWorldMutation(request, authority);
                    source.thenAccept(this::observeDebugMutation);
                    return CancellableWork.map(
                            source,
                            result -> {
                                guard.run();
                                return result;
                            });
                });
    }

    private CompletableFuture<JsonObject> observeFixture(
            CompletableFuture<JsonObject> mutation, String requestId, String operation) {
        // The observation stage is not the response future: cancelling a response must not
        // suppress evidence for an upstream operation which has already committed.
        CompletableFuture<JsonObject> observed =
                mutation.thenApply(
                        result -> {
                            recording.contaminate("FIXTURE", operation, result);
                            protocolState.noteFixtureMutation(requestId);
                            return result;
                        });
        CompletableFuture<JsonObject> response = new CompletableFuture<>();
        observed.whenComplete(
                (result, failure) -> {
                    if (failure == null) response.complete(result);
                    else response.completeExceptionally(failure);
                });
        response.whenComplete(
                (ignored, failure) -> {
                    if (response.isCancelled()) mutation.cancel(true);
                });
        return response;
    }

    private void observeDebugMutation(JsonObject result) {
        String operationId =
                result.has("debugOperationId")
                        ? result.get("debugOperationId").getAsString()
                        : UUID.randomUUID().toString();
        String namespace =
                result.has("namespace") ? result.get("namespace").getAsString() : "unknown";
        String operation =
                result.has("operation") ? result.get("operation").getAsString() : "debug.mutation";
        recording.contaminate("DEBUG_PRIVILEGED", operation, result);
        JsonObject evidence = protocolState.noteDebugMutation(operationId, namespace, operation);
        JsonObject completed = result.deepCopy();
        completed.addProperty(
                "type",
                result.has("nativeEffectsComplete")
                                && !result.get("nativeEffectsComplete").getAsBoolean()
                        ? "debug.operation.partial"
                        : "debug.operation.completed");
        completed.add("evidenceWindow", evidence);
        broadcast(completed);
        JsonObject changed = new JsonObject();
        changed.addProperty("type", "resource.changed");
        changed.addProperty("category", "debug");
        changed.addProperty("causedByDebugOperationId", operationId);
        changed.addProperty("operation", operation);
        if (result.has("afterResourceVersion")) {
            changed.add("resourceVersion", result.get("afterResourceVersion").deepCopy());
        }
        broadcast(changed);
    }

    private static JsonObject debugEvent(String type, JsonObject request, String operationId) {
        JsonObject event = new JsonObject();
        event.addProperty("type", type);
        event.addProperty("category", "debug");
        event.addProperty("debugOperationId", operationId);
        if (request.has("operation")) {
            event.addProperty("operation", request.get("operation").getAsString());
        }
        event.addProperty("evidence", "diagnostic");
        return event;
    }

    private static String debugDomain(String operation) {
        int separator = operation.indexOf('.');
        String domain = separator < 0 ? "" : operation.substring(0, separator);
        if (!List.of(
                        "player",
                        "entity",
                        "world",
                        "block_entity",
                        "chunk",
                        "menu",
                        "client",
                        "network",
                        "provider",
                        "ui")
                .contains(domain)) {
            throw new ProtocolState.ProtocolException(
                    "CAPABILITY_UNAVAILABLE", 409, "Unknown typed Debug domain: " + domain);
        }
        return domain;
    }

    private static String requiredString(JsonObject body, String name) {
        if (!body.has(name)
                || !body.get(name).isJsonPrimitive()
                || body.get(name).getAsString().isBlank()) {
            throw new ProtocolState.ProtocolException(
                    "VALUE_PRECONDITION_FAILED", 400, "Missing " + name);
        }
        return body.get(name).getAsString();
    }

    private static java.util.Set<String> stringSet(JsonObject body, String name) {
        if (!body.has(name)) return java.util.Set.of();
        if (!body.get(name).isJsonArray()) {
            throw new ProtocolState.ProtocolException(
                    "INVALID_DEBUG_ARM", 400, name + " must be an array");
        }
        java.util.Set<String> values = new java.util.LinkedHashSet<>();
        for (com.google.gson.JsonElement element : body.getAsJsonArray(name)) {
            values.add(element.getAsString());
        }
        return values;
    }

    private static int intQuery(QueryStringDecoder decoder, String name, int fallback) {
        return Integer.parseInt(stringQuery(decoder, name, Integer.toString(fallback)));
    }

    private static long longQuery(QueryStringDecoder decoder, String name, long fallback) {
        return Long.parseLong(stringQuery(decoder, name, Long.toString(fallback)));
    }

    private static double doubleQuery(QueryStringDecoder decoder, String name, double fallback) {
        return Double.parseDouble(stringQuery(decoder, name, Double.toString(fallback)));
    }

    private void sendError(ChannelHandlerContext context, String requestId, Throwable throwable) {
        Throwable error = unwrap(throwable);
        int status = 500;
        String code = error.getClass().getSimpleName();
        if (error instanceof ProtocolState.ProtocolException protocolException) {
            status = protocolException.httpStatus();
            code = protocolException.code();
        } else if (error instanceof AgentControlSession.ModeException modeError) {
            status = 409;
            code = modeError.code();
        } else if (error instanceof TimeoutException) {
            status = 408;
            code = "REQUEST_DEADLINE_EXCEEDED";
        } else if (error instanceof CancellationException) {
            boolean closing = this.closed.get();
            status = closing ? 503 : 409;
            code = closing ? "RUNTIME_SHUTTING_DOWN" : "REQUEST_CANCELLED";
        }
        JsonObject json = new JsonObject();
        json.addProperty("error", code);
        json.addProperty("message", error.getMessage() == null ? "unknown" : error.getMessage());
        if (error instanceof ProtocolState.ProtocolException protocolError) {
            JsonObject details = protocolError.details();
            JsonObject partialMutation = PartialDebugMutation.result(protocolError);
            if (partialMutation != null) {
                json.add("partialMutation", partialMutation);
                json.addProperty("executionOutcome", "partial");
                json.addProperty("retrySafe", false);
            }
            if ((code.equals("ASSERTION_FAILED") || code.equals("WAIT_TIMEOUT"))
                    && details.has("readiness")
                    && details.get("readiness").isJsonObject())
                json.add("readiness", details.get("readiness").deepCopy());
            ResourceVersionVerifier.staleMetadata(code, details)
                    .entrySet()
                    .forEach(entry -> json.add(entry.getKey(), entry.getValue()));
            for (String key : List.of("retryAfterMillis", "rateLimit")) {
                if (details.has(key)) json.add(key, details.get(key).deepCopy());
            }
            if (code.equals("WORLD_TARGET_NOT_HIT")
                    && details.has("actualHit")
                    && details.get("actualHit").isJsonObject())
                json.add(
                        "actualHit",
                        WorldHitEvidence.bounded(details.getAsJsonObject("actualHit")));
        }
        if (error instanceof CancellationException
                || error instanceof TimeoutException
                || code.equals("REQUEST_DEADLINE_EXCEEDED")
                || code.equals("DEADLINE_EXCEEDED")) {
            // A native callback may already have applied its effect, including Quit Game.
            // Cancellation is not a rollback or a safe reason to replay player input.
            json.addProperty("executionOutcome", "not_confirmed");
            json.addProperty("retrySafe", false);
        }
        if ("USER_MANUALLY_ENDED_CONTROL".equals(code)) {
            json.addProperty("controlState", "MANUALLY_REVOKED");
            json.addProperty("reconsentRequired", true);
            json.addProperty("manualRevocationReason", "human_manual_revocation");
        }
        if (code.startsWith("MODE_")
                || code.startsWith("STALE_MODE")
                || code.startsWith("STALE_CONTROL")
                || code.startsWith("TAKEOVER_")
                || code.equals("OPERATE_REQUIRED")
                || code.equals("USER_MANUALLY_ENDED_CONTROL")
                || code.equals("SCOPE_DENIED")
                || code.startsWith("DEBUG_")
                || code.startsWith("CONTROL_")) {
            json.add("control", this.protocolState.modeStatus());
        }
        json.addProperty("requestId", requestId);
        json.addProperty("protocolVersion", ProtocolState.PROTOCOL_VERSION);
        sendBytes(
                context,
                requestId,
                GSON.toJson(json).getBytes(CharsetUtil.UTF_8),
                "application/json; charset=utf-8",
                HttpResponseStatus.valueOf(status));
    }

    private CompletableFuture<NativeSurface.Snapshot> nativeExtensionProvider(
            NativeReadRequest request) {
        String id = request.target().id();
        if (id == null || request.query() != null && !request.query().isJsonObject())
            throw NativeSurface.unsupported(
                    "An installed Provider ID and a detached query object are required");
        var descriptor =
                extensions.snapshot().stream()
                        .map(provider -> provider.descriptor())
                        .filter(value -> value.providerId().equals(id))
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        NativeSurface.unsupported(
                                                "Unknown installed extension Provider"));
        for (String scope : descriptor.requiredScopes()) protocolState.requireScope(scope);
        String perspective =
                descriptor.perspectives().contains("client_known")
                        ? "client_known"
                        : "server_authoritative";
        var providerQuery = new JsonObject();
        providerQuery.addProperty("category", "DEBUG");
        providerQuery.addProperty("perspective", perspective);
        providerQuery.addProperty("includeProviderData", true);
        providerQuery.add("domains", GSON.toJsonTree(java.util.List.of("providers")));
        providerQuery.add("providerIds", GSON.toJsonTree(java.util.List.of(id)));
        if (request.query() != null) providerQuery.add("providerQuery", request.query().deepCopy());
        return CancellableWork.map(
                worldReads.deepServer(providerQuery),
                response -> {
                    var results = response.getAsJsonArray("providers");
                    if (results == null || results.isEmpty())
                        throw NativeSurface.expired(
                                "Installed extension Provider is no longer present");
                    var captured = results.get(0).getAsJsonObject();
                    if (!captured.has("data"))
                        throw NativeSurface.unsupported(
                                captured.has("reason")
                                        ? captured.get("reason").getAsString()
                                        : "Extension Provider returned no data");
                    var identity = new NativeIdentity(null, id, null, null, null, null);
                    var name =
                            new NativeName(
                                    null, null, id, null, java.util.List.of("display", "kind"));
                    return new NativeSurface.Snapshot(
                            "extension-provider:" + id + ":" + providerQuery,
                            Integer.toHexString(System.identityHashCode(extensions)),
                            java.util.List.of(
                                    new NativeObject(
                                            identity,
                                            name,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            java.util.List.of(),
                                            captured.get("data"),
                                            null,
                                            null)));
                });
    }

    private void sendNativeFuture(
            ChannelHandlerContext context,
            ProtocolState.RequestMetadata metadata,
            String path,
            CompletableFuture<JsonObject> future) {
        this.activeResponses.incrementAndGet();
        future.whenComplete(
                (json, failure) -> {
                    this.activeResponses.decrementAndGet();
                    if (failure == null) sendImmediate(context, metadata, path, json);
                    else {
                        protocolState.audit(
                                metadata.requestId(),
                                auditConnectionId(context.channel()),
                                path,
                                "failed");
                        sendNativeError(context, metadata.requestId(), failure);
                    }
                });
    }

    private void sendNativeError(
            ChannelHandlerContext context, String requestId, Throwable throwable) {
        Throwable error = unwrap(throwable);
        NativeErrorKind kind = NativeErrorKind.UNSUPPORTED;
        com.google.gson.JsonElement message = null;
        if (error instanceof NativeSurface.Failure failure) {
            kind = failure.kind();
            message = failure.nativeMessage();
        } else if (error instanceof TimeoutException || error instanceof CancellationException) {
            kind = NativeErrorKind.EXPIRED;
        } else if (error instanceof AgentControlSession.ModeException mode) {
            kind =
                    mode.code().equals("OPERATE_REQUIRED")
                            ? NativeErrorKind.PERMISSION_DENIED
                            : NativeErrorKind.EXPIRED;
        } else if (error instanceof ProtocolState.ProtocolException failure) {
            int status = failure.httpStatus();
            if (status == 401 || status == 403) kind = NativeErrorKind.PERMISSION_DENIED;
            else if (status == 408
                    || status == 410
                    || failure.code().equals("RUNTIME_INSTANCE_MISMATCH"))
                kind = NativeErrorKind.EXPIRED;
            else if (status == 413 || status == 429) kind = NativeErrorKind.LIMIT_EXCEEDED;
        }
        int status =
                switch (kind) {
                    case PERMISSION_DENIED -> 403;
                    case EXPIRED -> 409;
                    case LIMIT_EXCEEDED -> 429;
                    case UNSUPPORTED -> 422;
                };
        String description =
                error.getMessage() == null
                        ? "The native operation could not be completed"
                        : error.getMessage();
        var response = new NativeError(kind, description, message, requestId);
        sendBytes(
                context,
                requestId,
                GSON.toJson(response).getBytes(CharsetUtil.UTF_8),
                "application/json; charset=utf-8",
                HttpResponseStatus.valueOf(status));
    }

    private static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        while ((current instanceof CompletionException
                        || current.getClass()
                                .getName()
                                .equals("java.util.concurrent.ExecutionException"))
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    public static Throwable unwrapForInternalUse(Throwable throwable) {
        return unwrap(throwable);
    }

    private static void sendBytes(
            ChannelHandlerContext context,
            String requestId,
            byte[] bytes,
            String contentType,
            HttpResponseStatus status) {
        FullHttpResponse response =
                new DefaultFullHttpResponse(
                        HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(bytes));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        response.headers().set(ProtocolState.REQUEST_ID_HEADER, requestId);
        response.headers().set(ProtocolState.PROTOCOL_HEADER, ProtocolState.PROTOCOL_VERSION);
        HttpUtil.setContentLength(response, bytes.length);
        context.writeAndFlush(response);
    }
}
