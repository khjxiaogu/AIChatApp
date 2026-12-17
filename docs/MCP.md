# MCP 客户端 / 服务端与访问令牌

本文说明本程序新增的 MCP（Model Context Protocol）能力：

- **服务端**：把本地 `ToolData` 以标准 MCP 工具形式暴露给外部客户端（HTTP Streamable 传输）；
- **客户端**：连接外部 MCP 服务端（HTTP 或 stdio），把远程工具转换为本地 `ToolData` 注册进会话；
- **访问令牌**：用户自助创建令牌，调用工具时从令牌所属用户的**额外配额（补充配额）**中扣费，并记录消费明细。
  计费方式为**固定调用费 100 + 工具内部产生的费用合计**。

---

## 1. 结构总览

```
外部 MCP 客户端 (Claude / VS Code / 脚本)
        │  Streamable HTTP + Bearer 令牌
        ▼
┌──────────────────────────────────────────────┐
│ /aichat/mcp  McpServerEndpoint               │
│  ├─ 认证：McpAccessTokenStore（SHA-256 摘要） │
│  ├─ 协议：McpServer（initialize/tools/*）     │
│  ├─ 工具：McpToolRegistry ← 本地 ToolData     │
│  └─ 计费：预扣 100 → 执行 → 结算内部用量      │
└──────────────────────────────────────────────┘
        ▲
        │ 同一份 messages.db
        ▼
┌──────────────────────────────────────────────┐
│ 会话 / 应用                                  │
│  └─ McpClientManager ← save/mcp-client.json  │
│       └─ McpHttpClient / McpStdioClient       │
│            └─ McpToolBridge → ToolData        │
└──────────────────────────────────────────────┘
```

代码位置：

| 包 | 作用 |
| --- | --- |
| `com.khjxiaogu.aiwuxia.mcp.protocol` | JSON-RPC 消息、协议版本、错误码 |
| `com.khjxiaogu.aiwuxia.mcp.server` | 工具注册表、MCP 调度、HTTP 端点、令牌与计费 |
| `com.khjxiaogu.aiwuxia.mcp.client` | HTTP/stdio 客户端、ToolData 桥接、配置管理 |

---

## 2. 服务端

### 2.1 挂载与启用

MCP 服务端由 `AIChatService#mcp` 转发到 `/aichat/mcp`（不再在 `AIServerMain` 单独挂载）：

- MCP 端点：`http://<host>:8999/aichat/mcp`
- 令牌管理页：`http://<host>:8999/aichat/mcptoken`（用户标识由外部框架通过 URL 参数注入，页面上不展示）

配置文件 `save/mcp.json`（不存在时使用默认值，服务端默认启用）：

```json
{
  "enabled": true,
  "usageType": "MCP工具",
  "exposeSessionTools": false,
  "toolPrefix": "k_mm_"
}
```

| 字段 | 说明 |
| --- | --- |
| `enabled` | 服务端开关；`false` 时不转发 `/aichat/mcp`，也不初始化令牌存储（客户端不受影响） |
| `usageType` | 写入 `paid_usage_record.usage_type` 的用量类型，默认 `MCP工具` |
| `exposeSessionTools` | 是否把令牌所属用户**在线会话**中的工具一并暴露（默认关闭） |
| `toolPrefix` | 发送给客户端的工具名前缀，默认 `k_mm_`；空串表示不加前缀（也可用 `-DmcpToolPrefix`） |

> 旧配置项 `defaultPrice` 已废弃：调用费固定为 100，不再按工具单独定价。

服务端内置以下工具（不依赖会话状态；对外工具名会加上 `toolPrefix` 前缀，默认 `k_mm_`，
例如 `k_mm_mcp_echo`。前缀来自 `save/mcp.json` 的 `toolPrefix`（或 `-DmcpToolPrefix`），
设为空串可关闭）：

- `mcp_echo`：参数 `text`，原样返回；
- `mcp_server_time`：无参数，返回服务端当前时间；
- `mcp_task_result`：参数 `task_id`（异步工具返回的任务 ID），查询任意异步工具的任务结果
  （任务未完成时返回“状态：排队中/执行中”以及排队预计、任务预计完成、进度）；
- `mcp_task_cancel`：参数 `task_id`（同上），请求取消仍在执行的异步任务。是否成功由任务执行方（本地模型
  客户端）按任务实际实现决定；排队阶段固定全额返还，执行中按执行方给出的返还比例退还本次调用
  预扣的配额，已消费部分仍扣除；
