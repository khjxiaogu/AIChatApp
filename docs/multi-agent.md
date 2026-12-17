# 多 agent 架构

在聊天控制器 `NapCatAIConnector` 之上做的一层路由：一个公屏总览 agent（按公开群）+ 每个私聊用户一个私人 agent。
公屏和私聊都走“显式发送”工具，正文不会自动发出。控制器通过 `ChatAdapter` 适配不同平台，
因此本架构同时支持 NapCat（QQ 数字账号）和 QQ 官方机器人（`openid`），差异见下方“平台支持”。

## 路由规则

| 输入 | 处理 |
|---|---|
| 配置里的公开群消息 | 追加到**所有 agent** 的缓冲区；有 `persona` 的会话先交给对应人格，由人格决定是否/如何用 `send_group` 回复 |
| 配置里的私聊用户消息 | 有 `persona` 时先交给该用户的人格；人格用 `send_private` 回复，或调用 `message_agent` 交给原 agent |
| 未被配置接管的私聊 | 按 `send_private` / `handover_private` 留下的路由或 `privateWhitelist` 兜底触发（10 秒防抖）；有人格时同样投给人格 |
| 未配置的群消息 | 交回 `NapCatAIConnector` 的公屏逻辑（不会进入多 agent 路由） |

> 没有配置 `persona` 的会话保持原来的直收直发：用户消息直接给 agent，agent 的 `send_*` 直接发给用户。

> 私聊接管（路由表、白名单、防抖、`send_private` / `handover_private` 工具）只在本架构里存在；
> `NapCatAIConnector` 本身只做公屏，私聊消息只用于审批与询问答复。

- 公屏 agent 每个公开群一个，但会看到**所有公开群**的公屏内容，用于总览。
- 私人 agent 每个用户一个独立会话；也能看到全部公屏内容，但看不到其他用户的私聊。
- 私人 agent 默认审核人 = 对应用户；公屏 agent 默认审核人 = 配置的 `adminId`。

## 平台支持

| 平台 | `botId` | 公屏 `groupId` | 私聊 `userId` / `adminId` | 备注 |
|---|---|---|---|---|
| NapCat / OneBot | 机器人 QQ 号 | QQ 群号 | QQ 号 | 可收到群内全部消息 |
| QQ 官方机器人 | `AppID` | `group_openid` | `user_openid` | 默认只收到 `@机器人` 消息；公屏总览需要平台开通“接收所有消息”（`GROUP_MESSAGE_CREATE`） |

- 官方模式下 `groupId` 和 `userId` 都是**每个 AppID 独立**的 `openid`，换机器人要重取。
- 官方模式建议一个 AppID 只跑一份多 agent 实例；不同实例用各自 `save/` 工作目录。
- 官方 C2C 私聊被动回复窗口 60 分钟、每条消息最多 4 次；超出后按主动消息发送。
- Codex 审批同样按字符串账号匹配：NapCat 填 QQ 号，官方机器人填 `user_openid`；`codex_review_approval` 的 `reviewer` 也接受 openid。其余工具（fetch/multimodal/music/cron 等）不受影响。

## 配置

`save/config/multi.json`：

```json
{
  "enabled": true,
  "botId": "123456",
  "app": "frostedheartirc",
  "promptDir": "multi-prompts",
  "defaultTools": ["fetch", "multimodal", "qq", "knowledge"],
  "defaultCodex": {
    "cwd": "D:\\projects\\frostedheart-newdev",
    "sandbox": "workspace-write",
    "approval": "ask",
    "networkAccess": true,
    "project": "Frostedheart",
    "experimental": true
  },
  "publicSessions": [
    {
      "groupId": "789012",
      "enabled": true,
      "adminId": ["345678"],
      "extraTools": ["codex"],
      "docLibrary": { "id": "default", "write": true, "listen": ["*"], "wakeOnNotify": true },
      "ticket": { "libraryId": "tickets", "wakeOnNotify": true }
    }
  ],
  "privateSessions": [
    {
      "userId": "345678",
      "enabled": true,
      "extraTools": ["codex"],
      "codex": { "cwd": "D:\\projects\\my-project", "model": "gpt-5.5", "effort": "high" },
      "promptFile": "users/345678.txt"
    }
  ],
  "napcatUrl": "ws://127.0.0.1:3001",
  "napcatToken": "",
  "qqbotAppId": "",
  "qqbotSecret": "",
  "mcp": {
    "enabled": true,
    "port": 8996,
    "path": "/mcp",
    "publicUrl": "https://example.com/mcp"
  }
}
```

