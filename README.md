# Hermes Twin

**云端 Hermes Agent + Android 手机分身全栈工程**（Author: Tanner）

Hermes Twin 将云端 [NousResearch/hermes-agent](https://github.com/NousResearch/hermes-agent) 与 Android 手机分身打通为完整的双端闭环：手机端支持免 GMS 端到端加密 `ntfy` 唤醒、原生 Shizuku 控屏与硬件生物识别审批、Solum 级通知监听与智能日程引擎，以及与 AgentHub v2.8.9 的双向工作站联动。Agent-VScreen 可作为可选控屏后端。

---

## 架构总览

| 模块 | 路径 | 职责与核心能力 |
|---|---|---|
| **Android 手机分身** | `androidApp/`, `shared/{core,designsystem,ui}/` | `applicationId = dev.tanner.hermestwin`，基于 `Giton22/kyllene` 裁减重构；内建 3 个新侧边栏页面（后台控屏 / 日程与通知 / AgentHub）、`BiometricGuard`（StrongBox/TEE P-256）、`AndroidVScreenToolHandler`、`VScreenEventReceiver`、`TwinNotificationListener`、`NotifSpoolDrainer`、`TwinAlarmScheduler` |
| **云端 Hermes 插件** | `cloud/hermes-phone-twin/` | 基于 `Giton22/hermes-herald-push` 演进；100% 兼容 `herald-push/v1` E2E 加密推送；精简 3 工具 Shizuku 虚拟屏 `/v2/run` 桥接（保留可恢复 UI 状态与截图、防 `isError` 3 次熔断）；`--keep wake` 唤醒回传；Solum 通知分诊与日程提议；AgentHub 工具联动 |
| **AgentHub ACP 插件** | `cloud/hermes-acp-bridge/` | 零依赖 Node 22+ ESM 插件（`manifest.json` schema v1, `id: "hermes"`），将云端 `hermes-acp` 接入 AgentHub v2.8.9 Runner 权威插件体系，支持 `agenthub/{probe,discover,models,history}` 与双向 ACP 代理 |
| **部署编排脚本** | `deploy/` | `ntfy-compose.yml`（自托管轻量 `ntfy`）、`install-hermes-phone-twin.sh`、`install-hermes-acp-bridge.sh`（支持 `--dry-run` 与安全安装） |

---

## 核心安全与工程不变量

1. **Shizuku 后台副屏硬件级审批（Fail-Closed）**
   - 默认 `armed = false`，云端 `phone_vscreen_run` 在未解锁时直接拒绝。
   - 开启后台控屏需经 AndroidKeyStore EC P-256（StrongBox 优先、TEE 回退）单次使用 `BiometricPrompt.CryptoObject` 签名确认。
   - 授权期间，Hermes Twin 的前台服务保持网关连接。切换到其他 App 后，可从系统通知点“停止控屏”撤销授权。
   - 原生虚拟副屏是实验模式，需要 Android 10 及以上。应用须成功在副屏打开，才能在其上截图和操作；需要主屏时可切换为主屏模式后重新启动应用，或使用移交命令。
   - 紧急急停开关（`disarmAndStop`）原子执行：立即持久化 `armed = false` -> 取消全部在途协程 -> 下发 `/v2/run ["stop"]`。
2. **Solum 通知监听与隐私铁律**
   - **权限物理分离**：`allowedPackages`（读通知）与 `autoEventPackages`（自动建本地日程）独立控制，开启读通知绝不隐式授予自动建日程；撤销读权限同步撤销自动建日程。
   - **不可变 `local_only` 溯源**：每条捕获在入队瞬间根据当前 `cloudTriageEnabled` 盖戳；事后开启云端分诊绝不倒灌上传历史本地通知。
   - **原子落盘与诚实溢出**：`TwinNotificationListener` 按单文件 `tmp -> fsync -> .json` 落盘，溢出写独立 `.mark` 文件，畸形文件隔离至 `notif-spool/failed/` 绝不静默丢弃。
   - **先存盘再取消旧闹钟**：`TwinAlarmScheduler` 原子写完 `alarm-schedule.json` 后才取消旧 `AlarmManager` 闹钟，并由 `TwinBootReceiver` 在重启/更新/权限变更后自动重建。
   - **云端提议必经人类确认**：云端 Hermes 输出的日程提议仅写入待确认列表，点击“确认”后才修改本地日程与系统闹钟。
3. **AgentHub 远程 v3 联动防护**
   - 仅允许 HTTPS（或 loopback / LAN / Tailnet 地址）传输 Bearer Token；Cloudflare Access Service Token 严禁走明文 HTTP。
   - 25 秒单飞（single-flight）轮询互斥，避免弱网下请求堆积；Diff / `<thinking>` / `〔结果〕` 折叠渲染与幂等 `client_cmd_id` 命令下发。
4. **单文件行数治理**
   - 所有新增/自研生产源码文件严格控制在 `<= 800` 行，运行 `python scripts/check-line-limits.py` 门禁验收。

---

## 本地构建与验收命令

Android 10+ 可在“后台控屏 → 主屏录音”中选择播放器。系统授权后，等界面显示正在录音，再打开所选 App 播放整段内容。从 Hermes Twin 或通知栏停止，保存到本机后可播放、导出 WAV 或发起转写。采集按应用 UID 过滤，录音独立于网关连接。若系统撤销授权，已写入的录音以中断状态保存。播放器屏蔽采集时可能只录到静音。

“用 Hermes 转写”使用当前 Hermes 配置的 STT。若使用 Deepgram，可将 `deploy/deepgram-stt.py` 配置为 `stt.providers.deepgram` 的命令后端，命令格式为 `python3 /path/to/deepgram-stt.py --key-file /path/to/private-key {input_path}`。密钥文件留在服务器并仅供 Hermes 服务账户读取。

```powershell
# 1. 代码行数红线检查
python scripts/check-line-limits.py

# 2. Android 单元测试、Debug APK 打包与 Lint（JDK 21 + Android compileSdk 37 / targetSdk 36）
.\gradlew.bat :shared:core:testAndroidHostTest :shared:ui:testAndroidHostTest :androidApp:assembleDebug :androidApp:lintDebug --console=plain
.\gradlew.bat --stop

# 3. 云端 Hermes 插件测试（Python 3.11+）
cd cloud\hermes-phone-twin
python -m pytest -v

# 4. AgentHub ACP 插件测试（Node 22+）
cd ..\hermes-acp-bridge
node --test
```

---

## 上游开源归属（MIT License）

本项目集成、裁减或借鉴了以下优秀开源项目，主权与原始版权归属各自上游仓库：

| 上游仓库 | 许可证 | 负责模块 / 借鉴部分 |
|---|---|---|
| [NousResearch/hermes-agent](https://github.com/NousResearch/hermes-agent) | MIT | 云端 Agent 运行时、插件契约与 `hermes-acp` 协议接口 |
| [Giton22/kyllene](https://github.com/Giton22/kyllene) | MIT | Android 移动端核心壳（WebSocket/RPC、聊天渲染、语音、Push/PhoneTools 框架） |
| [Giton22/hermes-herald-push](https://github.com/Giton22/hermes-herald-push) | MIT | `herald-push/v1` 端到端加密 `ntfy` 推送与手机工具网关插件原型 |
| [kilolonion/agent-vscreen](https://github.com/kilolonion/agent-vscreen) | MIT | Shizuku VirtualDisplay 后台虚拟副屏 `/v2/run` 与 `com.kilon.agentvscreen.action.EVENT` 广播协议对接 |
| [avifenesh/hermes-android-app](https://github.com/avifenesh/hermes-android-app) | MIT | AndroidKeyStore StrongBox/TEE EC P-256 `BiometricPrompt.CryptoObject` 单次使用签名审批设计 |