- `mcp_quota`：无参数，仅返回当前额外配额余额，免费；
- `mcp_files`：可选参数 `limit`，列出当前访问令牌用户名下仍在保留期内的文件（上传 + 工具生成产出），
  返回 `file_id`、`short_id`、来源、大小、类型、创建/过期时间与 `url_template` 拼接规则，免费。
  文件上传接口与保留规则见 [2.2.1](#221-文件上传与保留)；
- `mcp_upload_token`：无参数，签发仅用于上传接口的临时令牌（只存内存、6 小时有效、可并存多个、不能调用
  MCP 工具），免费。

除此之外还会注册角色设定查询工具（`list_characters` / `search_characters` /
`get_character_setting`），见 [2.8](#28-角色设定工具)。

> 工单系统（`ticket_*`）**不在**在线 MCP 端点暴露：它是 agent 工具，通过在
> `save/config/agents.json` 的 `tools` 中加入 `ticket`（别名 `ticketmcp`）启用，
> 见 [ticket-system.md](ticket-system.md)。

### 2.2 协议支持

- 传输：**Streamable HTTP**（`POST /aichat/mcp`，返回 `application/json`；客户端 `Accept` 含 `text/event-stream` 时仍返回 JSON）
- 版本协商：`2025-06-18` / `2025-03-26` / `2024-11-05`，客户端提出受支持的版本时原样回显
- 方法：
  - `initialize`、`notifications/initialized`、`ping`
  - `tools/list`（自动生成 `inputSchema`，参数类型均为 `string` 且全部 required）
  - `tools/call`（计费入口）
  - `resources/list`、`resources/templates/list`、`prompts/list` 返回空列表（兼容探测）
  - `logging/setLevel`、`completion/complete` 空实现
  - 未知方法返回 `-32601`；支持 JSON-RPC 批量请求
- 会话：`initialize` 下发 `Mcp-Session-Id`，后续请求可回传；服务端无状态，不强制校验
- `GET /aichat/mcp` 返回 405（不支持服务端主动推送），`DELETE /aichat/mcp` 返回 200（结束会话）
- 异步工具：凡是 `ToolData.async()` 的工具，`tools/call` 都立即返回 `task_id`（任务 ID，仅提交任务的
  用户可用），随后用内置的 `mcp_task_result`（参数 `task_id`）查询结果。已完成的任务结果写入
  SQLite，从任务完成时起保留 24 小时，服务重启后仍可查询。查询可重复进行，不延长有效期。
  单次查询最多等待 20 秒。
  任务 ID 随机生成，与任务本身没有任何关联；**按用户独立**，
  同一用户内唯一、不同用户可以重复，只有提交任务的用户能查到对应任务。
  任务完成时立即结算内部用量，查询只读取结果，因此并发查询不会重复扣费。
  任务未完成时只返回状态：排队中会显示排队预计（按队列里前面所有任务的预计耗时累加）与
  任务预计完成（排队预计 + 本任务预计耗时），执行中会显示进度与任务预计完成。
  如果本地模型服务不在线、异步工具立即返回失败，则不会创建任务，直接返回失败并免基础调用费。
- 20 秒自动转异步：**所有**工具（不只 `async()` 工具）的 `tools/call` 最多等待 20 秒（从收到请求
  开始计）；到时仍未完成就立即转为异步任务、返回 `task_id`，工具在后台继续执行，
  结果与内部用量在任务真正完成时才结算，之后用 `mcp_task_result` 查询。
  内置的 `mcp_task_result` / `mcp_task_cancel` 在服务端直接处理，不参与自动转异步，
  避免把一次查询/取消再转成任务。

### 2.2.1 文件上传与保留

- **临时上传令牌**：调用 MCP 工具 `mcp_upload_token`（免费）签发，返回 `token`、`expires_at`、
  `upload_url`。令牌只保存在内存、6 小时有效、仅用于上传接口，不能调用 MCP 工具；同一用户可并存多个。
- **上传接口**使用 `POST /aichat/mcp/upload`（MultiAgent 为 `{MCP 基址}/upload`）和请求头
  `Authorization: Bearer <临时令牌>`。可以直接发送文件原始字节，也可以用 `multipart/form-data`
  发送单个文件（例如 `curl -F "file=@example.png"`），文件字段名不限。查询参数 `filename` 可指定
  文件名，省略时使用 multipart 文件字段自带的文件名。文件大小上限默认 64 MiB
  （`-DmcpUploadMaxMb` 可调），multipart 请求体可在该上限之外携带最多 1 MiB 的表单开销。
- **保留期**：上传文件和 MCP 本地生成文件默认保留 24 小时（`-DmcpFileRetentionMs` 可调）。
  到期后 `/media` 拒绝访问、`mcp_files` 不再列出，后台清扫在无其它登记引用时尝试删除本地文件。
  本地模型客户端直接上传到对象存储并回传 URL 的产物，保留时间由对应存储桶的生命周期规则决定。
- **返回**（示例）：

  ```json
  {"success":true,"short_id":"<短id>",
   "created_at":1700000000000,"expires_at":1700021600000,
   "note":"返回的 short_id 可直接作为工具参数（url 类参数也接受该 id）。"}
  ```

  `short_id` 可以**直接作为工具参数**（包括声明为 URL 的参数）；下载时用它替换
  `GET /aichat/mcp/media?file_id={file_id}` 里的 `{file_id}`。工具参数里直接填整条
  `/media?file_id=...` 链接也可以：服务端会识别并提取 `file_id`、换成真实对象 id 下发，
  不会再走一次 HTTP 下载。
- **生成产出**：MCP 工具结果里的图片/音频/视频会按调用者登记到同一张文件表（`source=generated`），
  因此 `mcp_files` 会把它们和上传文件一起列出；同一份内容即使被多个用户持有，也会按用户分别登记、
  分别过期。

### 2.2.2 工具名前缀

- 配置：`save/mcp.json` 的 `toolPrefix`（MultiAgent 为 `mcp.toolPrefix`），也可用 `-DmcpToolPrefix`；
  未配置时默认 `k_mm_`，显式空串表示不加前缀。前缀只允许 `A-Z a-z 0-9 . _ -`。
- 发送给客户端的工具名（`tools/list`、管理页 `/tools`、`/status` 的 `staticTools`）统一加上前缀；
  `tools/call` 收到名字后会自动去掉前缀再查内部工具表，未带前缀的旧名字也仍然可用。
- 工具描述/说明里提到其它工具时同样使用带前缀的名字。
- MCP 规范（2025-11-25，SEP-986）允许工具名包含 `.`，长度 1~128；但部分客户端/上游 API 只接受
  `A-Z a-z 0-9 _ -`，遇到这类客户端请在配置里使用下划线前缀（默认已经是 `k_mm_`）。

### 2.3 注册要暴露的工具

任何地方拿到端点后都可以注册 `ToolData`：

```java
McpToolRegistry registry = chatService.getMcpEndpoint().getRegistry();

registry.register(new ToolData.Builder("my_search", "搜索内部资料")
        .putParam("keyword", "关键词", "关键词")   // 第三个参数是人可读名称，仅用于本地审核界面
        .tool((arguments, output, manager) -> {
            // arguments 是 JSON 文本，例如 {"keyword":"xxx"}
            // 工具不绑定会话：需要记账时写 output.addUsage(...)，需要会话上下文时读 manager
            return "结果";
        })
        .build());

// 也可以整批注册一个 MCP 模块（工具不再需要会话参数）
registry.register(FetchMcp.create(tos));
```

也可以挂载**按用户动态返回工具**的来源：

```java
registry.addSource(new McpToolSource() {
    public String getName() { return "my-source"; }
    public Collection<ToolData> getTools(String uid) {
        return toolsOf(uid); // uid 来自访问令牌
    }
});
```

`exposeSessionTools=true` 时，内置会话来源会返回该用户在线 WebSocket 会话里的工具（例如 `web_view`、`image_recognition`）。默认关闭，避免外部调用触发聊天副作用。

工具统一返回 `ToolResult`，职责分两部分：

- **结果内容**（`MessageContents`）：只提供给模型进一步处理，可以按顺序包含文本、图片等；
  例如 `SDXLMcp` 的图片生成工具把生成的图片 Content 插在结果文本中间，而不是放进附件；
- **附件**：用于附加在结果中返回给用户（例如群聊里发图/发语音），由会话统一处理。

服务端还会按令牌所属用户暴露 `AIChatService` 中的 SDXL 图片工具（`image_interrogate`、
`sdxl_gen_image`、`regional_image`、`image_to_image`，以及配置了角色列表时的 `search_character`），
与绘画会话使用同一套按用户绑定的本地模型。

图生图 / 分区图生图 / 反推提示词需要把参考图交给本地模型。参考图是对象存储 id 时，服务器把它
登记成附件（`attachments[]`，带内容键 `key`），由接管该请求的本地模型连接器按需通过
`{"type":"attachment.get",...}` 在同一条 WebSocket 上拉取；连接器的部署侧缓存（`LocalModelFileCache`）
命中同一内容键时直接读本地文件，不再拉取。H3 的首/尾帧与参考视频、Qwen 的参考图使用同一套附件
机制，不再内联 Base64。不是存储 id 的引用（外部链接）仍然按链接下发；浏览器接入页
（`/aichat/painter-local`）不使用附件通道，只会收到 `/aichat/mcp/media?file_id=...` 或
`/painter/image?image_id=...` 链接。

同时注册本地语音工具：

| 工具 | 参数 | 说明 |
| --- | --- | --- |
| `list_voice_speakers` | 无 | 列出本地语音配置中的全部可用说话人（角色名称） |
| `generate_voice` | `role`、`text`；可选 `context`、`guidance` | 用角色名称和话语内容生成语音；内部先经过 `VoiceTagger` 分句与情感标注，再调用本地语音模型。`context`（上下文）与 `guidance`（指导）作为独立字段交给语音 API，只影响标注，不会被朗读 |

**MCP 生成内容统一存储与访问**：

- 所有 MCP 工具生成的图片、语音等内容统一写入 MCP 本地存储（`save/mcp_files`）；
- 对外统一使用一个入口 + 文件 id 参数访问：

```text
GET /aichat/mcp/media?file_id=<文件id>
```

- **分层**：工具结果/链接里的 id 由服务端生成并交给模型；程序内部（历史记录、会话状态、
  工具结果与参数、缓存键）一律使用完整 id。完整 id 自包含，不依赖任何索引；
- 链接里使用的 id 不可逆，靠全局映射表 `save/object_ids.db` 解析（可用 `-DobjectIdIndexDb=路径` 覆盖）；
  撞键时重新哈希，仍撞才加长，兜底退化为原始 id；
- 该映射表与链接 id 同生命周期：`save/object_ids.db` 丢失/被删后，已经发出的链接 id 会解析失败
  （需要在客户端重新拿到 id 或重新上传）；完整 id 不依赖索引，始终可用。
  系统不会扫描对象存储重建索引，行为完全可预测；
- 入口与工具参数**同时接受**服务端发出的 id 与历史遗留写法，旧客户端/旧存档不需要迁移；
  链接 id 在入口解析成完整 id 后，内部一律用完整 id 流转；
- 工具结果里可以放对象存储 id，MCP 服务端会把它以及 `图片id：...`、`<image id=...>` 等多媒体引用
  统一转换为上面的入口链接（链接里的 id 由服务端生成），不再直接返回内部 id，
  也不再区分图片/语音各自的访问路径；
- 图片 id 没有扩展名时，入口会根据文件头自动识别 `Content-Type`。

### 2.4 访问令牌

令牌由用户自助创建，明文只在创建时返回一次，数据库只保存 SHA-256 摘要，因此无法从库里还原明文。

表结构（均创建在 `messages.db`）：

```sql
mcp_access_token(id, uid, name, token_hash, token_prefix,
                 quota_limit, quota_used, call_count, enabled,
                 created_at, expires_at, last_used_at)
mcp_tool_call_log(id, token_id, uid, tool, cost, call_cost, usage_cost,
                  ok, error, request_id, client_ip, duration_ms,
                  result_chars, created_at)
```

- `quota_limit`：单个令牌累计可消耗的额外配额上限，`0` 表示不限制；
- `expires_at`：毫秒时间戳，空表示永不过期；
- `mcp_tool_call_log`：每一次调用（成功与失败）都有记录，包括工具、耗时、结果长度、客户端 IP 与失败原因。
  `call_cost` 为固定调用费（100），`usage_cost` 为工具内部用量折算出的费用，`cost` 为实际扣除的合计；
  调用失败时 `cost` 与 `usage_cost` 为 0（固定费用已退回），`call_cost` 保留名义值。
- 旧库启动时会自动补上 `call_cost` / `usage_cost` 两列；旧版 `mcp_tool_price` 表不再使用。

管理 API：

用户标识（`uid`）只从请求 URL 的查询参数读取，由外部框架在打开页面/发起请求时注入；
**请求体一律不携带用户标识**，只放业务字段。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/aichat/mcp/token?uid=` | 创建令牌，请求体 `{name,quotaLimit,expiresInDays}`，返回一次性明文 |
| `GET` | `/aichat/mcp/token?uid=` | 列出用户的令牌（不含明文） |
| `POST` | `/aichat/mcp/token/revoke?uid=` | 停用令牌，请求体 `{id}` |
| `POST` | `/aichat/mcp/token/delete?uid=` | 删除令牌及其调用记录，请求体 `{id}` |
| `GET` | `/aichat/mcp/usage?uid=&tokenId=&limit=` | 消费记录 + 汇总统计 |
| `GET` | `/aichat/mcp/usage/charts?uid=&days=` | 消费图表聚合：按工具类型 + 按日（默认最近 30 天，最多 365 天） |
| `GET` | `/aichat/mcp/status` | 统计信息 |
| `GET` | `/aichat/mcp/tools?uid=` | 当前暴露的工具列表 |
| `GET` | `/aichat/mcp/media?file_id=` | MCP 生成内容的统一访问入口（图片、语音等） |
| `GET` | `/aichat/mcp/whoami` | 用令牌自检（需要 `Authorization`） |

### 2.5 计费规则

价格单位与配额单位一致（token，等同于“补充配额”）。一次 `tools/call` 的实际费用为：

```text
总费用 = 固定调用费 100 + Σ ceil(工具内部每一笔用量的 getEquivantTokens())
```

固定调用费与工具无关，任何工具每次调用都先扣 100；工具执行期间通过 `output.addUsage(...)`
写入的每一笔用量（额外模型调用、图片/视频生成、搜索、对象存储等）都会在调用结束后按与主流程
补充配额一致的向上取整规则折算并累加。

执行顺序：

1. 校验令牌（启用、未过期）；
2. 条件更新 `user_paid_balance`：`balance = balance - 100 WHERE balance >= 100`。
   余额不足直接返回 JSON-RPC `-32002`，不执行工具；
3. 条件更新令牌 `quota_used`（校验 `quota_limit`）；超限则退回余额并返回 `-32002`；
4. 写入一条 `mcp_tool_call_log`（待完成，`call_cost = 100`）；
5. 执行工具，收集工具内部写入的全部用量；
6. 成功：按内部用量合计补扣费用并累加令牌 `quota_used`，把日志 `cost` 更新为
   “100 + 内部费用”，写入 `daily_usage.paid_used` 与 `paid_usage_record`
   （`usage_type = MCP工具`），记录标记为成功，返回文本结果；
7. 工具明确标记为简单失败（`ToolResult.isSuccess() == false`，例如网络不可达、本地服务不存在）：
   退回固定调用费与对应令牌额度，但工具内部已经产生的用量照常补扣；结果带 `isError: true`，
   日志 `call_cost = 0`、`usage_cost = 内部费用`、`ok = 0`；
8. 工具抛异常等其它失败：退回固定调用费与令牌额度，结果带 `isError: true` 返回给客户端，
   日志 `cost = 0` 并记录失败原因。

因此：

- 扣的是**用户额外配额**（`user_paid_balance`，界面上的“补充配额”），不占用每日免费额度；
- 固定费用在调用前检查余额，内部费用在工具执行完成后按实际发生额结算；因此内部费用可能
  超过调用前的余额或令牌额度（余额可能为负），后续调用需补足后才能继续；
- 用户消费明细会出现在原有的用量统计中；
- 工具抛异常时不扣费；工具主动标记简单失败时只免固定调用费，内部已发生的用量费用仍扣除；
- 并发调用通过条件更新保证固定调用费不会把余额扣成负数。

调用结果的 `_meta` 会返回本次费用明细：

```json
"_meta": { "price": 100, "callPrice": 100, "usagePrice": 0, "charged": 100, "paidBalance": 49000 }
```

`price` 为合计费用，`callPrice` 为固定调用费，`usagePrice` 为工具内部费用，`charged` 为实际扣除，
`paidBalance` 为调用后的额外配额余额。

### 2.6 调用示例

```bash
# 1) 创建令牌（用户标识从 URL 查询参数读取，请求体不带）
curl -X POST 'http://127.0.0.1:8999/aichat/mcp/token?uid=your-uid' \
  -H 'Content-Type: application/json' \
  -d '{"name":"claude","quotaLimit":0,"expiresInDays":30}'

# 2) initialize（响应头会带 Mcp-Session-Id）
curl -X POST http://127.0.0.1:8999/aichat/mcp \
  -H 'Authorization: Bearer mcp_xxxxxxxx' \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{
        "protocolVersion":"2025-06-18","capabilities":{},
        "clientInfo":{"name":"curl","version":"1.0"}}}'

# 3) 列出工具
curl -X POST http://127.0.0.1:8999/aichat/mcp \
  -H 'Authorization: Bearer mcp_xxxxxxxx' \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}'