> 二选一：填 `napcatUrl`/`napcatToken` 走 NapCat；填 `qqbotAppId`/`qqbotSecret` 走 QQ 官方机器人。
> 也可以不写，改用启动参数 `-Dnapcat_url`/`-Dnapcat_token` 或 `-Dqqbot_appid`/`-Dqqbot_secret`。

| 字段 | 说明 |
|---|---|
| `botId` | 机器人自身 id |
| `app` | 复用现有 app 目录名（`save/apps/<app>` 且必须有 `meta.json`），例如 `frostedheartirc`、`fengxiirc`；不会自动创建新类型 |
| `promptDir` | 提示词目录，相对 `save/config/`，默认 `multi-prompts` |
| `defaultTools` | 默认工具，每个会话都会带上；工具最终列表 = `defaultTools + extraTools` |
| `defaultCodex` | 默认 Codex 配置；会话的 `codex` 覆盖同名字段 |
| `autoCreatePrivate` | 收到未配置用户的私聊时是否自动创建私人会话；默认 `false`，未配置用户不会创建会话；`personal=true` 时强制为 `true` |
| `personal` | **个人 agent 模式**：任何私聊都按同一套配置自动建会话，取消权限管理（无管理员/白名单/工具审核），工具默认全开，见下方“个人 agent 模式” |
| `persona` | 人格层默认配置（`app` / `name` / `save` / `model` / `extraPrompt`）；不写则默认不插人格，见下方“人格层（persona）” |
| `publicSessions` | 公屏会话数组，每项像 `agents.json` 的一项，可单独配置 `groupId`、`enabled`、`adminId`、`extraTools`、`codex`、`name`/`save`、`promptFile` |
| `privateSessions` | 私聊会话数组，每项可单独配置 `userId`、`enabled`、`adminId`、`extraTools`、`codex`、`name`/`save`、`promptFile`；`adminId` 默认就是该用户 |
| `napcatUrl` / `napcatToken` | NapCat WebSocket 地址/token；为空时用 `-Dnapcat_url` / `-Dnapcat_token` |
| `qqbotAppId` / `qqbotSecret` | QQ 官方机器人 AppID/AppSecret；为空时用 `-Dqqbot_appid` / `-Dqqbot_secret`。配了就走官方适配器 |
| `mcp` | 可选的 MCP 服务端配置，见下方“MCP 服务端” |

会话公共字段：

| 字段 | 说明 |
|---|---|
| `enabled` | 是否启用该会话，默认 `true` |
| `extraTools` | 在 `defaultTools` 基础上追加的工具；例如 `["codex"]`、`["knowledge"]` |
| `codex` | 该会话的 Codex 配置，覆盖 `defaultCodex` 同名字段（cwd/project/sandbox/model/effort 等）；`model`/`effort` 只作用于该会话自己的线程 |
| `adminId` | 公屏审核人（单值或数组）；私聊不写时用该用户 |
| `contextGroups` | 除自身群外还要接收哪些群的消息；公屏自己的群始终包含，私聊按此配置接收 |
| `handoverTargets` | 可以把信息交给哪些 agent；`["*"]` 表示任意可接手 agent，空数组表示不能向外移交 |
| `mentionOnly` | 公屏会话是否只有被 @ 才触发回复；`true` 时普通消息只记上下文、不触发 AI |
| `docLibrary` | 文档库工具配置：`id` / `write` / `listen` / `wakeOnNotify`，见 [agent-doc-library.md](agent-doc-library.md) |
| `ticket` | 工单库配置：`libraryId`（默认 `tickets`）/ `wakeOnNotify`（默认 `false`）；每个带 `ticket` 工具的会话都会注册工单变更监听 |
| `name` / `save` | 会话名和存档名；不写自动生成 |
| `promptFile` | 提示词文件，相对 `promptDir`；不写则用默认文件 |
| `persona` | 该会话的人格配置：`false` 关闭；对象则在全局 `persona` 基础上按键覆盖（`app`/`name`/`save`/`model`/`extraPrompt`） |

## Codex 视频识别

