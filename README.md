# Live Avatar Channel SDK

**English** | [中文](./README.zh.md)

Java SDK for the Live Avatar WebSocket Agent protocol.

## Quick Start

```java
AvatarAgent agent = AvatarAgent.builder()
    .config(AvatarAgentConfig.builder()
        .apiKey("lk_live_...")
        .avatarId("avatar_...")
        .build())
    .listener(new AgentListener() {
        // Voice input (default: Developer ASR) — receive raw audio, run ASR+LLM locally
        public void onAudioFrame(AudioFrame frame) {
            String text = yourAsr.recognize(frame);
            if (text != null) {
                String requestId = "req_" + UUID.randomUUID();
                ResponseStream response = agent.beginResponse(requestId);
                response.sendChunk(yourLLM.chat(text));
                response.done();
            }
        }

        // Text input (Platform ASR mode) — user typed or platform transcribed
        public void onTextInput(String text, String requestId) {
            ResponseStream response = agent.beginResponse(requestId);
            response.sendChunk(yourLLM.chat(text));
            response.done();
        }

        public void onResponseState(ResponseStateEvent event) {
            if ("FINISHED".equals(event.getState())
                    && "COMPLETED".equals(event.getReason())) {
                onPlaybackCompleted(event.getRequestId(), event.getResponseId());
            }
        }
    })
    .build();

SessionInfo info = agent.start();
// → info.getUserToken() + info.getSfuUrl() to your frontend
```

`agent.start()` does the REST call, WebSocket connection, and protocol handshake in one call.

## Features

- **One-call start** — REST + WS + handshake in `agent.start()`
- **Response lifecycle** — correlate playback completion with `requestId` and `responseId`
- **Streaming prompts** — stable identity and thread-safe chunk sequencing
- **Simple listener** — callbacks are default no-op — override only what you need
- **Developer ASR + Platform TTS** by default — receive raw audio, run ASR+LLM locally, send text back
- **Developer ASR / TTS** available — full send API for all 4 mode combos
- **Auto-reconnect** — exponential backoff, enabled by default
- **Native ping/pong** — RFC 6455, handled by OkHttp

## Maven

```xml
<dependency>
    <groupId>io.github.newportai-lab</groupId>
    <artifactId>liveavatar-channel-sdk</artifactId>
    <version>1.3.9</version>
</dependency>
```

## Architecture

```
AgentListener (your AI — onTextInput)
    ↓
AvatarAgent (lifecycle + 17 send methods)
    ↓
AvatarWebSocketClient (OkHttp3 transport, auto-handshake)
```

## Core API

### AvatarAgent