# 4) 调用工具（固定调用费 100，mcp_echo 无内部用量）
curl -X POST http://127.0.0.1:8999/aichat/mcp \
  -H 'Authorization: Bearer mcp_xxxxxxxx' \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{
        "name":"mcp_echo","arguments":{"text":"hello"}}}'
```

工具调用结果：

```json
{
  "jsonrpc": "2.0",
  "id": 3,
  "result": {
    "content": [{ "type": "text", "text": "hello" }],
    "_meta": { "price": 100, "callPrice": 100, "usagePrice": 0, "charged": 100, "paidBalance": 49000 }
  }
}
```

### 2.7 令牌管理页

浏览器打开：

```
http://127.0.0.1:8999/aichat/mcptoken
```

页面不展示、也不手工填写用户标识：外部框架打开页面时通过 URL 参数注入身份，
页面把该 URL 参数原样转发到管理接口（请求体不携带），服务端只从请求 URL 读取。
页面支持创建令牌（明文复制一次）、查看额度/调用次数/过期时间、停用或删除、查看消费记录，
并给出客户端配置示例。页面文件为 `save/mcptoken.html`。

### 2.7.1 MultiAgent 的独立 MCP 端点

多 agent 架构可以在 `save/config/multi.json` 的 `mcp` 段额外启动一个独立端点（默认
`http://<host>:8996/mcp`），与网页的 `/aichat/mcp` 分开：

