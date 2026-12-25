package com.newportai.liveavatar.channel.client;

import com.newportai.liveavatar.channel.agent.AgentListener;
import com.newportai.liveavatar.channel.exception.ConnectionException;
import com.newportai.liveavatar.channel.exception.MessageSerializationException;
import com.newportai.liveavatar.channel.model.*;
import com.newportai.liveavatar.channel.reconnect.ExponentialBackoffStrategy;
import com.newportai.liveavatar.channel.reconnect.ReconnectStrategy;
import com.newportai.liveavatar.channel.util.JsonUtil;
import com.newportai.liveavatar.channel.util.MessageBuilder;
import okhttp3.*;
import okio.ByteString;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WebSocket transport for the Live Avatar Channel protocol.
 *
 * <p>Package-private — use {@link com.newportai.liveavatar.channel.agent.AvatarAgent}
 * instead. It provides the full lifecycle (REST + WS + handshake) with a simplified
 * {@link AgentListener} callback interface.
 */
public class AvatarWebSocketClient {

    private static final Logger logger = LoggerFactory.getLogger(AvatarWebSocketClient.class);
    private static final Set<Integer> NON_RECONNECTABLE_CLOSE_CODES =
            Collections.unmodifiableSet(new HashSet<Integer>(Arrays.asList(
                    1000, // Normal Closure
                    1002, // Protocol Error
                    1008  // Policy Violation
            )));

    private final String url;
    private final AgentListener listener;
    private final Runnable onDefinitiveClose;
    private final OkHttpClient httpClient;
    private volatile WebSocket webSocket;
    private volatile boolean connected = false;

