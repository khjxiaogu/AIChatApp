# 开发者参考：新增 app 类型（Java）

> **面向开发者**：本篇涉及 Java 代码，供**要新增 app 类型（`type`）**的人参考。
> 只想用配置和提示词做出 app，不需要写代码 —— 看 [`docs/apps/`](../apps/README.md) 那套教程。

---
本篇是给**要写新 app 类型（`type`）的人**看的：继承 `AIApplication`、把 app 挂到注册表、然后按需覆写钩子。
目录结构与文件作用见 [files.md](../apps/files.md)，配置字段见 [configuration.md](../apps/configuration.md)。

> 只想改提示词、不想动代码？那你需要的不是本篇，而是**配置型智能体**（`custom` 类型 +
> `agentedit` 页面运行时配置），见 [配置型智能体](../apps/configuration.md#sec-custom-agent)。

---

## 1. 最小可用 app：5 个抽象方法

`com.khjxiaogu.aiwuxia.apps.AIApplication` 声明了 5 个抽象方法，全部实现才能编译通过：

| 方法 | 何时被调用 | 约定返回 |
|---|---|---|
| `String getName()` | 应用列表（`/applist`）、存档页（`/archiveApplist`）、日志 | **UI 上显示的应用名就是它**（`ApplicationAttributes.getName()` 直接转发到这里）。`meta.json` 的 `name` 只用于"加载门槛"和传给工厂，**不影响显示**——两者不一致是常见困惑来源 |
| `String constructSystem(ApplicationState state)` | 框架内部在需要"纯状态版"系统提示时调用 | 绝大多数 app 直接 `return ""`，真正的系统提示在自己的 `constructSystem(AISession)` 重载里拼 |
| `String getBrief(AISession state)` | 对话显示标题：存档名（`chats.brief`）、导出文件名 | 一句话标题；返回 `null`/空串表示"还没有标题"，调用方应保留已有标题或等标题生成后补上。**不要返回应用名或玩家名**——玩家显示名请用 `state.getUserName()`（配合 `getRoleName`） |
| `String getMemory(AISession state)` | 记忆导出（`/exportMemory`）、记忆页 | 记忆文本，通常 `return state.getLastSummary()` |
| `void provideInitial(AISession state)` | **每次 WebSocket 连上时**都会跑（`WebSocketAISession.onOpen` → `prepareInitialHint`），加载已有存档时 `onLoad` 还会再跑一次 | 初始化阶段与首条提示。**必须用 `stage` 守卫**，否则重连会重复弹窗/重复开局，见 [§3](#sec-lifecycle) |

可选覆写（都有默认空实现）：

| 钩子 | 用途 |
|---|---|
| `void prepareScene(AISession state)` | 准备场景图片数据（要求线程安全、只读），配合 `state.sendSceneContent(...)` |
| `String getRoleName(AISession state, Role role)` | 自定义角色显示名（`Role.ASSISTANT` 换成角色名）；`Role.USER` 请用 `state.getUserName()`，不要拿 `getBrief`（那是对话标题） |
| `CompletableFuture<Boolean> generateVoice(AISession state, String text, String audioId)` | 生成语音，默认返回 `false`（不生成） |
| `boolean supportsVoice()` | 是否声明本应用包含朗读服务；默认 `false`，`talk` 返回 `true`。前端据此展示朗读入口，与语音服务是否在线无关 |
| `void onload(AISession state)` | 默认实现就是 `provideInitial(state)`，一般不用覆写 |
| `String constructBackLog(AISession state)` | 导出/调试用的纯文本历史 |

> ⚠️ **`constructSystem` 有两个同名重载**：抽象的是 `constructSystem(ApplicationState)`，
> 各 app 自己加的便利方法是 `constructSystem(AISession)`（能读 `state.getExtra()` 里的存档级配置）。
> 写新 app 时两个都写：抽象的那个 `return ""`，实际逻辑放 `AISession` 版。

---

## 2. 构造函数：读文件 + 装消息处理器

app 实例在 `AIChatService.reload()` 里由工厂创建一次，**全局共享**（不是每个会话一个），
所以：**构造函数里只读文件、只做不可变初始化，绝不要存会话状态**。

```java
public AICustomMain(File basePath, JsonObject meta) throws IOException {
    super();                                             // ← 必须，基类会装 checkTokenUse
    compactor = new HistoryCompacter(
        FileUtil.readString(new File(basePath, "summary.txt")).replace("\r", ""), "1");
    handlers.add((state, ret) -> { ... });               // ← 注册消息处理器（见 §4）
}
```

- `basePath` 是**应用自己的目录** `save/apps/<appid>`，不是数据根目录。
  要读全局配置（`save/config/*`）请用 `ConfigPaths`，别用 `basePath` 拼。
- 文本文件统一用 `AIApplication.readFile(File)`（会顺手去掉 `\r`）或 `FileUtil.readString`。
- `meta` 是 `meta.json` 解析后的对象，app 私有字段（如 `charaName`）在这里读。
- 文件缺失会让构造函数抛异常 → `reload()` 捕获后打印"AI加载失败"，该 app 直接不出现。
  所以**要么把文件随 app 一起交付，要么显式降级**。

---

<a id="sec-lifecycle"></a>
## 3. 生命周期与阶段

```
createSession/loadSession          工厂已创建好 app 实例
        ↓
WebSocket 连上 → provideInitial(state)        初始化弹窗/首条消息（重连也会跑）
        ↓
WebSocketAISession.onOpen → prepareScene(state) → 下发 status 帧
        ↓
用户输入 → state.handleUserSpeech → app.handleSpeech(state, msg)
        ↓                                    ↓
   commandExec(单线程)            onGenerateStart → handlers 链 → onGenComplete
        ↓
   app.handleSpeech 结束 → state 推 done 帧（前端停止"生成中"）
```

> ⚠️ `provideInitial` 有**两条触发路径**：新建会话时 `onOpen → provideInitialHint`，
> 加载已有存档时再走 `onLoad → onload → provideInitial`。断线重连也会重跑 `onOpen` 那一次。
> 所有内置 app 都用 `if (state.getStage() != STARTED)` 之类的守卫来保证幂等——**你的 app 也必须这么写**，
> 否则重连会重复问候、重复开局、甚至把存档里的开场白又写一遍。

`ApplicationStage`（存档级，随会话持久化）只有三态：

| 阶段 | 含义 |
|---|---|
| `INITIALIZE` | 刚创建，还没开始正式对话 |
| `NAMING` | 需要 AI 给对话起名（框架会调用 app 生成标题） |
| `STARTED` | 正式进行中 |

多数 app 在 `provideInitial` 里直接 `state.setStage(ApplicationStage.STARTED)`；
角色对话类会在首轮里塞开局文本（`prelogue.txt`）再把阶段推到 `STARTED`。

**线程模型**：每个会话有一条**单线程** `commandExec`，`onLoad` / `handleUserSpeech` / 各种
回调都提交到它上面串行执行。这意味着同一会话内不必加锁，但也**不要在里面长时间阻塞**，
否则该会话所有操作都会卡住（LLM 调用本身是流式的，会把线程占住，属预期行为）。

**加载与卸载**：`AIChatService` 把会话缓存在 `uidsockets` 里，连接断开后不立即卸载：

1. 引用（连接、正在生成、后台任务）归零时，`markRelease` 排一个 10 秒计时器
   （`-DsessionReleaseDelayMs` 可调，0 表示立即卸载）；同一会话只保留一个计时器。
2. 计时期间引用恢复（刷新/重连）会取消计时器，继续复用同一个会话对象。
3. 计时到点再复核引用（`ChatIdentity.hasActiveReferences` / `claimRelease`），仍为 0 才 `close()`
   并从 `uidsockets` 移除。

应用层可以监听 `SessionLifecycleListener.onSessionClosed` 释放自己按会话/用户缓存的资源：
例如 `AIWorldMain` 的 `WorldAppRuntime` 按 uid 计引用，最后一个会话卸载时一起卸载世界运行时。

---

## 4. 消息处理链（handlers）

`handleSpeech` 会把消息依次喂给 `handlers` 里的每个 `MessageHandler`：

```java
public interface MessageHandler {
    MessageContents apply(AISession state, MessageContents message) throws Throwable;
}
```

- 返回 `null` → **终止链**（视为本轮结束）；
- 返回消息 → 继续传给下一个 handler；
- handler 抛异常会被基类捕获并打印，**不会**中断其它 handler；
- 基类构造时已把 `checkTokenUse` 放在第 0 位：配额不足/服务不可用时它 `sendNotice` +
  `refillChatBox` 并返回 `null`，链直接结束。**自己写的 handler 不需要再查配额**。

最典型的一条链（`AICustomMain` 的写法）：

```java
// 1) 欢迎/阶段修正
handlers.add((state, ret) -> {
    if (state.getStage() != ApplicationStage.STARTED)
        state.setStage(ApplicationStage.STARTED);
    return ret;
});
// 2) 写用户消息 + 调模型 + 收尾
handlers.add((state, ret) -> {
    try {
        try (HistoryWriteContext write = state.beginWrite(Role.USER)) {
            write.append(ret, true);                        // 第二个参数 = 是否同时进上下文
        }
        try (HistoryWriteContext write = state.beginWrite(Role.ASSISTANT)) {
            sendAndProcessResultStreamed(state, write, constructAIrequest(state));
        }
    } finally {
        // 失败/空回复回滚：把刚写的用户消息撤掉并把内容退回输入框
        if (state.getLast().getRole() == Role.USER) {
            HistoryItem hi = state.removeLast();
            state.refillChatBox(hi.getContextContent());
        }
    }
    state.addDialogRow();                                  // 回合数 +1（影响标题生成、可撤回范围）
    return null;
});
```

`schema` 校验型 app（武侠、TRPG 等）会在 handler 里先要求模型输出 JSON、解析校验、
失败就重问，再把结果落成历史——套路相同，只是中间多了状态计算。

---

## 5. 写入历史：`HistoryWriteContext`

**所有**历史写入都必须通过它拿到的上下文，用 try-with-resources 包住：

```java
try (HistoryWriteContext write = state.beginWrite(Role.ASSISTANT)) {
    write.append(text, true);
}   // close() 时才真正提交；完全空白（正文/上下文/思维链都没写）→ 整条记录被自动撤回
```

| 方法 | 说明 |
|---|---|
| `append(String content, boolean addToContext)` | 追加一段。`addToContext=true` 时这段也作为"上下文内容"发给模型；`false` 表示只用于显示 |
| `appendLine(String content, boolean addToContext)` | 同上，末尾补换行 |
| `append(MessageContent content, boolean addToContext)` | 追加结构化内容（文本/图片/工具调用等） |
| `appendDisplayOnly(String content)` | 只显示、不发给模型（"查看面板"这类系统提示用；上下文会被置空） |
| `setContextContent(String fullContent)` | 直接指定"上下文内容"（与显示内容不同的场景，如绘画页） |
| `appendReasoner(MessageContent content)` | 追加思维链（不会发给模型，只用于展示） |
| `setLastState(ApplicationState)` | 把本条记录对应的状态快照存下来，供「撤回/重新生成」回滚 |
| `setAudioId(String)` | 绑定本条消息的语音 ID |
| `commit()` / `rollback()` | 显式提交 / 硬删除该记录并通知前端移除；`close()` 会自动处理，重复调用是空操作 |

`beginWrite` vs `continueWrite`：

- `beginWrite(role)` —— **新开**一条同角色的记录；
- `continueWrite(role)` —— 在**当前**记录上继续追加（流式分段写入时用）。

历史行数控制（决定"能撤回多远"）：`state.addDialogRow()`、`state.getDialogRow()`、
`state.minDialogRow()`、`state.setDialogRows(n)`、`state.minDialogRows(n)`。
压缩历史后框架会调用 `setDialogRows((int)(history.getContextLimit()-5))` 来收紧可撤回范围。

---

## 6. 调用模型：`AIRequest` / `AIOutput`

```java
Builder b = AIRequest.builder(state)                  // ← 传 state 才会自动带上该会话的模型选择与工具
        .taskType(TaskType.STORY)
        .strength(ReasoningStrength.WEAK)
        .multimodal(MultimodalType.TEXT_ONLY)
        .streamed()                                   // 流式（前端逐字显示）
        .temperature(1.3f)
        .maxTokens(8192);
b.addHistoryItem(Role.SYSTEM, systemPrompt);          // 系统提示
b.addHistoryItem(Role.USER, "额外要求");               // 也可直接塞字符串
for (Iterator<HistoryItem> it = history.validContextIterator(); it.hasNext(); )
    b.addHistoryItem(it.next());                      // 有效上下文（压缩后的历史）
AIOutput resp = LLMConnector.call(b.build());
resp.addUsageListener(state::addUsage);               // ← 计费/用量统计，必须加
```

`Builder` 主要参数：

| 参数 | 取值 | 说明 |
|---|---|---|
| `taskType(...)` | `LOGIC` / `CODE` / `ANALYSIS` / `STORY` | 影响路由到哪类模型 |
| `strength(...)` | `NONE` / `WEAK` / `MEDIUM` / `STRONG` | 推理强度（推理型模型才生效） |
| `format(...)` | `ResponseFormat.TEXT` / `JSON` | 要求模型输出 JSON（结构化 app 必备） |
| `multimodal(...)` | `TEXT_ONLY` / `TEXT_IMAGE` / `TEXT_AUDIO` / `TEXT_VIDEO` / `IMAGE_ONLY` | 输入模态 |
| `modelHint(...)` | 模型标识，如 `deepseek/pro` | 不传则用会话当前模型；指定后忽略 `budget` |
| `budget(double)` | 消费预算倍率，默认 `-1` | 没有模型提示时按预算选提供商（DeepSeek Flash = 1）；`-1` 表示按提供商定义顺序 |
| `stream(boolean)` / `streamed()` | — | 流式开关 |
| `temperature(float)` / `maxTokens(int)` | — | 采样温度与上限 |
| `enableDeepThink()` | — | 开启深度思考 |
| `prefix(String)` | — | 续写前缀 |
| `title(boolean)` / `enableTitle()` | — | 请求会话标题（DeepSeek 官方顺带生成；其它提供商轮末用最便宜模型兜底，有少量用量，建议只在会话第一次请求开启） |
| `toolCallManager(...)` | — | 显式指定工具集；`builder(state)` 已自动取 |
| `storage(...)` | `ObjectStorageProvider` | 对象存储；`builder(state)` 自动取 `state.getObjectStorage()` |

**模型选择顺序**：有 `modelHint` 时先按提示路由（忽略 `budget`）；提示找不到可用提供商时，
若 `budget >= 0`，在支持该请求的提供商中选择 `ModelProvider#budget(request)` 最接近的一个；
否则按提供商的定义顺序取第一个可用的。轻量任务（语音标注、主动回复判定）默认使用
`ModelBudget.MIMO`（Mimo 档位，0.6）。

**附件按对象存储 ID 传递**：历史消息里的 `ImageContent` / `AudioContent` / `VideoContent` 只保存对象存储 ID，
不要自己先换成 public URL 或 base64。模型调用层（`AttachmentResolver`）会用请求上的 `ObjectStorage`：
ID 解析成提供者可访问的地址；输入消息里的 `data:` URL、`http(s)` 链接或本地文件先上传成 ID 再提交。
也可在调用时直接传入：

```java
AIOutput resp = LLMConnector.call(b.build(), tos);
```

不支持图片的提供者会把附件降级为带对象存储 ID 的文本标签，消息内容始终只有 ID。

`AIOutput`（`com.khjxiaogu.aiwuxia.llm.AIOutput`）：

| 成员 | 说明 |
|---|---|
| `MessageReader getContent()` | 正文内容流，逐段 `read()` 成 `MessageContent`（纯文本、图片等），可直接 `write.append(content, true)` 写入历史 |
| `Reader getContentReader()` | 过渡适配器：把正文还原成旧的逐字符/逐行 `Reader`（已有的按字符流处理正文的 app 用这个，行为与旧版一致） |
| `MessageReader getReasoner()` | 思维链流，逐段 `read()` 成 `MessageContent` |
| `String getTitle()` | 官方顺带生成的会话标题；未请求或不支持时为 `null`，流式下通常在轮末才可用 |
| `String getContentText()` | 一次读完全部正文（非流式/摘要场景用） |
| `boolean isEnded()` | 流是否已结束 |
| `void interrupt()` | 中断生成：是否提前结束当前这一轮取决于提供者的计费方式（见下方说明）；工具处理不再发起新轮次 |
| `boolean isInterrupted()` | 是否已被中断（用于区分"模型正常结束"与"用户停止生成"） |
| `addUsageListener(Consumer<UsageIntf<?>>)` | 用量回调；会先补发已累计的用量，再持续接收新用量。接 `state::addUsage` 才会计费 |
| `addUsage(UsageIntf<?>)` | 追加一条用量（模型提供者与工具都调用，用量在输出对象内按列表累计） |
| `List<UsageIntf<?>> getUsages()` | 当前累计用量的只读快照 |
| `ToolResult` 结果内容 | 工具返回给模型的结果，类型为 `MessageContents`，可按顺序包含文本、图片等；默认不展示给用户 |
| `ToolResult` 附件 | 工具返回给用户的图片/音频/视频等附件；`ToolCallManager` 交给会话的 `handleToolAttachments(...)`，由会话写入当前上下文并按需发送 |

**会话标题（官方顺带生成 / 其它提供商兜底）**：请求打开 `title(true)`（或 `enableTitle()`）后：

- DeepSeek 官方：`deepseek-flash` 在请求体带上 `"title":{"enabled":true}`，由模型在回答时顺带返回标题；
  `deepseek-v4-pro` 暂不支持内置工具（标题/搜索/拉取），这类请求改用下面的兜底生成；
- 其它提供商（火山方舟 / Agent Plan、MiMo、SiliconFlow、Grok）以及 pro，由各自的模型管理类
  在主轮次生成完之后才补生成（**不与主回答并发**）：用该系列**最便宜的模型**、**关闭思维链**、
  **JSON 输出**（格式固定为 `{"title":"..."}`）；输入取**最近 2 轮**的用户输入与 AI 正文，
  并拼上本轮刚产出的正文，整段文本放进单条 USER 消息。

调用方都从 `AIOutput#getTitle()` 读取：

```java
AIOutput resp = LLMConnector.call(AIRequest.builder(state).enableTitle().streamed().build());
// 读完整轮输出后再取标题（兜底生成在轮末完成）
String title = resp.getTitle();                       // 可能为 null
if (title == null) title = fallbackTitle(firstUserMessage);   // 自行兜底
```

- 标题**不计费**（官方能力），但官方不保证一定下发（被拒答或出错时可能没有）；
- 官方建议**只在会话第一次请求**开启，拿到标题后就不再开启；何时开启、标题怎么用（展示、落库、
  覆盖已有标题）由调用方决定；
- 兜底生成的那次调用会产生真实用量，会补记到同一个 `AIOutput` 上，计费与统计不会漏；
- 标题不会进入会话历史，也不占用工具调用轮次。

已接入的两处：

- 绘画存档：存档没有标题（`chats.brief` 为空或仍是应用默认名且未被用户改名）时，下一轮生成标题并写回 `chats.brief`；
- QQ 群会话：会话没有标题时，下一轮生成标题并存入会话 `extra` 的 `chatTitle`（群会话没有 `chats` 记录，
  标题不进入模型上下文、历史与摘要）。

**中断（用户停止生成）**：中断的作用范围是"不再继续"，是否截断当前这一轮由提供者的计费方式决定：

- 随分块返回用量的提供者（Volcano、Grok）：**已经收到过用量时允许提前结束**，读到中断就把当前累计的用量
  记进输出再停读，已生成的内容照常写入历史，计费不会因为提前停止而错账；还没收到用量时继续读下去；
- 只在整轮执行完成才返回用量的提供者（DeepSeek、MiMo、SiliconFlow）：**等这一轮跑完**再结束，
  以保证用量完整、计费正确；跑完后内容全部写入历史。

工具处理侧的规则与提供者无关：不再发起新的模型请求；同一批工具里已经开始的调用等它跑完并保留结果，
还没开始的调用统一回写 `ToolCallContext.INTERRUPTED_MESSAGE`（"用户已停止生成。"）。
记录关闭时一定会先等后台思维链写入收尾，中断后补写的工具调用不会丢。

**正文直接写历史**（新写法，回复边产生边进历史、边推给前端）：

```java
observeReasonerWrite(handleReasonerContent(resp, state, write));   // 思维链后台异步写
MessageReader reader = resp.getContent();
MessageContent current;
while ((current = reader.read()) != null)
    write.append(current, true);                                  // 纯文本/图片原样进入本轮记录
```

仍按字符流处理正文的 app 用过渡适配器，读取逻辑不用改：

```java
BufferedReader reader = new BufferedReader(resp.getContentReader());
```

**思维链必须异步读**，用基类给的方法，别自己另起线程：

```java
CompletableFuture<Void> reasoner = handleReasonerContent(resp, state, write); // 边产生边写入
BufferedReader reader = new BufferedReader(resp.getContentReader());
// ... 处理正文 ...
reasoner.join();   // 正文处理完再 join，异常会在这里抛出
```

原因：推理流往往要等整轮（含工具调用）结束才关闭，同步读会把 `commandExec` 的线程一直占住，
正文就只能等推理流结束才被处理。

---

## 7. 历史压缩与"长期记忆"

上下文超限时把早期对话压成摘要（事务式：摘要与主请求并行，轮末统一提交、下一轮生效）：

```java
// 请求已经构建完、尚未发出时触发：选块同步完成，摘要模型在后台跑
Map<String, String> workState = new LinkedHashMap<>(state.getHistoryState());
triggerHistoryCompaction(state, history, limit, min,   // 触发阈值 / 保留下限
    role -> role == Role.USER ? "【你】：" : "",         // 压缩文本的行前缀
    dialog -> {                                        // 后台摘要任务（只读工作副本）
        compacter.compactHistory(state, workState, dialog,
                state.getExtra().get("charaset"), state::addUsage);
        return () -> {                                 // 轮末提交动作：把摘要写回会话
            compacter.applySummaryState(state.getHistoryState(), workState);
            state.setLastSummary(compacter.constructHistory(state.getHistoryState()));
            state.setDialogRows((int) (history.getContextLimit() - 5));
        };
    });
String lastSummary = state.getLastSummary();           // 每轮都作为 SYSTEM 消息塞进请求
```

| 类型 | 作用 |
|---|---|
| `utils.HistoryCompactor` | **静态工具**：`prepare(...)` 同步选块 + 后台摘要并返回事务；`compact(...)` 是同步入口（管理指令用）；遍历有效上下文用 `history.validContextIterator()` |
| `utils.HistoryCompaction` | **压缩事务**：会话在轮末（`handleSpeech` 的 finally）统一提交；摘要失败/超时整份作废，历史零改动 |
| `subagent.HistoryCompacter` | **有状态摘要器**：`new HistoryCompacter(摘要系统提示, 版本号)`，把对话块压成摘要文本，结果存在 `state.getHistoryState()` 里；`applySummaryState(target, work)` 把后台工作副本合并回会话 |

`state.getHistoryState()` 是随存档持久化的 `Map<String,String>`，可以放自己的分级记忆
（各 app 用它存"前情提要""角色记忆"等分节文本）。

压缩触发时框架会在本轮回复的**显示内容**开头放一个 `compact` 内容段（`state.history.message.CompactContent`）：
它**不进入模型上下文**，`toText()` 为空，因此只渲染文本的前端看不到它；想展示的前端按 `type == "compact"`
读 `text` 自行渲染（目前 `painter.html`、`custom.html` 会显示“已压缩历史记录”）。世界演出的导演/演员上下文
（`WorldActorContext`）不经过这里，不会带标记。

---

## 8. 状态与数值（`ApplicationState`）

需要"血量/好感/时间/阶段"这类数值的 app 用 `ApplicationState`：

```java
ApplicationState status = state.getState();
AttributeSet hp = status.getOrCreateInterface("hp");   // 按名取/建一组属性
hp.put("current", "100");
hp.get("current");                                      // "100"（全是字符串）
status.perks.put("buff", "attack+10");
status.extras.add("已完成的支线：初遇");
```

- 一组属性 = 一个 `AttributeSet`（`Map<String,String>` 语义），`ApplicationState.intfs` 保持插入顺序；
- `new ApplicationState(old)` 是**快照拷贝**，配合 `write.setLastState(snapshot)` 实现「撤回/重新生成」时状态一起回滚；
- `state.getExtra()` 是**存档级的 `Map<String,String>`**（字符串！），放配置/计数；
- 校验与约束可复用 `state.status.AttributeValidator`（按规则表校验/裁剪属性）。

---

## 9. 注册到工厂

新 type 必须登记，否则 `meta.json` 里写了也不会被创建：

```java
// apps/AIApplicationRegistry.java 的 static 块
register("trpg", (base, folder, name, meta) -> new AITRPGSceneMain(base, folder, name, meta));
```

工厂签名固定：

```java
public interface AIApplicationFactory {
    AIApplication createInstance(File basePath, File folder, String name, JsonObject meta) throws Throwable;
}
```

| 参数 | 含义 |
|---|---|
| `basePath` | 数据根目录（`save`），用于读全局配置 |
| `folder` | 该应用的目录（`save/apps/<appid>`） |
| `name` | `meta.json` 的 `name` |
| `meta` | `meta.json` 全文 |

`register` 重名会抛 `RuntimeException`；`meta.json` 的 `type` 没注册则抛 `NoSuchElementException`，
现象是启动日志里的"AI加载失败：<appid>"。

---

## 10. 工具调用（MCP）

群聊侧（`NapCatAIConnector`）会给会话挂工具（`SDXLMcp`、`QQMcp`、`FetchMcp`…）。
自己写 app 时加工具的标准姿势：

```java
ToolData t = new ToolData.Builder("get_weather", "查询城市天气")
        // 参数名 → 说明（写进给模型的工具描述）→ 人可读名称（工具审核等界面显示，可省略）
        .putParam("city", "城市名", "城市")
        .toolText((paramsJson, output, manager) -> "晴，26℃")  // 直接返回文本
        .build();
state.registerTool(t);                       // 挂到会话，随后 AIRequest.builder(state) 自动带上
```

- `Tool.run(String params, AIOutput output, ToolCallManager manager)` 收到的是**参数 JSON 字符串**，返回 `CompletableFuture<ToolResult>`；
  只返回文本的工具可以用 `ToolData.Builder.toolText(...)`；需要把图片等放进结果给模型处理时用
  `ToolResult.content(MessageContents)`（例如图片生成工具把图片 Content 插在文本中间），
  需要把图片/音频等返回给用户时用 `ToolResult.of(text, attachments...)` 的附件参数；
- 工具**不再绑定会话**：同一份 `ToolData` 可以在任意会话、任意一次生成中复用；
- 一组需要共享配置/状态的工具实现 `ToolProvider`，用 `state.registerTools(provider)` 注册；
- 异步工具在注册时声明（`async()` 或 `registerTool(tool, true, maxCalls)`），工具先统一等待 1 秒：
  1 秒内完成直接返回真实结果，未完成才创建任务并返回任务 ID，完成时通知会话；同一批多个异步工具共享一个 1 秒窗口；
  子 agent 可用 `ToolCallManager.setDisableAsyncTasks(true)` 统一改为同步等待，确保拿到真实结果后才返回；
  每个 AI 的未完成异步任务上限用 `setMaxPendingAsyncTasks(n)` 设置，同一批工具调用只检查一次；
- 同一批工具调用默认**并发**执行（工具本体在独立线程池上运行，结果仍按模型给出的顺序推送）；
  有前后依赖或用户可见副作用顺序的工具用 `.orderSensitive()` 声明，它是**屏障**：
  启动前等待此前所有同步工具，它（若为同步工具）完成后才启动后续工具；声明为异步的工具只返回任务回执，不被等待；屏障前后的普通工具仍可并发。
  中断时：已经开始的调用会等它跑完并保留结果，还没开始的调用统一回写“用户已停止生成。”；
- 注册工具集的共享次数：`state.registerTools(provider, 10)` 让该工具集内所有工具共享 10 次；
  也可以先注册再 `state.bindTools(10, "tool_a", "tool_b")` 把已有工具绑定为共享组（组 ID 自动递增）；
- 工具产生的用量写入 `output.addUsage(...)`（会话通过 `output.addUsageListener(state::addUsage)` 统一记账）；
  只使用参数的简单工具仍可写单参数 lambda，`ToolData.Builder` 会自动适配；
- 需要会话级行为时使用传入的 `manager`（例如读取本次生成的上下文、下发图片），不要持有 `AISession`；
- 审批流由 `ToolApprovalManager` / `ToolCallApprover` 控制；生产环境建议挂审批，见 `ManagedToolCallApprover`。
  许可方实现可覆盖 `ToolCallApprover#decide(...)`，拒绝时返回 `ToolApprovalResult.deny("原因")`，
  该原因会作为工具结果回传给模型（只返回 `false` 时回退到 `ToolCallManager#getUnapprovedMessage()`）；
  答复方可用 `ToolApprovalRequest#deny("原因")` 附带原因，WebSocket/桌面端/群聊私聊审核均已支持。
  审批界面默认展示的是一段人可读参数文本（`ToolApprovalRequest#getDisplayArguments()`）：
  `putParam` 的第三个参数就是该文本里的参数名，省略时回退为参数名本身；
- 内置联网工具：`FetchMcp` 提供 `web_view` / `moegirl_search`；`DeepseekSearchMcp` 提供 `web_search`
  （DeepSeek 官方 Search API，需要 `-Ddeepseektoken`，未配置时不注册，见 README「网页搜索」一节）。
  **火山方舟**（按量调用与 Agent Plan）使用 OpenAI 兼容的函数工具：请求下发 `tools`，流式响应里的
  `tool_calls` 由客户端执行、结果按 `tool` 消息回写，并支持多轮工具续跑；有工具时提供商内部改用流式请求。
  **DeepSeek `deepseek-flash` 请求不会真正调用这个工具**：提供者会把它换成官方服务端工具 `deepseek_web_search`
  （搜索在服务端完成，客户端不执行工具，也不产生按次用量）；`deepseek-v4-pro` 不使用该优化，它与其它模型、
  以及 DeepSeek 的 JSON 输出 / `prefix` 续写请求一样走 MCP 工具。服务端调用记录保存在 `ServerToolUseContent` 里，
  下一轮原样回传 `server_tool_calls`；不支持内置工具的 `deepseek-v4-pro` 与其它模型一样降级成占位文本。
  **按次计费**的外部接口要等确认成功后再记账：搜索每次成功请求折算 2500 等效 token（0.005 元），
  失败、超时与空结果不记账（见 `DeepseekSearchUsage`）；
- 注意：**内置 app 一个工具都没挂**（`apps/` 里没有 `registerTool` 调用），工具只在群聊侧
  （`NapCatAIConnector` 按 `tools` 清单注册 SDXL/QQ/Fetch/搜索等）和绘画会话里用。

---

## 10.1 通用多媒体 API

`com.khjxiaogu.aiwuxia.multimedia` 把图片/视频/语音统一成“可选附件 + 提示词”的输入和
“附件 + 提示词”的输出：

```java
MultimediaApi api = SDXLAgentMcp.createMultimediaApi(path, tos, lora, charas, false, lock);
// 或 SeedreamMcp.createMultimediaImage(...) / createMultimediaVideo(...)
// 或 LocalVoiceMcp.createMultimediaApi(storage)

MultimediaRequest request = MultimediaRequest.builder("一个女孩在樱花树下")
        .attachments(referenceImages)      // 可选，ImageContent/VideoContent/AudioContent
        .option("duration", "8")           // 可选，实现相关参数（语音用 role / context / guidance）
        .storage(tos)                      // 可选，用于解析/上传附件
        .build();

MultimediaResult result = api.generate(request).join();
if (result.isSuccess()) {
    List<MessageContent> outputs = result.getAttachments();
    String prompt = result.getPrompt();
}
```

- 附件与提示词都由 `MessageContent` / `String` 表达，不绑定具体模型；
- 现有工具方法（`createImage`、`createVideo`、`generateVoice`）保持不变，适配器内部复用它们；
- 调用方暂时不需要改动，后续可逐步把工具调用迁移到这套 API。

### 10.2 Qwen-Image 2.1（ComfyUI）

`com.khjxiaogu.aiwuxia.vision.QwenImageApi` 接入本地 ComfyUI 的 Qwen-Image 2.1：

```java
QwenImageApi qwen = new QwenImageApi("http://127.0.0.1:8188")
        .setResourceLock(resourceLock, 6);       // 与 SDXL 等本地模型共用锁，Qwen 占 6 份

List<QwenImageApi.ImageResult> images = qwen.textToImage("一个银发少女站在屋顶"); // 文生图
qwen.reference(List.of(new QwenImageApi.InputImage(bytes, "ref.png")), "让她穿上图2的衣服");
```

- 支持 `textToImage`、极速草稿 `fast=true`、`edit` 单图改图和 `reference` 最多 10 张参考图；
- MCP 工具只暴露提示词、负面词、画面比例（`16:9/9:16/3:4/4:3/1:1`）和 `fast`；
  步数、CFG、种子、任务结束释放显存均由服务端固定（CFG=1、普通 25 步、极速 8 步、随机种子、始终释放）；
- 普通模式尺寸：16:9=1024×576、9:16=576×1024、3:4=768×1024、4:3=1024×768、1:1=1024×1024；
  极速模式长边 768（16:9=768×432 等）；
- 内部按 README 的工作流节点构造 `/prompt` 图，轮询 `/history` 并下载 `/view`；
- 生成的 `ImageResult.data` 是图片字节，可直接上传对象存储；
- 可选 `ResourceLock`：生成、上传、显存释放都会占用资源并自动释放（Qwen 默认 6 份）；
- `QwenImageMcp` 提供 `qwen_gen_image` / `qwen_edit_image` 两个工具，但**不注册给群聊连接器**；
  其中同步文生图工具会挂到 `SDXLAgent` 的子 agent 工具表，作为“参考底图生成器”使用；
  绘画页（`ui: "painter"`）也会注册同步文生图工具 `qwen_gen_image`，与 SDXL 图片工具共享
  每轮 5 次额度，见 `AIChatService#registerPainterTools`；

### 10.2.1 MiniMax H3 视频（ComfyUI）

`com.khjxiaogu.aiwuxia.vision.H3VideoApi` 与 Qwen 共用同一个 ComfyUI（默认 `8188`），按
`api/graphs/h3-*.json` 的节点图构造视频工作流：

```java
H3VideoApi h3 = new H3VideoApi("http://127.0.0.1:8188")
        .setModelTier(H3VideoApi.ModelTier.NVFP4)   // INT8 / NVFP4，NVFP4 权重 10.86GB
        .setSteps(6)                                // 默认跟随档位：int8=8、NVFP4=6
        .setSparse(true)                            // 稀疏注意力，默认开
        .setAudioEnabled(false)                     // 视频 MCP 全部禁用音频
        .setResourceLock(resourceLock, 0);          // 0 表示：至少 8 份，然后占满剩余；处理器侧两档固定 14 份
List<H3VideoApi.VideoResult> videos = h3.textToVideo("黄昏天台，镜头缓慢推近", 864, 480,
        H3VideoApi.snapFrames(5), H3VideoApi.randomSeed(), true);
h3.video("她转头微笑", 864, 480, 124, seed,
        new H3VideoApi.InputImage(first, "a.png"), null, true);
```

- 宽高必须是 **32** 的倍数；帧数必须是 **17k+5**：`snapFrames(秒)` 按 24fps 换算后向上吸附，
  `normalizeFrames(帧)` 规整已有帧数（5 秒→124 帧、10 秒→243、15 秒→362）；
- 步数默认 8（int8）/ 6（NVFP4），采样 `euler` + `simple`、走 `BasicGuider`，**没有 CFG、也不能加负面词**；
- 默认**不生成音频**：`setAudioEnabled(false)` 时工作流不加载音频 VAE、不做音频解码，输出无声 mp4；
  只有显式打开时才使用 fp32 音频 VAE；
- 默认 90 分钟超时；`/free` 在提交前挂一次性标记，任务结束卸载模型（16GB 卡靠分层卸载跑 19.5GB 权重）；
- 资源锁：int8 / NVFP4 两个档位都固定占用 `INT8_RESOURCE_AMOUNT = NVFP4_RESOURCE_AMOUNT = 14` 份；
  资源锁默认总容量为 14 份，因此 H3 视频任务期间会独占全部资源（其它本地模型全部排队）；
- `downloadVideos` 不依赖具体输出字段名，凡是 history 输出里“含 filename 的对象”都会下载；
  新工作流还会输出首帧/末帧 png（节点 16~19），`runOutput(...)` 返回 `H3Output`
  （`videos` + `firstFrame` / `lastFrame`），`downloadVideos` / `downloadImages` 分别按扩展名过滤；
- 视频截帧：`buildVideoFrame(已上传视频名, batch_index)` 对应 `api/graphs/video-frame.json`，
  `extractFrame(InputImage, batch_index)` / `extractFrameUnlocked(...)` 上传视频并返回
  `ImageResult`；`batch_index=0` 首帧、`-1` 末帧、`-2` 倒数第二帧；
- `com.khjxiaogu.aiwuxia.vision.H3LocalModelHandler`（`model_type=h3`）把请求转成 ComfyUI 调用，
  生成的 mp4 以**原始字节 + `format=mp4`** 回传（连接器再按二进制分块发送）；请求里的 `seconds`
  由处理器再吸附成帧数，`frames` 优先；`action=extract_frame` 时返回 png；请求可带
  `first_video` / `last_video`（视频 Base64），处理器先截帧再作为 H3 的首/尾帧；排队与生成阶段通过
  `ProgressReporter` 上报 `queued` / `running` 与进度；旧版本的 JSON `{"videos":[...]}` 形式仍可解析；
- `com.khjxiaogu.aiwuxia.mcp.H3VideoMcp` 提供两种生成模式和一个截帧工具，生成模式暴露提示词、
  参考图（1 张首帧 / 2 张首尾帧）、参考视频（`video`，1 个取首末帧、2 个取首/末）、
  画面比例（16:9/9:16/1:1/4:3/3:4）和时长：
  - `h3_gen_video`（int8，8 步，1~15 秒，默认 5，画布 864×480 一档）；
  - `h3_gen_anim`（NVFP4，6 步，1~8 秒，默认 3，画布 960×544 一档；基础 640×352 宽高各 +50%）；
  - `video_extract_frame`（`video` + 可选 `frame`，0 首帧、-1 末帧、-2 倒数第二帧，返回图片 id）。
  尺寸、帧数换算、步数、采样、种子、模型、显存释放全部由代码固定。视频生成耗时远超图片，
  工具通过 `LocalModel.require(..., timeoutMs)` 把等待上限放大到 90 分钟，并依赖进度协商在生成
  期间不断续期，避免被默认 5 分钟判超时；
- 计费：生成成功后由 `H3VideoUsage` 按算力时长上报配额，**每 1 小时 = 1,000,000 配额**。
  公式见 `H3VideoUsage` 类注释；`-Dh3DiskMBps` 可校准磁盘读吞吐（默认 1000 MB/s）。

### 10.2.2 H3 视频子 agent

`com.khjxiaogu.aiwuxia.mcp.H3VideoAgentMcp` 与 `SDXLAgentMcp` 同构：对主模型只暴露一个
`h3_video_agent` 工具（参数 `prompt` + 可选 `reference` / `video`），内部跑一个子 agent：

- 内层工具：`h3_gen_video` 与 `h3_gen_anim`（同步版本，`H3VideoMcp.createGenerateTool(tos, false, mode)`）、
  `video_extract_frame`（视频截帧）、`qwen_gen_image`（没有参考图时先出首帧）、`image_recognition`、
  `web_view` / `web_search`、`search_character`；每种视频模式最多生成 2 次；
- 子 agent 最多 6 轮、最多生成 2 次视频、最多生成 2 张首帧，`setDisableAsyncTasks(true)`；
- 聊天进程不持有资源锁：视频排队与显存占用由本地模型服务一侧的 `H3LocalModelHandler` 负责；
- 子 agent 的系统提示词取 `config/h3/agent/{role,charaset,rules}.txt`（都可缺省），缺省时用内置
  “视频导演”提示词，并始终追加“必须等工具真实返回、必须输出视频 id、视频一律无声”的硬性要求；
- 子 agent 内的工具结果只回到子 agent，因此工具会收集内层产生的 `VideoContent`，在子 agent
  结束后作为外层工具附件返回；内层视频的算力用量也会补记到外层 `AIOutput`，不会漏计费；
- 与直接注册 `h3_gen_video` 的区别：主模型不需要懂 H3 提示词写法，也不用自己决定比例/时长，
  适合“给我来一段……”这类模糊需求；确定参数时直接用 `h3video` 技能更省 token。
- 绘画页（`PainterSession`）只注册 `h3_gen_video` / `h3_gen_anim`，**不注册** `h3_video_agent`。
  两件直连工具通过 `AIChatService` 的同步包装使用：强制 `async=false`，并去掉结果附件里的
  `VideoContent`，只把视频 id 文本返回给模型；需要展示视频时由模型调用 `send_video` 显式发送。
  这样绘画页的 H3 视频不会自动写进助手回复，而是在同一轮内完成并结算配额。

同步版本的工具在调用线程里直接执行（不再嵌套线程池任务），避免子 agent 与生成任务同时
占用公共线程池造成并发阻塞。

### 10.2.3 H3 子 agent 真实调用

`H3VideoAgentRunner`（`src/main/java/.../mcp/`）是真实调用入口，不是测试：

- 常量输入提示词和 `target/pic1.png` 参考图；
- 使用真实大模型、真实 `H3VideoAgentMcp`、真实 `h3_gen_video` / `h3_gen_anim`；
- 要求本地模型服务已连上 H3 通道、ComfyUI 与权重可用；
- 对象存储与生产一致（有 TOS 配置时本地 + TOS）。

```powershell
java -Ddeepseektoken=你的key -Dfile.encoding=UTF-8 `
  -cp "target/classes;target/aiwx_lib/*" `
  com.khjxiaogu.aiwuxia.mcp.H3VideoAgentRunner
```

运行后会实际生成视频并打印视频 id。

### 10.3 SVS（歌声转换）

`com.khjxiaogu.aiwuxia.mcp.SvsMcp` 是唯一的 SVS 工具层：输入按项目通用的“链接或文件 id”参数
（`audio`，通过 `putDeferredUrlParam` 声明），登记成 `LocalModelReferences` 附件后，通过
`LocalModelCall.svs`（带附件）交给已接入的 `svs` 本地模型通道，结果音频上传对象存储后作为附件返回。
聊天进程**不直接访问 localemp.py**，也不持有资源锁。

SvsMcp 不设置默认音色、每次请求无状态：`voice` 传角色名，按
`config/svs-voices.json`（`{"角色名":"音频id"}`）解析出实际模型名；配置文件每次调用重新读取。
工具 `list_svs_voices` 列出可用角色（刻意避开 `list_voice_speakers` / `list_characters`）。
`svs_convert` 参数：`audio`（http/https 链接、项目媒体链接或对象存储 id）、`voice`、`pitch`（-24~24）、
`filter_radius`（0~7）、`protect`（0~1）、`do_split`（默认 true）。
`do_split=false` 时不做伴奏分离、不混伴奏；固定使用临时文件，不提供文件名参数。
每次成功生成按输出体积计费：`LocalSVSUsage` 每 0.6 MiB 计 5000 token；
`do_split=false` 时只按输出体积的 1/3 计费。

localemp.py 的实际 HTTP 调用在模型侧完成，分两层：

- `com.khjxiaogu.aiwuxia.vision.SvsApi`：从 `SvsMcp` 抽出的 localemp API 集合，负责拼装
  `url` / `voice` / `reqid` / `pitch` / `filter_radius` / `protect` / `do_split` / `stream`，
  注册本地回调任务并等待回调结果。请求固定带 `stream=true`：新版 localemp 按 SSE 推送
  `stage` / `end` 帧，每帧带 `eta_total_seconds`（从请求开始算的预计总耗时），由本类解析成
  `StageFrame`；旧版会把 `stream` 当未知参数忽略并返回一次性纯文本，按响应的 `Content-Type`
  自动退化到原读取路径；
- `com.khjxiaogu.aiwuxia.vision.SvsLocalModelHandler`：注册到统一管理器的 `svs` 处理器，
  负责资源锁与进度上报，内部调用 `SvsApi`（处理器需与服务器在同一 JVM）。不论音源是外部
  HTTP 链接还是对象 id / data URL，都会先由客户端下载到本地、写入 `save/tts-cache`，并通过
  同进程 `VoiceModelLocalServer` 的 `/aichat/tts/cache?file=...` 公开给 localemp，处理结束
  立即删除；下载发生在进入执行队列之前，不会占用资源锁。每条 stage 帧都用
  `eta_total_seconds` 作为进度协议的 `eta` 重新上报，文案分别为“下载音频 x%”“伴奏分离
  （音频 x 秒）”“人声合成（音频 x 秒）”，因此计划耗时可以在任务中途修正；首个阶段帧到达
  前的初始估计取 `-DsvsEtaMs`（默认 60000 毫秒）。

`svs_convert` 声明为异步工具，MCP 层会立即返回 `task_id`，再用通用 `mcp_task_result`
轮询获取音频。`LocalModelClient` 断线后不再打印错误，按固定间隔无限静默重连。

### 10.4 音乐子 agent

`MusicMcp` 对主模型只暴露 `find_music`、`send_music`：
`find_music` 子 agent 负责在原曲目录和合成目录中查找、搜索、下载及角色歌声合成，
内部注册 `list_music`、`search_local_music`、`search_music`、`download_platform_music`、
`download_url_music`、`sing_local_music` 以及 `SvsMcp`。成功时返回“文件名 + 信息”，
找不到歌曲或失败时只返回“信息”。子 agent 使用 `deepseek/pro`，最多 8 轮工具调用。

目录约定：

- 原曲：`save/music`（已有歌曲也在这里）；
- 合成输出：`save/music/output`；
- `sing_music` / `sing_local_music` 自动写入输出目录；
- `download_platform_music` / `download_url_music` 下载到原曲目录；
- `send_music` 同时查找两个目录；
- 服务端公开 `GET /aichat/music/original?file=...` 与 `/aichat/music/output?file=...`，
  代码用 `-DmusicBaseUrl`（群聊模式默认 `http://127.0.0.1:8998/aichat`）生成给 localemp 的 HTTP 链接。

### 10.5 本地模型通道（传输 / 协议 / 会话 / 模型调用分层）

`LocalModelConnectionService` 进程同时接入两条部署通道：

| 通道 | 地址 | 入口 |
|---|---|---|
| 配置的远端 | `-DlocalModelServer=host:port`，缺省按 `site.json` / `--site-host` | 对外聊天服务器 |
| 本机网关 | `ws://127.0.0.1:8997/aichat/kh$localModelDeploy`（`-DlocalModelPort` 可改） | `NapCatAIConnector` 启动的 `LocalModelGateway` |

**每条通道只建一条连接**，所有模型共用；分层职责：

| 层 | 类 | 职责 |
|---|---|---|
| 传输 | `modelproxy.transport.LocalModelTransport`（SPI）、`WebSocketLocalModelTransport`、`LocalModelTransportFactory` | 只管连接与文本收发。新增协议（TCP 自定义帧、stdio、IPC…）实现接口 + 工厂即可，业务层零改动 |
| 协议 | `modelproxy.protocol.LocalModelProtocol` | 请求 / 响应 / 进度 / 能力集合 / 取消任务报文的字段与编解码，服务端与连接器共用 |
| 会话 | `modelproxy.LocalModelClient` | 一条连接 + “模型类型 → 处理器”表：按请求的 `type` 分发、进度心跳、重连、按类型健康检查 |
| 模型调用 | `vision.SvsApi` / `SvsLocalModelHandler`、`vision.SDXLApi` / `SDXLLocalModelHandler` / `QwenLocalModelHandler` / `H3LocalModelHandler`、`voice.AudioLocalModelHandler` | 只把请求翻译成 SD WebUI / localemp / ComfyUI / TTS 调用；`SDXLApi` 负责 SDXL 的路径、采样器、分区参数与结果还原，`SvsApi` 负责 localemp 的请求拼装与回调等待，服务器只下发 `action` + 语义参数 |
| 请求对象 | `modelproxy.api.LocalModelCall` + `LocalModelCodec` | 统一信封：`type` + `reqid` + 各 API 独立参数对象（`SdxlParams` / `AudioParams` / `SvsParams` / `QwenParams` / `H3Params`，彼此无继承）+ `attachments[]`；服务端只构造对象，客户端只解析对象 |
| 附件 | `LocalModelAttachments` / `AttachmentFetcher` | 附件只登记字节来源、按 `reqid` 作用域保存；客户端在**同一条 WebSocket** 上发 `{"type":"attachment.get",...}`，服务器按 `LMA1` 二进制分块回传；请求结束自动释放，不走 HTTP、不内联 Base64。服务端知道内容哈希时会在附件里带上内容键（`key`，即对象存储 id），供部署侧直接命中磁盘缓存。任务从下发到结束期间附件被固定（pin），**只要任务还在排队/执行就不会因 TTL 过期**；结束后随请求释放，未释放的按兜底 TTL（默认 2 小时，`-DlocalModelAttachmentTtlMinutes` 可调）清理 |
| 部署侧缓存 | `modelproxy.cache.LocalModelFileCache` / `vision.ComfyUploadSupport` | 连接器把成功结果按内容键落盘；拉取输入附件前先查缓存。输出与输入共用 `save/localmodel_cache`，服务端对象 id 与缓存键（内容哈希）是同一份内容，所以“用上次生成的图继续图生图/反推”不需要再传一遍文件。上传 ComfyUI 前再查一次上传记录，同内容只上传一次 |

- 各处理器由 `LocalModelConnectionService.createHandlers()` 统一注册，不再各自建连接；
  `audio` 始终注册：优先把朗读请求转发给主动接入本机的 TTS 客户端（例如 GPT-SoVITS 的
  `localemp.py`，结果由它 `POST /aichat/kh$localModelDeployData` 回调完成），未接入时才调用
  `-DttsUrl` 配置的本机 HTTP TTS；连接建立时只有“本机已有 audio 客户端”或“已配置 `-DttsUrl`”
  才向服务器声明该能力，之后由健康检查（`AudioLocalModelHandler.serviceHealthCheck()`）自动补报/移除；
- **结果文件走二进制分块**：处理器返回原始字节（`png` / `mp4` / `mp3` / `json`），连接器按
  `[LMF1][reqidLen][reqid][formatLen][format][current][total][content]` 的二进制帧发送，
  每块内容体最大 5 MiB（`LocalModelProtocol.DEFAULT_FILE_CHUNK_SIZE`），超过自动分包。
  服务端用 `FileChunkAssembler` 收齐 `1..total` 后才完成任务；`-DlocalModelFileTimeoutMs`
  （默认 60 秒）内没有新分块则任务失败并丢弃已收到的块，连接断开同样丢弃。
  旧的文本 Base64 响应仍然兼容；
- **协议能力标记（`flags`）**：与模型类型分开——`model_type` 说明“能跑什么模型”，
  `flags` 说明“支持协议的哪些可选部分”。连接器在握手 URL 写 `flags=chunked`（可逗号分隔多个），
  或运行期发 `{"type":"capabilities","model_types":[...],"flags":["chunked"]}` 更新；
  `LocalModelProtocol.FLAG_CHUNKED` 表示支持分块/大报文；
- **请求也支持二进制分块**：连接器声明 `chunked` 后，服务器把超过
  `-DlocalModelRequestChunkSize`（默认 1 MiB）的请求拆成 `LMR1` 分块下发，连接器收齐再按普通
  请求处理；`LocalModelHandshaker#supportsChunked(uid, modelType)`（或通用的
  `supportsFlag(uid, modelType, flag)`）可查询“这次会落到哪个连接器、它声明了哪些能力”。
  SDXL 的图生图 / 分区图生图 / 反推提示词把参考图交给连接器：参考图是对象存储 id 时登记为附件
  （连接器按需拉取，见下一条），不是存储 id 的引用才回退链接 / Base64；读图失败时回退链接
  （见 `SDXLMcp#referencePayload`）；
- **部署侧磁盘缓存**：连接器把每个成功结果按内容哈希写入 `save/localmodel_cache/objects/`
  （`-DlocalModelCacheDir` 改目录，`-DlocalModelCacheMb` 改上限，默认 4096 MB，`0` 不限，
  负数或 `-DlocalModelCache=off` 关闭；超出上限按最后访问时间淘汰）。服务端登记附件时带上内容键
  （`AttachmentRef#key`，就是对象存储 id），连接器拉取前先查缓存：命中就直接用本地文件，不再发
  `attachment.get`。因此“用上次生成的图片继续图生图/反推、用上次生成的视频继续配音/截帧”不会再传
  一遍文件；从服务端拉回来的输入附件同样按内容哈希落盘，同一份文件再次出现时可以直接命中。
  H3 的首/尾帧与参考视频、Qwen 的参考图都改成附件（`LocalModelCall.h3/qwen` + `attachments[]`，
  不再内联 Base64）；上传 ComfyUI 前再按“地址 + 子目录 + 内容键”查已上传记录
  （`vision.ComfyUploadSupport`），ComfyUI input 目录里已有同一文件时直接复用、不再上传。
  附件缓存与上传缓存命中/未命中都会打印 `[LocalModelCache]` / `[ComfyUpload]` 日志。
- 进度协商：处理器用 `ProgressReporter` 上报状态，语义固定——`queued` = 正在排队（等待同一处理器的
  执行队列/退避，或等待本地模型资源锁；可带 `queue_eta` 排队预计时长与本任务 `eta`），
  `running` = 请求已经正式下发给对应的本地软件
  （SD WebUI / localemp / ComfyUI / TTS，执行中），另有可选的进度比例和预计总耗时 `eta`。
  连接器在状态/进度**变化时立即上报**；
  与上次成功上报完全相同（状态、进度、ETA、说明都没变）的更新会被丢弃，避免重复报文。
  ETA 由各处理器按请求的 API/动作解析（`LocalModelEta`）：先查 `-D<模型><动作>EtaMs`（例如
  `-DsdxlImg2imgEtaMs`），再回落到原来的 ETA 属性（如 `sdxlEtaMs`、`h3FrameEtaMs`），最后用内置默认值。
  H3 视频生成的“内置默认值”是按计费口径的理论计算时间（`H3VideoUsage.estimateSeconds`：权重加载 +
  文本编码 + 采样 + VAE 解码）乘 1.15 动态算出；SVS 由 localemp 流式 `stage` 帧的
  `eta_total_seconds` 随时更新（见 §10.3）；SDXL 分区绘图（`regional`）的默认估计取普通生图的 2 倍，
  显式 `-DsdxlRegionalEtaMs` 直接生效、不再乘倍率；
  空闲超过一个心跳间隔（`-DlocalModelProgressIntervalMs`，默认 20 秒）时连接器会补一条心跳，防止服务端判超时；
  服务端收到 `progress` 报文后把该任务超时延长到现在 + 3 分钟（`-DlocalModelProgressTimeoutMs`），
  `registerTask` 注册的外部任务同样适用；
- **任务取消**：连接器在能力标记里额外声明 `cancel`（`LocalModelProtocol.FLAG_CANCEL`，和
  `chunked` 一样随握手 URL / `capabilities` 报文下发）。服务器用
  `LocalModel.cancelTask(reqid)`（或按工具 job 的 `LocalModel.cancelTask(sink, reason)`）下发
  `{"type":"cancel","reqid":...}`，连接器**按任务实际实现**决定能否取消并回 `cancel.result`：
  排队/还没开始调用本地模型的任务固定 `refund=1`（全额），已执行的任务交给处理器新增的
  `RequestHandler.cancel(...)` 钩子判断；`success=false` 时任务继续执行、不退款。
  取消成功后等待方以 `LocalModelCancelledException` 结束，`LocalModelClient` 不再回传结果、
  调用记录记为 `cancelled`。MCP 工具调用按 `refund` 比例调
  `McpAccessTokenStore.refundPartial(...)`：已消费的预扣配额仍然扣除，未消费部分退回；
  对外工具是 `mcp_task_cancel`（传 `task_id`，免费、按令牌用户校验任务归属）；
- **停止生成时取消运行中的工具**：用户停止生成（`AIOutput#interrupt`）会触发工具调用上下文
  注册的中断回调：正在执行的 `ToolJob` 逐个交给 `LocalModel.cancelTask(job, ...)` 尽力中止
  本地模型请求，工具调用管理器同时取消全部运行中的后台任务；无法取消的任务仍按原逻辑等它跑完，
  未启动的工具调用结果统一写成“用户已停止生成。”；
- **调用记录（两段式写库）**：`LocalModelClient` 在任务开始时同步插入一条 `running` 记录
  （`LocalModelServiceStore.start`，返回行主键），结束时用同一个主键异步更新为最终状态
  （`ok` / `external` / `error` / `cancelled`）。进程在任务中途崩溃/被杀时，记录停留在 `running`；
  下次打开 `save/localmodel.db` 时统一标记为 `interrupted` 并补上结束时间与说明，管理页显示
  “已中断”。请求级拒绝（管理页禁用、没有处理器）仍直接写一条完整记录；
- 能力集合：连接 URL 的 `model_type` 是初始值，运行期 `LocalModelClient.setModelTypes(...)`（或
  `LocalModelConnectionService.setModelTypes(...)`）发送
  `{"type":"capabilities","model_types":[...]}`，服务器更新连接池并回执；
- 健康检查按类型独立：某类本地服务连续失败只把该类型移出能力集合，连接与其它模型不受影响，
  恢复后自动重新加入；
- 资源锁只在**模型服务**一侧（`LocalModelConnectionService` 持有的 `ResourceLock`），聊天进程的
  MCP 不再加锁。H3 处理器 `H3LocalModelHandler` 的 int8 / NVFP4 两个档位都固定占用 14 份
  （资源锁默认总容量 14 份，等于独占）。资源锁按**任务到达时间**先来先得：队头到达最早，
  到达时间相同按申请先后；
- **插空执行（队头预留）**：队头任务资源不够、正等其它任务释放时，后面的任务可以使用
  「队头就位那一刻的空闲份数」插空执行（非独占申请，按到达时间先后）；队头等待释放的
  预定部分不允许插空，它释放出来的资源只留给队头。预定部分**全部释放**（含冷却）后禁止新的
  插空，已经在跑的插空任务继续跑完，队头需要的份数凑齐后执行——需要全部资源的任务（如 H3）
  即“所有资源释放后才执行”。这样既能让小任务填补大任务等待期间的空隙，又不会把大任务饿死
  （原 `TaskPriority` / `-DlocalModelMaxOvertakes` 已删除）；
- **释放冷却（不做全局串行）**：`ResourceLock` 在任务结束时不会立刻归还资源，而是再额外占用
  `-DlocalModelResourceCooldownMs`（默认 1000 毫秒，0 表示立即归还）后才加回可用量；归还动作
  在后台定时器上执行，不阻塞调用线程。同一个资源上前后两个任务因此至少间隔 1 秒，不同资源的任务
  仍可并行；不是所有服务串行；
- **服务端连接下发与负载均衡**：服务器不再把连接“取出后独占到一个任务结束”。
  `LocalModelChannelBalancer` 统一管理用户池与共享池：每次下发选择“已下发但尚未完成”任务最少的
  连接（待定量相同按最久未使用轮转），下发后连接仍可继续接收其它任务；任务结束只把该连接的待定
  计数减一。因此任务会尽快送达客户端，由客户端的 `BackoffRequestHandler` / `ServiceBackoff`
  负责调用者公平与到达时间排序；服务端只在池里没有任何在线连接时等待（每 5 秒重试）。
- **服务执行队列**：每个处理器由 `BackoffRequestHandler` 包一层（`modelproxy.ServiceBackoff`）：
  同一处理器一次只执行一个任务，同一处理器的两次执行之间至少间隔
  `-DlocalModelServiceDelayMs`（默认 500 毫秒），并可叠加按服务配置的退避冷却
  （上次运行耗时 × 系数，默认 0）。
  **排队按调用者公平 + 到达时间**：每个调用者本轮最多执行一个任务，轮到谁由各自队首任务的
  到达时间决定（先到达的先执行；到达时间相同按入队先后），同一调用者内部严格按到达顺序。
  一个人连续提交多个任务不会把其他人的任务全部堵在后面；一个调用者本轮执行过一次后，
  它剩下的任务“退避”到本轮队尾（其它还没轮到过的调用者先执行），对外仍然只显示“排队中”，
  不暴露退避状态。
  调用者标识由服务器下发（`caller` 字段，随机 12 位十六进制，与真实 uid 无关联，真实 uid 与来源
  不会发给本地模型客户端）。排队期间上报 `queued(queue_eta, eta)`：
  `queue_eta` = 还要等多久才开始（当前间隔/退避剩余 + 按轮转顺序排在前面任务的预计耗时及间隔累计），
  `eta` = 本任务预计耗时（处理器 `RequestHandler.estimateEtaMs(call)` 给出）。MCP 的
  `mcp_task_result` 显示“状态：排队中，排队第 N 位，排队预计：…，任务预计完成：…”。不同服务的任务
  仍可并行，资源争用由资源锁负责。退避系数按服务用系统属性覆盖：`-DlocalModelBackoff=0.5`（全部服务）或
  `-DlocalModelBackoffSdxl` / `Qwen` / `H3` / `Svs` / `Audio`（单服务优先）。启动日志会打印
  实际生效的系数与固定间隔；H3 视频生成 ETA 在理论耗时 × 1.15 之后默认再加 30 秒
  （`-Dh3EtaExtraMs` 可调，只影响预计时间，不影响计费；Foley/截帧/读时长不加）。
- **附件先取完再执行**：带附件的任务在 `BackoffRequestHandler` 中先用后台线程通过
  `AttachmentFetcher` 预取全部附件，附件取完之前不进入执行；预取期间任务仍出现在排队快照里，
  但按队尾处理，其它已就绪任务可以越过它。附件全部取完（或预取失败）后才获得执行权，
  避免下载占用执行队列、拖慢整个节点。
- **异种服务资源冲突按到达时间**：不同模型类型之间没有统一执行队列，由共享 `ResourceLock`
  仲裁。资源锁的等待者带任务到达时间（处理器通过 `ProgressReporter#arrivalTimeMs()` 传给
  `ResourceLock.acquire(...)`），只检查到达最早的申请：资源够就授予，不够时后面的任务不能越过它
  先拿资源；到达时间相同按申请先后。因此多个处理器同时有任务时，先到达的任务先拿资源。
- **节点级排队上报与丢失判定**：本地模型连接器每 `-DlocalModelQueueReportMs`（默认 5000 毫秒，
  最小 1000）向服务器发送一次 `queue_state` 报文，内容是**整个节点**的排队顺序（`queued`，
  不按模型类型分组）与执行中的任务（`running`）。节点队列由连接器合并各服务队列得到：
  每个服务内部保持公平顺序，不同服务之间按队首任务的到达时间决定先后。
  服务器按上报顺序给每个排队任务记一个序号（1 起），随进度事件下发给前端
  （`tool_status` / `task` 帧的 `queue` 字段）并在 MCP 的 `mcp_task_result` 中显示“排队第 N 位”
  ——**只显示当前任务排第几，不下发队列总长度**；开始执行后序号自动清空。服务器只核对
  **最近一次上报为 `queued`** 的任务：任务连续两次既不在排队列表也不在执行列表里，就判定该任务
  在客户端已经丢失，立刻以失败结束（不必等到超时），并尽力向连接器补一条取消；再次出现则清零。
  请求分块还在传输（尚未入队）的任务不参与核对，避免大报文被误判。

`NapCatAIConnector` 注册的 `sdxl` / `sdxl-nsfw` / `sdxl-agent` / `svs` / `qwen` / `h3video` /
`h3video-agent` 工具都走
`LocalModel` 通道（`SDXLMcp.createRemoteLocalModel`、`SvsMcp`、`QwenLocalModelMcp`、
`H3VideoMcp`、`H3VideoAgentMcp`），
不再直接访问上面三个本地 HTTP 服务，也不持有资源锁；模型服务没启动时工具会提示“本地模型服务未连接”。
语音回复仍走 `VoiceModelHandler` → `LocalVoiceApi` → `LocalModel.requireAudio(ModelType.AUDIO)`；
`VoiceModelHandler.init` 会在启动时打印已注册的语音后端与 audio 在线状态，找不到可用的语音模型时
每分钟最多打印一条 `[Voice] 没有可用语音模型…` 诊断。`qwen` / `h3video` / `h3video-agent` 是技能名，
要在 `save/config/agents.json` 之类的 `tools` 里显式启用。

---

## 11. 与前端协作：帧协议
服务端 → 浏览器都是带 `type` 的 JSON 帧，前端由 `save/ai-protocol.js` 统一分发。app 常用的出口：

| API | 前端效果 |
|---|---|
| `state.sendNotice(msg)` | 系统提示条（如"token限额已达到"） |
| `state.refillChatBox(text)` | 把文本填回输入框 |
| `state.requestUserInput(input, prompt, consumer)` | 弹输入框，用户提交后回调 |
| `state.sendSceneContent(type, value)` | 切换立绘/场景图（配合 `prepareScene`） |
| `state.postAudioComplete(id, audioId)` | 给某条消息挂语音 |
| `write.append(...)` / `appendReasoner(...)` | 正文 / 思维链逐段推送 |

完整帧表见 `save/ai-protocol.js` 文件头注释（`status`/`message`/`content`/`remove`/`batch_messages`/
`thinking`/`tool_call`/`audio`/`done`/`scene`/`input`/`toolApproval`/`local_request`/`pong`…）。
`message`/`content`/`batch_messages` 里的 `content` 是结构化内容数组：纯文本是字符串或 `{type:"text",text}`，
图片/视频带 id 与描述，`{type:"compact",text}` 是历史压缩标记（只在显示内容里、不进入模型上下文，
纯文本前端拿到空文本，只有自己处理该类型的前端才展示）。
上行帧同样统一带 `type`：`genVoice{id?,regenerate?}` 可以为历史记录里的任意一条助手消息生成朗读音频
（省略 `id` 表示最新一条，与旧前端兼容；`regenerate=true` 时该条已有音频也重新合成并覆盖，缺省直接回发
已有音频）。合成期间服务端下发 `voicePending{id,pending}`，成功后与自动朗读一样下发 `audio{id,audioId}`，
失败回 `notice`。合成期间会话不会被释放（`canReleaseWhenIdle()`），期间刷新/断线重连会复用同一个会话，
`audio` 帧补发到新连接；成功后先 `flush()` 把 audioId 写进会话存档，再下发 `audio` 帧。
前端页面通过 `?chatid=xxx` 打开，WebSocket 地址由 `aiSiteWsBase() + this.url + "/chatsocket?..."` 拼出；
`aiSiteWsBase()` 使用 `save/site.json` 的 `ws_host`（未配置时与 `host` 相同），网页地址用 `aiSiteHttpBase()`。

---

## 12. 常见坑

| 现象 | 原因与处理 |
|---|---|
| 用户消息没落库 | `beginWrite` 块里什么都没写 → 记录被自动撤回；确认 `append` 至少调用了一次 |
| 回复重复/串轮 | 在 handler 外自己起线程调模型；所有模型调用都应在 `commandExec` 线程内完成 |
| 重连后重复问候/重复开局 | `provideInitial` 没有 `stage` 守卫（它每次连上都会跑） |
| 「撤回」后状态没回滚 | 写记录时没 `write.setLastState(snapshot)`，基类的 `doRevert/doRegen` 只能回滚历史，回滚不了状态 |
| 撤回/重新生成没反应 | `doRevert` 要求 `getDialogRow() > getMinDialogRow()`；另外 Web 端走的是 WS 帧 `revert`/`regen`，**在输入框里打「撤回」两个字没用** |
| 流式正文开头总是空一行 | 正常现象，流式实现会先推空段落，读的时候跳过开头空行 |
| 一句话生成完但前端一直"生成中" | handler 链没有正常结束（抛了未捕获的 `Error`，或阻塞在流读取上） |
| 上下文越来越长、费用暴涨 | 没做历史压缩；在请求构建完之后调 `triggerHistoryCompaction(...)`（`write` 与 `sql` 两个内置 app 就没做，长文写作必然撞上限） |
| 计费为 0 | 忘了 `resp.addUsageListener(state::addUsage)` |
| 显示名和 `meta.json` 里的 `name` 不一致 | 正常：显示名取 `getName()`，`meta.name` 只用于加载门槛 |
| 改完文件不生效 | app 实例是全局单例，构造在启动/`reload()` 时完成，**改提示词要重启或触发 reload** |
| `meta.json` 写了但应用不出现 | `enabled` 为 `false`、缺 `name`、`type` 未注册、或构造函数抛异常（看启动日志） |