| Method | Description |
|--------|-------------|
| `start()` | Provisions session, connects WS, waits for handshake → `SessionInfo` |
| `stop()` | Sends `session.close` (with reason), disconnects (idempotent) |
| `beginResponse(reqId)` | Begin a `ResponseStream` with one stable response ID (recommended) |
| `ResponseStream.start(audioConfig)` | Configure platform TTS before the first chunk |
| `ResponseStream.sendChunk(text)` / `done()` / `cancel()` | Stream and terminate one response safely |
| `sendResponseStart`, `sendResponseChunk`, `sendResponseDone` | Deprecated compatibility API |
| `sendResponseCancel(responseId)` | Cancel a response stream |
| `sendResponseAudioStart(reqId, resId)` | Begin audio response (Developer TTS) |
| `sendAudioFrame(frame)` | Send an audio frame |
| `sendResponseAudioFinish(reqId, resId)` | End audio response |
| `sendVoiceStart(reqId)` | Notify platform of speech start (Developer ASR) |
| `sendVoiceFinish(reqId)` | Notify platform user stopped speaking (Developer ASR) |
| `sendAsrPartial(reqId, seq, text)` | Stream partial ASR result |
| `sendAsrFinal(reqId, text)` | Send final ASR result |
| `sendInterrupt()` | Stop voice playback. See External audio below |
| `sendInterrupt(InterruptScope)` | Stop voice, clear external audio, or both |
| `sendExternalAudio(pcm)` | Send accompaniment PCM. It does not drive lip sync |
| `sendExternalPlayback(reqId, resId, frames)` | Play developer PCM as the voice turn during platform TTS. Sends `purpose=external` |
| `sendPrompt(text)` | Send idle-wake prompt text |
| `beginPrompt(reqId[, responseId])` | Begin a lifecycle-aware `PromptStream` |
| `PromptStream.sendChunk(text)` / `done()` | Stream prompt text; `done()` ends input only |
| `sendPromptAudioStart()` / `sendPromptAudioFinish()` | Idle-wake audio (Developer TTS) |
| `sendCustomEvent(reqId, event, data)` | Send an application-specific event, including `scene.switchVideo`. See [Switch video](#switch-video) |
| `isConnected()` / `getSessionInfo()` | State queries |

### HiThink emotion SSML

**Plain text.** For speech without an explicit emotion, call `agent.sendPrompt(text)`. In a prompt or response stream, pass the plain text to `prompt.sendChunk(text)` or `response.sendChunk(text)`. Skip SSML generation and the `label` parameter.

**Emotion SSML.** Use this only for avatars configured with platform HiThink TTS. Use the HiThink voice ID from the avatar configuration. Import `com.newportai.liveavatar.channel.util.HithinkSsml`. Pass unescaped plain text to `HithinkSsml.emotionSegments(text, voiceId, label)`. The same label applies to every fragment. Send each fragment separately, in list order, within the same prompt or response stream. If the complete SSML fits within one fragment, the list contains one item.

**Emotion labels.** HiThink documents `natural`, `non`, `neutral`, `happy`, `sad`, `angry`, `fearful`, `disgust`, `surprised`. The effect depends on the voice. The SDK includes unrecognized labels in the SSML. HiThink treats an unrecognized label as speech without an explicit emotion. A blank label or a label containing invalid XML characters raises `IllegalArgumentException` during generation.

**Fragment limit.** The default is 3,000 Unicode code points per fragment, including tags and XML escapes. Set a custom limit with `HithinkSsml.emotionSegments(text, voiceId, label, 4000)`. Prefer 4,000 or fewer for playback. The valid range is 1 to 10,000, and the limit must leave room for the markup and escaped text.

### Session lip-sync model

To select a rendering model for the session, pass a model name to `AvatarAgentConfig.Builder.rendererProfileName(String)`.

| Value | Rendering model |
| --- | --- |
| `normal` | Standard human model; disables automatic 4K selection. |
| `pet` | Animal model. |
| `4k` | 4K model. |
| `cartoon` | Cartoon model. |

If no model is specified, the platform follows the avatar's default model selection rules.

```java
AvatarAgentConfig config = AvatarAgentConfig.builder()
    .apiKey(apiKey).avatarId(avatarId)
    .rendererProfileName("cartoon").build();
```

The selected model applies to this session.

### External audio

External audio is mixed for playback and does not drive lip sync. Do not send it through `response.audio.*` or `sendAudioFrame`.

`AvatarAgentConfig` adds the optional parameter `externalAudioConfig`.

| Field | Values |
|---|---|
| `sampleRate` | `0` or omitted follows the session voice format. Otherwise 16000, 24000, 44100, or 48000 |
| `channels` | `0` or omitted follows the session voice format. Otherwise 1 or 2 |

The SDK rejects any other value. On session start this parameter is sent as `externalAudioConfig`.

`sendExternalAudio(byte[] pcm, long timestampUs)` is a new method. `pcm` is 16-bit little-endian PCM. `timestampUs` of `0` lets the platform choose the presentation time. This audio does not drive lip sync. Do not send it with `response.audio.*` or `sendAudioFrame`.

The sample rate and channel count must match `externalAudioConfig` when that parameter is set. When it is not set, they must match the TTS audio format used for this session.

One binary frame, including its header, must not exceed 65536 bytes. A larger frame closes the WebSocket. Send each later packet before the audio already queued has finished playing. For example, do not wait a full 200 ms before sending the next 200 ms packet. Make the first packet longer than the later packets, while still staying under the 65536-byte limit, so playback has audio waiting when it starts.

`sendInterrupt` adds the parameter `InterruptScope scope`.

| Value | Effect |
|---|---|
| `null` or `VOICE_ONLY` | Stop voice playback. External audio continues |
| `BGM_ONLY` | Clear queued external audio. Voice playback continues |
| `VOICE_AND_ACCOMPANIMENT` | Stop voice playback and clear queued external audio |

`sendInterrupt()` with no argument uses `VOICE_ONLY`. The value is sent as `data.interruptScope` on the event `control.interrupt`. Audio that belongs to the base video is not cleared. External audio sent after the interrupt still plays.

### AgentListener

Override `onError(String code, String message, String requestId)` to receive structured platform feedback. The default delegates once to `onError(String message)` for existing listeners; overriding the structured callback replaces that delegation. Missing `code` and `requestId` remain null.

`SWITCH_VIDEO_PARTIAL_SUCCESS` means some targets were accepted; `SWITCH_VIDEO_RESULT_UNKNOWN` means acceptance is unknown. Branch on `code`, use `requestId` to correlate the original request, never parse `message`, and do not retry the entire request automatically. Acceptance does not confirm a playback transition; observe `onResourceTransition` for actual resource changes.

The REST switch response uses `code=0` for all accepted, `41005` for partial acceptance, and existing failure codes; `41004` may also mean an unknown result.

| Callback | When |
|----------|------|
| `onTextInput(text, requestId)` | User sent text or platform ASR result |
| `onSessionInit()` | Handshake complete |
| `onSceneReady()` | Frontend joined, scene rendered — conversation can begin |
| `onSessionState(state)` | Avatar state changed |
| `onResponseState(event)` | Response accepted, rejected, or finished |
| `onResourceTransition(data)` | Renderer is about to switch video resources |
| `onIdleTrigger(reason, idleMs)` | User inactive — optionally reply with `sendPrompt()` |
| `onSessionClosing(reason)` | Platform about to close session |
| `onAudioFrame(frame)` | Raw audio (Developer ASR mode only) |
| `onError(code, message, requestId)` | Structured platform feedback with request correlation; delegates to the legacy callback by default |
| `onError(message)` | Legacy platform feedback or protocol/transport error |
| `onClosed(code, reason)` | Connection closed |

Override only what you need. Callbacks have default no-op bodies except the structured `onError`, which delegates to the legacy callback.

### Response completion

Use `ResponseStream.getTerminalFuture()`, `PromptStream.getTerminalFuture()`,
or `onResponseState` to observe the first platform terminal event. Advance
business workflows only when the event belongs to the response being awaited
and has `state=FINISHED` with `reason=COMPLETED`.

`ResponseStream.done()`, `PromptStream.done()`, `response.audio.finish`, and
`session.state=IDLE` do not mean avatar playback has completed. An interrupted
response finishes with an interrupt reason and must not be mistaken for a
successful completion. The legacy `sendPrompt(text)` API remains available and
keeps its original one-shot wire format.

#### Video Resource Transition Callback

`scene.resourceTransition` is delivered only to the agent WebSocket when the
renderer is about to switch video resources. This covers natural completion, HARD
interruption, the actual GRACEFUL switch, and same-resource loops; first playback
does not add an event. This is a one-way notification.

```java
@Override
public void onResourceTransition(ResourceTransitionData data) {
    log.info("Avatar video switched: {} -> {}, nextDurationMs={}",
            data.getPreviousResourceId(), data.getNextResourceId(),
            data.getNextDurationMs() == null ? "unknown" : data.getNextDurationMs());
}
```

Field meanings:

| Field | Required | Meaning |
|---|---|---|
| `previousResourceId` | Yes | Stable business ID of the video resource being switched away from. It is not a URL, file path, or display name. |
| `nextResourceId` | Yes | Stable business ID of the video resource the renderer is about to switch to. It is not a URL, file path, or display name. |
| `nextDurationMs` | No | Positive signed 64-bit integer milliseconds (`1`–`9223372036854775807`) for the next complete resource's total duration, not remaining playback time. Read with `getNextDurationMs()` (`Long`); unknown is `null`. |
| `message` | No | Human-readable context from the platform. Treat it as optional diagnostic text and do not branch business logic on it. |

Unknown duration is omitted from the wire payload. Missing, `null`, or invalid duration values (non-positive integers, values above `Long.MAX_VALUE`, strings, booleans, decimals, objects, or arrays) are read as `null`; the event is still delivered when both resource IDs are valid. `setNextDurationMs(Long)` accepts a positive duration in milliseconds; `null` or a non-positive value sets it to unknown.

`sessionId`, `requestId`, and `timestamp` are message envelope fields, not
fields inside `ResourceTransitionData`. Both resource IDs must be non-blank;
otherwise the SDK drops the event without invoking `onResourceTransition`.

### AvatarAgentConfig

```java
AvatarAgentConfig.builder()
    .apiKey("lk_live_...")          // required
    .avatarId("avatar_...")         // required
    .baseUrl("https://facemarket.ai")  // default
    .sandbox(false)                 // true = X-Env-Sandbox header
    .developerAsr(true)             // true = Developer ASR / Omni (default)
    .developerTts(false)            // true = Developer TTS
    .reconnectEnabled(true)
    .voiceId("voice_...")           // optional voice override
    .voiceConfig(...)               // optional TTS runtime config (speed, volume, pitch, ...)
    .rtcProvider("livekit")         // optional RTC provider
    .userId("user_...")             // optional
    .build();
```

### SessionInfo

| Getter | Description |
|--------|-------------|
| `getSessionId()` | Platform session identifier |
| `getUserToken()` | Frontend RTC join token |
| `getSfuUrl()` | LiveKit SFU endpoint for frontend |
| `getJoinUrl()` | Frontend join URL returned by platform |

## Mode Combinations

| Config | Receive via AgentListener | Send via AvatarAgent |
|--------|--------------------------|---------------------|
| **Developer ASR + Platform TTS** (default) | `onAudioFrame` | `sendVoiceStart`, `sendVoiceFinish`, `sendAsrPartial`, `sendAsrFinal` → `sendResponseChunk`, `sendResponseDone` |
| Platform ASR + Developer TTS | `onTextInput` | `sendResponseAudioStart`, `sendAudioFrame`, `sendResponseAudioFinish` |
| Platform ASR + Platform TTS | `onTextInput` | `sendResponseChunk`, `sendResponseDone` |
| Developer ASR + Developer TTS | `onAudioFrame` | ASR events → `sendResponseAudioStart`, `sendAudioFrame`, `sendResponseAudioFinish` |

## Server Example

Reference Spring Boot app in [`liveavatar-channel-server-example/`](./liveavatar-channel-server-example/).

```bash
cd liveavatar-channel-server-example
mvn spring-boot:run
```

### REST API

```bash
# Start a session
curl -X POST http://localhost:8080/api/session/start \
  -H "Content-Type: application/json" \
  -d '{"avatarId": "avatar_xxx", "rtcProvider": "livekit"}'
# → {"sessionId":"...", "userToken":"...", "sfuUrl":"...", "agentWsUrl":"...", "joinUrl":"..."}

# Stop a session
curl -X POST http://localhost:8080/api/session/stop \
  -H "Content-Type: application/json" \
  -d '{"sessionId": "sess_xxx"}'
```

### Configuration (`application.yml`)

| Key | Default | Description |
|-----|---------|-------------|
| `avatar.api.key` | (example) | API Key from console |
| `avatar.id` | (example) | Default avatar ID |
| `avatar.api.base-url` | `https://facemarket.ai` | Platform dispatcher URL |
| `avatar.sandbox.enabled` | `false` | Route to sandbox (30 free min/month) |
| `avatar.asr.developer-enabled` | `true` | `false` = Platform ASR, `true` = Developer ASR (default) |
| `avatar.tts.developer-enabled` | `false` | `true` = Developer TTS |

### Customize

Edit `DemoAgentService.onTextInput()` — replace the echo AI with your own:

```java
@Override
public void onTextInput(String text, String requestId) {
    ResponseStream response = agent.beginResponse(requestId);
    response.sendChunk(yourLLM.chat(text));
    response.done();
}
```

## Build

```bash
mvn clean install -DskipTests -Dgpg.skip=true
```

## Switch video

There is no `switchVideo()` method. After `start()` and preferably after `onSceneReady()`, send `scene.switchVideo` with `sendCustomEvent`. At least one of `onceVideos`, `loopVideos`, `videoChoreographyGroups` must be non-empty. The call returns after the event is written; watch `onResourceTransition` for the actual cut. Switching video does not make the avatar speak.

```java
Map<String, Object> data = new HashMap<String, Object>();
data.put("onceVideos", Arrays.asList("fist_bump")); // resourceId or alias
data.put("loopVideos", Arrays.asList("01KTJNMD7NZJF4KMGCCFSTJN4X"));
data.put("mode", "HARD"); // HARD immediate, GRACEFUL wait (default)
agent.sendCustomEvent(null, "scene.switchVideo", data);
```

| Field | Meaning |
|---|---|
| `onceVideos` | Play each item once, then enter loop content |
| `loopVideos` | Loop after `onceVideos`. Ignored when `videoChoreographyGroups` is non-empty |
| `videoChoreographyGroups` | Groups of clips; each round picks one item at random from each group |
| `mode` | `GRACEFUL` (soft cut, default), `HARD` (hard cut). Unknown values become `GRACEFUL`  |

Each item may be a resource ID or a base-video alias (3–32 chars, starts with a letter, lowercase letters/digits/underscore, not ending with `_`). The SDK sends the string as-is. The platform replaces a matching alias with its resource ID. Field names must be camelCase. Alias support needs SDK 1.3.1 or later.

The example in `DemoAgentService` keeps this call commented and does not run it by default.

## Protocol

See [PROTOCOL.md](https://newportai-lab.github.io/liveavatar-integration-guide/PROTOCOL.html) for the full WebSocket protocol definition.

## Changelog

[CHANGELOG.md](./CHANGELOG.md)

## License

[LICENSE](./LICENSE)
