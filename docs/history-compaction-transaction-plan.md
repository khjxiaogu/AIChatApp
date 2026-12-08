# 历史记录压缩事务化改造方案

> 状态：**已实施**（2026-12-08），实现与本文档一致，落地映射见 [§12](#12-实现说明已落地)。
> 目标：把历史压缩从“发请求前先等摘要模型”改成“先构建并发出请求，后台并行生成摘要，本轮结束前把**移出上下文 + 写入新摘要**一次性事务提交”。
> 结论：**可行**。请求不再被压缩阻塞；迁移要么整体生效，要么完全不动。

---

## 0. 结论（TL;DR）

| 项目 | 现在的做法 | 改造后 |
|---|---|---|
| 压缩时机 | `constructAIrequest` 里同步压缩，等摘要模型返回 | 请求构建完、发出前触发后台压缩，与请求并行 |
| 请求是否被阻塞 | 是，摘要调用有多长就等多久 | 否，主请求立即发出 |
| 历史迁移 | 摘要成功后立即移出旧条目，失败则抛异常打断本轮 | 后台只生成摘要；**本轮结束前**统一提交事务 |
| 失败处理 | 异常冒泡，本轮回复可能中断 | 事务作废，历史保持原样，本轮回复不受影响 |
| 生效时间 | 当轮立即生效 | 压缩结果**下一轮**生效（本轮用压缩前历史） |

核心原则：**后台只读、只算；所有历史与会话状态的修改集中在本轮收尾处，作为一个事务提交。**

---

## 1. 背景与现状

### 1.1 现有流程

以 [AICharaTalkMain](../src/main/java/com/khjxiaogu/aiwuxia/apps/AICharaTalkMain.java)、[AICustomMain](../src/main/java/com/khjxiaogu/aiwuxia/apps/AICustomMain.java)、[AIGalgameMain](../src/main/java/com/khjxiaogu/aiwuxia/apps/AIGalgameMain.java)、[AIPainterApplication](../src/main/java/com/khjxiaogu/aiwuxia/apps/AIPainterApplication.java)、[AITRPGSceneMain](../src/main/java/com/khjxiaogu/aiwuxia/apps/AITRPGSceneMain.java)、[AIGroupApplication](../src/main/java/com/khjxiaogu/aiwuxia/apps/AIGroupApplication.java)、[AICodexAgentMain](../src/main/java/com/khjxiaogu/aiwuxia/apps/AICodexAgentMain.java) 为代表：

1. 构建请求时调用 [HistoryCompactor.compact(...)](../src/main/java/com/khjxiaogu/aiwuxia/utils/HistoryCompactor.java)：
   - 统计 token、选出要移出的对话块、拼出待摘要文本；
   - **同步**调用摘要模型（`HistoryCompacter.compactHistory` 或各应用的 `makeSummaryrequest`，失败最多重试 10 次）；
   - 成功后立刻隐藏旧条目、写入 `lastSummary` 等状态。
2. 以上全部完成后，主请求才真正发给模型。

因此只要触发压缩，用户就要凭空多等一整轮强推理摘要调用，回复明显变慢。世界演出的 [WorldActorContext.compact(...)](../src/main/java/com/khjxiaogu/aiwuxia/apps/WorldActorContext.java) 是请求之后调用，不阻塞当前回复，但会串行卡住导演/演员的后续请求。

### 1.2 涉及入口

- **聊天类应用**：7 个 `constructAIrequest` 中的压缩调用点；
- **世界演出**：导演与演员上下文的 `WorldActorContext.compact`；
- **管理指令**：“##清理上下文”（[NapCatAIConnector](../src/main/java/com/khjxiaogu/aiwuxia/NapCatAIConnector.java) → `AIGroupApplication.compactHistory`）。

---

## 2. 目标与非目标

### 目标

1. 主请求不再等待摘要模型，压缩与请求并行。
2. 把“移出上下文”和“写入新摘要”绑定为一个事务，只在本轮对话结束前执行。
3. 事务只在摘要成功时提交；摘要失败时历史零改动，本轮回复照常完成。
4. 后台线程不直接修改历史容器与会话状态，避免并发写。
5. 保持现有压缩算法、阈值、提示词、分段规则不变。

### 非目标

- 不改历史存储格式与 `history_search` 对隐藏条目的语义；
- 不改摘要模型的选择逻辑；
- 不改 `AIApplication.handleSpeech` 的轮次生命周期；
- 不改管理指令的对外行为（仍即刻完成清理）。

---

## 3. 核心设计

### 3.1 一轮的时间线

```text
① 构建请求
   完整历史 + 当前（上一版）摘要，不做任何压缩
        │
        ▼
② 触发后台压缩（请求已构建、尚未发送）
   同步：统计 token / 选出待移出块 / 生成待摘要文本
   后台：调用摘要模型（与主请求并行）
   —— 此时不改历史、不写摘要 ——
        │
        ▼
③ 发送请求并流式处理回复
   摘要模型同时在后台运行，不影响回复速度
        │
        ▼
④ 本轮结束前：提交事务
   等待后台摘要完成
   ├─ 成功：移出旧条目 + 写入新摘要（一次性生效）
   └─ 失败：不提交，历史与会话状态保持原样
        │
        ▼
⑤ 结算本轮用量（含压缩用量） → 落盘 → 结束“生成中”
```

### 3.2 三个阶段各自做什么

| 阶段 | 时机 | 做什么 | 不做什么 |
|---|---|---|---|
| **准备** | 请求构建完、发送前 | token 统计、选块、生成待摘要文本、准备待移出清单；启动后台摘要 | 不隐藏条目、不写摘要 |
| **后台** | 与请求并行 | 只读历史/状态快照，调用摘要模型，产出“提交内容” | 不修改历史容器、不写会话状态 |
| **提交** | 本轮结束前（会话线程） | 等待摘要；成功后一次性执行：移出条目 + 写新摘要 | 失败时什么都不改 |

### 3.3 事务的边界与语义

- **事务内容**：待移出上下文的条目清单 + 新摘要（以及各应用随摘要一起更新的历史状态）。
- **原子性**：提交前不改任何状态；提交时先确认摘要成功，再执行迁移；摘要失败则整个事务作废。
- **隔离性**：事务提交前，本轮请求、UI 读取、存档序列化看到的都是旧历史 + 旧摘要；不存在“条目已移出但摘要还没写”的中间状态。
- **顺序**：事务提交 → 用量结算 → 落盘，保证新摘要被持久化。

### 3.4 为什么“准备”阶段保持同步

选块与隐藏决定本轮之后、下一轮之前历史的状态，必须是确定的。把这部分也丢到后台会和请求构建、历史提交、存档序列化抢同一个历史容器；而 `MemoryHistory` 的迭代不是线程安全的。同步部分只是遍历与字符串拼接，毫秒级，不影响“请求不被压缩阻塞”的目标；真正耗时的摘要调用在后台。

---

## 4. 触发点与提交点

| 场景 | 触发时机 | 事务提交时机 |
|---|---|---|
| 聊天类 7 个应用 | 请求构建完、`LLMConnector.call` 之前 | `AIApplication.handleSpeech` 的 finally、`onGenComplete` 之前 |
| Codex 应用 | `constructAIrequest` 之后、`LLMConnector.call` 之前 | 同上 |
| 世界演出（导演/演员） | 各自请求结束、上下文追加完成后 | 回合存盘前（`renderAndWrite` / `finishNaming` 的 `runtime.save()` 之前） |
| 管理指令“##清理上下文” | 指令处理时 | 触发后立即提交 |

---

## 5. 线程与并发约定

1. 摘要使用独立的守护线程池，不占会话命令线程，也不占公共 `ForkJoinPool`。
2. 后台任务只允许：
   - 读取触发时拍下的历史副本/条目引用；
   - 读取会话状态的工作副本；
   - 调用模型。
3. 后台任务**禁止**：改 `validContext`、改 `lastSummary`、改历史条目内容、落盘。
4. 事务提交统一在会话命令线程或回合收尾线程执行，与请求处理、历史提交、存档序列化天然串行。
5. 同一会话可能有多份事务（例如世界演出导演 + 多个演员）；同一上下文的多次压缩串行：开始新事务前先提交该上下文上一份事务。
6. 会话关闭时未完成的事务直接放弃提交，等价于零改动。

---

## 6. 失败与边界情况

| 情况 | 处理 |
|---|---|
| 摘要模型失败 / 重试耗尽 | 事务作废；历史原样保留；记 warning；下一轮重新尝试压缩 |
| 摘要等待超时（可选配置） | 放弃提交，历史原样；不阻塞更久 |
| 本轮请求本身失败 | 压缩针对的是旧历史，与本次回复无关；事务仍可在轮末正常提交，也可按失败策略放弃 |
| 用户撤回/重新生成导致待移出条目已被删除 | 提交时跳过/安全处理，不报错 |
| 本轮结束后仍未等到摘要 | 轮次收尾会等待（可配置上限），这是“结束后等待”的既定行为 |
| 本轮请求携带压缩前历史 | 压缩阈值远低于模型上下文上限，正常不会超限；极端情况下本轮请求更大，这是异步化的既定取舍 |
| 摘要内容基于旧状态 | 后台使用触发时的工作副本生成摘要，提交时按摘要相关键合并，避免覆盖本轮其它状态变更 |

---

## 7. 行为变化

1. **本轮请求**：使用完整历史 + 上一版摘要；本轮不会看到“旧条目已移出”的效果。
2. **压缩生效时间**：迁移结果从下一轮请求开始生效。
3. **失败语义**：摘要失败不再打断本轮回复（旧实现会抛异常），只记录日志。
4. **用量统计**：事务提交发生在用量结算之前，压缩产生的 token 仍计入本轮。
5. **历史检索**：被移出的条目只是“隐藏”，没有被删除，`history_search` / `history_get` 语义不变。
6. **UI 行数/分页**：与原来压缩时机的语义保持一致（在事务提交时按提交前上下文计算）。

---

## 8. 模块改动清单（高层）

| 模块 | 改动 |
|---|---|
| [HistoryCompactor](../src/main/java/com/khjxiaogu/aiwuxia/utils/HistoryCompactor.java) | 压缩入口改为“同步准备 + 后台摘要 + 事务对象”；提供事务提交能力；保留同步清理入口 |
| [AISession](../src/main/java/com/khjxiaogu/aiwuxia/state/session/AISession.java) | 登记本轮待提交事务；提供轮末统一提交入口 |
| [AIApplication](../src/main/java/com/khjxiaogu/aiwuxia/apps/AIApplication.java) | `handleSpeech` 收尾处提交事务，再结算/落盘 |
| 7 个聊天应用 | 压缩代码从 `constructAIrequest` 挪到“请求发出前触发”；请求构建只带历史与旧摘要 |
| [HistoryCompacter](../src/main/java/com/khjxiaogu/aiwuxia/subagent/HistoryCompacter.java) | 增加“按工作副本合并摘要状态”的辅助方法，供事务提交使用；原有 `compactHistory` 逻辑不变 |
| [WorldActorContext](../src/main/java/com/khjxiaogu/aiwuxia/apps/WorldActorContext.java) / [AIWorldMain](../src/main/java/com/khjxiaogu/aiwuxia/apps/AIWorldMain.java) | 世界压缩改为事务；回合/开场存盘前先提交事务 |
| [AIGroupApplication](../src/main/java/com/khjxiaogu/aiwuxia/apps/AIGroupApplication.java) | 管理指令路径立即触发并提交事务 |

---

## 9. 实施顺序

1. 压缩事务基础设施：准备/后台/提交、会话登记与轮末提交。
2. 聊天类应用接入：请求构建去掉压缩，发送前触发。
3. Codex 应用接入。
4. 世界演出接入：导演/演员事务、存盘前提交、同上下文串行。
5. 管理指令接入。
6. 编译验证与调用点走查。

---

## 10. 验收标准

1. 触发压缩的轮次，主请求的发出时间不再包含摘要模型调用耗时。
2. 本轮结束前事务被提交；日志可看到“摘要成功 → 移出 N 条 + 写入新摘要”或“失败 → 零改动”。
3. 摘要失败注入时，历史条目、`lastSummary`、本轮回复均保持正常。
4. 下一轮请求使用裁剪后的历史与新摘要。
5. 世界演出回合存档中包含提交后的摘要状态。
6. 所有原压缩调用点均已改造，管理指令行为不变。
7. `C:\maven\bin\mvn -q -DskipTests package` 编译通过（按项目规则不跑测试）。

---

## 11. 风险与取舍

| 风险 / 取舍 | 说明 |
|---|---|
| 本轮请求更大 | 压缩结果下一轮才生效；阈值通常远低于上下文上限，正常无影响 |
| 轮末可能多等 | 摘要未完成时，本轮收尾会等待；这是“结束后等待”的既定行为，可配置上限 |
| 并发复杂度 | 通过“后台只读 + 收尾统一提交”把并发面收敛到事务对象，避免后台写历史/状态 |
| 世界多次压缩 | 同一上下文连续触发压缩时需串行提交，避免后一份摘要覆盖前一份 |
| 存档一致性 | 事务提交必须在对应存档之前完成，聊天类由 `onGenComplete` 落盘，世界由回合存盘点保证 |

---

## 12. 实现说明（已落地）

### 12.1 代码位置

| 方案模块 | 实现 |
|---|---|
| 压缩事务对象 | 新增 `utils/HistoryCompaction`：持有「待移出条目清单 + 后台摘要 Future」，`commit()` 在会话线程完成“确认摘要成功 → 写新摘要 → 移出旧条目”，`abort()` 放弃。摘要跑在独立守护线程池（`history-compact-*`），不占会话命令线程，也不占 `ForkJoinPool.commonPool` |
| 压缩入口 | `utils/HistoryCompactor#prepare(...)`：同步 token 统计 / 选块 / 拼待摘要文本，然后启动后台摘要并返回事务（未达阈值时返回 `null`）；`#compact(...)`：同步入口，等价于 `prepare` + 立即提交，返回是否提交 |
| 摘要状态合并 | `subagent/HistoryCompacter#applySummaryState(Map target, Map work)`：按摘要键把工作副本合并回会话状态（非导演模式：永久记忆 / 故事脉络 / 约定 / 角色状态 / 持有物品 / 前情提要；导演模式：故事脉络 / 玩家画像），摘要之外的键不受影响 |
| 会话登记与轮末提交 | `state/session/AISession#registerCompaction` / `#commitCompaction`（同上下文串行：新事务前先交上一份）/ `#commitCompactions`（轮末全量）/ `#discardCompactions`（`close()` 时放弃） |
| 轮末提交时机 | `apps/AIApplication#handleSpeech` 的 finally：先 `commitCompactions()`，再 `onGenComplete()`（结算用量 + 落盘） |
| 聊天类应用 | `AIApplication#triggerHistoryCompaction`、`#compacterSummaryTask`；`AICharaTalkMain` / `AICustomMain` / `AIGalgameMain` / `AIPainterApplication` / `AITRPGSceneMain` / `AIGroupApplication` / `AICodexAgentMain` 的 `constructAIrequest` 在请求 `build()` 之后触发压缩 |
| 世界演出 | `WorldActorContext#compact` 改为登记事务，新增 `commitPendingCompaction()` / `discardPendingCompaction()`；`WorldAppRuntime#save()` 开头提交导演与全部演员的事务，`restoreSnapshot()` 放弃被替换上下文里未提交的事务 |
| 管理指令 | `AIGroupApplication#compactHistory` 仍走同步 `HistoryCompactor#compact`：等待摘要后立即生效，对外行为不变 |

### 12.2 配置

- `-DhistoryCompactTimeoutMs=毫秒`：轮末等待摘要的上限，默认 `180000`（3 分钟）；超时视为失败，历史零改动。
- 同步入口（管理指令）不受该上限约束，与旧行为一致地一直等到摘要结束。

### 12.3 日志

统一以 `[历史压缩]` 开头，标签是应用名或 `世界演出-<角色>`：

- 成功：`<标签>：摘要成功，移出 N 条 + 写入新摘要（下一轮请求生效）`
- 失败：`<标签>：摘要失败，本轮不提交，历史保持原样：<异常>`；另有 `等待摘要超时`、`写入新摘要失败`、`无法启动后台摘要` 等分支，都是零改动。

### 12.4 与方案的实现取舍

1. **后台线程的读取范围**：摘要任务会调用 `HistoryCompacter#compactHistory(session, workState, ...)`，其中 `AIRequest.builder(session)` 只读取会话字段（模型标识、对象存储、工具管理器、leading prompt），不写会话；所有状态写入都集中在提交动作里，符合 §5 的“后台只读”。
2. **上一版摘要的来源**：各应用的摘要请求原本在内部读 `state.getLastSummary()`，异步化后那可能是本轮正在被改写的值。因此新增 `makeSummaryrequest(state, previousSummary, dialog)` 重载，由调用方显式传入触发时拍下的上一版摘要；原有二参重载保留给同步入口（管理指令）使用。
3. **同一上下文串行**：`triggerHistoryCompaction` 与 `WorldActorContext#compact` 都在 `prepare` 之前先提交该上下文上一份事务，保证后一份摘要基于“已经提交过前一份”的历史，不会把同一段对话重复塞进摘要。
4. **摘要请求不共用工具管理器**：摘要请求原本与主请求顺序执行，现在两者并行，因此所有摘要请求构造处都改成 `toolCallManager(null)`——既避免两个请求并行共用会话里同一份可变的 `ToolCallManager`，也避免摘要模型误调工具破坏“==分段==”输出格式（摘要只要正文）。

### 12.5 压缩标记（前端可选展示）

触发压缩的轮次，框架会在本轮回复的**显示内容**最前面插入一个压缩标记（`state/history/message/CompactContent`，内容类型 `compact`）：

- **不进入上下文**：只以 `addToContext == false` 写显示内容，`toText()` 为空，`isPlainText()` 为 `false`；请求构建只用上下文内容，摘要文本也只用纯文本段，所以模型和摘要都看不到它。
- **由前端决定是否显示**：它是独立内容类型，只做“内容数组 → 纯文本”的前端（QQ 群、世界页、galgame/trpg/ptrpg 等）拿到的是空文本；
  `save/painter.html` 把它渲染成回复顶部的灰色小胶囊，`save/custom.html` 把它渲染成回复上方的一行标记。其它页面保持原样。
- **插入位置**：`AIApplication#triggerHistoryCompaction` 在确实达到阈值、事务创建成功之后，往当前助手写入上下文追加；没触发压缩、或当前写入不是助手回复时不加。
- **世界演出不带标记**：导演/演员上下文走 `WorldActorContext#compact`，不经过会话写入上下文。
- **语义以“触发”为准**：本轮触发压缩但摘要在轮末失败时，标记仍保留（历史零改动、下一轮会重试），文字只说“已压缩历史记录”，不承诺条数。
- **只有标记不算内容**：模型调用失败、本轮没写出任何正文时，记录按空白记录撤回（`CompactContent.isOnlyMarkers` 在 `SessionWriteContext#close()` 里参与“是否写过内容”的判定），不会留下一条只有提示的空回复，也不会破坏应用原有的“失败时把用户输入退回输入框”逻辑。