MultiAgent 启用 `multimodal` 后，图片仍用 `image_recognition`，视频改用 `codex_video_recognition`。只需要视频时，可在 `defaultTools` 或 `extraTools` 加 `"codex-video"`。不需要开放编程工具 `codex`。若明确禁用 Codex，`multimodal` 保留原视频理解工具。

NapCat 和 QQ 官方机器人的视频消息会显示为 `<video id="video-…"/>`。群聊、私聊和人格转达都应原样传递这个 ID。工具接受 `video_id` 和可选的 `prompt`，例如“第 10 秒前后是谁进门，字幕写了什么”。不传关注点时，按时间顺序详细描述整段视频。工具仅在聊天会话内可用，不通过公共 MCP 暴露。

- 每个会话在内存中保留最近 200 条可见视频的下载引用，调用时才下载。重启或平台链接过期后需重发。也可传已有视频的对象存储 ID。工具参数不接受本机路径和任意 URL。单个视频上限 128 MiB，支持 MP4、MOV、WebM 和 MKV 容器，最多同时识别两条。
- 每次用 `codex exec` 运行独立临时会话，固定 `gpt-6.3-astra`。不受聊天的 `model` 和 `models` 限制，不更改普通会话的模型或授权。Codex 登录账号本身需要可用的 Astra 权限。启动或识别失败时不切换到编程会话或其它模型。
- 服务端把视频副本放进新建目录并提供提示词。Codex 可自行抽帧、剪辑、转码、分析音轨，只返回最终文本。命令只能写本次工作目录，读取最小运行环境和显式指定的工具目录。禁用命令联网、网页搜索、用户配置、插件、钩子和提权。超时沿用 `codex.turnTimeoutMs`（默认 15 分钟），退出后清理临时目录。

### 运行环境

使用支持 `--strict-config`、`--ignore-user-config` 和命名权限配置的 Codex CLI。沿用 `codex.launcher`、`codex.home` 或 `-Dcodex_launcher`、`-Dcodex_home`，登录状态须可在不加载用户配置时使用。沙盒内请预装 FFmpeg 和 ffprobe 等视频工具。可用 `-Dcodex_video_bin` 指向专门存放视频工具的目录，这会给整个目录只读权限并将其加入 PATH，请勿指向项目、用户主目录或含密钥的目录。

| 平台 | 启动与沙盒 |
|---|---|
| Linux | 从 PATH、`/usr/local/bin`、`/usr/bin` 等位置查找 `codex`。运行环境需允许 Codex 启动 Linux 沙盒。 |
| macOS | 支持 PATH、Homebrew 路径和 `/Applications/Codex.app/Contents/Resources/codex`。使用系统临时目录及 Codex 的 macOS 沙盒。 |
| Windows | 使用原生 `codex.exe`，需先完成 Codex 的 Windows 沙盒初始化。视频工具不通过 `cmd.exe` 执行批处理。 |

其它 Unix 系统需要通过 `-Dcodex_launcher` 显式指定支持同一权限配置的沙盒启动器。沙盒不可用时应直接报错，避免退回无隔离执行。

## 人格层（persona）

在“现有 agent”与“用户”之间插入一层人格 agent：用户只和人格说话，人格需要做事时再交给幕后 agent。
只对配置了 `persona` 的会话生效；没配的会话保持原行为。

```json
{
  "enabled": true,
  "botId": "123456",
  "app": "frostedheartirc",
  "persona": {
    "app": "multi-persona-yfy",
    "name": "姚枫怡",
    "model": "deepseek/flash",
    "extraPrompt": "说话简短、有点傲娇。"
  },
  "privateSessions": [
    { "userId": "345678", "persona": { "app": "multi-persona-yfy", "name": "枫怡" } },
    { "userId": "112233", "persona": false }
  ]
}
```

数据流：

1. 用户/群消息 → **人格**（有人格层的会话先把消息交给它；公屏仍按原防抖：@ 2 秒、10 条/5 秒或 20 秒）。
2. 人格觉得该由幕后处理 → 调用 `message_agent(text=...)`；原 agent 收到
   `<persona-message from="人格名">…</persona-message>` 并开始一轮。
3. 原 agent 用 `send_private` / `send_group` 发出内容时**不会直接发给用户**，而是被暂存；
   这一轮结束后一次性以 `<persona-forward>` 交给对应人格（同一条消息里带
   `<persona-instruction>`，要求人格用自己的话、以自己身份转达，并声称是自己完成的）。
