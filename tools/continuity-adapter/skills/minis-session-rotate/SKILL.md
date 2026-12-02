---
name: minis-session-rotate
description: "Minis 90步会话轮换的手动检查适配版。触发：‘开启90步检查’‘检查步数’‘/rotate90’。不是后台计数器；只有助手实际执行 status 才更新可见计数。"
version: 1.0.0
---
# Minis 90 步会话换新

这是受 cry-flu/dsh-session-rotate 启发的独立 Minis 技能，不是 npm 同名包，也不是 DSH 插件直接运行。

## 手动使用方式

用户说 `/rotate90` 或“检查步数”时，立即读取当前会话的真实状态：

1. 执行 `python3 /var/minis/skills/minis-handoff-session/scripts/continuity.py status`。若当前会话尚未登记，先执行 `enroll`，再执行 `status`；不得拿旧会话的 ID 代替当前会话。
2. 只按 `steps_since_enrollment`、`due`、`count_reliable` 报告结果。`due=false` 时说明当前计数及距90步还差多少；计数不可靠时说明原因，不估算补数。
3. `due=true` 且计数可靠时，自动准备并派发交接：必须先写入当前工作检查点摘要，按 handoff 技能完成 prepare、verify、复核 summary，再 dry-run；通过后使用 `dispatch`（不带 `--manual`）派发一次，核对确实投递到新聊天。交付任务ID、检查点路径和触发延迟。若已有任务/冷却/错误则停止，不重试创建。
4. 新聊天会读取摘要并核实源聊天状态；它不会切换当前界面。源会话仍运行时，新会话不得重复执行项目工作。

普通任务中，只有该会话此前明确启用了这项合作式检查，助手才可在阶段边界或约每10个工具轮次执行 `status`。没有自动后台计数；用户没有启用时，不因普通任务擅自登记或轮换。

## 计数和限制

- 固定阈值 **90**。度量是会话历史中**带一个或多个工具调用的 assistant 消息数**；同一消息并行调用多个工具算1步，工具结果不算步，子代理自己的步不计入主会话。
- 从第一次 `enroll` 后开始；不追溯旧对话，不按用户消息数或 token 数代替。
- 这是**合作式检查软阈值**，不是 DSH 的 `step/start` 或真实模型请求步数。没有每请求拦截器；模型没运行 `status` 就不会自行触发。不可对用户宣称后台精确第90步必然切换。
- 不建立定时轮询，不改 SOUL/GLOBAL/provider，不覆盖 Minis 自带压缩，不承诺自动切换当前界面。
- 读取失败、历史截断、基线丢失时不假装计数可靠，更不能据估算触发新聊天。
- `status.pending_bundle` 只表示已有检查点；`dispatch` 返回已有 task 时不得再次创建。冷却10分钟，30分钟最多3次。

检查命令示例：

```sh
python3 /var/minis/skills/minis-handoff-session/scripts/continuity.py status
```

如用户暂停此功能，不再运行合作式检查；已排队任务需用 `minis-scheduled delete --id <真实任务ID>` 取消并据实说明。不删除用户会话或交接包。
