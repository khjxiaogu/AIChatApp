# 全渠道 Token 消费统计（管理页）

管理员用的成本总览页，把网页对话、MCP 工具、TTS 语音与免费体验（`freeNow`）四个来源的
token 消耗汇总到一页，并按现有计费换算折算成人民币，便于直接看使用成本。

## 入口

| 项目 | 值 |
|---|---|
| 页面 | `/aichat/admin/usage`（例：`http://<host>:8999/aichat/admin/usage?uid=<管理员uid>`） |
| 聚合接口 | `GET /aichat/admin/usage/summary?uid=&start=&end=` |
| 页面文件 | `save/admin-usage.html` |

部署时请确认 `save/admin-usage.html` 随 `save/` 目录一起发布；页面引用的
`theme.js` / `page-common.css` / `echarts.min.js` / `feather.min.js` 都在同一层 `save/` 目录。

页面默认展示最近 30 天，可切换近 7 天 / 近 30 天 / 本月 / 本年或自定义区间；
单次查询跨度上限为 366 天（超出时只统计结束日期前一年）。

## 访问控制：管理员 uid 名单

两个来源同时生效、取并集；两个来源都为空时**拒绝所有人**（失败关闭）。

1. 启动参数 / 系统属性：

   ```bash
   -DadminUid=uid1,uid2
   # 也兼容 -Dadmin_uid=uid1,uid2
   ```

2. 配置文件 `save/config/admin.json`，支持以下几种写法：

   ```json
   { "uids": ["123", "456"] }
   ```

   ```json
   { "adminUid": "123,456" }
   ```

   ```json
   [ "123", "456" ]
   ```

   键名可用 `uids` / `admins` / `adminUids` / `adminUid` / `admin_uid` / `uid`；
   字符串值会再按逗号、分号或空白拆分。

> 页面和接口的 uid 都来自请求参数（与其他 uid 接口一致），生产部署应继续由外层
> 认证代理注入并校验 uid，不要把 8999 端口直接暴露到公网。

## 统计口径

所有数据都来自网页进程的 `save/messages.db`：

| 渠道 | 数据来源 | token 计算 |
|---|---|---|
| 网页对话 | `daily_usage.free_used` + 网页部分的补充配额 | `free + paid - MCP - TTS`（不会为负） |
| MCP 工具 | `mcp_tool_call_log`（`tool != tts_speech`） | 每条记录的 `cost` 合计 |
| TTS 语音 | `mcp_tool_call_log`（`tool = tts_speech`） | 每条记录的 `cost` 合计 |
| 免费体验（freeNow） | `free_now_usage_record` | 每条记录的 `tokens` 合计 |

- `daily_usage.paid_used` 同时包含网页补充配额与 MCP/TTS 扣费，所以网页渠道用差值反推；
- 已计费总额取 `free + paid` 与 `MCP + TTS` 的较大值；页面顶部的“总用量/总成本”再叠加
  `freeNow`，因此总量、成本与渠道占比的合计一致；
- **`freeNow` 应用不扣任何额度**，但每次用量事件都会按 `ceil(getEquivantTokens())` 写入
  `free_now_usage_record`（只影响统计，不影响免费额度、补充配额与余额）；
- 补充配额的类型明细来自 `paid_usage_record`（免费额度没有类型拆分）；
- MCP/TTS 的“调用次数”只统计成功调用（`ok = 1`），成本仍按日志里的实际扣费合计；
- 成本换算：`500000` 配额 token = 1 元（即 2 元/百万 token），与 `UsageTracker.calculatePrice()`
  保持一致；页面上的成本均为这个口径的估算值。

页面除了主统计区，还有一个独立的**「额外板块 · 免费体验（freeNow）用量」**，展示该部分的
用量、成本、用户数、每日走势、用量类型与用户排行，避免与配额扣费混在一起。

接口返回的主要字段：

```json
{
  "ok": true, "start": "2026-11-14", "end": "2026-12-13", "days": 30,
  "tokensPerYuan": 500000,
  "totals": { "tokens": 0, "cost": 0,
              "chargedTokens": 0, "chargedCost": 0,
              "freeNowTokens": 0, "freeNowCost": 0,
              "freeNowUsers": 0, "freeNowEvents": 0,
              "freeTokens": 0, "paidTokens": 0,
              "webTokens": 0, "mcpTokens": 0, "ttsTokens": 0,
              "users": 0, "mcpCalls": 0, "ttsCalls": 0 },
  "channels": [ { "channel": "网页对话", "tokens": 0, "cost": 0, "calls": 0 } ],
  "daily": [ { "date": "2026-11-14", "web": 0, "mcp": 0, "tts": 0,
               "freeNow": 0, "charged": 0, "total": 0, "cost": 0 } ],
  "users": [ { "uid": "...", "webTokens": 0, "mcpTokens": 0, "ttsTokens": 0,
               "tokens": 0, "cost": 0, "mcpCalls": 0, "ttsCalls": 0 } ],
  "types": [ { "type": "...", "tokens": 0, "count": 0, "cost": 0 } ],
  "freeNow": { "tokens": 0, "cost": 0, "userCount": 0, "eventCount": 0,
               "daily": [ { "date": "...", "tokens": 0, "cost": 0 } ],
               "types": [ { "type": "...", "tokens": 0, "count": 0, "cost": 0 } ],
               "users": [ { "uid": "...", "tokens": 0, "events": 0, "cost": 0 } ] }
}
```

> `channels` 数组里除了网页对话 / MCP 工具 / TTS 语音，还有“免费体验（freeNow）”一项；
> `freeNow.users` 是用户明细数组，用户数量见 `freeNow.userCount` / `totals.freeNowUsers`。

## 已知边界

- **`freeNow` 用量按事件记账**：每次用量回调都会写入一条 `free_now_usage_record`，
  token 按 `ceil(getEquivantTokens())` 向上取整，因此是成本估算值；不参与任何额度扣减；
- **QQ / 多 agent 等其它进程不统计**：它们使用各自的令牌库（如 `save/multi/mcp.db`），
  不写网页的用量表；
- **MCP/TTS 只有在网页进程启用 MCP 服务端时才有调用日志**，未启用时这两个渠道显示为 0；
- 本地模型服务（`save/localmodel.db`）记录的是调用次数，不产生按 token 的计费，不在本页。