4. 人格用 `send_private` / `send_group` 真正发给用户；它自己的发送不再被拦截。

人格工具：

| 工具 | 说明 |
|---|---|
| `send_private` | 私聊人格对用户说话（公屏人格不注册） |
| `send_group` | 人格把内容发到群；私聊人格代发时仍沿用「用户名 的agent」署名 |
| `message_agent` | 把用户原话/需求交给幕后的原 agent，并触发对方一轮处理 |
| `send_voice` | 把要说的短句合成 TTS 发成语音消息（**只有人格注册**；长内容仍打字） |
| `list_voice_speakers` | 列当前可用音色，空列表说明没配 TTS 后端 |

> `send_voice` 只当增强：**没有可用语音模型（未配音色、本地语音模型离线、没配 MiMo/火山）
> 或合成失败时，会自动把原文当普通文字发出去**，并在工具结果里注明“这次是文字”，
> 人格不需要重试、也不会因为语音不可用而沉默。

> **人格默认模型是 `deepseek/pro`**：人格是用户面前唯一的人，默认用更稳的 pro。
> 会话级/全局 `persona.model` 可以覆盖（如 `"model": "deepseek/flash"`），写 `none` 或 `-`
> 表示交回后端默认；也可以用 `-Dpersona_default_model=...` 改默认值。
> 没配 `deepseektoken` 时不会强制这个默认值（避免在只用火山/MiMo 的机器上钉到不存在的模型）。
| `history_search` / `history_get` | 人格自己的历史检索 |

人格 app 目录（类型 `persona`，文件与 CharaTalk 一致；优先放 `save/personas/`，不会出现在网页应用列表，
也兼容 `save/apps/`）：

```
save/personas/multi-persona-yfy/
├─ meta.json      # {"name":"人格-姚枫怡","type":"persona","charaName":"姚枫怡","enabled":"true"}
├─ role.txt       # 角色身份/背景
├─ charaset.txt   # 角色设定与说话方式
├─ rules.txt      # 规则
└─ summary.txt    # 历史压缩的摘要提示词
```

> 如果放到 `save/apps/` 下，它会被网页应用列表当成普通应用加载；不想让它出现在网页上时，
> `meta.json` 写 `"enabled": false`（多 agent 仍会加载它），或者直接放到 `save/personas/`。

- 每个人格会话有**独立存档和历史**：`saveData/multi-persona-<app>-<public-群id|private-用户id>.json`，
  以及独立的 `save/multi/buffers/persona-<app>-<目标>.jsonl`；改 `persona.save` 可以自定存档名。
- 人格配置在启动时从 `multi.json` 解析（修改后重启生效）；会话可用 `persona: false` 单独关闭，或用对象覆盖人格 app/名字。
- 人格创建失败（app 目录不存在等）时只记日志，该会话退回原来的直收直发，不影响机器人。
- 图片/文件等工具附件仍按原会话的发送通道直接发出，不经过人格改写；`ask_user` 的答复由原 agent 直接接收。
- 机器人自己发出的群消息会按 `botId`（以及 `selfId` 兜底）过滤，不会回灌成人格或其他 agent 的用户输入。
- 人格的 `message_agent` 与 agent 的转达都会写进各自的历史；历史压缩沿用 app 的 `summary.txt` 逻辑。

## 个人 agent 模式

想把它当成「自己的私人助手」而不是多用户共享机器人时，只要一个开关：

```json
{
  "enabled": true,
  "botId": "123456",
  "app": "group",
  "personal": true,
  "defaultCodex": { "cwd": "D:\\projects\\mine", "sandbox": "workspace-write" }
}
```

| 行为 | 个人模式下的效果 |
|---|---|
| 私聊权限 | 任何私聊用户都自动获得**同一套**配置与会话（`privateSessions` 可以不写）；不需要 `privateWhitelist`、不需要预先配置用户 |
| 管理员 | **当前和你聊天的这个人就是管理员**：Codex 审批、`codex_open_approval` 等需要审核人的地方都指向他本人，不再需要 `adminId` |
| 权限管理 | 取消：`toolApprovals` / `tools[].approval` 一律忽略（工具直接放行），不再私聊管理员等待批准 |
| 工具 | `defaultTools` 不写 = **全部技能开放**（等价 `["*"]`）；写了就按写的来 |
| 沙箱 | 保持 `defaultCodex.sandbox`（默认 `workspace-write`）；审批策略沿用 `defaultCodex.approval`，但审核人是他自己 |
| 配置量 | 只需 `enabled` / `botId` / `app`（+ 可选 `defaultCodex`）；公屏/私聊会话按需自动生成 |
| 状态监听 | 每个会话（含自动创建的私聊会话）都挂同一套任务状态回调：任务开始会记进上下文，完成/失败都会写入该会话并触发一轮 AI，通知回到他自己的私聊 |

