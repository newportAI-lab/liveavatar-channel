# 更新记录

[English](./CHANGELOG.md) | **中文**

本文件记录本 SDK 的主要变化。日期为发布日期。

## [1.3.9] - 2026-12-29

### Added

- `ResourceTransitionData` 新增可选字段 `nextDurationMs`，通过 `getNextDurationMs()` 以可空 `Long` 读取下一完整素材的总时长，单位毫秒，未知为 `null`。

## [1.3.8] - 2026-12-25

### Added

- `AgentListener.onError(String code, String message, String requestId)` 保留结构化平台反馈和请求关联信息，默认只调用一次原 `onError(String message)` 回调；缺失的 `code` 和 `requestId` 保留 null。
- 补充 `SWITCH_VIDEO_PARTIAL_SUCCESS`（部分受理）、`SWITCH_VIDEO_RESULT_UNKNOWN`（受理结果未知）、REST 切视频状态码及资源切换回调用法。按 `code` 判断、保留 `requestId`，不自动整单重试。

## [1.3.7] - 2026-12-08

### 修复

- 接收首次到达的乱序 `response.state` 事件，按会话 ID 和序号去重。
- 如果连接在启动过程中已确定关闭，`start()` 会抛出 `ConnectionException`。此时可以再次调用 `start()`。

## [1.3.6] - 2026-11-25

- 为使用 HiThink TTS 的数字人新增情感 SSML 分段方法，返回闭合片段列表。默认每段最多 3,000 个 Unicode 码点，可自定义上限，最大为 10,000，播放建议不超过 4,000。

## [1.3.5] - 2026-11-18

### Added

- 新增卡通渲染模型 `cartoon`。通过 `AvatarAgentConfig.Builder` 的 `rendererProfileName("cartoon")` 选择该模型。

## [1.3.4] - 2026-11-10

### Added

- `AvatarAgentConfig.Builder` 新增可选参数 `rendererProfile`，类型为枚举 `RendererProfile`：`NORMAL` 强制普通人物且不自动选择 4K，`PET` 使用动物，`FOUR_K` 使用 4K，null 保留原选型规则。通过 `/v1/session/start` 的 JSON 字段 `rendererProfile` 发送 `normal`、`pet`、`4k`。

## [1.3.3] - 2026-10-28

1. Changed: 项目发布工具现在可以把受权限保护且被 Git 忽略的 `.env` 中的 `GPG_PASSPHRASE` 安全传给 Maven，不执行该文件，也不输出变量值。本版本没有 SDK API 或线协议变化。
2. Documented: 中英文 README 和协议文档补充了 `scene.switchVideo` 用法、`HARD` 与 `GRACEFUL` 模式，以及通过 `scene.resourceTransition` 观察实际切换的流程。

## [1.3.2] - 2026-10-22

1. Added: `sendExternalPlayback(requestId, responseId, frames)` 在平台 TTS 会话中把开发者 PCM 当人声轮播放。它发送 `response.audio.start` 和 `response.audio.finish`，`data.purpose` 为 `external`，随后发送现有二进制音频帧。SDK 不重采样。这不是 `sendExternalAudio`；后者仍是伴奏，不会替换口播。start 之后如果某一帧发送失败，仍会发送 `response.audio.finish`。平台 Dispatcher 必须已经接受 `purpose=external`。

## [1.3.1] - 2026-10-15

1. Added: `AvatarAgentConfig` 新增可选参数 `externalAudioConfig`。`sampleRate`：`0` 或不填表示跟随本次语音格式，其他值只能是 16000、24000、44100 或 48000。`channels`：`0` 或不填表示跟随本次语音格式，其他值为 1 或 2。其余取值会被拒绝。开播时以 `externalAudioConfig` 发送。
2. Added: `sendExternalAudio(byte[] pcm, long timestampUs)` 是新增方法。`pcm` 为 16 位小端 PCM。`timestampUs` 为 `0` 时由平台填写呈现时间。这段音频不驱动口型。不要用 `response.audio.*` 或 `sendAudioFrame`。采样率和声道必须与 `externalAudioConfig` 一致；未设置该参数时，必须与本次会话的 TTS 音频格式一致。单个二进制帧含协议头后不得超过 65536 字节。后续包要在已发送音频播完前送到，第一包可以比后面的包更长，但仍不能超过该限制。
3. Added: `sendInterrupt` 新增参数 `InterruptScope scope`。`null` 和 `VOICE_ONLY` 只停止语音播放。`BGM_ONLY` 只清除尚未播放的外部音频。`VOICE_AND_ACCOMPANIMENT` 停止语音播放，并清除尚未播放的外部音频。不带参数的 `sendInterrupt()` 等同于 `VOICE_ONLY`。该参数的值写入事件 `control.interrupt` 的 `data.interruptScope`。底板视频中的音频不会被清除。
4. Changed: 开播字段 `onceVideoIds`、`loopVideoIds`，以及 `scene.switchVideo` 的 `onceVideos`、`loopVideos`、`videoChoreographyGroups`，原先每项只能是 resourceId。现在也可以是该数字人底板视频的 alias。alias 长度为 3 到 32，以字母开头，只含小写字母、数字和下划线，且不能以下划线结尾。SDK 原样传递。平台在播放前把 alias 换成 resourceId。

## [1.3.0] - 2026-09-28

### Added

- 响应状态回调，以及流式系统提示接口。

## [1.1.10] - 2026-08-14

### Added

- `session.close` 事件。

## [1.1.9] - 2026-08-06

### Added

- 资源切换消息。

## [1.1.5] - 2026-06-21

### Fixed

- WebSocket 客户端不再无限重连。

## [1.1.4] - 2026-06-21

### Added

- 智能体配置支持声音参数。

## [1.1.3] - 2026-06-21

### Added

- `AgentListener` 支持 `scene.ready`。

## [1.1.1] - 2026-05-17

### Changed

- 事件数据支持本版本新增的字段。

## [1.1.0] - 2026-05-15

### Changed

- 修订了公开协议和智能体监听接口。

## [1.0.0] - 2026-04-08

### Added

- SDK 首次发布。
