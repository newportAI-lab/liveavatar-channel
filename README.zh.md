# Live Avatar Channel SDK

[English](./README.md) | **中文**

Live Avatar WebSocket Agent 协议 Java SDK。

## 快速开始

```java
AvatarAgent agent = AvatarAgent.builder()
    .config(AvatarAgentConfig.builder()
        .apiKey("lk_live_...")
        .avatarId("avatar_...")
        .build())
    .listener(new AgentListener() {
        // 语音输入（默认：开发者 ASR）— 接收原始音频，本地跑 ASR+LLM
        public void onAudioFrame(AudioFrame frame) {
            String text = yourAsr.recognize(frame);
            if (text != null) {
                String requestId = "req_" + UUID.randomUUID();
                ResponseStream response = agent.beginResponse(requestId);
                response.sendChunk(yourLLM.chat(text));
                response.done();
            }
        }

        // 文本输入（平台 ASR 模式）— 用户打字或平台转写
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
// → info.getUserToken() + info.getSfuUrl() 给前端
```

`agent.start()` 一次调用完成 REST 请求、WebSocket 连接和协议握手。

## 特性

- **一行启动** — REST + WS + 握手全在 `agent.start()`
- **Response 生命周期** — 使用 `requestId` 和 `responseId` 精确关联播报完成
- **流式 Prompt** — 固定 response identity，线程安全地生成 chunk 序号
- **简洁回调** — 回调全部默认空实现 — 按需覆盖
- **默认开发者 ASR + 平台 TTS** — 接收原始音频，本地跑 ASR+LLM，回传文本
- **支持开发者自提供 ASR / TTS** — 覆盖全部 4 种模式组合
- **自动重连** — 指数退避策略，默认开启
- **原生心跳** — RFC 6455 ping/pong，OkHttp 自动处理

## Maven

```xml
<dependency>
    <groupId>io.github.newportai-lab</groupId>
    <artifactId>liveavatar-channel-sdk</artifactId>
    <version>1.3.9</version>
</dependency>
```

## 架构

```
AgentListener（你的 AI 逻辑 — onTextInput）
    ↓
AvatarAgent（生命周期 + 17 个发送方法）
    ↓
AvatarWebSocketClient（OkHttp3 传输层，自动握手）
```

## 核心 API

### AvatarAgent

