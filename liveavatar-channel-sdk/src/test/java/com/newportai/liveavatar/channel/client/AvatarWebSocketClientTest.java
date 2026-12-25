package com.newportai.liveavatar.channel.client;

import com.newportai.liveavatar.channel.agent.AgentListener;
import com.newportai.liveavatar.channel.model.EventType;
import com.newportai.liveavatar.channel.model.Message;
import com.newportai.liveavatar.channel.model.ResourceTransitionData;
import com.newportai.liveavatar.channel.model.ResponseStateEvent;
import com.newportai.liveavatar.channel.util.JsonUtil;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AvatarWebSocketClientTest {
    @Test
    public void platformErrorPreservesCorrelationAndCallsLegacyOnce() throws Exception {
        AtomicInteger oldCalls = new AtomicInteger();
        AgentListener oldListener = new AgentListener() {
            @Override public void onError(String message) { oldCalls.incrementAndGet(); }
        };
        Message error = JsonUtil.fromJson("{\"event\":\"error\",\"requestId\":\"req-123\",\"data\":{\"code\":\"SWITCH_VIDEO_PARTIAL_SUCCESS\",\"message\":\"partial\"}}");
        invokeHandleMessage(new AvatarWebSocketClient("ws://localhost", oldListener), error);
        assertEquals(1, oldCalls.get());
        AtomicReference<String> fields = new AtomicReference<>();
        AgentListener structured = new AgentListener() {
            @Override public void onError(String message) { throw new AssertionError("duplicate legacy callback"); }
            @Override public void onError(String code, String message, String requestId) {
                fields.set(code + ":" + message + ":" + requestId);
            }
        };
        invokeHandleMessage(new AvatarWebSocketClient("ws://localhost", structured), error);
        assertEquals("SWITCH_VIDEO_PARTIAL_SUCCESS:partial:req-123", fields.get());
    }


    @Test
    public void testResponseStateDispatchesCompleteLifecycleEvent() throws Exception {
        AtomicReference<ResponseStateEvent> received = new AtomicReference<>();
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override
            public void onResponseState(ResponseStateEvent event) {
                received.set(event);
            }
        });

        invokeHandleMessage(client, JsonUtil.fromJson("{"
                + "\"event\":\"response.state\","
                + "\"sessionId\":\"session-123\","
                + "\"requestId\":\"request-42\","
                + "\"responseId\":\"response-7\","
                + "\"seq\":128,"
                + "\"timestamp\":1788960000000,"
                + "\"data\":{\"state\":\"FINISHED\",\"reason\":\"COMPLETED\"}"
                + "}"));

        ResponseStateEvent event = received.get();
        assertEquals("session-123", event.getSessionId());
        assertEquals("request-42", event.getRequestId());
        assertEquals("response-7", event.getResponseId());
        assertEquals(128L, event.getSeq());
        assertEquals(1788960000000L, event.getTimestamp());
        assertEquals("FINISHED", event.getState());
        assertEquals("COMPLETED", event.getReason());
    }

    @Test
    public void testResponseStatePreservesUnknownStateAndReason() throws Exception {
        AtomicReference<ResponseStateEvent> received = new AtomicReference<>();
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override
            public void onResponseState(ResponseStateEvent event) {
                received.set(event);
            }
        });

        invokeHandleMessage(client, JsonUtil.fromJson("{"
                + "\"event\":\"response.state\","
                + "\"sessionId\":\"session-123\","
                + "\"requestId\":\"request-42\","
                + "\"responseId\":\"response-7\","
                + "\"seq\":129,"
                + "\"timestamp\":1788960000001,"
                + "\"data\":{\"state\":\"PLAYING_V2\",\"reason\":\"NEW_REASON\",\"futureField\":true}"
                + "}"));

        assertEquals("PLAYING_V2", received.get().getState());
        assertEquals("NEW_REASON", received.get().getReason());
    }

    @Test
    public void testSceneReadyDispatchesToListener() throws Exception {
        AtomicBoolean sceneReadyCalled = new AtomicBoolean(false);
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override
            public void onSceneReady() {
                sceneReadyCalled.set(true);
            }
        });

        invokeHandleMessage(client, new Message(EventType.SCENE_READY));

        assertTrue(sceneReadyCalled.get());
    }

    @Test
    public void testResourceTransitionDispatchesToListener() throws Exception {
        AtomicBoolean transitionCalled = new AtomicBoolean(false);
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override
            public void onResourceTransition(ResourceTransitionData data) {
                transitionCalled.set(
                        "video-a".equals(data.getPreviousResourceId())
                                && "video-b".equals(data.getNextResourceId())
                                && "switch from video-a to video-b".equals(data.getMessage()));
            }
        });

        Message message = JsonUtil.fromJson("{"
                + "\"event\":\"scene.resourceTransition\","
                + "\"data\":{"
                + "\"previousResourceId\":\"video-a\","
                + "\"nextResourceId\":\"video-b\","
                + "\"message\":\"switch from video-a to video-b\""
                + "}"
                + "}");
        invokeHandleMessage(client, message);

        assertTrue(transitionCalled.get());
    }

    @Test
    public void testMalformedResourceTransitionDoesNotDispatch() throws Exception {
        AtomicBoolean transitionCalled = new AtomicBoolean(false);
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override
            public void onResourceTransition(ResourceTransitionData data) {
                transitionCalled.set(true);
            }
        });

        Message message = JsonUtil.fromJson("{"
                + "\"event\":\"scene.resourceTransition\","
                + "\"data\":{\"nextResourceId\":\"video-b\"}"
                + "}");
        invokeHandleMessage(client, message);

        assertFalse(transitionCalled.get());
    }

    @Test
    public void testProtocolErrorDoesNotReconnect() {
        LinkedBlockingQueue<WebSocketListener> callbacks = new LinkedBlockingQueue<>();
        FakeWebSocket socket = new FakeWebSocket();
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                callbacks.add(callback);
                return socket;
            }
        };
        AtomicInteger cleanup = new AtomicInteger();
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {},
                http, cleanup::incrementAndGet);
        client.enableAutoReconnect(attempt -> 0);
        try {
            client.connect();
            callbacks.remove().onClosed(socket, 1002, "protocol error");
            assertEquals(1, cleanup.get());
            assertEquals(0, client.getReconnectAttempts());
            assertTrue(callbacks.isEmpty());
        } finally {
            client.disableAutoReconnect();
            client.disconnect();
        }
    }

    @Test
    public void testSessionInitResetsReconnectAttempts() throws Exception {
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {});

        Field reconnectAttempts = AvatarWebSocketClient.class.getDeclaredField("reconnectAttempts");
        reconnectAttempts.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicInteger) reconnectAttempts.get(client)).set(3);

        Field connected = AvatarWebSocketClient.class.getDeclaredField("connected");
        connected.setAccessible(true);
        connected.set(client, true);

        Field webSocket = AvatarWebSocketClient.class.getDeclaredField("webSocket");
        webSocket.setAccessible(true);
        webSocket.set(client, new FakeWebSocket());

        dispatchParsed(client, new Message(EventType.SESSION_INIT), (WebSocket) webSocket.get(client), null);

        assertEquals(0, client.getReconnectAttempts());
    }

    @Test
    public void failureWithReconnectDisabledRunsDefinitiveCleanup() throws Exception {
        assertDefinitiveFailure(false);
    }

    @Test
    public void failureRetainsHistoryThroughRetryAndCleansUpOnExhaustion() throws Exception {
        assertDefinitiveFailure(true);
    }

    private void assertDefinitiveFailure(boolean retryOnce) throws Exception {
        LinkedBlockingQueue<WebSocketListener> callbacks = new LinkedBlockingQueue<>();
        FakeWebSocket socket = new FakeWebSocket();
        AtomicInteger cleanup = new AtomicInteger();
        OkHttpClient http = new OkHttpClient() {
            @Override
            public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                callbacks.add(callback);
                return socket;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {},
                http, cleanup::incrementAndGet);
        if (retryOnce) {
            client.enableAutoReconnect(new com.newportai.liveavatar.channel.reconnect.ReconnectStrategy() {
                @Override
                public long getDelayMillis(int attempt) { return 0; }

                @Override
                public boolean shouldContinue(int attempt) { return attempt == 1; }
            });
        }
        try {
            client.connect();
            callbacks.remove().onFailure(socket, new IllegalStateException("first disconnect"), null);
            if (retryOnce) {
                assertEquals(0, cleanup.get());
                WebSocketListener retry = callbacks.poll(2, TimeUnit.SECONDS);
                org.junit.Assert.assertNotNull(retry);
                retry.onFailure(socket, new IllegalStateException("retry exhausted"), null);
            }
            assertEquals(1, cleanup.get());
        } finally {
            client.disableAutoReconnect();
            client.disconnect();
        }
    }

    @Test
    public void closeNotifiesBeforeSchedulingAndDisableInsideListenerPreventsRetry() throws Exception {
        assertDisablePreventsRetry(true);
    }

    @Test
    public void disableDuringBackoffFinalizesPendingRetryOnce() throws Exception {
        assertDisablePreventsRetry(false);
    }

    private void assertDisablePreventsRetry(boolean duringNotification) throws Exception {
        AtomicReference<WebSocketListener> callback = new AtomicReference<>();
        AtomicReference<AvatarWebSocketClient> owner = new AtomicReference<>();
        AtomicInteger connects = new AtomicInteger();
        AtomicInteger cleanup = new AtomicInteger();
        FakeWebSocket socket = new FakeWebSocket();
        OkHttpClient http = new OkHttpClient() {
            @Override
            public WebSocket newWebSocket(Request request, WebSocketListener listener) {
                connects.incrementAndGet();
                callback.set(listener);
                return socket;
            }
        };
        java.util.concurrent.ScheduledThreadPoolExecutor scheduler =
                new java.util.concurrent.ScheduledThreadPoolExecutor(1);
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override
            public void onClosed(int code, String reason) {
                if (duringNotification) {
                    // Even a queued retry would violate notification ordering.
                    assertEquals(0, scheduler.getTaskCount());
                    owner.get().disableAutoReconnect();
                }
            }
        }, http, cleanup::incrementAndGet);
        owner.set(client);
        client.enableAutoReconnect(attempt -> 60_000);
        Field field = AvatarWebSocketClient.class.getDeclaredField("reconnectScheduler");
        field.setAccessible(true);
        ((java.util.concurrent.ScheduledExecutorService) field.get(client)).shutdownNow();
        field.set(client, scheduler);
        try {
            client.connect();
            callback.get().onClosed(socket, 1011, "retryable close");
            if (!duringNotification) assertEquals(0, cleanup.get());
            client.disableAutoReconnect();
            client.disableAutoReconnect();
            assertEquals(1, cleanup.get());
            assertEquals(1, connects.get());
        } finally {
            client.disableAutoReconnect();
            client.disconnect();
        }
    }

    @Test
    public void cancelledInFlightRetryDiscardsReplacementAndItsCallbacks() throws Exception {
        LinkedBlockingQueue<WebSocketListener> callbacks = new LinkedBlockingQueue<>();
        CountDownLatch releaseFactory = new CountDownLatch(1);
        CountDownLatch socketCancelled = new CountDownLatch(1);
        AtomicInteger connections = new AtomicInteger();
        AtomicInteger cleanup = new AtomicInteger();
        FakeWebSocket first = new FakeWebSocket();
        FakeWebSocket retry = new FakeWebSocket() {
            @Override public void cancel() { socketCancelled.countDown(); }
        };
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                callbacks.add(callback);
                if (connections.incrementAndGet() == 1) return first;
                try {
                    assertTrue(releaseFactory.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(error);
                }
                return retry;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {},
                http, cleanup::incrementAndGet);
        client.enableAutoReconnect(attempt -> 0);
        try {
            client.connect();
            callbacks.remove().onClosed(first, 1011, "retry");
            WebSocketListener retryCallback = callbacks.poll(2, TimeUnit.SECONDS);
            org.junit.Assert.assertNotNull(retryCallback);
            client.disconnect();
            retryCallback.onOpen(retry, upgradeResponse(retry));
            assertFalse(client.isConnected());
            releaseFactory.countDown();
            assertTrue(socketCancelled.await(2, TimeUnit.SECONDS));
            assertEquals(1, cleanup.get());
        } finally {
            releaseFactory.countDown();
            client.disableAutoReconnect();
            client.disconnect();
        }
    }

    @Test
    public void oldCloseDoesNotDisconnectReplacement() {
        LinkedBlockingQueue<WebSocketListener> callbacks = new LinkedBlockingQueue<>();
        AtomicInteger cleanup = new AtomicInteger();
        FakeWebSocket socket = new FakeWebSocket();
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                callbacks.add(callback);
                return socket;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {},
                http, cleanup::incrementAndGet);
        client.connect();
        WebSocketListener old = callbacks.remove();
        old.onOpen(socket, upgradeResponse(socket));
        client.disconnect();
        client.connect();
        callbacks.remove().onOpen(socket, upgradeResponse(socket));
        old.onClosed(socket, 1000, "late close");
        assertTrue(client.isConnected());
        assertEquals(0, cleanup.get());
        client.disconnect();
    }

    @Test
    public void throwingRetryStrategyStillCleansUpAndNotifiesListener() {
        AtomicReference<WebSocketListener> callback = new AtomicReference<>();
        AtomicInteger cleanup = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        FakeWebSocket socket = new FakeWebSocket();
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener listener) {
                callback.set(listener);
                return socket;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override public void onClosed(int code, String reason) { closed.incrementAndGet(); }
        }, http, cleanup::incrementAndGet);
        client.enableAutoReconnect(attempt -> { throw new IllegalStateException("invalid strategy"); });
        try {
            client.connect();
            callback.get().onClosed(socket, 1011, "retryable close");
            assertEquals(1, cleanup.get());
            assertEquals(1, closed.get());
        } finally {
            client.disableAutoReconnect();
            client.disconnect();
        }
    }

    @Test
    public void duplicateConnectDoesNotReplacePendingUpgrade() {
        AtomicInteger opens = new AtomicInteger();
        AtomicInteger cancels = new AtomicInteger();
        FakeWebSocket socket = new FakeWebSocket() {
            @Override public void cancel() { cancels.incrementAndGet(); }
        };
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                opens.incrementAndGet();
                return socket;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {}, http);
        try {
            client.connect();
            client.connect();
            assertEquals(1, opens.get());
        } finally {
            client.disconnect();
        }
        assertEquals(1, cancels.get());
    }

    @Test
    public void cancellingFromAnotherThreadDoesNotWaitForRetryStrategy() throws Exception {
        LinkedBlockingQueue<WebSocketListener> callbacks = new LinkedBlockingQueue<>();
        AtomicInteger cleanup = new AtomicInteger();
        FakeWebSocket socket = new FakeWebSocket();
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                callbacks.add(callback);
                return socket;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {},
                http, cleanup::incrementAndGet);
        java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        AtomicBoolean cancelledDuringDecision = new AtomicBoolean();
        client.enableAutoReconnect(attempt -> {
            try {
                worker.submit(client::disableAutoReconnect).get(2, TimeUnit.SECONDS);
                cancelledDuringDecision.set(true);
                return 0;
            } catch (Exception error) {
                throw new AssertionError("Cancellation blocked by the retry strategy", error);
            }
        });
        try {
            client.connect();
            callbacks.remove().onFailure(socket, new IllegalStateException("transport"), null);
            assertTrue(cancelledDuringDecision.get());
            assertEquals(1, cleanup.get());
            assertTrue(callbacks.isEmpty());
        } finally {
            client.disableAutoReconnect();
            client.disconnect();
            worker.shutdownNow();
        }
    }

    @Test
    public void disconnectCancelsRetryUpgradeAfterFactoryReturn() throws Exception {
        assertPendingUpgradeCancelled(true);
    }

    @Test
    public void disablesRetryWhileUpgradeIsPending() throws Exception {
        assertPendingUpgradeCancelled(false);
    }

    private void assertPendingUpgradeCancelled(boolean disconnect) throws Exception {
        LinkedBlockingQueue<WebSocketListener> callbacks = new LinkedBlockingQueue<>();
        AtomicInteger cleanup = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();
        FakeWebSocket socket = new FakeWebSocket() {
            @Override public void cancel() { cancelled.set(true); }
        };
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                callbacks.add(callback);
                return socket;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {},
                http, cleanup::incrementAndGet);
        client.enableAutoReconnect(attempt -> 0);
        try {
            client.connect();
            callbacks.remove().onClosed(socket, 1011, "retry");
            WebSocketListener upgrade = callbacks.poll(2, TimeUnit.SECONDS);
            org.junit.Assert.assertNotNull(upgrade);
            Field field = AvatarWebSocketClient.class.getDeclaredField("reconnectScheduler");
            field.setAccessible(true);
            ((java.util.concurrent.ScheduledExecutorService) field.get(client))
                    .submit(() -> {}).get(2, TimeUnit.SECONDS);
            if (disconnect) client.disconnect();
            else client.disableAutoReconnect();
            upgrade.onOpen(socket, upgradeResponse(socket));
            assertTrue(cancelled.get());
            assertFalse(client.isConnected());
            assertEquals(1, cleanup.get());
        } finally {
            client.disableAutoReconnect();
            client.disconnect();
        }
    }

    @Test
    public void sendsReadyBeforeFactoryReturnsAndIgnoresStaleParsedInit() throws Exception {
        AtomicInteger sent = new AtomicInteger();
        AtomicInteger initialized = new AtomicInteger();
        FakeWebSocket socket = new FakeWebSocket() {
            @Override public boolean send(String text) {
                assertTrue(text.contains("session.ready"));
                sent.incrementAndGet();
                return true;
            }
        };
        String init = "{\"event\":\"session.init\"}";
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                callback.onOpen(socket, upgradeResponse(socket));
                callback.onMessage(socket, init);
                return socket;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override public void onSessionInit() {
                assertEquals(initialized.incrementAndGet(), sent.get());
            }
        }, http);
        client.connect();
        Field generation = AvatarWebSocketClient.class.getDeclaredField("socketGeneration");
        generation.setAccessible(true);
        Object previous = generation.get(client);
        client.disconnect();
        client.connect();
        Field attempts = AvatarWebSocketClient.class.getDeclaredField("reconnectAttempts");
        attempts.setAccessible(true);
        ((AtomicInteger) attempts.get(client)).set(3);
        dispatchParsed(client, JsonUtil.fromJson(init), socket, previous);
        assertEquals(3, client.getReconnectAttempts());
        assertEquals(2, initialized.get());
        assertEquals(2, sent.get());
        client.disconnect();
    }

    @Test
    public void reentrantStrategyDisableAndManualCloseFailureNotifyOnce() {
        LinkedBlockingQueue<WebSocketListener> callbacks = new LinkedBlockingQueue<>();
        AtomicInteger cleanup = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        FakeWebSocket socket = new FakeWebSocket();
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                callbacks.add(callback);
                return socket;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override public void onError(String message) { errors.incrementAndGet(); }
        }, http, cleanup::incrementAndGet);
        client.enableAutoReconnect(attempt -> {
            client.disableAutoReconnect();
            return 0;
        });
        client.connect();
        callbacks.remove().onFailure(socket, new IllegalStateException("transport"), null);
        assertEquals(1, cleanup.get());
        assertEquals(1, errors.get());
        client.connect();
        WebSocketListener closing = callbacks.remove();
        client.disconnect();
        closing.onFailure(socket, new IllegalStateException("close failed"), null);
        closing.onFailure(socket, new IllegalStateException("duplicate"), null);
        assertEquals(2, errors.get());
        assertEquals(1, cleanup.get());
    }

    @Test
    public void peerRetryableCloseWithRetryDisabledPreventsPublication() throws Exception {
        AtomicReference<WebSocketListener> callback = new AtomicReference<>();
        AtomicInteger cleanup = new AtomicInteger();
        FakeWebSocket socket = new FakeWebSocket();
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {},
                factory(callback, socket), cleanup::incrementAndGet);
        client.connect();
        WebSocketListener peer = callback.get();
        peer.onOpen(socket, upgradeResponse(socket));
        peer.onMessage(socket, "{\"event\":\"session.init\"}");
        peer.onClosing(socket, 1011, "done");
        org.junit.Assert.assertThrows(com.newportai.liveavatar.channel.exception.ConnectionException.class,
                () -> client.publishSession(() -> true));
        peer.onClosed(socket, 1011, "done");
        assertEquals(1, cleanup.get());
    }

    @Test
    public void terminalListenerCanReconnectManuallyWithAutomaticRetryDisabled() throws Exception {
        assertTerminalListenerCanReconnectManually(false);
        assertTerminalListenerCanReconnectManually(true);
    }

    private void assertTerminalListenerCanReconnectManually(boolean failure) throws Exception {
        LinkedBlockingQueue<WebSocketListener> callbacks = new LinkedBlockingQueue<>();
        AtomicReference<AvatarWebSocketClient> owner = new AtomicReference<>();
        AtomicInteger cleanup = new AtomicInteger();
        FakeWebSocket first = new FakeWebSocket();
        FakeWebSocket replacement = new FakeWebSocket();
        AtomicInteger opens = new AtomicInteger();
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                WebSocket socket = opens.incrementAndGet() == 1 ? first : replacement;
                callback.onOpen(socket, upgradeResponse(socket));
                callbacks.add(callback);
                return socket;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override public void onError(String error) { owner.get().connect(); }
            @Override public void onClosed(int code, String reason) { owner.get().connect(); }
        }, http, cleanup::incrementAndGet);
        owner.set(client);
        try {
            client.connect();
            WebSocketListener original = callbacks.remove();
            if (failure) original.onFailure(first, new IllegalStateException("transport"), null);
            else original.onClosed(first, 1011, "retryable close");
            assertEquals(2, opens.get());
            assertTrue(client.isConnected());
            assertEquals(0, client.getReconnectAttempts());
            assertEquals(0, cleanup.get());
        } finally {
            client.disconnect();
        }
    }

    @Test
    public void errorListenerCanEnableReconnectForCurrentLoss() throws Exception {
        LinkedBlockingQueue<WebSocketListener> callbacks = new LinkedBlockingQueue<>();
        AtomicReference<AvatarWebSocketClient> owner = new AtomicReference<>();
        FakeWebSocket socket = new FakeWebSocket();
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                callbacks.add(callback);
                return socket;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override public void onError(String error) { owner.get().enableAutoReconnect(attempt -> 0); }
        }, http);
        owner.set(client);
        try {
            client.connect();
            callbacks.remove().onFailure(socket, new IllegalStateException("transport"), null);
            org.junit.Assert.assertNotNull(callbacks.poll(2, TimeUnit.SECONDS));
            assertEquals(1, client.getReconnectAttempts());
        } finally {
            client.disableAutoReconnect();
            client.disconnect();
        }
    }

    @Test
    public void factoryReturnDoesNotCancelSocketAlreadyClosingGracefully() {
        AtomicReference<AvatarWebSocketClient> owner = new AtomicReference<>();
        AtomicInteger closes = new AtomicInteger();
        AtomicInteger cancels = new AtomicInteger();
        FakeWebSocket socket = new FakeWebSocket() {
            @Override public boolean close(int code, String reason) {
                closes.incrementAndGet();
                return true;
            }
            @Override public void cancel() { cancels.incrementAndGet(); }
        };
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                callback.onOpen(socket, upgradeResponse(socket));
                owner.get().disconnect();
                return socket;
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {}, http);
        owner.set(client);
        client.connect();
        assertEquals(1, closes.get());
        assertEquals(0, cancels.get());
        assertFalse(client.isConnected());
    }

    @Test
    public void peerNormalClosePreventsPublicationAndFailureDoesNotRetry() throws Exception {
        AtomicReference<WebSocketListener> callback = new AtomicReference<>();
        AtomicInteger cleanup = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        FakeWebSocket socket = new FakeWebSocket();
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {
            @Override public void onError(String message) { errors.incrementAndGet(); }
        }, factory(callback, socket), cleanup::incrementAndGet);
        client.enableAutoReconnect(attempt -> { throw new AssertionError("peer ended the session"); });
        try {
            client.connect();
            WebSocketListener peer = callback.get();
            peer.onOpen(socket, upgradeResponse(socket));
            peer.onMessage(socket, "{\"event\":\"session.init\"}");
            peer.onClosing(socket, 1000, "done");
            org.junit.Assert.assertThrows(com.newportai.liveavatar.channel.exception.ConnectionException.class,
                    () -> client.publishSession(() -> true));
            peer.onFailure(socket, new IllegalStateException("close handshake failed"), null);
            peer.onClosed(socket, 1000, "done");
            assertEquals(1, cleanup.get());
            assertEquals(1, errors.get());
            assertEquals(0, client.getReconnectAttempts());
        } finally {
            client.disableAutoReconnect();
            client.disconnect();
        }
    }

    @Test
    public void definitiveClosePreventsPublicationBeforeCleanupFinishes() throws Exception {
        AtomicReference<WebSocketListener> callback = new AtomicReference<>();
        CountDownLatch cleanupEntered = new CountDownLatch(1);
        CountDownLatch finishCleanup = new CountDownLatch(1);
        FakeWebSocket socket = new FakeWebSocket();
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {},
                factory(callback, socket), () -> {
                    cleanupEntered.countDown();
                    awaitTestLatch(finishCleanup);
                });
        java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            client.connect();
            callback.get().onOpen(socket, upgradeResponse(socket));
            java.util.concurrent.Future<?> close = worker.submit(() -> callback.get().onClosed(socket, 1000, "done"));
            awaitTestLatch(cleanupEntered);
            org.junit.Assert.assertThrows(com.newportai.liveavatar.channel.exception.ConnectionException.class,
                    () -> client.publishSession(() -> { throw new AssertionError("published closed session"); }));
            finishCleanup.countDown();
            close.get(2, TimeUnit.SECONDS);
        } finally {
            finishCleanup.countDown();
            worker.shutdownNow();
            client.disconnect();
        }
    }

    @Test
    public void sendAdmittedOnClosedSocketNeverUsesReplacement() throws Exception {
        AtomicReference<WebSocketListener> callback = new AtomicReference<>();
        AtomicReference<WebSocket> selected = new AtomicReference<>();
        AtomicInteger replacementSends = new AtomicInteger();
        FakeWebSocket original = new FakeWebSocket() {
            @Override public boolean send(String text) { return false; }
        };
        FakeWebSocket replacement = new FakeWebSocket() {
            @Override public boolean send(String text) { replacementSends.incrementAndGet(); return true; }
        };
        selected.set(original);
        OkHttpClient http = new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener listener) {
                callback.set(listener);
                return selected.get();
            }
        };
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {}, http);
        CountDownLatch encoding = new CountDownLatch(1);
        CountDownLatch finishEncoding = new CountDownLatch(1);
        Message message = new Message(EventType.SESSION_INIT) {
            @Override public String getEvent() {
                encoding.countDown();
                awaitTestLatch(finishEncoding);
                return super.getEvent();
            }
        };
        java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            client.connect();
            callback.get().onOpen(original, upgradeResponse(original));
            java.util.concurrent.Future<?> send = worker.submit(() -> org.junit.Assert.assertThrows(
                    com.newportai.liveavatar.channel.exception.ConnectionException.class, () -> client.sendMessage(message)));
            awaitTestLatch(encoding);
            callback.get().onClosed(original, 1000, "done");
            selected.set(replacement);
            client.connect();
            callback.get().onOpen(replacement, upgradeResponse(replacement));
            finishEncoding.countDown();
            send.get(2, TimeUnit.SECONDS);
            assertEquals(0, replacementSends.get());
        } finally {
            finishEncoding.countDown();
            worker.shutdownNow();
            client.disconnect();
        }
    }

    @Test
    public void replacementStrategyOwnsPendingDecision() {
        assertReplacementStrategyOwnsPendingDecision(false);
        assertReplacementStrategyOwnsPendingDecision(true);
    }

    private void assertReplacementStrategyOwnsPendingDecision(boolean obsoleteDecision) {
        AtomicReference<WebSocketListener> callback = new AtomicReference<>();
        AtomicInteger newPolicyCalls = new AtomicInteger();
        AtomicInteger cleanup = new AtomicInteger();
        FakeWebSocket socket = new FakeWebSocket();
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {},
                factory(callback, socket), cleanup::incrementAndGet);
        client.enableAutoReconnect(new com.newportai.liveavatar.channel.reconnect.ReconnectStrategy() {
            @Override public boolean shouldContinue(int attempt) {
                client.enableAutoReconnect(retry -> {
                    newPolicyCalls.incrementAndGet();
                    return TimeUnit.DAYS.toMillis(1);
                });
                return obsoleteDecision;
            }
            @Override public long getDelayMillis(int attempt) { throw new AssertionError("obsolete strategy"); }
        });
        try {
            client.connect();
            callback.get().onClosed(socket, 1011, "retry");
            assertEquals(1, newPolicyCalls.get());
            assertEquals(0, cleanup.get());
            assertTrue(client.isAutoReconnectEnabled());
        } finally {
            client.disableAutoReconnect();
            client.disconnect();
        }
        assertEquals(1, cleanup.get());
    }

    @Test
    public void invalidUrlDoesNotReserveAnAttempt() {
        AvatarWebSocketClient client = new AvatarWebSocketClient("invalid", new AgentListener() {});
        org.junit.Assert.assertThrows(IllegalArgumentException.class, client::connect);
        org.junit.Assert.assertThrows(IllegalArgumentException.class, client::connect);
    }

    @Test
    public void nullPolicyIsRejectedBeforeEnablingRetries() {
        AvatarWebSocketClient client = new AvatarWebSocketClient("ws://localhost", new AgentListener() {});
        try {
            org.junit.Assert.assertThrows(NullPointerException.class, () -> client.enableAutoReconnect(null));
            assertFalse(client.isAutoReconnectEnabled());
        } finally {
            client.disableAutoReconnect();
        }
    }

    private static OkHttpClient factory(AtomicReference<WebSocketListener> callback, WebSocket socket) {
        return new OkHttpClient() {
            @Override public WebSocket newWebSocket(Request request, WebSocketListener listener) {
                callback.set(listener);
                return socket;
            }
        };
    }

    private static void awaitTestLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(2, TimeUnit.SECONDS));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private static Response upgradeResponse(WebSocket socket) {
        return new Response.Builder().request(socket.request()).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build();
    }

    private static class FakeWebSocket implements WebSocket {
        @Override
        public Request request() {
            return new Request.Builder().url("ws://localhost").build();
        }

        @Override
        public long queueSize() {
            return 0;
        }

        @Override
        public boolean send(String text) {
            return true;
        }

        @Override
        public boolean send(ByteString bytes) {
            return true;
        }

        @Override
        public boolean close(int code, String reason) {
            return true;
        }

        @Override
        public void cancel() {
        }
    }

    private static void invokeHandleMessage(AvatarWebSocketClient client, Message message)
            throws Exception {
        dispatchParsed(client, message, null, null);
    }

    private static void dispatchParsed(AvatarWebSocketClient client, Message message, WebSocket source,
                                       Object generation) throws Exception {
        Method handleMessage = AvatarWebSocketClient.class.getDeclaredMethod(
                "handleMessage", Message.class, WebSocket.class, Object.class);
        handleMessage.setAccessible(true);
        handleMessage.invoke(client, message, source, generation);
    }
}
