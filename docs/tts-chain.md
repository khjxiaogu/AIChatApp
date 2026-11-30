# ming-TTS + SVS 串联朗读链路

本地模型服务进程里的另一种朗读（`model_type=audio`）实现：**先用 ming-TTS 按分段逐句合成，再把整段音频交给 SVS 以 `do_split=false` 变声，最后把变声结果作为朗读音频回传**。

原来的本机 TTS 实现（已接入的 `model_type=audio` 客户端 / `-DttsUrl` 的 HTTP TTS）完全保留，由启动开关二选一。

## 开关

| 启动参数 | 效果 |
| :--- | :--- |
| 不传 / `-DttsChain=off` | 走原来的本机 TTS（`AudioLocalModelHandler`） |
| `-DttsChain=mingsvs` | 走 ming-TTS + SVS 串联链路（`MingSvsTtsHandler`） |

开关只认显式配置，配置文件存在不会自动打开。`-DttsChain` 还接受 `ming-svs` / `ming` / `chain` / `on` / `true` / `yes` / `1`。

## 处理流程

```
服务器下发朗读请求 JSON
  {"chara":"…","content":[{"text":"…","emotion":"难过"},{"text":"…","emotion":"生气"}]}
        │
        ├─ 1. 逐句合成：按 content 顺序，一句一次 POST /tts
        │       emotion 按映射表换成 ming 情感，并优先使用「基座_情感」情感音色
        │       → 每句一段 44.1 kHz WAV
        │
        ├─ 2. 拼接：各段解码成 44100 Hz / 16 bit / 单声道 PCM 后顺序拼成整段 WAV
        │
        ├─ 3. 公开：整段 WAV 写到 save/tts-cache/<uuid>.wav
        │       → http://127.0.0.1:8998/aichat/tts/cache?file=<uuid>.wav
        │
        └─ 4. SVS 变声：localemp.py 以 do_split=false（纯人声，不做伴奏分离）转换
                → localemp 通过回调把 mp3 回传，作为最终朗读音频
                → 中间 WAV 立即删除
```

为什么要“先拼接再变声”：如果逐句变声，每句都会重新加载/推理 RVC，音色和衔接会更跳；整段一次变声只跑一遍模型。为什么必须公开成 URL：`localemp.py` 只接受音频 URL（`url` 参数），不接受上传字节。

## 配置

`save/config/tts-chain.json`（文件不存在时用默认值：本机 ming-TTS、不指定音色、不做变声）：

```json
{
  "mingHost": "127.0.0.1:8199",
  "mingVoice": "灵心恬",
  "svsVoice": "yaofengyi",
  "pitch": 0,
  "filterRadius": 0,
  "protect": 0.33,
  "fallbackOnSvsError": true,
  "voices": {
    "灵小柔": { "mingVoice": "灵小柔" },
    "姚枫茜": { "mingVoice": "灵心恬", "svsVoice": "fengqian" }
  }
}
```

| 字段 | 说明 |
| :--- | :--- |
| `mingHost` | ming-TTS 地址，默认 `127.0.0.1:8199`；也可用 `-DmingTtsHost` |
| `mingVoice` | ming 内置音色基座 id（`GET /voices` 的 `plain` 项）。留空时改为按句子情感控制（ming 的 `EMOTION` 任务） |
| `instruction` / `instructionSchema` | 自然语言语气指令（只在没有 `mingVoice` 时生效；ming 的 `FREEFORM` 任务，优先级低于音色） |
| `svsVoice` | localemp 的 RVC 模型名（不含 `.pth`）。留空表示不做变声，直接返回 ming 合成结果 |
| `pitch` | 变调半音，`-24~24`，默认 `0` |
| `filterRadius` | 中值滤波半径，`0~7`，默认 `0` |
| `protect` | 防撕裂保护，`0~1`，默认 `0.33`（纯人声的折中值） |
| `fallbackOnSvsError` | SVS 失败时是否回退成 ming 原声，默认 `true` |
| `voices` | 按请求里的 `chara`（角色音色标识 = `local-voice.json` 里的值）覆盖上面的 `mingVoice` / `svsVoice` |

其他相关参数：

| 参数 | 说明 |
| :--- | :--- |
| `-DsvsHost=host:port` | localemp.py 地址，默认 `127.0.0.1:8064` |
| `-DttsChainBaseUrl=http://host:port/aichat` | 中间文件的公开基址，默认 `http://127.0.0.1:8998/aichat`（本进程 HTTP 服务） |
| `-DttsEtaMs` / `-DsvsEtaMs` | 进度条上的预计耗时，默认分别不提供 / 60 秒 |