- 每个令牌对应该令牌所属私聊用户（QQ 号 / openid），`tools/list` 返回这个用户私聊 agent 的
  非 `sessionOnly` 工具（文档库 `doc_*`、工单 `ticket_*` 会包含；`send_image`、
  `send_emoji_image`、`send_video` 不包含）。
- 令牌存在 `save/multi/mcp.db`，使用免费模式，不读写网页的 `user_paid_balance`、
  `paid_usage_record` 等计费表。
- 只通过 MCP 工具 `mcp_token_create` / `mcp_token_delete` 管理令牌，**不提供管理页面**：
  `/token`、`/usage`、`/usage/charts`、`/status`、`/tools`、`/whoami` 一律 404，只保留 `/media`。
- 详细配置和客户端示例见 [multi-agent.md](multi-agent.md) 的「MCP 服务端」。

### 2.8 角色设定工具

服务端启动时还会注册一组只读的「角色设定」工具，数据来自人类可读的索引文件
`character-list.txt`（不再读取 `charaset.txt`）。索引文件同时承担“角色列表”和“角色设定数据”
两个职责，每次调用时重新读取，修改后立即生效。

文件位置：新位置 `save/config/sdxl/agent/`，兼容旧位置 `save/painteragent/`。

| 工具 | 参数 | 说明 |
| --- | --- | --- |
| `list_characters` | 无 | 列出全部作品与角色（含别名） |
| `search_characters` | `query` | 按角色名、别名（简称/拼音/外号）或作品名模糊搜索 |
| `get_character_setting` | `character`、`work` | 取角色完整设定，并附所属作品的公共设定；同名角色用 `work` 区分 |

