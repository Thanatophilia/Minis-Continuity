# Continuity 开发状态

## 2026-12-02：初始固化

- 已确认上游 GPLv3 及 CONTRIBUTING.md 对 fork、修改、自行构建的明确许可。
- 基于上游 `1a71df0` 建立非官方个人 fork；工作分支 `feature/agent-step-rotation-90`。
- 已归档手动适配技能、脚本及 23 项回归测试。未归档任何真实历史或交接包。
- 上一会话仅进行了宿主源码调查，未有可恢复的宿主改动；本轮从上游基线重新开始。
- 原生模型响应计数、持久化状态机、宿主接入及 CI 正在开发，不应视为已完工。
- 未构建 APK，未安装或修改当前 Minis；未更改账户、模型、提供商或配置。

## 2026-12-02：原生基础状态机

新增 `continuity/AgentStepRotation.kt` 与 `SharedPreferencesAgentStepRotationRepository.kt`：

- 默认关闭；默认阈值 90；开启时捕获已分配请求序号，历史和开启前已在途响应不补计。
- 持久化请求序号分配、成功响应计数、有界事件去重及高水位，支持重启恢复。
- 达阈值只设 pending；安全边界包括队列、工具、子 Agent、userAsk、正常结束状态。
- 确定性后继 ID、PREPARED/CREATED 阶段；创建失败和落盘失败不假装交接成功。
- 34 项原生 JUnit 用例已在 GitHub Actions `46835645860` 使用真正 Kotlin 2.1.0 / JDK 17 编译运行，全部通过。该轮 Python CI 因 Ubuntu 镜像缺少 `rg` 导致 1 项环境错误；已补充安装依赖，待复跑确认。
- 新增 `Continuity regression`：手动适配 Python 测试、独立 Kotlin/真实 Android 接口编译及 JUnit；可手动选择完整宿主 Kotlin 编译（需要真实 Go/rclone 绑定）。
- 本地 JVM 启动受 Android/PRoot 可执行内存限制，`java -version` 和 `java -Xint -version` 均失败；不在本地伪造 JVM 测试成功。
- 此阶段状态机不自行创建/切换聊天，宿主计数接入另行提交。

## 2026-12-02：恢复宿主草稿并接入响应计数

- `76edcd1`：从上一会话原始工具操作恢复未提交宿主草稿，修复菜单重复代码、私有属性访问、重复状态收集及误导性“自动交接”文案。菜单默认关闭，只提供响应计数启停；尚无自动建会话。
- 主循环每次模型调用前分配持久序号，包括关闭期间；开启时捕获在途基线，不补计历史。工具预填充本身不计，之后真实模型调用正常计数。子 Agent 不计；compact/摘要调用不走这两个主循环响应挂点。
- 仅持久化成功且结束原因在严格白名单内的非空文本/工具响应计数。一次并行多工具响应计一次，失败、拒绝、截断、缺失/未知结束原因不计；重试前清除旧结束原因。可选计数错误不阻断普通聊天，取消异常仍向上传播。
- `4de0e64`：覆盖固定 Android setup action 已下架的默认 `tools` 包，使用 `platform-tools`。CI `46839995386` **全部成功**：真实 SDK/NDK 准备、实际 rclone/Tailscale Go 绑定构建、完整 `compileGithubDebugKotlin` 和目标 Gradle 单测均通过。
- 本轮本地手动适配 Python **23/23** 通过，同轮 CI Python 也成功。独立 Kotlin/JUnit **42/42** 通过；真实 Android Gradle `testGithubDebugUnitTest` 的 XML 报告已下载汇总：**42 tests / 0 failures / 0 errors / 0 skipped**（策略15、持久化19、状态/响应门控8）。完整宿主源码（包括 ChatViewModel/Compose）已通过 Kotlin 编译，但该批单测不构成计数挂点的端到端设备验收。
- 没有执行 APK assemble、安装或真机验收，没有更改手机现用 Minis。
- 自动摘要、幂等后继创建、会话设置复制、安全调度门及可见性受控导航仍未接入。下一阶段必须先解决 `CONTINUITY_HOST_NEXT.md` 中的非破坏性插入、异步回调/问答交付竞态及导航所有权，不能把状态机已测试当作闭环完成。

后续结果须记明实际执行的验证，不以源码阅读、提交或纯策略测试代替完整应用测试。