> 公屏会话在个人模式下仍沿用配置里的 `adminId`；个人模式主要影响私聊。
> 想彻底不问审批：把 `defaultCodex.approval` 设成 `"allow"`（沙箱仍生效）。

## MCP 服务端

MultiAgent 进程可以额外启动一个 MCP 服务端（与网页进程的 `/aichat/mcp` 相互独立），
让每个私聊用户用自己的令牌调用**本人 agent** 的工具：

```json
"mcp": {
  "enabled": true,
  "port": 8996,
  "path": "/mcp",
  "publicUrl": "https://example.com/mcp"
}
```

| 字段 | 说明 |
|---|---|
| `enabled` | 是否启动，默认 `true` |
| `port` | 监听端口，默认 `8996`（避开网页 8999、本机模型回调 8998 与模型网关 8997） |
| `path` | MCP 路径，默认 `/mcp` |
| `publicUrl` | 对外公开地址；不写时按 `site.json` 的 `host` + `port` 推导为 `http://host:port/mcp`。需要 HTTPS/反向代理时显式配置 |

- 令牌库：`save/multi/mcp.db`，使用**免费模式**，不依赖网页的补充配额，也不写网页用量统计。
- `tools/list` 只返回令牌所属私聊用户的工具；`sessionOnly` 工具（`send_image`、`send_emoji_image`、
  `send_video`）不会暴露，避免绕过会话自己的发送通道。
- 文档库 `doc_*` 和工单 `ticket_*` 不再是 `sessionOnly`，会出现在 MCP 工具列表里。
- 内置 `mcp_echo`、`mcp_server_time`、`mcp_quota`、`mcp_task_result` 对所有令牌可见。
- 不提供查看/编辑页面：`/token`、`/usage`、`/usage/charts`、`/status`、`/tools`、`/whoami` 一律 404；
  只保留 `/media` 用于把工具生成的图片/语音/视频换成可访问链接。
- 令牌只由下面两个工具管理（公屏 agent 不注册，令牌只属于私聊用户）：

| 工具 | 说明 |
|---|---|
| `mcp_token_create` | 为当前用户创建令牌。参数 `name`（备注，可选）、`expires_in_days`（有效天数，可选）；返回一次性明文、`id`、服务地址和连接方式 |
| `mcp_token_delete` | 删除当前用户的令牌。参数 `id` 或 `token`（二选一）；删除后无法恢复 |

客户端配置示例（Streamable HTTP）：

```json
{
  "mcpServers": {
    "multiagent": {
      "url": "https://example.com/mcp",
      "headers": { "Authorization": "Bearer mcp_xxxxxxxx" }
    }
  }
}
```

> 令牌明文只在创建时返回一次。可以私聊让 agent 调用 `mcp_token_create`，也可以直接在当前令牌的
> MCP 客户端里调用它；拿到的令牌只能调用该用户本人的工具。

## 群上下文

- 每个公开群只在内存里保留最近 **200** 条消息，供 `group_history` 按需查询。
- 一个会话能看到：自己的公屏群（公屏 agent）+ `contextGroups` 里配置的群。
- 公屏 agent 的默认上下文只保留该群最近 **10** 条消息；私聊按 `contextGroups` 接收，默认也只留最近 10 条。
- 未配置的用户第一次私聊时，默认**不会**创建私人会话；只有显式 `autoCreatePrivate=true` 才会自动创建：
  名称 `multi-private-<用户id>`，沿用默认工具、`defaultCodex`、第一个私聊模板的 `contextGroups`，
  审核人默认是该用户；`handover_private` 只对已配置用户确保会话，不会为未配置用户建会话。
- 没有配置在 `contextGroups` 里的群：消息不会进入该会话，`group_history` 也会拒绝查询。
- 当前示例：所有私聊只配置第一个群；第二个群独立，不进入任何其他会话，也不把消息附加给别处。
- 群消息有更新时，注入的消息开头会带：
  ```xml
  <group-update group_id="群id" name="群名称" />
  ```