索引文件格式：

```text
[work] 雪之本境

[character] 江城雪
别名：城雪, chengxue
性别：女
年龄：18
身高：168
设定：手无缚鸡之力，独自很难存活。
身份：校花、江庭雪之姐
外貌：留着通透亮粉色的顺滑长直发……
常服：内搭黑色高领打底衫……
角色提示词：chengxue,red eyes,pink hair,hair ornament,hairclip
服装提示词：chengxuefu,pleated skirt,shoes,……
```

- `[work]` 开始作品，`[public]` 开始该作品的公共设定（可省略），`[character]` 开始角色；
- 其余普通行按原文保存并返回，建议统一写成 `字段：值`；
- `别名：` 行只用于模糊搜索，不会出现在设定正文里；
- 查询角色时自动附带所属作品的 `[public]` 内容；
- 同一角色名出现在多部作品时（如「归海枫」同时在《雾之本境》《雪之本境》），
  用 `work` 指定作品。

调用示例（JSON-RPC）：

```json
{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{
  "name":"get_character_setting",
  "arguments":{"character":"枫茜","work":""}}}
```

绘画会话（`PainterSession`）默认已注册这组工具；其它会话也可以手动注册：

```java
session.registerTools(CharacterSettingMcp.create(dataFolder));
```

### 2.9 记录检索工具

