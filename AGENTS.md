# Hermes Twin — 项目开发规范 (AGENTS.md)

本项目是 Tanner 基于开源项目重构的 **云端 Hermes + 手机分身全栈工程**，包含三大部分：
1. **Android 手机分身壳**（`androidApp/`、`shared/{core,designsystem,ui}/`）：基于 `Giton22/kyllene`（MIT）裁减重构，集成 Shizuku 虚拟屏控制（对接 `kilolonion/agent-vscreen` MIT）、Solum 级通知监听与智能日程引擎、StrongBox 生物特征审批（借鉴 `avifenesh/hermes-android-app` MIT）与 AgentHub 双向联动。
2. **云端 Hermes 插件**（`cloud/hermes-phone-twin/`）：基于 `Giton22/hermes-herald-push`（MIT）演进，负责免 GMS 端到端加密 `ntfy` 推送、精简 3 工具 Shizuku 虚拟屏 `/v2/run` 代理（规避 `isError` 误熔断与 2x Token 膨胀）、通知分诊与日程提议、以及 AgentHub 工具联动。
3. **AgentHub ACP 插件**（`cloud/hermes-acp-bridge/`）：将云端 `hermes-acp` 接入 `AgentHub v2.8.9` 的 Runner 权威插件体系。

## 工程红线
- **单文件行数**：所有新增和自研源码文件严格 `<= 800` 行，运行 `python scripts/check-line-limits.py` 验收；上游遗留大文件只降不升。
- **隐私与权限铁律**：通知监听读写权限物理分离（读通知 != 自动建日程）、`local_only` 逐行溯源防历史倒灌、支付/高危命令走硬件生物特征确认。
- **构建与资源清理**：Android 编译环境为本机 JDK 21 + Android compileSdk 37 / targetSdk 36；每次 Gradle 构建收尾必跑 `.\gradlew.bat --stop` 释放守护内存；APK 归档至 `Deliverables/hermes-twin/`。
- **生产红线**：部署插件或代理时严禁随意重启生产机在线 AI 网关；提交、推送、生产部署按授权分步执行。