## 情感映射表

项目原有的情感标注（`voice/VoiceTagger` 的七种取值）与 ming 的两套词表**不通用**，对应关系在 `voice/MingEmotionMap`：

| 项目情感 | 音色后缀（`ip` 里下划线后） | `emotion` 字段 |
| :--- | :--- | :--- |
| `开心` | `高兴` | `高兴` |
| `吃惊` | `惊讶` | `惊讶` |
| `恐惧` | `恐惧` | `恐惧` |
| `难过` | `悲伤` | `悲伤` |
| `生气` | `生气` | `愤怒` |
| `中立` | `中性` | `中性` |
| `厌恶` | `厌恶` | `厌恶` |

注意 `生气` 在两套词表里写法不同：**音色后缀是 `生气`，`emotion` 字段是 `愤怒`**，混用会被 ming 判为 422。

ming 的每个基座只支持一部分情感（例如 `灵心恬` 支持 7 种，`灵律雅` 只支持 `恐惧/生气/高兴`），不能随意组合，因此拼接音色 id 时按「目标情感 → 最接近的情感 → 基础音色」的顺序回退：

| 项目情感 | 回退顺序 |
| :--- | :--- |
| `开心` | 高兴 → 惊讶 → 中性 |
| `吃惊` | 惊讶 → 恐惧 → 高兴 → 中性 |
| `恐惧` | 恐惧 → 惊讶 → 悲伤 → 中性 |
| `难过` | 悲伤 → 中性 → 恐惧 |
| `生气` | 生气 → 厌恶 → 惊讶 → 中性 |
| `中立` | 中性 |
| `厌恶` | 厌恶 → 生气 → 中性 → 惊讶 |

实际可用的 `基座_情感` 组合以 `GET /voices` 返回的 `emotional` 列表为准；取不到列表时不做猜测，直接用基础音色。

## 中间文件与公开端点

- 目录：`save/tts-cache/`（`MingSvsTtsHandler.CACHE_DIR`）
- 端点：`GET /aichat/tts/cache?file=<name>`，由 `VoiceModelLocalServer` 提供，拒绝路径穿越与非法文件名
- 生命周期：SVS 处理期间可访问，请求结束（成功或失败）立即删除；极端情况下残留的文件可以安全手动清理

## 失败与回退

| 情况 | 行为 |
| :--- | :--- |
| ming 某句失败 | 整次朗读失败（错误信息带“第 N 句合成失败”），不回退半截音频 |
| `svsVoice` 未配置 | 跳过变声，直接返回 ming 合成的 WAV |
| SVS 失败（localemp 不可达/模型不存在/链接下载失败） | `fallbackOnSvsError=true` 时打印原因并返回 ming 原声；为 `false` 时整次朗读失败 |
| ming 不可达 | 健康检查把 `audio` 从能力集合移除，服务器不会再把朗读请求派过来 |

## 启动示例

```powershell
# 本地模型服务进程：打开串联链路
java -DlocalVoiceToken=TOKEN -DttsChain=mingsvs -DsvsHost=127.0.0.1:8064 `
     -cp "target/AIWuxia-0.0.1-SNAPSHOT.jar;target/aiwx_lib/*" `
     com.khjxiaogu.aiwuxia.voice.LocalModelConnectionService

# 恢复原来的本机 TTS：去掉 -DttsChain 即可
```

启动日志会打印生效的音色与参数：

```
[TTS-Chain] ming-TTS=127.0.0.1:8199 音色=灵心恬；SVS=yaofengyi，pitch=0 filterRadius=0 protect=0.33 do_split=false，SVS 失败时回退原声
```

## 排查

| 现象 | 检查 |
| :--- | :--- |
| 日志没有 `[TTS-Chain]` | 开关没生效：确认 `-DttsChain=mingsvs` 传给了**本地模型服务进程** |
| `audio` 能力一直不在线 | `curl http://127.0.0.1:8199/health` 是否可达；`-DmingTtsHost` 是否写错 |
| SVS 阶段报“链接下载失败” | 8998 端口是否监听、`-DttsChainBaseUrl` 是否指向 `localemp` 所在机器能访问的地址 |
| 句子的情感没体现 | 该基座没有对应情感变体，或 `GET /voices` 取不到列表；可换支持该情感的基座（见 API.md 速查表） |
| 变声语气不对 | 调 `pitch` / `protect`；`protect` 越大越“完全转换” |
