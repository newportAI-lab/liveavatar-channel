package com.newportai.liveavatar.channel.agent;

import com.newportai.liveavatar.channel.client.AvatarWebSocketClient;
import com.newportai.liveavatar.channel.exception.ConnectionException;
import com.newportai.liveavatar.channel.exception.MessageSerializationException;
import com.newportai.liveavatar.channel.model.AudioConfigData;
import com.newportai.liveavatar.channel.model.EventType;
import com.newportai.liveavatar.channel.model.Message;
import com.newportai.liveavatar.channel.model.ResponseStateEvent;
import com.newportai.liveavatar.channel.model.SessionState;
import com.newportai.liveavatar.channel.util.JsonUtil;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.WebSocketListener;
import okhttp3.WebSocket;
import okio.ByteString;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;

public class AvatarAgentResponseTest {

    @Test
    public void promptLifecycleIsRegisteredBeforeStartIsSent() throws Exception {
        AtomicReference<AvatarAgent> owner = new AtomicReference<>();
        AvatarWebSocketClient client = new AvatarWebSocketClient(
                "ws://localhost", new AgentListener() { }) {
            @Override
            public void sendMessage(Message message)
                    throws MessageSerializationException, ConnectionException {
                if (EventType.SYSTEM_PROMPT_START.equals(message.getEvent())) {
                    owner.get().handleResponseState(event(
                            "session", message.getRequestId(), message.getResponseId(), 1,
                            "FINISHED", "COMPLETED"));
                }
            }
        };
        AvatarAgent agent = AvatarAgent.builder()
                .config(AvatarAgentConfig.builder().apiKey("test").avatarId("test").build())
                .listener(new AgentListener() { })
                .build();
        owner.set(agent);
        setStartedState(agent, client);

        PromptStream prompt = agent.beginPrompt("req_1", "prompt_1");

        assertEquals("COMPLETED",
                prompt.getTerminalFuture().get(1, TimeUnit.SECONDS).getReason());
    }

    @Test
    public void lifecycleDeduplicatesBySessionSequenceAndAcceptsGaps() throws Exception {
        AtomicInteger delivered = new AtomicInteger();
        Fixture fixture = new Fixture(new AgentListener() {
            @Override
            public void onResponseState(ResponseStateEvent event) {
                delivered.incrementAndGet();
            }
        });
        ResponseStream response = fixture.agent.beginResponse("req_1");

        fixture.agent.handleResponseState(event("session", "other", "other", 130,
                "ACCEPTED", null));
        fixture.agent.handleResponseState(event("session", "req_1", response.getResponseId(), 130,
                "FINISHED", "FAILED"));
        fixture.agent.handleResponseState(event("session", "req_1", response.getResponseId(), 128,
                "FINISHED", "COMPLETED"));
        fixture.agent.handleResponseState(event("session", "req_1", response.getResponseId(), 135,
                "FINISHED", "FAILED"));

        assertEquals(3, delivered.get());
        assertEquals("FINISHED", response.getLatestState().getState());
        assertEquals("COMPLETED", response.getTerminalFuture().get(1, TimeUnit.SECONDS).getReason());
    }

    @Test
    public void lifecycleFirstTerminalWinsAndDoneOrIdleDoNotCompleteIt() throws Exception {
        Fixture fixture = new Fixture();
        ResponseStream response = fixture.agent.beginResponse("req_1");

        response.done();
        fixture.listener.onSessionState(SessionState.IDLE);
        assertFalse(response.getTerminalFuture().isDone());

        fixture.agent.handleResponseState(event("session", "req_1", response.getResponseId(), 1,
                "FINISHED", "USER_COMMAND_INTERRUPT"));
        fixture.agent.handleResponseState(event("session", "req_1", response.getResponseId(), 2,
                "FINISHED", "COMPLETED"));

        assertEquals("USER_COMMAND_INTERRUPT",
                response.getTerminalFuture().get(1, TimeUnit.SECONDS).getReason());
    }

    @Test
    public void lowerNonterminalIsDeliveredWithoutRewindingSnapshot() throws Exception {
        AtomicInteger delivered = new AtomicInteger();
        Fixture fixture = new Fixture(new AgentListener() {
            @Override
            public void onResponseState(ResponseStateEvent event) {
                delivered.incrementAndGet();
            }
        });
        ResponseStream response = fixture.agent.beginResponse("req_1");
        fixture.agent.handleResponseState(event("session", "req_1", response.getResponseId(), 130,
                "ACCEPTED", null));
        fixture.agent.handleResponseState(event("session", "req_1", response.getResponseId(), 128,
                "ACCEPTED", null));
        assertEquals(2, delivered.get());
        assertEquals(130L, response.getLatestState().getSeq());
        fixture.agent.handleResponseState(event("session", "req_1", response.getResponseId(), 129,
                "FINISHED", "COMPLETED"));
        assertEquals(129L, response.getTerminalFuture().get(1, TimeUnit.SECONDS).getSeq());
    }