上下文压缩（`HistoryCompactor`）会把旧对话总结进摘要，然后用
`history.setValidContext(item, false)` 把这些记录标记为**无效上下文**：它们不再发给模型，
但仍完整保存在历史里（与真正被撤回、`isDeleted() == true` 的记录不同）。
`HistorySearchMcp` 提供两个只读工具，专门找回这些“掉出上下文但还没删”的旧记录：

| 工具 | 参数 | 说明 |
| --- | --- | --- |
| `history_search` | `keyword`、`max_results`、`page`、`role` | 只在**未删除且已从上下文隐藏**（`should_send=0 AND deleted=0`）的记录里**按从新到旧**搜索，返回 `#id`、角色、命中字段（正文/上下文/思维链）与片段；结果也按这个顺序给出，用 `page` 翻到更旧的匹配 |
| `history_get` | `id`、`include_reasoning`、`max_chars` | 按 id 读取记录全文（正文 + 上下文内容）；`include_reasoning=true` 时附带思维链 |

约定：

- 搜索关键字不区分大小写，多个中英文/同义词用 `|` 分隔（如 `生日|birthday`）；
  `max_results` 默认 5、最多 50，`page` 从 1 开始、默认 1（每页 `max_results` 条，
  第一页永远是最新的匹配），`role` 可填 `user` / `assistant` / `tool`，省略为全部；