| 方法 | 说明 |
|------|------|
| `start()` | 创建会话、连接 WS、等待握手 → `SessionInfo` |
| `stop()` | 发送 `session.close`（带 reason），断开连接（可重复调用） |
| `beginResponse(reqId)` | 创建持有固定 responseId 的 `ResponseStream`（推荐） |
| `ResponseStream.start(audioConfig)` | 在首个 chunk 前配置平台 TTS |
| `ResponseStream.sendChunk(text)` / `done()` / `cancel()` | 安全地流式发送并结束一个回复 |
| `sendResponseStart`、`sendResponseChunk`、`sendResponseDone` | 已弃用的兼容 API |
| `sendResponseCancel(responseId)` | 取消一个回复流 |
| `sendResponseAudioStart(reqId, resId)` | 开始音频回复（开发者 TTS） |
| `sendAudioFrame(frame)` | 发送音频帧 |
| `sendResponseAudioFinish(reqId, resId)` | 音频回复结束 |
| `sendVoiceStart(reqId)` | 通知平台用户开始说话（开发者 ASR） |
| `sendVoiceFinish(reqId)` | 通知平台用户停止说话（开发者 ASR） |
| `sendAsrPartial(reqId, seq, text)` | 流式 ASR 中间结果 |
| `sendAsrFinal(reqId, text)` | ASR 最终结果 |
| `sendInterrupt()` | 停止语音播放。范围见下方「外部音频」 |
| `sendInterrupt(InterruptScope)` | 停止语音、清除外部音频，或两者都做 |
| `sendExternalAudio(pcm)` | 发送伴奏 PCM。不驱动口型 |
| `sendExternalPlayback(reqId, resId, frames)` | 平台 TTS 会话中把开发者 PCM 当人声轮播放。事件带 `purpose=external` |
| `sendPrompt(text)` | 发送冷场唤醒文本 |
| `beginPrompt(reqId[, responseId])` | 创建可观察生命周期的 `PromptStream` |
| `PromptStream.sendChunk(text)` / `done()` | 流式发送 prompt；`done()` 仅结束文本输入 |
| `sendPromptAudioStart()` / `sendPromptAudioFinish()` | 冷场唤醒音频（开发者 TTS） |
| `sendCustomEvent(reqId, event, data)` | 发送自定义事件，包括 `scene.switchVideo`。见 [切视频](#切视频) |
| `isConnected()` / `getSessionInfo()` | 状态查询 |

### HiThink 情感 SSML

**普通文本。** 无需指定情感时，直接调用 `agent.sendPrompt(text)`。在提示流或回复流中，直接调用 `prompt.sendChunk(text)` 或 `response.sendChunk(text)`。无需构造 SSML 或传 `label`。

**情感 SSML。** 仅用于配置了平台 HiThink TTS 的数字人，音色 ID 取自该数字人的 HiThink 配置。导入 `com.newportai.liveavatar.channel.util.HithinkSsml`。将未转义的普通文本传给 `HithinkSsml.emotionSegments(text, voiceId, label)`，同一个 `label` 应用于每个片段。按列表顺序将每个片段单独发到同一条提示流或回复流。完整 SSML 能放进一片时，返回一个片段。

**情感标签。** HiThink 文档列出 `natural`、`non`、`neutral`、`happy`、`sad`、`angry`、`fearful`、`disgust`、`surprised`，实际效果取决于音色。拼错或未识别的标签仍会写入 SSML，HiThink 按未指定情感处理。空标签或含非法 XML 字符的标签会在生成时抛出 `IllegalArgumentException`。

**片段长度。** 默认每片最多 3,000 个 Unicode 码点，包含标签和 XML 转义。可用 `HithinkSsml.emotionSegments(text, voiceId, label, 4000)` 自定义。播放建议不超过 4,000，参数允许 1 至 10,000，且必须能容纳标签和转义后的正文。

### 开播嘴唇驱动模型

通过 `AvatarAgentConfig.Builder.rendererProfileName(String)` 为本次会话指定渲染模型。

| 参数值 | 渲染模型 |
| --- | --- |
| `normal` | 普通人物模型，不会自动选择 4K。 |
| `pet` | 动物模型。 |
| `4k` | 4K 模型。 |
| `cartoon` | 卡通模型。 |

未指定模型时，平台按 Avatar 的默认规则选模。

```java
AvatarAgentConfig config = AvatarAgentConfig.builder()
    .apiKey(apiKey).avatarId(avatarId)
    .rendererProfileName("cartoon").build();
```

所选模型用于本次会话。

### 外部音频

外部音频只参与播放，不驱动口型。不要通过 `response.audio.*` 或 `sendAudioFrame` 发送。

`AvatarAgentConfig` 新增可选参数 `externalAudioConfig`。

| 字段 | 取值 |
|---|---|
| `sampleRate` | `0` 或不填表示跟随本次语音格式。其他值只能是 16000、24000、44100 或 48000 |
| `channels` | `0` 或不填表示跟随本次语音格式。其他值为 1 或 2 |

SDK 拒绝其余取值。开播时这个参数以 `externalAudioConfig` 发送。

`sendExternalAudio(byte[] pcm, long timestampUs)` 是新增方法。`pcm` 为 16 位小端 PCM。`timestampUs` 为 `0` 时由平台填写呈现时间。这段音频不驱动口型。不要用 `response.audio.*` 或 `sendAudioFrame` 发送。

采样率和声道必须与 `externalAudioConfig` 一致。未设置该参数时，必须与本次会话的 TTS 音频格式一致。

单个二进制帧含协议头后不得超过 65536 字节，超过后 WebSocket 会被关闭。后续每个包都要在已发送音频播放完之前送到。例如一包含 200 毫秒音频时，不要等满 200 毫秒再发下一包。第一包可以比后面的包更长，用来先准备一段可播放的音频，但仍然不能超过 65536 字节。

`sendInterrupt` 新增参数 `InterruptScope scope`。

| 取值 | 效果 |
|---|---|
| `null` 或 `VOICE_ONLY` | 只停止语音播放。外部音频继续播放 |
| `BGM_ONLY` | 只清除尚未播放的外部音频。语音继续播放 |
| `VOICE_AND_ACCOMPANIMENT` | 停止语音播放，并清除尚未播放的外部音频 |

不带参数的 `sendInterrupt()` 等同于 `VOICE_ONLY`。该参数的值写入事件 `control.interrupt` 的 `data.interruptScope`。底板视频中的音频不会被清除。打断之后新发送的外部音频仍会播放。

### AgentListener

覆盖 `onError(String code, String message, String requestId)` 接收结构化平台反馈。默认只调用一次原 `onError(String message)`，兼容既有监听器；覆盖结构化回调后由该回调处理，不再默认委托。缺失的 `code` 和 `requestId` 保留 null。

`SWITCH_VIDEO_PARTIAL_SUCCESS` 表示部分目标已受理，`SWITCH_VIDEO_RESULT_UNKNOWN` 表示受理结果未知。按 `code` 判断，通过 `requestId` 关联原请求，不解析 message，不自动整单重试。受理不代表已发生播放切换；通过 `onResourceTransition` 观察实际资源切换。

REST 切视频响应的 `code=0` 表示全部受理，`41005` 表示部分受理，其余沿用既有失败码；`41004` 也可能表示结果未知。

| 回调 | 触发时机 |
|------|---------|
| `onTextInput(text, requestId)` | 用户输入文本或平台 ASR 结果 |
| `onSessionInit()` | 握手完成 |
| `onSceneReady()` | 前端入会、场景渲染完成 — 可以开始对话 |
| `onSessionState(state)` | 数字人状态变更 |
| `onResponseState(event)` | response 被接纳、拒绝或完成 |
| `onResourceTransition(data)` | renderer 即将切换视频资源 |
| `onIdleTrigger(reason, idleMs)` | 用户闲置 — 可选回复 `sendPrompt()` |
| `onSessionClosing(reason)` | 平台即将关闭会话 |
| `onAudioFrame(frame)` | 原始音频帧（仅开发者 ASR 模式） |
| `onError(code, message, requestId)` | 关联原请求的结构化平台反馈；默认委托给原回调 |
| `onError(message)` | 原平台反馈回调，或协议/传输错误 |
| `onClosed(code, reason)` | 连接关闭 |

只需覆盖你需要的回调。除结构化 `onError` 默认委托给原回调外，其余回调均有默认空实现。

### Response 完成判定

可以通过 `ResponseStream.getTerminalFuture()`、
`PromptStream.getTerminalFuture()` 或 `onResponseState` 观察平台发布的首个终态。
业务流程只能在事件属于当前等待的 response，且 `state=FINISHED`、
`reason=COMPLETED` 时推进。

`ResponseStream.done()`、`PromptStream.done()`、`response.audio.finish` 和
`session.state=IDLE` 都不表示数字人已经播报完成。被打断的 response 会携带打断原因
进入终态，不能当成成功完成。旧的 `sendPrompt(text)` API 继续保留，并维持原有
one-shot 消息格式。

#### 视频资源切换回调

`scene.resourceTransition` 只会通过 agent WebSocket 下发。它表示 renderer
即将切换视频资源，包括自然结束、HARD 中途强切、GRACEFUL 实际切换及同资源循环；
首播不新增事件。该事件是单向通知。

```java
@Override
public void onResourceTransition(ResourceTransitionData data) {
    log.info("Avatar video switched: {} -> {}, nextDurationMs={}",
            data.getPreviousResourceId(), data.getNextResourceId(),
            data.getNextDurationMs() == null ? "unknown" : data.getNextDurationMs());
}
```

字段含义：

| 字段 | 是否必填 | 含义 |
|---|---|---|
| `previousResourceId` | 是 | 即将切走的上一个视频资源的稳定业务 ID。它不是 URL、文件路径或展示名称。 |
| `nextResourceId` | 是 | 即将切到的下一个视频资源的稳定业务 ID。它不是 URL、文件路径或展示名称。 |
| `nextDurationMs` | 否 | 下一完整素材的总时长，不是剩余播放时长。单位为毫秒，取值为正的有符号 64 位整数（`1`–`9223372036854775807`）；通过 `getNextDurationMs()`（`Long`）读取，未知为 `null`。 |
| `message` | 否 | 平台补充的可读说明文本。它可能为空，只适合日志和排查，不要用它做业务分支判断。 |

时长未知时，协议 payload 不带该字段。时长缺失、为 `null` 或非法（非正整数、超过 `Long.MAX_VALUE`、字符串、布尔值、小数、对象或数组）时，读取为 `null`；两个资源 ID 合法时仍触发回调。`setNextDurationMs(Long)` 接受正整数毫秒值；传入 `null` 或非正数将时长设为未知。

`sessionId`、`requestId`、`timestamp` 是消息信封字段，不属于
`ResourceTransitionData`。两个资源 ID 均须为非空白字符串；否则 SDK 丢弃事件，
不触发 `onResourceTransition`。

### AvatarAgentConfig

```java
AvatarAgentConfig.builder()
    .apiKey("lk_live_...")          // 必填
    .avatarId("avatar_...")         // 必填
    .baseUrl("https://facemarket.ai")  // 默认
    .sandbox(false)                 // true = X-Env-Sandbox 头
    .developerAsr(true)             // true = 开发者自提供 ASR（默认）
    .developerTts(false)            // true = 开发者自提供 TTS
    .reconnectEnabled(true)
    .voiceId("voice_...")           // 可选音色覆盖
    .voiceConfig(...)               // 可选 TTS 运行时配置（语速、音量、音高等）
    .rtcProvider("livekit")         // 可选 RTC 提供方
    .userId("user_...")             // 可选
    .build();
```

### SessionInfo

| Getter | 说明 |
|--------|------|
| `getSessionId()` | 平台会话标识 |
| `getUserToken()` | 前端 RTC 入会 token |
| `getSfuUrl()` | 前端 LiveKit SFU 地址 |
| `getJoinUrl()` | 平台返回的前端入会 URL |

## 模式组合

| 配置 | 通过 AgentListener 接收 | 通过 AvatarAgent 发送 |
|------|------------------------|----------------------|
| **开发者 ASR + 平台 TTS**（默认） | `onAudioFrame` | `sendVoiceStart`, `sendVoiceFinish`, `sendAsrPartial`, `sendAsrFinal` → `sendResponseChunk`, `sendResponseDone` |
| 平台 ASR + 开发者 TTS | `onTextInput` | `sendResponseAudioStart`, `sendAudioFrame`, `sendResponseAudioFinish` |
| 平台 ASR + 平台 TTS | `onTextInput` | `sendResponseChunk`, `sendResponseDone` |
| 开发者 ASR + 开发者 TTS | `onAudioFrame` | ASR 事件 → `sendResponseAudioStart`, `sendAudioFrame`, `sendResponseAudioFinish` |

## 服务端示例

[`liveavatar-channel-server-example/`](./liveavatar-channel-server-example/) 中的 Spring Boot 参考应用。

```bash
cd liveavatar-channel-server-example
mvn spring-boot:run
```

### REST API

```bash
# 创建会话
curl -X POST http://localhost:8080/api/session/start \
  -H "Content-Type: application/json" \
  -d '{"avatarId": "avatar_xxx", "rtcProvider": "livekit"}'
# → {"sessionId":"...", "userToken":"...", "sfuUrl":"...", "agentWsUrl":"...", "joinUrl":"..."}

# 结束会话
curl -X POST http://localhost:8080/api/session/stop \
  -H "Content-Type: application/json" \
  -d '{"sessionId": "sess_xxx"}'
```

### 配置（`application.yml`）

| 键 | 默认值 | 说明 |
|-----|-------|------|
| `avatar.api.key` |（示例）| 控制台 API Key |
| `avatar.id` |（示例）| 默认头像 ID |
| `avatar.api.base-url` | `https://facemarket.ai` | 平台调度器 URL |
| `avatar.sandbox.enabled` | `false` | 路由到沙箱（30 分钟/月免费） |
| `avatar.asr.developer-enabled` | `true` | `false` = 平台 ASR，`true` = 开发者 ASR（默认） |
| `avatar.tts.developer-enabled` | `false` | `true` = 开发者自提供 TTS |

### 自定义

编辑 `DemoAgentService.onTextInput()` — 替换 echo AI：

```java
@Override
public void onTextInput(String text, String requestId) {
    ResponseStream response = agent.beginResponse(requestId);
    response.sendChunk(yourLLM.chat(text));
    response.done();
}
```

## 构建

```bash
mvn clean install -DskipTests -Dgpg.skip=true
```

## 切视频

没有 `switchVideo()`。`start()` 成功后，建议等到 `onSceneReady()`，再用 `sendCustomEvent` 发送 `scene.switchVideo`。`onceVideos`、`loopVideos`、`videoChoreographyGroups` 至少一个非空。方法在消息写出后即返回，画面是否切过去看 `onResourceTransition`。切视频不会让数字人开口。

```java
Map<String, Object> data = new HashMap<String, Object>();
// resourceId 或 alias
data.put("onceVideos", Arrays.asList("fist_bump")); 
data.put("loopVideos", Arrays.asList("01KTJNMD7NZJF4KMGCCFSTJN4X"));
// HARD 硬切，GRACEFUL 软切（默认）
data.put("mode", "HARD"); 
agent.sendCustomEvent(null, "scene.switchVideo", data);
```

| 字段 | 含义 |
|---|---|
| `onceVideos` | 按顺序各播一次，然后进入循环内容 |
| `loopVideos` | `onceVideos` 之后循环。编排分组非空时忽略 |
| `videoChoreographyGroups` | 分组抽片，每组随机一条 |
| `mode` | `GRACEFUL`（软切，默认）、`HARD`（硬切）。无法识别时按 `GRACEFUL` |

每项可以是 resourceId，或底板 alias（3–32 位，字母开头，小写字母数字下划线，不能以下划线结尾）。SDK 原样传递。字段名必须是 camelCase。alias 需要 1.3.1 或更高。

`DemoAgentService` 里这段调用是注释，默认不执行。

## 协议

完整 WebSocket 协议定义见 [PROTOCOL.zh.md](https://newportai-lab.github.io/liveavatar-integration-guide/PROTOCOL.zh.html)。

## 更新记录

[CHANGELOG.zh-CN.md](./CHANGELOG.zh-CN.md) 

## License

[LICENSE](./LICENSE)
