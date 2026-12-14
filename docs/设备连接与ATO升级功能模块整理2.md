# 设备连接与ATO升级功能模块整理

> **Workspace:** d:\devFile\ai\code\github\xiaozhi-esp32-server-java

---

**User**

请系统整理设备连接与ATO升级相关的功能模块，包括但不限于：设备发现机制、连接建立流程、连接状态管理、数据传输协议、ATO固件版本检测、升级包下载管理、升级过程监控、升级结果验证、异常处理机制等功能点。需明确各功能模块的具体实现逻辑、接口定义、数据格式、交互流程及相关技术参数，形成结构化的功能说明文档。

**Assistant**

我将系统梳理设备连接与 OTA 升级相关的功能模块。先并行检索代码库中的关键实现。

已获取核心流程。继续检索连接状态管理、固件包管理与心跳机制的细节。

核心流程已基本清晰。再补充服务地址组装、设备状态机与固件管理相关实现的确认。

已完成全部代码检索。以下是基于源码形成的结构化功能说明文档（注：您提到的"ATO"按项目实际术语 **OTA** 整理）。

---

# 设备连接与 OTA 升级功能模块说明

## 0. 总体架构与职责划分

设备连接与 OTA 功能横跨两个独立进程，职责边界清晰：

| 进程 | 端口 | 在本功能中的职责 |
|------|------|------|
| `xiaozhi-server` | 8091 | OTA 接入点（HTTP）、设备激活/绑定、服务器分配、设备信息落库 |
| `xiaozhi-dialogue` | 8092 | WebSocket 长连接、会话/状态管理、实时数据传输 |
| Redis | — | 实例注册中心、设备-实例映射、跨实例广播 |

```
ESP32 设备开机
   │
   ├─① HTTP POST /api/device/ota (xiaozhi-server) ──→ 激活/分配 WebSocket 地址
   │
   └─② WebSocket 连接 (xiaozhi-dialogue) ──→ hello 握手 ──→ Opus 音频流
```

---

## 1. 设备发现机制

### 1.1 设备侧入口：固件内置 OTA_URL

设备烧录的固件中写入 OTA 检查地址（见 [FIRMWARE-BUILD.md](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/docs/FIRMWARE-BUILD.md)），固件 1.6.2+ 通过 `OTA_VERSION_URL` Kconfig 配置指向 `http://<server-ip>:8091/api/device/ota`。**设备每次开机先走 OTA 接口，再决定连哪台 dialogue 实例**——这是整个服务发现链条的起点。

### 1.2 服务端自注册：DialogueServerRegistrar

每个 dialogue 实例启动时向 Redis 自注册，实现位于 [DialogueServerRegistrar.java](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-dialogue/src/main/java/com/xiaozhi/communication/DialogueServerRegistrar.java)：

- `@PostConstruct register()` — 启动即注册（失败仅 warn，靠后续心跳重试）
- `scheduleAtFixedRate(30, 30, SECONDS)` — 每 30 秒续心跳
- `@PreDestroy unregister()` — 优雅关闭时注销
- 注册地址由 [ServerAddressProvider.java](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-common/src/main/java/com/xiaozhi/communication/ServerAddressProvider.java) 动态组装（非写死配置）

### 1.3 注册中心与健康检查：RedisDialogueServerRegistry

接口定义在 [DialogueServerRegistry.java](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-common/src/main/java/com/xiaozhi/communication/registry/DialogueServerRegistry.java)，Redis 实现使用两个结构：

| Redis 结构 | 内容 | 作用 |
|-----------|------|------|
| `xiaozhi:dialogue:servers` (Hash) | instanceId → JSON(地址信息) | 实例列表 |
| `xiaozhi:dialogue:heartbeat:<id>` (String) | TTL = 60s | 健康检查 |

**关键设计**：心跳 TTL（60s）> 上报间隔（30s），容忍一次心跳丢失；`getAvailableServers()` 用 `multiGet` 批量校验心跳时顺手清理过期条目（僵尸实例自动摘除），无需额外清理任务。

---

## 2. 连接建立流程（OTA 引导 → WebSocket 握手）

### 2.1 OTA 接口：`POST/GET /api/device/ota`