- **只检索 `user` / `assistant` / `tool` 三种角色的记录**：`system`（系统提示）、
  `application`（应用状态）这类内部记录既不出现在搜索结果里，也不能用 `history_get` 按 id 读出；
- **已删除的记录既不会被搜到，也不能用 `history_get` 读出**；仍在上下文中的记录不参与搜索，
  但知道 id 时可以用 `history_get` 读取；
- 前端显示：`history_search` 的调用卡片显示**关键词与页码**，`history_get` 显示要读取的**消息 id**
  （即历史记录 id，与结果里的 `#id` 一致）；
- 正文与上下文内容不同时（例如流式写入时冻结的上下文快照），`history_get` 会分两段返回；
- 思维链默认不返回；记录里有思维链时会提示，传 `include_reasoning=true` 即可一起读取；
- `max_chars` 默认不限制，只用于防止整条超长记录撑爆工具结果；
- 两个工具只读、不产生用量。名字以 `history_` 开头，因此和 `doc_` / `kb_` 一样
  不占“工具调用轮次上限”。

这组工具只注册到**本来就会启用工具**的会话，不会给所有会话自动加上：

- 绘画会话：`AIChatService#registerPainterTools`（`PainterSession` 构造时调用）；
- QQ 群聊/私聊、多 agent、codex 等：`NapCatAIConnector#registerSkills`
  （多 agent 继承同一入口，codex 应用也依赖这里注册的 `codex_*` 工具）；
- 普通 Web 聊天等原本没有启用工具的会话保持原样，不注册这两个工具。

工具绑定该会话自己的历史，所以 AI 在压缩发生后仍能按关键字回忆旧内容。外部 MCP 客户端只有在
`save/mcp.json` 打开 `exposeSessionTools=true` 时才能看到它们（工具绑定令牌所属用户的在线会话，见 2.1）。

调用示例（JSON-RPC）：

```json
{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{
  "name":"history_search",
  "arguments":{"keyword":"生日|birthday","role":"user","max_results":"10","page":"1"}}}
```

```json
{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{
  "name":"history_get",
  "arguments":{"id":"128","include_reasoning":"true"}}}
```

---

## 3. 客户端

### 3.1 配置

配置文件 `save/mcp-client.json`（不存在时不启用，不影响启动）：

```json
{
  "servers": [
    {
      "name": "local",
      "type": "http",
      "url": "http://127.0.0.1:8999/aichat/mcp",
      "token": "mcp_xxxxxxxx",
      "prefix": "wx_",
      "connectTimeoutMs": 10000,
      "readTimeoutMs": 60000
    },
    {
      "name": "filesystem",
      "type": "stdio",
      "command": ["npx", "-y", "@modelcontextprotocol/server-filesystem", "D:\\data"],
      "env": { "npm_config_cache": "D:\\cache" },
      "cwd": "D:\\data",
      "prefix": "fs_",
      "timeoutMs": 60000
    }
  ]
}
```

| 字段 | 适用 | 说明 |
| --- | --- | --- |
| `name` | 全部 | 客户端名称，用于日志与默认前缀 |
| `type` | 全部 | `http`（默认）或 `stdio` |
| `enabled` | 全部 | 默认 `true` |
| `prefix` | 全部 | 工具名前缀，默认 `name + "_"` |
| `url` / `token` / `headers` | http | 端点、Bearer 令牌、附加请求头 |
| `command` / `env` / `cwd` | stdio | 启动命令（数组）、环境变量、工作目录 |
| `connectTimeoutMs` / `readTimeoutMs` | http | 超时，默认 10s / 60s |
| `timeoutMs` | stdio | 单次请求超时，默认 60s |

### 3.2 工作方式

`AIChatService` 启动时在后台线程连接所有服务端：