    // Auto-reconnect support
    private volatile boolean autoReconnectEnabled = false;
    private volatile boolean manualDisconnect = false;
    private ReconnectStrategy reconnectStrategy;
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);
    private ScheduledExecutorService reconnectScheduler;
    private final Object reconnectLock = new Object();
    private Object pendingRetry;
    private Object socketGeneration;
    private Object manuallyClosedGeneration;
    private boolean definitivelyClosed;
    private boolean peerClosing;
    private long reconnectPolicyRevision;

    public AvatarWebSocketClient(String url, AgentListener listener, OkHttpClient httpClient) {
        this(url, listener, httpClient, () -> {});
    }

    public AvatarWebSocketClient(String url, AgentListener listener, OkHttpClient httpClient,
                                 Runnable onDefinitiveClose) {
        this.url = url;
        this.listener = listener;
        this.httpClient = httpClient;
        this.onDefinitiveClose = onDefinitiveClose;
    }

    public AvatarWebSocketClient(String url, AgentListener listener) {
        this(url, listener, new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(5, TimeUnit.SECONDS)
                .build());
    }

    public void connect() {
        openSocket(null);
    }

    private void openSocket(Object retry) {
        Object generation = retry == null ? new Object() : retry;
        // Guarded by reconnectLock. onOpen hands the socket to normal teardown.
        java.util.concurrent.atomic.AtomicBoolean socketPublished = new java.util.concurrent.atomic.AtomicBoolean();
        synchronized (reconnectLock) {
            if (socketGeneration != null || (retry == null && pendingRetry != null && autoReconnectEnabled)) {
                logger.debug("WebSocket connection is open or in progress");
                return;
            }
            if (retry == null) {
                manualDisconnect = false;
                definitivelyClosed = false;
                pendingRetry = null;
                manuallyClosedGeneration = null;
            } else if (pendingRetry != retry || manualDisconnect || !autoReconnectEnabled) {
                return;
            }
            socketGeneration = generation;
            webSocket = null;
            peerClosing = false;
        }

        WebSocket replacement;
        try {
            Request request = new Request.Builder().url(url).build();
            replacement = httpClient.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(@NotNull WebSocket webSocket, @NotNull Response response) {
                synchronized (reconnectLock) {
                    if (socketGeneration != generation) return;
                    AvatarWebSocketClient.this.webSocket = webSocket;
                    socketPublished.set(true);
                    connected = true;
                    if (pendingRetry == generation) pendingRetry = null;
                }
                logger.info("WebSocket connection opened");
            }

            @Override
            public void onMessage(@NotNull WebSocket webSocket, @NotNull String text) {
                if (!isCurrentSocket(generation)) return;
                try {
                    handleMessage(JsonUtil.fromJson(text), webSocket, generation);
                } catch (MessageSerializationException e) {
                    logger.error("Failed to parse message: {}", text, e);
                    listener.onError(e.getMessage());
                }
            }

            @Override
            public void onMessage(@NotNull WebSocket webSocket, @NotNull ByteString bytes) {
                if (!isCurrentSocket(generation)) return;
                try {
                    AudioFrame frame = AudioFrame.parse(bytes.toByteArray());
                    logger.debug("Received audio frame: {}", frame);
                    listener.onAudioFrame(frame);
                } catch (Exception e) {
                    logger.error("Failed to parse audio frame", e);
                    listener.onError(e.getMessage());
                }
            }

            @Override
            public void onClosing(@NotNull WebSocket webSocket, int code, @NotNull String reason) {
                synchronized (reconnectLock) {
                    if (socketGeneration == generation) {
                        peerClosing = true;
                        if (NON_RECONNECTABLE_CLOSE_CODES.contains(code)) definitivelyClosed = true;
                    }
                }
                logger.info("WebSocket closing: {} - {}", code, reason);
                webSocket.close(1000, null);
            }

            @Override
            public void onClosed(@NotNull WebSocket webSocket, int code, @NotNull String reason) {
                logger.info("WebSocket closed: {} - {}", code, reason);
                handleDisconnect(generation, !NON_RECONNECTABLE_CLOSE_CODES.contains(code),
                        () -> listener.onClosed(code, reason));
            }

            @Override
            public void onFailure(@NotNull WebSocket webSocket, @NotNull Throwable t, Response response) {
                logger.error("WebSocket connection failed", t);
                handleDisconnect(generation, true, () -> listener.onError(t.getMessage()));
            }
            });
        } catch (RuntimeException error) {
            handleDisconnect(generation, false, () -> listener.onError(error.getMessage()));
            throw error;
        }
        synchronized (reconnectLock) {
            if (socketGeneration == generation) {
                webSocket = replacement;
                return;
            }
            if (socketPublished.get()) return;
        }
        replacement.cancel();
    }

    private boolean isCurrentSocket(Object generation) {
        synchronized (reconnectLock) {
            return socketGeneration == generation;
        }
    }

    public void disconnect() {
        boolean finalizeRetry;
        boolean cancelUpgrade;
        WebSocket socket;
        synchronized (reconnectLock) {
            manualDisconnect = true;
            definitivelyClosed = true;
            finalizeRetry = pendingRetry != null;
            cancelUpgrade = socketGeneration != null && !connected;
            pendingRetry = null;
            if (socketGeneration != null && !finalizeRetry) {
                manuallyClosedGeneration = socketGeneration;
            }
            socketGeneration = null;
            socket = webSocket;
            webSocket = null;
            connected = false;
        }
        if (socket != null) {
            if (cancelUpgrade) socket.cancel();
            else socket.close(1000, "Client disconnect");
        }
        if (finalizeRetry) onDefinitiveClose.run();
    }

    /** Atomically publishes the agent state while the startup transport has not closed. */
    public boolean publishSession(BooleanSupplier publication) throws ConnectionException {
        synchronized (reconnectLock) {
            if (definitivelyClosed || (!autoReconnectEnabled && (peerClosing || pendingRetry != null))) {
                throw new ConnectionException("WebSocket closed before session startup completed");
            }
            return publication.getAsBoolean();
        }
    }

    private WebSocket connectedSocket() throws ConnectionException {
        synchronized (reconnectLock) {
            if (!connected || webSocket == null || definitivelyClosed) throw new ConnectionException("Not connected");
            return webSocket;
        }
    }

    public void sendMessage(Message message) throws MessageSerializationException, ConnectionException {
        WebSocket socket = connectedSocket();
        String json = JsonUtil.toJson(message);
        if (!socket.send(json)) {
            throw new ConnectionException("Failed to send message");
        }
        logger.debug("Sent: {}", json);
    }

    public void sendBinary(byte[] bytes) throws ConnectionException {
        WebSocket socket = connectedSocket();
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("bytes required");
        if (!socket.send(ByteString.of(bytes))) throw new ConnectionException("Failed to send binary frame");
    }

    public void sendAudioFrame(AudioFrame frame) throws ConnectionException {
        WebSocket socket = connectedSocket();
        byte[] bytes = frame.encode();
        if (!socket.send(ByteString.of(bytes))) throw new ConnectionException("Failed to send audio frame");
        logger.debug("Sent audio frame: {} bytes", bytes.length);
    }

    public void sendImageFrame(ImageFrame frame) throws ConnectionException {
        WebSocket socket = connectedSocket();
        byte[] bytes = frame.encode();
        if (!socket.send(ByteString.of(bytes))) throw new ConnectionException("Failed to send image frame");
        logger.debug("Sent image frame: {} bytes", bytes.length);
    }

    public boolean isConnected() { return connected; }

    public void enableAutoReconnect() { enableAutoReconnect(new ExponentialBackoffStrategy()); }

    public void enableAutoReconnect(ReconnectStrategy strategy) {
        synchronized (reconnectLock) {
            this.reconnectStrategy = Objects.requireNonNull(strategy, "reconnect strategy");
            reconnectPolicyRevision++;
            if (this.reconnectScheduler == null) {
                this.reconnectScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "websocket-reconnect");
                    t.setDaemon(true);
                    return t;
                });
            }
            this.autoReconnectEnabled = true;
        }
    }

    public void disableAutoReconnect() {
        boolean finalizeRetry;
        WebSocket cancelledSocket = null;
        synchronized (reconnectLock) {
            autoReconnectEnabled = false;
            finalizeRetry = pendingRetry != null;
            if (finalizeRetry) definitivelyClosed = true;
            if (finalizeRetry && socketGeneration == pendingRetry) {
                socketGeneration = null;
                connected = false;
                cancelledSocket = webSocket;
                webSocket = null;
            }
            pendingRetry = null;
            if (reconnectScheduler != null) {
                reconnectScheduler.shutdownNow();
                reconnectScheduler = null;
            }
        }
        if (cancelledSocket != null) cancelledSocket.cancel();
        if (finalizeRetry) onDefinitiveClose.run();
    }

    public boolean isAutoReconnectEnabled() { return autoReconnectEnabled; }
    public int getReconnectAttempts() { return reconnectAttempts.get(); }

    // ── Event dispatch ──────────────────────────────────────────────────────

    private void handleMessage(Message message, WebSocket source, Object generation) {
        if (!isCurrentSocket(generation)) return;
        String event = message.getEvent();
        logger.debug("Received: event={}", event);
        if (event == null) { logger.debug("Null event type"); return; }

        switch (event) {
            case EventType.SESSION_INIT:
                // Auto-handshake: platform sends session.init → reply session.ready
                synchronized (reconnectLock) {
                    if (socketGeneration != generation) return;
                    reconnectAttempts.set(0);
                }
                try {
                    if (!source.send(JsonUtil.toJson(MessageBuilder.sessionReady()))) {
                        throw new ConnectionException("Failed to send session.ready");
                    }
                    logger.debug("Auto-replied session.ready");
                } catch (Exception e) {
                    logger.error("Failed to send session.ready", e);
                    if (isCurrentSocket(generation)) listener.onError(e.getMessage());
                    break;
                }
                if (isCurrentSocket(generation)) listener.onSessionInit();
                break;

            case EventType.SESSION_STATE: {
                SessionStateData d = JsonUtil.convertData(message.getData(), SessionStateData.class);
                if (d != null) listener.onSessionState(SessionState.fromValue(d.getState()));
                break;
            }
            case EventType.RESPONSE_STATE: {
                ResponseStateData d = JsonUtil.convertData(message.getData(), ResponseStateData.class);
                if (d != null) {
                    listener.onResponseState(new ResponseStateEvent(
                            message.getSessionId(), message.getRequestId(), message.getResponseId(),
                            message.getSeq() != null ? message.getSeq() : 0L,
                            message.getTimestamp() != null ? message.getTimestamp() : 0L,
                            d.getState(), d.getReason()));
                }
                break;
            }
            case EventType.SCENE_RESOURCE_TRANSITION: {
                ResourceTransitionData d = JsonUtil.convertData(message.getData(), ResourceTransitionData.class);
                if (d != null && d.hasRequiredResourceIds()) {
                    listener.onResourceTransition(d);
                } else {
                    // Required resource IDs are the contract boundary for this event.
                    // Dropping malformed notifications avoids calling business code
                    // with empty IDs that could be mistaken for real resources.
                    logger.warn("Malformed scene.resourceTransition payload");
                }
                break;
            }
            case EventType.SESSION_CLOSING: {
                CloseReasonData d = JsonUtil.convertData(message.getData(), CloseReasonData.class);
                listener.onSessionClosing(d != null ? d.getReason() : "unknown");
                break;
            }

            case EventType.INPUT_TEXT: {
                TextData d = JsonUtil.convertData(message.getData(), TextData.class);
                if (d != null && d.getText() != null)
                    listener.onTextInput(d.getText(), nz(message.getRequestId()));
                break;
            }
            case EventType.SYSTEM_IDLE_TRIGGER: {
                IdleTriggerData d = JsonUtil.convertData(message.getData(), IdleTriggerData.class);
                if (d != null) listener.onIdleTrigger(d.getReason(), d.getIdleTimeMs());
                break;
            }
            case EventType.ERROR: {
                ErrorData d = JsonUtil.convertData(message.getData(), ErrorData.class);
                listener.onError(d != null ? d.getCode() : null,
                        d != null ? d.getMessage() : "Unknown platform error", message.getRequestId());
                break;
            }
            case EventType.SCENE_READY:
                logger.debug("scene.ready — conversation can begin");
                listener.onSceneReady();
                break;

            default:
                logger.debug("Unhandled event: {}", event);
                break;
        }
    }

    private static String nz(String s) { return s != null ? s : ""; }

    // ── Reconnect ───────────────────────────────────────────────────────────

    private void handleDisconnect(Object generation, boolean canReconnect, Runnable notifyListener) {
        Object retry = new Object();
        boolean retryableLoss = false;
        boolean definitive = false;
        synchronized (reconnectLock) {
            if (manuallyClosedGeneration == generation) {
                manuallyClosedGeneration = null;
            } else if (socketGeneration == generation) {
                socketGeneration = null;
                webSocket = null;
                connected = false;
                if (pendingRetry == generation) pendingRetry = null;
                if (canReconnect && !definitivelyClosed) {
                    pendingRetry = retry;
                    retryableLoss = true;
                } else {
                    definitivelyClosed = true;
                    definitive = true;
                }
            } else {
                return;
            }
        }
        if (definitive) onDefinitiveClose.run();
        boolean notified = false;
        try {
            notifyListener.run();
            notified = true;
        } finally {
            if (retryableLoss) {
                if (notified) finishRetryDecision(retry);
                else abandonRetry(retry);
            }
        }
    }

    private void finishRetryDecision(Object retry) {
        int attempt;
        synchronized (reconnectLock) {
            if (pendingRetry != retry) return;
            if (!autoReconnectEnabled) {
                pendingRetry = null;
                definitivelyClosed = true;
                attempt = 0;
            } else {
                attempt = reconnectAttempts.incrementAndGet();
            }
        }
        if (attempt == 0) onDefinitiveClose.run();
        else scheduleRetry(retry, attempt);
    }

    private void scheduleRetry(Object retry, int attempt) {
        while (true) {
            ReconnectStrategy strategy;
            long policyRevision;
            synchronized (reconnectLock) {
                if (pendingRetry != retry) return;
                strategy = reconnectStrategy;
                policyRevision = reconnectPolicyRevision;
            }
            long delay = 0;
            boolean eligible = false;
            try {
                if (strategy.shouldContinue(attempt)) {
                    synchronized (reconnectLock) {
                        if (pendingRetry != retry) return;
                        if (reconnectPolicyRevision != policyRevision) continue;
                    }
                    delay = strategy.getDelayMillis(attempt);
                    eligible = true;
                }
            } catch (RuntimeException error) {
                logger.warn("Reconnect strategy failed", error);
            }
            synchronized (reconnectLock) {
                if (pendingRetry != retry) return;
                if (reconnectPolicyRevision != policyRevision) continue;
                if (eligible) {
                    reconnectScheduler.schedule(() -> runReconnect(retry), delay, TimeUnit.MILLISECONDS);
                    return;
                }
                pendingRetry = null;
                definitivelyClosed = true;
                disableAutoReconnect();
            }
            onDefinitiveClose.run();
            return;
        }
    }

    private void abandonRetry(Object retry) {
        synchronized (reconnectLock) {
            if (pendingRetry != retry) return;
            pendingRetry = null;
            definitivelyClosed = true;
        }
        onDefinitiveClose.run();
    }

    private void runReconnect(Object retry) {
        openSocket(retry);
    }
}