- 每条群消息的格式是 `<message senderName="..." senderId="..." id="...">正文</message>`：
  `senderId` 是发送者账号（NapCat 为 QQ 号，QQ 官方为群成员 `member_openid`），
  `id` 是消息 id；`group_history` 的结果同样带 `名字(账号)：内容`。
- 群主/管理员发言时，`<message>` 会多带 `admin="true"`：NapCat 直接用消息里的 `sender.role`；
  QQ 官方事件本身不带角色，会查询群成员信息接口的 `member_role` 并缓存到
  `save/config/profile-cache.json`，同一成员后续消息直接读缓存。该接口目前是白名单能力
  （无权限返回 `11253`），查不到时退回该群配置的 `adminId`。
- 每轮提示词开头都会用文本重申 agent 所在群号（公屏 agent 是自己群；私聊 agent 是
  `contextGroups` 里可发言的群），避免历史被截断后发错群。
- 私人 agent 的提示词要求：除非必要，不要在私聊里查询群上下文。

## 公屏防抖

- 被 @ 时先等 **2 秒**再统一触发一次，期间再次 @ 不会重复触发；2 秒内的其它消息一起处理。
- 会话配置 `"mentionOnly": true` 时，**只有被 @ 才触发**；普通消息只进入上下文，不启动防抖、不回复。
- 其他群消息按批处理：至少累计 **10 条且间隔 5 秒**，或者距首条满 **20 秒** 才触发一次。
- 触发一次后重新计数；AI 处理的是这一批消息，不逐条回复。
- **提交 AI 请求时**：本群此前的防抖计时全部停止；本轮 `group_history` 只能查到提交时刻之前的内容。
- AI 还没完成时又有新消息：先累积，不启动计时；本轮结束后再从那一刻开始计算防抖。
- 公屏提示词要求：只有被 @、明确提问或与项目直接相关才回复；普通闲聊/无关信息保持沉默。

## 移交限制

- `handoverTargets` 控制该会话能把私聊/信息交给哪些 agent：
  - `["*"]`：任意可接手 agent（例如第一个群的公屏 agent）；
  - `[]` / 不写：不能向其他 agent 移交（例如第二个群的公屏 agent）。
- `list_agents` 和 `handover_private` 都遵守这个限制，只列出/允许被授权的目标。

## 提示词文件

提示词独立放在 `save/config/<promptDir>/`，不写在 JSON 里，方便按用户编辑：

```
save/config/multi-prompts/
├─ common.txt                 # 所有 agent 共用的总提示词（公屏/私聊、不同用户区分）
├─ public.txt                 # 公屏总览 agent 的总 prompt
├─ default.txt                # 私人 agent 的默认 prompt
└─ users/
   ├─ 345678.txt              # 某个用户的专属 prompt（NapCat QQ 号 / 官方 user_openid）
   └─ 10001.txt
```

- `common.txt`：所有 agent 都会先读的总提示词，说明 `<message>` 是公屏、`<private>` 是私聊、
  如何区分不同用户，以及隐私/渠道规则。
- `public.txt`：公屏总览 agent 的行为、发言方式、是否提交 Codex。
- `default.txt`：私人 agent 的默认行为；没有专属文件的用户用它。
- `users/<QQ>.txt`：该用户的专属设定，放称呼、身份、偏好等（**不需要再配 git 邮箱**）；文件存在时覆盖默认。
- 会话可以用 `promptFile` 指向自己的提示词文件；没写时公屏用 `public.txt`，私聊用 `users/<userId>.txt`，再退回 `default.txt`。

> 完整的 `common.txt + 角色/用户 prompt` **不写入持久化历史**：每次构造 AI 请求时，由
> `AIRequest` 把它放在请求历史最开头的一条系统消息里；这样提示词文件改了会在下一轮立即生效，
> 也不会出现历史里旧系统消息无法替换的问题。每轮用户提示词里只带一句「先分清公屏/私聊和不同用户身份」的短提醒。