入口 [DeviceController.ota()](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-server/src/main/java/com/xiaozhi/device/DeviceController.java#L122-L140)，`@SaIgnore` 免鉴权（设备无登录态）。请求解析逻辑（`parseOtaRequest`）：

**请求格式**（兼容 Header 与 Body 两种来源）：
```json
// Header: Device-Id: AA:BB:CC:DD:EE:FF（优先）
// Body（设备未带 Header 时的回退）：
{
  "mac_address": "AA:BB:CC:DD:EE:FF",
  "chip_model_name": "esp32s3",
  "application": { "version": "1.6.2" },
  "wifi_name": "...", "type": "..."
}
```

**核心业务逻辑** [DeviceAppService.handleOta()](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-server/src/main/java/com/xiaozhi/device/DeviceAppService.java#L203-L273)：

1. **IP 地理位置解析**：`CmsUtils.getIPInfoByAddress()` 解析设备 IP 归属地
2. **设备 ID 校验**：`CommonUtils.isMacAddressValid()`，非法抛 `IllegalArgumentException` → HTTP 400
3. **固件信息**：返回 `{url, version: "1.0.0"}` + `server_time`（含时区偏移 480）
4. **分支处理**：
   - **未绑定设备** → 调 `generateCode()` 生成验证码，返回 `activation` 块（用于 Web 端扫码/输码绑定）
   - **已绑定设备** → `dialogueServerRegistry.selectServer()` 随机负载均衡选出实例，返回 `websocket: {url, token: ""}`；随后异步同步设备上报信息（版本/芯片/IP/位置）到 DB（失败不影响 OTA 返回）

**响应格式（已绑定设备）**：
```json
{
  "firmware": { "url": "http://ip:8091/api/device/ota", "version": "1.0.0" },
  "server_time": { "timestamp": 1690000000000, "timezone_offset": 480 },
  "websocket": { "url": "ws://ip:8092/ws/xiaozhi/v1/", "token": "" }
}
```

**响应格式（未绑定设备）**：
```json
{
  "firmware": { ... },
  "server_time": { ... },
  "activation": { "code": "123456", "message": "123456", "challenge": "AA:BB:CC:DD:EE:FF" }
}
```

### 2.2 激活状态查询：`POST /api/device/ota/activate`

设备轮询该接口确认是否已在 Web 端完成绑定（见 [DeviceController.java](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-server/src/main/java/com/xiaozhi/device/DeviceController.java#L143-L157)）：

- 已激活（DB 中设备存在）→ `200 "success"`
- 未激活 / 设备 ID 无效 / 异常 → `202 Accepted`（**异常也返回 202 而非 5xx**，避免设备侧误判为服务故障而反复重试风暴）

### 2.3 WebSocket 连接建立

端点路径 `/ws/xiaozhi/v1/`（常量 `ServerAddressProvider.WS_PATH`）。设备通过 Header 或 URL 查询参数携带 `device-id`（兼容 `device-id` / `mac_address` / `uuid` / `Authorization` 四种键，见 [WebSocketHandler.getHeadersFromSession()](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-dialogue/src/main/java/com/xiaozhi/communication/server/websocket/WebSocketHandler.java#L178-L208)）。

**连接建立时序**：

```
设备                          xiaozhi-dialogue
 │── WS 握手 (device-id) ──→│ afterConnectionEstablished()
 │                           │  ├─ device-id 为空 → CloseStatus.BAD_DATA 关闭
 │                           │  ├─ MessageHandler.afterConnection()
 │                           │  │   ├─ registerSession() + 发布 ChatSessionOpenedEvent
 │                           │  │   ├─ 幽灵会话清理: deviceRegistry.getInstance()
 │                           │  │   │   若设备在其他实例 → Redis 广播通知旧实例关闭
 │                           │  │   ├─ deviceService.getBO() 查询设备
 │                           │  │   └─ registerDevice() → Redis bind + DeviceOnlineEvent
 │                           │  └─ openAudioChannel() → ChatAudioOpenedEvent
 │                           │
 │── hello (Text) ─────────→│ handleHelloMessage()
 │                           │  记录设备音频参数（协商参考）
 │←─ hello 响应 ───────────│ 回复 transport/sessionId/audioParams(Opus)
 │                           │  features.mcp=true → 虚拟线程异步初始化 MCP 工具
 │── 二进制 Opus 帧 ───────→│ 进入对话管道
```

**hello 响应格式**：
```json
{
  "transport": "websocket",
  "session_id": "...",
  "audio_params": { "format": "opus", "sample_rate": 16000, "channels": 1, "frame_duration": 60 }
}
```

**未绑定设备的自动绑定**：收到非 hello 消息时若 `roleId == null`，尝试 `messageHandler.handleUnboundDevice()` 自动绑定（失败或需验证码则挂起等待）。

---

## 3. 连接状态管理（三层模型）

### 3.1 三层状态体系

| 层 | 承载者 | 内容 |
|----|--------|------|
| 连接层 | `WebSocketSession` | TCP/WS 连接开关、音频通道开关 |
| 会话层 | [SessionManager](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-dialogue/src/main/java/com/xiaozhi/communication/common/SessionManager.java) + `ChatSession` | 会话注册表、deviceId→sessionId 反向索引、最后活动时间 |
| 业务层 | [DeviceState](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-common/src/main/java/com/xiaozhi/enums/DeviceState.java) 状态机 | IDLE → LISTENING → THINKING → SPEAKING |

### 3.2 设备-实例映射：DeviceRegistry

[DeviceRegistry.java](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-dialogue/src/main/java/com/xiaozhi/communication/common/DeviceRegistry.java) 用 Redis 维护集群路由：

- Key：`xiaozhi:device:instance:<deviceId>` → Value: instanceId，**TTL 300 秒（5 分钟）**
- `bind()`（上线）/ `unbind()`（下线）/ `refresh()`（心跳续期，由 InactiveSessionChecker 周期调用）/ `getInstance()`（查询）/ `getOwnDeviceIds()`（启动时 SCAN 扫描本实例设备）

### 3.3 不活跃会话检查：InactiveSessionChecker

[InactiveSessionChecker.java](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-dialogue/src/main/java/com/xiaozhi/communication/common/InactiveSessionChecker.java) 周期执行：

1. 遍历所有会话，刷新 `deviceRegistry.refresh()` 心跳
2. 超过 `inactive.timeout.seconds`（默认 **60 秒**）无有效活动的会话 → 清空音频流、播放超时告别语、自动关闭
3. **超时豁免规则**：`SPEAKING` / `THINKING` 状态不触发超时（有活跃处理）；`IDLE` / `LISTENING` 可触发

### 3.4 设备在线状态落库

- **上线**：`registerDevice()` 绑定 Redis + DB 状态更新（DomainSignal 事件驱动）
- **下线**：`afterConnectionClosed()` 中以虚拟线程异步 `deviceRepository.updateState(deviceId, OFFLINE)`，含**时序保护**——若设备已在新会话重连则跳过写库
- **进程启动**：延迟 1 秒 `batchUpdateState()` 将本实例残留设备批量重置为离线，并清理旧 Redis 映射（避免实例宕机后设备永久显示在线）
- **优雅关闭**：`shuttingDown` 标志跳过逐台写库（依赖启动时 bulk reset）

---

## 4. 数据传输协议

### 4.1 文本消息（JSON，密封类体系）

| 消息类 | type | 方向 | 用途 |
|--------|------|------|------|
| `HelloMessage` | `hello` | 设备→服务 | 握手（AudioParams + Features） |
| `HelloMessageResp` | — | 服务→设备 | 握手响应 |
| `ListenMessage` | `listen` | 设备→服务 | 聆听控制（mode: auto/manual/realtime） |
| `AbortMessage` | `abort` | 设备→服务 | 打断对话 |
| `GoodbyeMessage` | `goodbye` | 设备→服务 | 主动退出（触发 `ChatAbortedEvent` + 关闭会话 + VAD/AEC 复位） |
| `IotMessage` | `iot` | 双向 | IoT 设备控制 |
| `DeviceMcpMessage` | `mcp` | 双向 | 设备 MCP 协议 |

### 4.2 二进制消息

- **格式**：Opus 编码音频帧
- **参数**：16 kHz 采样率 / 单声道 / 60 ms 帧时长
- **上行**：设备 → `handleBinaryMessage()` → VAD → STT
- **下行**：TTS 产出的 Opus 帧，由 `ScheduledPlayer` 以 60ms 绝对时间调度下发

### 4.3 跨实例消息：Redis Pub/Sub

[RedisBroadcast](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-common/src/main/java/com/xiaozhi/communication/common/RedisBroadcast.java) 发布、`RedisSubscriber` 订阅，6 类消息（清对话历史/角色变更/关闭会话/设备更新/AI 配置变更等），订阅端采用"**设备不在我这 → 跳过**"的条件处理模式。

---

## 5. OTA 固件版本检测（现状实现）

**当前实现为轻量级版本探测，而非完整升级系统**：

1. 设备上报 `application.version`（固件 1.6.2+）
2. 服务端 [Device.sync()](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-service/src/main/java/com/xiaozhi/device/domain/Device.java#L136-L145) 将版本号落库（非空才覆盖）
3. OTA 响应中 `firmware.version` **硬编码 "1.0.0"**，`firmware.url` 指向 OTA 接口自身（即 ESP-IDF 的 OTA_VERSION_URL 检查端点）
4. 版本比较、升级决策逻辑**未实现**——服务端不做"是否需要升级"的判断

---

## 6. 升级包下载管理 / 升级过程监控 / 升级结果验证（未实现，需明确）

| 功能点 | 现状 | 证据 |
|--------|------|------|
| 升级包上传与管理 | ❌ 无 Firmware 模块（全代码库 `firmware` 仅 5 处引用，均为 DTO 字段） | Grep 结果 |
| 升级包下载服务 | ❌ 无 bin 分发端点（`FileUploadController` 允许 `.bin` 上传但用于通用文件） | [FileUploadController.java](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-server/src/main/java/com/xiaozhi/file/FileUploadController.java) |
| 升级过程监控 | ❌ 无升级状态跟踪 | — |
| 升级结果验证 | ⚠️ **预留扩展点**：[DeviceOnlineEvent](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-common/src/main/java/com/xiaozhi/event/DeviceOnlineEvent.java) Javadoc 明确写"用于触发 OTA 升级结果的即时检查"，有两个发布点（server 侧 Device 聚合 ONLINE 信号、dialogue 侧 SessionManager），但**无任何监听器**——设备重启上线后新版本号经 `sync()` 落库，即隐式完成"结果验证" | 事件发布无消费 |

**实际固件升级路径**：本项目的 OTA 接口核心价值是**引导与分配**（返回 websocket 地址），真正的固件烧录通过 ESP-IDF 工具链完成（`idf.py build` → `merged-binary.bin` → ESP-Launchpad Web 烧录，见 FIRMWARE-BUILD.md）。

---

## 7. 异常处理机制

### 7.1 OTA 链路降级策略（Redis 故障场景）

| 环节 | 异常行为 | 降级效果 |
|------|---------|---------|
| 实例选择 | `selectServer()` 返回 null → 回退 `serverAddressProvider.getWebsocketAddress()` | 所有设备指向默认地址，**服务可用但水平扩展能力丧失** |
| 实例心跳注册 | 静默失败，30s 后重试 | 自愈 |
| 设备建连 | `DeviceRegistry.bind()` 裸调 Redis 无兜底 | **新设备连不上 dialogue（已知短板）**，已建会话不受影响 |
| 跨实例广播 | 静默失败仅 error 日志 | 幽灵会话靠 TTL 300s 过期兜底 |

### 7.2 HTTP 层异常映射

| 异常 | HTTP 状态 | 场景 |
|------|----------|------|
| `IllegalArgumentException` | 400 + `{error: msg}` | 设备 ID 非法 |
| 其他 `RuntimeException` | 500 + `{error: "处理请求失败"}` | 内部错误 |
| 激活查询异常 | 202（统一） | 防设备重试风暴 |

### 7.3 连接层异常

- **客户端正常关闭**：识别后降级为 info 日志，走正常清理流程
- **传输错误**：error 日志，会话/VAD/AEC 资源清理（`afterConnectionClosed`）
- **会话清理失败**：try/catch 包裹，记 error 不抛出（防止单会话问题影响其他会话）
- **设备信息同步失败**：warn 日志，不影响 OTA 响应返回

---

## 8. 关键技术参数速查表

| 参数 | 值 | 位置 |
|------|-----|------|
| WebSocket 路径 | `/ws/xiaozhi/v1/` | `ServerAddressProvider.WS_PATH` |
| 音频参数 | Opus / 16kHz / 单声道 / 60ms | `AudioParams.Opus` |
| 实例心跳间隔 | 30 秒 | `DialogueServerRegistrar` |
| 实例心跳 TTL | 60 秒 | `RedisDialogueServerRegistry` |
| 设备-实例映射 TTL | 300 秒（5 分钟） | `DeviceRegistry` |
| 不活跃超时 | 60 秒（可配 `inactive.timeout.seconds`） | `InactiveSessionChecker` |
| 会话检查开关 | `xiaozhi.check.inactive.session=true` | 同上 |
| OTA 固件版本 | 硬编码 "1.0.0" | `DeviceAppService.handleOta` |
| 服务器端口 | 8091（server）/ 8092（dialogue） | `application.yml` |

---

## 9. 设计要点总结（教学视角）

1. **OTA 是服务发现的入口**：设备"每次开机走 OTA"而非"每句话"，一旦连上实例，会话粘滞在该实例（会话状态在实例内存中）；实例故障 = 该实例设备断连重连 → 重新 OTA 被分配到存活实例——这正是水平扩展容错的原理。
2. **两级心跳防误判**：实例级（30s 上报/60s TTL）与设备级（InactiveSessionChecker 刷新/300s TTL）均遵循"TTL > 刷新间隔"原则。
3. **埋点式事件设计**：`DeviceOnlineEvent` 等悬空事件是刻意预留的扩展点——未来加 OTA 升级结果检查只需新增 `@EventListener`，无需改协议层。
4. **诚实的功能边界**：本项目 OTA 定位是"设备引导 + 实例分配"，不含完整固件升级生命周期管理；若需真正升级能力，需补 Firmware 实体（版本/文件/校验和）、升级任务状态机与 bin 分发端点。

---

如需将本文档保存为 `docs/设备连接与OTA升级功能说明.md`，或需要进一步深入某个模块（如验证码绑定流程、RedisSubscriber 六类消息细节），请告知。

---

**User**

请补充升级包下载与监控模块的设计方案

**Assistant**

我先确认存储模块与迁移文件的现状，确保设计方案与现有架构严格对齐。

已确认关键事实：Flyway 当前至 V10、`StorageService` 接口能力（upload/download/exists，支持 local/COS/OSS）、固件下载上限 50MB 可配置。以下为与现有架构严格对齐的设计方案。

---

# OTA 升级包下载与监控模块设计方案

## 一、设计目标与约束

| 约束 | 说明 |
|------|------|
| **设备端零改动** | ESP-IDF 固件已实现标准 OTA 行为：开机 `GET firmware.url` → 解析 JSON 比对 `version` → 决定下载 `url` 指向的固件。服务端只需让现有 `handleOta()` 的 `firmware` 块返回**真实数据** |
| **复用现有基建** | 存储复用 `StorageServiceFactory`（local/COS/OSS 三态），跨实例通知复用 `RedisBroadcast` 模式，结果验证挂载现有悬空事件 `DeviceOnlineEvent` |
| **遵循项目规范** | DDD 目录结构、Flyway 版本化迁移（新增 V11）、`@CheckOwner` 权限体系、ArchUnit 规则 |

## 二、整体数据流

```
管理员上传固件 ──→ firmware 表（draft）
      │ 发布（released）
      ▼
设备开机 ──POST /api/device/ota──→ 版本决策器（semver 比较）
      │                              │ 需升级
      │                              ├─ 创建 upgrade_task(PENDING)
      │                              ▼
      │            firmware: {url: 直链/OSS地址, version: 目标版本}
      ▼
设备 esp_https_ota 下载（Range 断点续传）──→ DOWNLOADING（按 Range 推断进度）
      │ SHA256 校验 → 烧录 → 重启
      ▼
设备重新开机 ──POST /api/device/ota──→ DeviceOnlineEvent 监听器
                                         │ device.version == targetVersion?
                                         ├─ 是 → task = SUCCESS
                                         └─ 否/超时 → task = FAILED
```

## 三、数据模型（Flyway V11）

```sql
-- xiaozhi-server/src/main/resources/db/migration/V11__add_firmware_tables.sql

CREATE TABLE firmware (
    firmware_id     INT AUTO_INCREMENT PRIMARY KEY,
    version         VARCHAR(32)     NOT NULL COMMENT '语义化版本，如 1.6.3',
    chip_model_name VARCHAR(64)     NOT NULL COMMENT '适用芯片，如 esp32s3；* 表示通用',
    file_path       VARCHAR(512)    NOT NULL COMMENT '存储路径（本地相对路径或 OSS URL）',
    file_size       BIGINT          NOT NULL,
    checksum        VARCHAR(64)     NOT NULL COMMENT 'SHA-256',
    status          TINYINT         NOT NULL DEFAULT 0 COMMENT '0=draft 1=released 2=deprecated',
    created_by      INT             NOT NULL,
    create_time     DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_chip_version (chip_model_name, version),
    KEY idx_status (status, chip_model_name)
) ENGINE=InnoDB COMMENT '固件包元数据';

CREATE TABLE firmware_upgrade_task (
    task_id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    device_id       VARCHAR(64)     NOT NULL,
    firmware_id     INT             NOT NULL,
    from_version    VARCHAR(32)     COMMENT '升级前版本',
    to_version      VARCHAR(32)     NOT NULL,
    status          TINYINT         NOT NULL DEFAULT 0 COMMENT '0=PENDING 1=DOWNLOADING 2=SUCCESS 3=FAILED 4=TIMEOUT',
    progress        TINYINT         NOT NULL DEFAULT 0 COMMENT '下载进度 0-100',
    error_message   VARCHAR(512),
    create_time     DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time     DATETIME       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_device_status (device_id, status),
    KEY idx_status_time (status, update_time)
) ENGINE=InnoDB COMMENT '固件升级任务';
```

**设计决策**：
- `chip_model_name` 设唯一键（芯片+版本），`*` 通配兜底未上报芯片型号的设备
- 进度只记百分比整数，避免高频写库（下载进度由 Range 请求推断，见 §5.2）
- 不在 device 表加"目标版本"字段——**任务表即升级状态的唯一事实源**，避免双写不一致

## 四、模块结构（xiaozhi-server + xiaozhi-service）

遵循现有 DDD 目录约定：

```
xiaozhi-service/src/main/java/com/xiaozhi/firmware/
├── dal/mysql/
│   ├── dataobject/FirmwareDO.java
│   ├── dataobject/FirmwareUpgradeTaskDO.java
│   └── mapper/FirmwareMapper.java
├── domain/
│   ├── Firmware.java                    # 聚合根：publish()/deprecate() 触发 DomainSignal
│   ├── FirmwareUpgradeTask.java          # 聚合根：状态机转移方法
│   └── repository/FirmwareRepository.java
├── infrastructure/
│   └── FirmwareRepositoryImpl.java
├── service/
│   ├── FirmwareService.java
│   ├── FirmwareUpgradeTaskService.java
│   └── impl/...
└── convert/FirmwareConvert.java          # MapStruct

xiaozhi-server/src/main/java/com/xiaozhi/firmware/
├── FirmwareController.java               # 管理端 CRUD + 发布
└── FirmwareUpgradeTaskController.java    # 任务查询/统计
```

注意：`xiaozhi-server` 启动类 `@ComponentScan` 需追加 `com.xiaozhi.firmware`（显式扫描模式的项目约定，见 CLAUDE.md）。

## 五、核心功能设计

### 5.1 固件上传与发布

**上传接口**（复用 `StorageServiceFactory`）：

```java
@PostMapping("/api/firmware/upload")
@SaCheckPermission("system:firmware:api:upload")
@AuditLog(module = "固件管理", operation = "上传固件")
public ApiResponse<?> upload(@RequestParam MultipartFile file,
                             @RequestParam String version,
                             @RequestParam(defaultValue = "*") String chipModelName) {
    // 1. 校验：.bin 后缀、大小上限（复用 StorageService.DEFAULT_MAX_SIZE，固件建议独立上限配置）
    // 2. 计算 SHA-256（流式 DigestInputStream，防篡改 + 升级校验双重用途）
    // 3. storageService.upload(file, "firmware/" + chipModelName, version + ".bin")
    // 4. 落库 status=draft —— draft 状态不参与版本决策
}
```

**发布接口**（状态机）：
`draft → released`（管理端触发）；`released → deprecated`（回滚旧版本入口，决策器自动选次高 released 版本）。

**关键点**：云存储模式下 `upload()` 返回完整 OSS URL——**设备直连 OSS 下载，固件流量不经 server 中转**，这是复用现有存储层的最大收益；本地存储模式走 §5.3 的代理下载端点。

### 5.2 版本检测与升级决策（改造 handleOta）

在 [DeviceAppService.handleOta()](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-server/src/main/java/com/xiaozhi/device/DeviceAppService.java#L218-L222) 中替换硬编码块：

```java
// 原代码：firmwareInfo.put("version", "1.0.0");
// 改为：
FirmwareUpgradeDecision decision = firmwareService.decideUpgrade(deviceId, req.getChipModelName(), req.getVersion());
Map<String, Object> firmwareInfo = new HashMap<>();
firmwareInfo.put("version", decision.targetVersion());
firmwareInfo.put("url", decision.downloadUrl());
otaResponse.put("firmware", firmwareInfo);

if (decision.needUpgrade()) {
    upgradeTaskService.createTask(deviceId, decision.firmwareId(),
        req.getVersion(), decision.targetVersion());
}
```

**决策器逻辑**（`FirmwareService.decideUpgrade`）：

1. 查询该芯片（无匹配则 `*`）`status=released` 的最高版本
2. **semver 比较**（`fromMavenArtifactVersion` 或手写三段式比较，勿用 `String.compareTo`——`1.10.0 < 1.9.0` 是经典坑）
3. `req.version >= 最高版本` → 返回当前版本（`needUpgrade=false`），**URL 仍指向该版本**（ESP-IDF 比对后跳过下载，行为与现状一致）
4. `req.version < 最高版本` → 返回新版本 + 创建任务

**兼容性保证**：无固件记录时返回现有默认值（`version="1.0.0"`、`url=otaAddress`），**老部署升级零感知**。

### 5.3 升级包下载服务

**模式 A — 云存储（推荐生产）**：`firmware.url` 直接返回 OSS/COS 直链，无服务端开发量。

**模式 B — 本地存储**：新增代理下载端点，支持 ESP-IDF `esp_https_ota` 的 Range 断点续传：

```java
@GetMapping("/api/device/ota/download/{firmwareId}")
@SaIgnore  // 设备无登录态，与 /ota 同级开放
public ResponseEntity<Resource> download(@PathVariable Integer firmwareId,
        @RequestHeader(value = "Range", required = false) String rangeHeader) {
    // 1. 查 firmware 元数据，status 必须 released
    // 2. 本地文件 → FileSystemResource
    // 3. 解析 Range: bytes=x- → 206 Partial Content + Content-Range
    // 4. 响应头：X-Checksum-SHA256（设备端二次校验）
}
```

**下载进度推断**（模式 B 专属，零设备端协议改动）：ESP-IDF 断点续传会发 `Range: bytes=<offset>-`，`offset / file_size` 即进度——在下载端点内更新任务 `progress` 字段并置 `DOWNLOADING`。模式 A 下进度不可见，直接从 PENDING 跳到终态（可接受的降级）。

### 5.4 升级过程监控

**任务状态机**：

```
PENDING ──(收到首个下载请求)──→ DOWNLOADING ──(DeviceOnlineEvent 验证通过)──→ SUCCESS
   │                                  │
   └──(超时未开始/超时未完成)──────────┴──→ TIMEOUT / FAILED
```

**超时守护**（复用 `InactiveSessionChecker` 的调度模式）：

```java
@Component
public class FirmwareTaskTimeoutChecker {
    // 每 5 分钟扫描：status IN (PENDING, DOWNLOADING) 且 update_time < now - 30min
    // → 置 TIMEOUT，error_message = "升级超时未完成"
    // 超时阈值可配：xiaozhi.firmware.upgrade-timeout-minutes=30
}
```

**监控统计接口**（管理端）：

| 接口 | 用途 |
|------|------|
| `GET /api/firmware/task/page` | 任务分页（按设备/状态/版本过滤），供升级看板 |
| `GET /api/firmware/task/stats` | 聚合：成功率、失败数、进行中数、按版本分布 |

前端推送通道：现有管理端无 WebSocket 推送，**首期用轮询**（30s 拉任务列表，`update_time` 变更即可见）；后续可挂 SSE 扩展，不在本期范围。

### 5.5 升级结果验证（点睛：激活悬空事件）

上一轮分析确认 [DeviceOnlineEvent](file:///d:/devFile/ai/code/github/xiaozhi-esp32-server-java/xiaozhi-common/src/main/java/com/xiaozhi/event/DeviceOnlineEvent.java) 有发布点、无监听器——本模块正好补上这个消费者：

```java
@Component
public class FirmwareUpgradeResultListener {

    @EventListener
    public void onDeviceOnline(DeviceOnlineEvent event) {
        String deviceId = event.getDeviceId();
        // 1. 查该设备活跃任务（PENDING/DOWNLOADING，取最新）
        // 2. 重新读 device.version（此时 OTA 上报已 sync 落库）
        // 3. version == task.toVersion → SUCCESS
        //    version == task.fromVersion（重启后版本未变）→ FAILED "升级后版本未变化"
        //    version 为其他值 → FAILED "版本异常: xxx"
        // 4. 幂等保护：任务已终态则跳过
    }
}
```

**注意**：该事件的两个发布点中，**server 侧 `DeviceRepositoryImpl` 的 ONLINE 信号**是本监听器的正确挂载点（同进程读库无一致性问题）；dialogue 侧发布点在另一进程，监听器只部署在 server，天然不会误消费。

## 六、异常处理矩阵

| 异常场景 | 处理策略 |
|---------|---------|
| 固件文件上传失败/校验失败 | 拒绝落库，返回明确错误（不产生 draft 脏数据） |
| 下载中 SHA-256 不匹配 | 设备端 ESP-IDF 校验失败自动中止（重启后走 OTA 重试）；服务端任务最终被超时守护置 TIMEOUT |
| 设备升级失败重启回旧版本 | `DeviceOnlineEvent` 验证：版本未变 → FAILED + `version == fromVersion` 证据字段 |
| 设备升级成功但 WebSocket 未恢复 | 不影响验证——验证挂在 OTA 接口链路（开机必经），与 WebSocket 无耦合 |
| 决策器查库异常 | `try/catch` 回退现有默认 firmware 块（`1.0.0`），**OTA 主链路不因新模块故障而中断**（对齐项目"降级不 fail-closed"原则，反例见 DeviceRegistry 短板） |
| 重复任务（设备多次开机） | 创建前查活跃任务：同设备同目标版本存在 → 复用；不同目标版本 → 旧任务置 FAILED 后新建 |
| 任务表写入失败 | 仅 warn 日志，不阻断 OTA 响应（监控缺失 < 设备不可用） |

## 七、安全性设计

1. **下载端点鉴权困境与对策**：`/download/{firmwareId}` 必须与 `/ota` 同样 `@SaIgnore`（设备无登录态）。缓解：固件 SHA-256 在设备端强制校验（元数据经 OTA 响应下发，篡改下载流会校验失败）；firmwareId 为自增 int，枚举成本≈公开固件，风险可接受
2. **上传强校验**：`.bin` 白名单（已在 `FileUploadController.ALLOWED_EXTENSIONS` 中）、大小上限、`@SaCheckPermission("system:firmware:api:upload")` + `@AuditLog`
3. **released 不可变**：发布后禁止覆盖文件（唯一键 `uk_chip_version` + status 校验），防在途升级校验失败

## 八、实施拆分（三个独立 PR）

| 阶段 | 内容 | 依赖 |
|------|------|------|
| PR1：固件管理 | V11 迁移 + Firmware 域 + 上传/发布接口 + 前端固件管理页 | 无 |
| PR2：升级决策与下载 | `decideUpgrade` + `handleOta` 改造 + 下载端点（Range） + 任务创建 | PR1 |
| PR3：监控与验证 | `DeviceOnlineEvent` 监听器 + 超时守护 + 任务看板接口 + 前端监控页 | PR2 |

## 九、与现有架构的对齐说明（教学视角）

1. **决策嵌入点选择**：不改设备协议、不加新接口，把智能决策藏进既有 `firmware` 块——这是对"存量设备兼容性"代价最低的扩展方式，与 `HelloMessageResp` 协商音频参数的渐进式思路一致
2. **验证器挂悬空事件**：`DeviceOnlineEvent` 从"埋点式设计"的预留点变为真实消费者，且**只部署在 server 进程**——同一事件类在双进程发布、单进程消费，体现了 Spring 事件"进程内广播"边界与双进程架构的组合技巧
3. **降级策略补课**：决策器异常回退默认值，避免重蹈 `DeviceRegistry` 裸调 Redis 导致"Redis 挂 → 新设备连不上"的 fail-closed 覆辙

---

如需将本方案保存为 `docs/OTA升级包下载与监控模块设计.md`，或直接进入 PR1 的代码实现（V11 迁移脚本 + Firmware DDD 骨架），请告知。

---