1. `initialize` 握手（协商版本、发送 `notifications/initialized`）；
2. `tools/list` 拉取工具（自动跟随分页游标）；
3. `McpToolBridge` 把每个远程工具转换为 `ToolData`：名称加前缀并清洗、参数说明取自 `inputSchema`；
4. 汇总后注册到 Web 聊天会话（当前在线会话与之后新建/加载的会话都会带上这些工具）。

> 群聊机器人等独立创建、不经过 `AIChatService#loadSession` 的会话不会自动注册，
> 需要时可在自己的初始化代码里调用 `state.registerTools(chatService.getMcpClientManager().getTools())`。

工具调用时，本地 `ToolData#tool.run` 把 JSON 文本参数解析为对象，调用远程 `tools/call`，
把返回的文本内容作为工具结果；远程报错时返回带 `MCP工具调用失败：` 的文本，不会中断对话。

连接失败只写日志（`simpleLogger` 标签 `MCP客户端`），不影响主服务；单个服务端失败不影响其他服务端。

### 3.3 代码内使用

```java
McpHttpClient client = new McpHttpClient("remote", "http://127.0.0.1:8999/aichat/mcp", token, null, 10000, 60000);
client.initialize();
List<ToolData> tools = McpToolBridge.toTools(client, "wx_");
session.registerTools(tools);          // AI 即可调用
String text = client.callTool("mcp_echo", new JsonObject());
```

`McpClientManager` 也提供 `reload()` 重新连接、`getTools()` 取当前快照、`addChangeListener()` 监听变化。

---

## 4. 安全与部署建议

- 令牌明文只返回一次，数据库只存 SHA-256；泄露后可在管理页停用或删除。
- 令牌权限等于所属用户：会扣除该用户的额外配额，并可调用该用户可见的工具。
- 管理 API（`/aichat/mcp/token` 等）与本项目其他接口一样**不做登录校验**：
  身份只认请求 URL 中的用户标识，且该参数由外部框架注入，请求体不作为身份来源。
  对外部署时请：
  - 把 `/aichat/mcp/token`、`/aichat/mcp/usage` 等管理路径限制为内网/本机；
  - 或只监听 `127.0.0.1`，由反向代理转发、注入 URL 参数并添加鉴权；
  - 生产环境使用 HTTPS（令牌以 Bearer 明文传输）。
- 建议为对外令牌设置 `quotaLimit` 与有效期，降低泄露风险。

---

## 5. 已知限制

- 服务端只实现 Streamable HTTP 的 POST 通道，不支持旧版 HTTP+SSE 的 `GET /sse` 长连接；
- `ToolData` 的参数模型只有“字符串参数 + 全部必填”，因此 MCP 工具的 `inputSchema` 会被简化；
- `exposeSessionTools` 默认关闭；即使开启，也只覆盖 WebSocket 聊天会话，且可能带来副作用（如发图、发消息）；
- 工具内部费用无法在调用前预知：固定调用费在调用前校验余额，内部费用只能等工具执行完成后按实际用量补扣，
  因此内部费用可能超过调用前的余额或令牌额度；
- 旧的单工具价格表 `mcp_tool_price` 与 `/aichat/mcp/price` 接口已不再使用，计费统一为“固定 100 + 内部用量”；
- 客户端工具自动注册到 Web 聊天会话，群聊机器人等独立会话需手动注册（见 3.2）；
- 客户端只在启动时连接一次，修改 `mcp-client.json` 后需重启；代码内可调用 `getMcpClientManager().reload()` 热重载；
- `paid_usage_record` 与 `daily_usage` 依赖主服务已建表；独立使用本模块时需自行准备这两张表。

---

## 6. 验证

`mvn clean package` 可编译。已通过两组临时端到端测试（未提交进仓库）：

- 服务端 + HTTP/stdio 客户端 + 令牌 + 计费断言：初始化/列表/调用、固定 100 调用费、
  工具内部用量合计、管理 API、令牌额度、余额不足、失败退款、吊销、批量请求、stdio 客户端、ToolData 桥接；
- `AIChatService` 集成测试：`/aichat/mcp` 由服务内方法转发、令牌扣费写入主库、管理 API 可达。

另外，`src/test/java/com/khjxiaogu/aiwuxia/mcp/HistorySearchMcpTest.java`（`main` 直接运行）
覆盖记录检索：只搜未删除且隐藏的记录、按 id 读全文、思维链开关、已删除/不存在 id 的拒绝，
以及 `SqliteHistory` 关闭重开后仍能按 `should_send/deleted` 检索并读出思维链。