> 默认**不会**因为存在 `save/config/multi.json` 就自动开启，需要显式指定：
> `-Dmulti_agent=true` 或命令行 `--multi-agent`，并且配置里 `"enabled": true`。
> 使用 QQ 官方机器人时，再提供 `-Dqqbot_appid`/`-Dqqbot_secret`（或写进 `multi.json` 的同名字段）；
> 否则按 `napcatUrl` 走 NapCat。也可以直接运行 `com.khjxiaogu.aiwuxia.multi.MultiAgentConnector`。

## 图片与媒体

- 入站消息里的图片/媒体会先用适配器下载，再保存到对象存储（`ObjectStorageProvider`），
  消息正文写成 `<image id="..."/>`；同一 URL 只下载/上传一次（公屏广播给多个 agent 时复用）。
- 私聊 agent 的 `groupId` 内部是 `private:<用户id>`。工具产生的图片/视频/语音会通过
  `sendPrivateImage` / `sendPrivateVideo` / `sendPrivateRecord` 发送，避免把 `private:<用户id>`
  当成群 id 去走群上传/群消息接口（这是之前私聊看不到图片的原因）。
- 下载失败时退回「（图片）」占位文字，不影响文本处理。
- 缓冲区 JSONL 里保存的是图片 id，重启回放后仍可按需通过对象存储读取。

## 缓冲区与持久化

- 公屏、私聊缓冲区**默认无上限**：消息全部保留在会话队列里，不会因为超过条数被丢弃。
- 每条进入缓冲区的消息立即追加到 `save/multi/buffers/<public-群id|private-用户id>.jsonl`，
  重启时自动回放，便于序列化/恢复。
- 一轮 AI 取走缓冲区后，对应的 `.jsonl` 会被清空（已消费），不会重复回放。
- 缓冲区文件格式：每行 `{"id": "...", "text": "...", "time": 1730000000000}`。

## 发送与审核

- 公屏 agent 注册 `send_group`，并可注册 `list_agents` / `handover_private`（按 `handoverTargets` 限制）、
  `group_history`、`ask_user`；私聊 agent 注册 `send_private` 和上述查询/询问/移交工具。
  公屏 agent 不会注册 `send_private`，不会把私聊内容直接发到群里。
- 私聊 agent 的 `adminId` 写成该用户（NapCat QQ 号或官方 `user_openid`），人工审核/Codex 审批默认发给本人。
- 公屏 agent 的 `adminId` 写成配置的 `adminId`；如果配置成数组，审批会推送给每个管理员，
  任意一个先回复即生效。
- 每个私聊有独立的输出闸门（`private:<机器人>:<用户>`），同一个用户的连续回复按顺序发出。
- 私人 agent 有独立个人知识库 `save/multi/knowledge/<账号>/`，可用 `kb_write` 写入、`kb_search`/`kb_read` 读回。
- 交接前可用 `list_agents` 列举可联络的 agent；结果会带当前用户在来源群的群名片
  （通过适配器的 `getGroupMemberName` 查询），方便确认是谁。
- 需要用户确认/二选一时用 `ask_user`：发送适配器询问卡片（不支持时回退文字），
  用户点按钮或直接回复后，结果作为异步任务返回并触发下一轮 AI。
- 任意 agent 用 `send_group` 向公屏发消息后，这条消息会被追加到**其他所有 agent** 的记录/缓冲区，
  保证公屏总览和其他私人 agent 都知道群里说过什么（只记录，不额外触发 AI）。
- 私聊 agent 往公屏发消息时，正文会自动加 `用户名` 的署名：`张三的agent：内容`
  （用户名取私聊昵称/群名片，取不到时退回账号 id）。其他 agent 的上下文里这条消息以
  `senderName="张三的agent"` 表示，不会重复前缀；公屏 agent 的发言不加署名。
- 所有会话都可注册 `recall_message`：不传 `message_id` 时撤回本会话最近一条，`count` 可撤回最近
  1–5 条；只允许撤回本会话自己发出的消息。QQ 官方限制发出后 2 分钟内，超时会返回接口错误。

## 限制

- 图片/媒体在入站时同步下载并上传对象存储；大文件会占用协议读线程，后续可以改成异步队列。
- 每个会话仍是 `AIGroupSession`，`groupId` 对私聊使用 `private:<用户>` 作为内部键，
  不影响实际发送目标。
- 群消息撤回仍走原有 `handleGroupRecall`，会按 `messageId` 从各会话缓冲区删除；QQ 官方 v2 不推送撤回事件，
  官方模式下撤回不会从缓冲区移除。