    @Test
    public void missingCorrelationIdStillParticipatesInSequenceDeduplication() throws Exception {
        AtomicInteger delivered = new AtomicInteger();
        Fixture fixture = new Fixture(new AgentListener() {
            @Override
            public void onResponseState(ResponseStateEvent event) {
                delivered.incrementAndGet();
            }
        });
        ResponseStream response = fixture.agent.beginResponse("req_1");
        fixture.agent.handleResponseState(event("session", null, response.getResponseId(), 130,
                "FINISHED", "COMPLETED"));
        fixture.agent.handleResponseState(event("session", "req_1", response.getResponseId(), 130,
                "FINISHED", "COMPLETED"));
        assertEquals(1, delivered.get());
        assertFalse(response.getTerminalFuture().isDone());
    }

    @Test
    public void reconnectPreservesExactSequenceHistoryThroughAgentListener() throws Exception {
        java.util.concurrent.LinkedBlockingQueue<WebSocketListener> callbacks =
                new java.util.concurrent.LinkedBlockingQueue<>();
        List<Long> sequences = new ArrayList<>();
        RecordingWebSocket first = new RecordingWebSocket();
        RecordingWebSocket replacement = new RecordingWebSocket();
        AtomicInteger attempts = new AtomicInteger();
        OkHttpClient http = new OkHttpClient(new OkHttpClient.Builder().addInterceptor(chain ->
                new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body(ResponseBody.create(
                                "{\"data\":{\"sessionId\":\"session\",\"agentWsUrl\":\"ws://localhost\"}}",
                                MediaType.get("application/json"))).build())) {
            @Override
            public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                WebSocket socket = attempts.incrementAndGet() == 1 ? first : replacement;
                callback.onOpen(socket, new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(101).message("Switching Protocols").build());
                callback.onMessage(socket, "{\"event\":\"session.init\"}");
                callbacks.add(callback);
                return socket;
            }
        };
        AvatarAgent agent = AvatarAgent.builder().httpClient(http)
                .config(AvatarAgentConfig.builder().apiKey("test").avatarId("test").build())
                .listener(new AgentListener() {
                    @Override public void onResponseState(ResponseStateEvent event) {
                        sequences.add(event.getSeq());
                    }
                }).build();
        String accepted = "{\"event\":\"response.state\",\"sessionId\":\"session\","
                + "\"requestId\":\"req\",\"responseId\":\"res\",\"seq\":130,"
                + "\"data\":{\"state\":\"ACCEPTED\"}}";
        String finished = accepted.replace("130", "128").replace("ACCEPTED", "FINISHED");
        try {
            agent.start();
            WebSocketListener original = callbacks.remove();
            original.onMessage(first, accepted);
            original.onClosed(first, 1011, "retry");
            WebSocketListener reopened = callbacks.poll(5, TimeUnit.SECONDS);
            org.junit.Assert.assertNotNull(reopened);
            reopened.onMessage(replacement, accepted);
            reopened.onMessage(replacement, finished);
            reopened.onMessage(replacement, finished);
            assertEquals(java.util.Arrays.asList(130L, 128L), sequences);
        } finally {
            agent.stop();
        }
    }

    @Test
    public void definitiveCloseBeforeStartPublicationClearsHistoryAndRejectsLateEvents() throws Exception {
        AtomicInteger delivered = new AtomicInteger();
        AtomicInteger attempts = new AtomicInteger();
        RecordingWebSocket socket = new RecordingWebSocket();
        String stateEvent = "{\"event\":\"response.state\",\"sessionId\":\"session\","
                + "\"requestId\":\"req\",\"responseId\":\"res\",\"seq\":130,\"timestamp\":1,"
                + "\"data\":{\"state\":\"ACCEPTED\"}}";
        OkHttpClient http = new OkHttpClient(new OkHttpClient.Builder().addInterceptor(chain ->
                new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body(ResponseBody.create(
                                "{\"data\":{\"sessionId\":\"session\",\"agentWsUrl\":\"ws://localhost\"}}",
                                MediaType.get("application/json"))).build())) {
            @Override
            public WebSocket newWebSocket(Request request, WebSocketListener callback) {
                callback.onMessage(socket, "{\"event\":\"session.init\"}");
                callback.onMessage(socket, stateEvent);
                if (attempts.incrementAndGet() == 1) {
                    callback.onClosed(socket, 1000, "closed during start");
                    callback.onMessage(socket, stateEvent.replace("130", "131"));
                }
                return socket;
            }
        };
        AvatarAgent agent = AvatarAgent.builder().httpClient(http)
                .config(AvatarAgentConfig.builder().apiKey("test").avatarId("test").build())
                .listener(new AgentListener() {
                    @Override
                    public void onResponseState(ResponseStateEvent event) {
                        delivered.incrementAndGet();
                    }
                }).build();
        try {
            assertThrows(com.newportai.liveavatar.channel.exception.AvatarChannelException.class, agent::start);
            assertEquals(1, delivered.get());
            agent.start();
            assertEquals(2, delivered.get());
        } finally {
            agent.stop();
        }
    }

    @Test
    public void consecutiveSequencesMergeAndLateGapsRemainDeliverable() {
        java.util.NavigableMap<Long, Long> ranges = new java.util.TreeMap<>();
        for (long seq = 100; seq < 1100; seq++) {
            org.junit.Assert.assertTrue(AvatarAgent.recordSequence(ranges, seq));
        }
        org.junit.Assert.assertTrue(AvatarAgent.recordSequence(ranges, 98));
        org.junit.Assert.assertTrue(AvatarAgent.recordSequence(ranges, 99));
        assertFalse(AvatarAgent.recordSequence(ranges, 100));
        assertEquals(java.util.Collections.singletonMap(98L, 1099L), ranges);
    }

    @Test
    public void unknownAndIdentityMismatchedLifecycleEventsStillReachListener() throws Exception {
        AtomicInteger delivered = new AtomicInteger();
        Fixture fixture = new Fixture(new AgentListener() {
            @Override
            public void onResponseState(ResponseStateEvent event) {
                delivered.incrementAndGet();
            }
        });
        ResponseStream response = fixture.agent.beginResponse("req_1");

        fixture.agent.handleResponseState(event("session", "wrong", response.getResponseId(), 1,
                "FINISHED", "FAILED"));
        fixture.agent.handleResponseState(event("session", "external", "external-response", 2,
                "FINISHED", "COMPLETED"));

        assertEquals(2, delivered.get());
        assertFalse(response.getTerminalFuture().isDone());
    }

    @Test
    public void beginResponseKeepsOneIdentityUntilDone() throws Exception {
        Fixture fixture = new Fixture();

        ResponseStream response = fixture.agent.beginResponse("req_1");
        response.sendChunk("one");
        response.sendChunk("two");
        response.done();

        List<Message> messages = fixture.messages();
        assertEquals(3, messages.size());
        String responseId = messages.get(0).getResponseId();
        for (Message message : messages) {
            assertEquals("req_1", message.getRequestId());
            assertEquals(responseId, message.getResponseId());
        }
    }

    @Test
    public void beginResponseRejectsOverlapButAllowsLaterResponse() throws Exception {
        Fixture fixture = new Fixture();

        ResponseStream first = fixture.agent.beginResponse("req_1");
        assertThrows(IllegalStateException.class,
                () -> fixture.agent.beginResponse("req_1"));
        first.done();

        ResponseStream second = fixture.agent.beginResponse("req_1");

        assertNotEquals(first.getResponseId(), second.getResponseId());
    }

    @Test
    public void legacyChunksAndDoneReuseOneResponseId() throws Exception {
        Fixture fixture = new Fixture();

        fixture.agent.sendResponseChunk("req_legacy", "one", 0);
        Thread.sleep(2);
        fixture.agent.sendResponseChunk("req_legacy", "two", 1);
        Thread.sleep(2);
        fixture.agent.sendResponseDone("req_legacy");

        List<Message> messages = fixture.messages();
        assertEquals(3, messages.size());
        String responseId = messages.get(0).getResponseId();
        assertEquals(responseId, messages.get(1).getResponseId());
        assertEquals(responseId, messages.get(2).getResponseId());
    }

    @Test
    public void legacyStartRejectsOverlapAndDoneRequiresActiveResponse() throws Exception {
        Fixture fixture = new Fixture();

        assertThrows(IllegalStateException.class,
                () -> fixture.agent.sendResponseDone("missing"));

        fixture.agent.sendResponseStart("req_legacy", new AudioConfigData());
        assertThrows(IllegalStateException.class,
                () -> fixture.agent.sendResponseStart("req_legacy", new AudioConfigData()));
    }

    @Test
    public void legacyCompletedResponseIsReplacedWithNewIdentity() throws Exception {
        Fixture fixture = new Fixture();

        fixture.agent.sendResponseChunk("req_legacy", "first", 0);
        fixture.agent.sendResponseDone("req_legacy");
        String firstId = fixture.messages().get(0).getResponseId();

        fixture.agent.sendResponseChunk("req_legacy", "second", 0);
        fixture.agent.sendResponseDone("req_legacy");
        String secondId = fixture.messages().get(2).getResponseId();

        assertNotEquals(firstId, secondId);
    }

    @Test
    public void differentRequestsHaveDifferentActiveResponseIds() throws Exception {
        Fixture fixture = new Fixture();

        ResponseStream first = fixture.agent.beginResponse("req_1");
        ResponseStream second = fixture.agent.beginResponse("req_2");

        assertNotEquals(first.getResponseId(), second.getResponseId());
    }

    @Test
    public void concurrentLegacyChunksForOneRequestShareOneResponseId() throws Exception {
        Fixture fixture = new Fixture();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> first = executor.submit(() -> {
                start.await();
                fixture.agent.sendResponseChunk("req_shared", "one", 0);
                return null;
            });
            Future<?> second = executor.submit(() -> {
                start.await();
                fixture.agent.sendResponseChunk("req_shared", "two", 1);
                return null;
            });

            start.countDown();
            first.get();
            second.get();
            fixture.agent.sendResponseDone("req_shared");
        } finally {
            executor.shutdownNow();
        }

        List<Message> messages = fixture.messages();
        assertEquals(3, messages.size());
        String responseId = messages.get(0).getResponseId();
        assertEquals(responseId, messages.get(1).getResponseId());
        assertEquals(responseId, messages.get(2).getResponseId());
    }

    @Test
    public void legacyCancelClosesMatchingActiveResponse() throws Exception {
        Fixture fixture = new Fixture();
        ResponseStream first = fixture.agent.beginResponse("req_1");

        fixture.agent.sendResponseCancel(first.getResponseId());
        ResponseStream second = fixture.agent.beginResponse("req_1");

        assertNotEquals(first.getResponseId(), second.getResponseId());
    }

    private static final class Fixture {
        private final RecordingWebSocket webSocket = new RecordingWebSocket();
        private final AvatarAgent agent;
        private final AgentListener listener;

        private Fixture() throws Exception {
            this(new AgentListener() { });
        }

        private Fixture(AgentListener listener) throws Exception {
            this.listener = listener;
            AvatarWebSocketClient client = new AvatarWebSocketClient(
                    "ws://localhost", listener);
            setField(client, "connected", true);
            setField(client, "webSocket", webSocket);

            agent = AvatarAgent.builder()
                    .config(AvatarAgentConfig.builder()
                            .apiKey("test")
                            .avatarId("test")
                            .build())
                    .listener(listener)
                    .build();
            setStartedState(agent, client);
        }

        private List<Message> messages() throws Exception {
            List<Message> messages = new ArrayList<>();
            for (String json : webSocket.messages()) {
                messages.add(JsonUtil.fromJson(json));
            }
            return messages;
        }
    }

    private static ResponseStateEvent event(String sessionId, String requestId, String responseId,
                                            long seq, String state, String reason) {
        return new ResponseStateEvent(sessionId, requestId, responseId, seq, 1788960000000L,
                state, reason);
    }

    private static void setStartedState(AvatarAgent agent, AvatarWebSocketClient client)
            throws Exception {
        Class<?> stateClass = Class.forName(AvatarAgent.class.getName() + "$State");
        Constructor<?> constructor = stateClass.getDeclaredConstructor(
                SessionInfo.class, AvatarWebSocketClient.class);
        constructor.setAccessible(true);
        Object started = constructor.newInstance(
                new SessionInfo("session", "", "", "ws://localhost", ""), client);

        Field stateField = AvatarAgent.class.getDeclaredField("state");
        stateField.setAccessible(true);
        @SuppressWarnings("unchecked")
        AtomicReference<Object> state = (AtomicReference<Object>) stateField.get(agent);
        state.set(started);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class RecordingWebSocket implements WebSocket {
        private final List<String> textMessages = new ArrayList<>();

        @Override
        public Request request() {
            return new Request.Builder().url("ws://localhost").build();
        }

        @Override
        public long queueSize() {
            return 0;
        }

        @Override
        public synchronized boolean send(String text) {
            textMessages.add(text);
            return true;
        }

        private synchronized List<String> messages() {
            return new ArrayList<>(textMessages);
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
}
