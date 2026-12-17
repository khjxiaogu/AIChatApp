/*
 * MIT License
 *
 * Copyright (c) 2026 khjxiaogu
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 * 
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 * 
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.khjxiaogu.aiwuxia.utils;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 数据目录下配置文件的路径定义。
 * <p>
 * 站点的手工配置统一放在数据目录的 {@code config} 子目录，文件名取可读的英文名，
 * 生图（SDXL / Seedream）相关的放进 {@code config/sdxl} 子目录。
 * 代码里一律通过这里取值，避免路径字符串散落各处：
 * </p>
 * <pre>
 * save/
 * └─ config/
 *    ├─ object-storage.json     对象存储（火山 TOS）凭据
 *    ├─ image-generation.json   图片生成（Seedream）凭据
 *    ├─ jimeng-video.txt        即梦视频脚本提示词
 *    ├─ voice-tags.txt          语音标签（配音情感标注）提示词
 *    ├─ local-voice.json        本地语音模型 bot 映射
 *    ├─ volcano-voice.json      火山语音 bot 映射
 *    ├─ agents.json             群聊 agent 清单
 *    ├─ crontab.json            定时任务
 *    ├─ deepseek-payment.json   DeepSeek 开放平台充值凭据（cookie / 设备指纹）
 *    ├─ tencent-docs.json       腾讯文档开放平台凭据（在线表格 API）
 *    ├─ feishu-bitable.json     飞书多维表格凭据（在线表格 API）
 *    ├─ admin.json              管理员名单（管理页访问控制）
 *    ├─ model-discounts.json    模型折扣（模型提示 → 折扣系数）
 *    ├─ agent-plan.json         Agent Plan 套餐开关（是否允许非 Seed 模型）
 *    └─ sdxl/                   生图相关
 *       ├─ character-tags.txt   角色 tag 库（提示词关键词）
 *       ├─ loras.json           LoRA 配置
 *       ├─ reference-images.json 参考图
 *       └─ agent/               绘画 agent 提示词（role.txt / charaset.txt / rules.txt / character-list.txt）
 *    └─ h3/
 *       └─ agent/               视频 agent 提示词（role.txt / charaset.txt / rules.txt，可缺省）
 * </pre>
 * <p>
 * 为兼容旧部署，新位置不存在时会退回 {@code save} 根目录下的旧位置（{@code save/tos.json} 等），
 * 并提示一次迁移建议；旧位置也不存在时返回新路径，便于报错信息直接指向应该放文件的位置。
 * </p>
 */
public final class ConfigPaths {

	/** 配置子目录名 */
	public static final String FOLDER = "config";
	/** 生图配置子目录名（{@code config} 下） */
	public static final String SDXL_FOLDER = "sdxl";

	// ---- 通用配置文件名 ----
	/** 对象存储凭据（原 {@code save/tos.json}） */
	public static final String OBJECT_STORAGE = "object-storage.json";
	/** 图片生成凭据（原 {@code save/img.json}） */
	public static final String IMAGE_GENERATION = "image-generation.json";
	/** 即梦视频脚本提示词 */
	public static final String JIMENG_VIDEO = "jimeng-video.txt";
	/** 语音标签提示词（原 {@code save/voicetag.txt}） */
	public static final String VOICE_TAGS = "voice-tags.txt";
	/** 语音标签提示词文件（Flash 标注后端）；不存在时回退到 {@link #VOICE_TAGS}。 */
	public static final String VOICE_TAGS_FLASH = "voice-tags-flash.txt";
	/** 本地语音 bot 映射（原 {@code save/localvoice.json}） */
	public static final String LOCAL_VOICE = "local-voice.json";
	/** 火山语音 bot 映射（原 {@code save/volcanovoice.json}） */
	public static final String VOLCANO_VOICE = "volcano-voice.json";
	/** 群聊 agent 清单（原 {@code save/agents.json}） */
	public static final String AGENTS = "agents.json";
	/** 定时任务（原 {@code save/crontab.json}） */
	public static final String CRONTAB = "crontab.json";
	/** SVS 音色角色配置：角色名 → 音频 ID */
	public static final String SVS_VOICES = "svs-voices.json";
	/** ming-TTS + SVS 串联朗读链路配置（替代原来的本机 TTS） */
	public static final String TTS_CHAIN = "tts-chain.json";
	/** DeepSeek 开放平台充值凭据（cookie、shumei_device_id） */
	public static final String DEEPSEEK_PAYMENT = "deepseek-payment.json";
	/** 腾讯文档开放平台凭据（在线表格 API） */
	public static final String TENCENT_DOCS = "tencent-docs.json";
	/** 飞书多维表格凭据（在线表格 API） */
	public static final String FEISHU_BITABLE = "feishu-bitable.json";
	/** 工单看板在线表格配置 */
	public static final String TICKET_SHEET = "ticket-sheet.json";
	/** 管理员名单（管理页访问控制） */
	public static final String ADMIN = "admin.json";
	/** 模型折扣配置：模型提示 → 折扣系数（0~1，1 = 原价） */
	public static final String MODEL_DISCOUNTS = "model-discounts.json";
	/** Agent Plan 套餐配置：是否允许非 Seed 模型 */
	public static final String AGENT_PLAN = "agent-plan.json";

	// ---- 生图（config/sdxl）文件名 ----
	/** 角色 tag 库（原 {@code save/promptdo.txt}） */
	public static final String SDXL_CHARACTER_TAGS = "character-tags.txt";
	/** LoRA 配置（原 {@code save/loras.json}） */
	public static final String SDXL_LORAS = "loras.json";
	/** 参考图（原 {@code save/reference_image.json}） */
	public static final String SDXL_REFERENCE_IMAGES = "reference-images.json";
	/** 绘画 agent 提示词目录（原 {@code save/painteragent}） */
	public static final String SDXL_AGENT = "agent";
	/** 角色设定索引（作品公共设定 + 角色设定 + 别名，人类可读） */
	public static final String SDXL_CHARACTER_LIST = "character-list.txt";

	// ---- 视频（config/h3） ----
	/** 视频相关配置子目录名（{@code config} 下） */
	public static final String H3_FOLDER = "h3";
	/** 视频 agent 提示词目录（{@code config/h3/agent}） */
	public static final String H3_AGENT = "agent";

	// ---- 旧位置，仅用于平滑升级 ----
	private static final String LEGACY_OBJECT_STORAGE = "tos.json";
	private static final String LEGACY_IMAGE_GENERATION = "img.json";
	/** 即梦视频脚本提示词的旧文件名（同目录下的 {@code jimeng_video.txt}） */
	private static final String LEGACY_JIMENG_VIDEO = "jimeng_video.txt";
	private static final String LEGACY_VOICE_TAGS = "voicetag.txt";
	private static final String LEGACY_LOCAL_VOICE = "localvoice.json";
	private static final String LEGACY_VOLCANO_VOICE = "volcanovoice.json";
	private static final String LEGACY_AGENTS = "agents.json";
	private static final String LEGACY_CRONTAB = "crontab.json";
	private static final String LEGACY_SDXL_CHARACTER_TAGS = "promptdo.txt";
	private static final String LEGACY_SDXL_LORAS = "loras.json";
	private static final String LEGACY_SDXL_REFERENCE_IMAGES = "reference_image.json";
	private static final String LEGACY_SDXL_AGENT = "painteragent";

	/** 已提示过迁移建议的旧路径，避免每次调用都刷日志。 */
	private static final Set<String> LEGACY_NOTICED = ConcurrentHashMap.newKeySet();

	private ConfigPaths() {
	}

	/**
	 * 配置目录（{@code save/config}）。不保证已存在。
	 *
	 * @param dataFolder 数据目录
	 * @return 配置目录
	 */
	public static File folder(File dataFolder) {
		return new File(dataFolder, FOLDER);
	}

	/**
	 * 生图配置目录（{@code save/config/sdxl}）。不保证已存在。
	 *
	 * @param dataFolder 数据目录
	 * @return 生图配置目录
	 */
	public static File sdxlFolder(File dataFolder) {
		return new File(folder(dataFolder), SDXL_FOLDER);
	}

	/**
	 * 对象存储凭据文件。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/object-storage.json}
	 */
	public static File objectStorage(File dataFolder) {
		return locate(folder(dataFolder), OBJECT_STORAGE, dataFolder, LEGACY_OBJECT_STORAGE);
	}

	/**
	 * 图片生成凭据文件。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/image-generation.json}
	 */
	public static File imageGeneration(File dataFolder) {
		return locate(folder(dataFolder), IMAGE_GENERATION, dataFolder, LEGACY_IMAGE_GENERATION);
	}

	/**
	 * 即梦视频脚本提示词文件。
	 * <p>
	 * 同时兼容同一目录下的旧文件名 {@code jimeng_video.txt}。
	 * </p>
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/jimeng-video.txt}
	 */
	public static File jimengVideo(File dataFolder) {
		File target = new File(folder(dataFolder), JIMENG_VIDEO);
		if (target.exists())
			return target;
		File legacy = new File(folder(dataFolder), LEGACY_JIMENG_VIDEO);
		if (legacy.exists()) {
			if (LEGACY_NOTICED.add(legacy.getPath())) {
				System.out.println("[配置] 仍在使用旧文件名 " + legacy.getPath()
					+ "，建议改名为 " + target.getPath() + "（新文件名生效后旧文件会被忽略）");
			}
			return legacy;
		}
		return target;
	}

	/**
	 * 语音标签提示词文件。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/voice-tags.txt}
	 */
	public static File voiceTags(File dataFolder) {
		return locate(folder(dataFolder), VOICE_TAGS, dataFolder, LEGACY_VOICE_TAGS);
	}

	/**
	 * 语音标签提示词文件（Flash 标注后端）。
	 * <p>文件不存在时回退到 {@link #voiceTags(File)}，避免新增后端因为少一个提示词文件而无法启动。</p>
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/voice-tags-flash.txt}；不存在时返回标准提示词文件
	 */
	public static File voiceTagsFlash(File dataFolder) {
		File flash = new File(folder(dataFolder), VOICE_TAGS_FLASH);
		return flash.isFile() ? flash : voiceTags(dataFolder);
	}

	/**
	 * 本地语音 bot 映射文件。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/local-voice.json}
	 */
	public static File localVoice(File dataFolder) {
		return locate(folder(dataFolder), LOCAL_VOICE, dataFolder, LEGACY_LOCAL_VOICE);
	}

	/**
	 * 火山语音 bot 映射文件。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/volcano-voice.json}
	 */
	public static File volcanoVoice(File dataFolder) {
		return locate(folder(dataFolder), VOLCANO_VOICE, dataFolder, LEGACY_VOLCANO_VOICE);
	}

	/**
	 * 群聊 agent 清单文件。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/agents.json}
	 */
	public static File agents(File dataFolder) {
		return locate(folder(dataFolder), AGENTS, dataFolder, LEGACY_AGENTS);
	}

	/**
	 * 定时任务文件。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/crontab.json}
	 */
	public static File crontab(File dataFolder) {
		return locate(folder(dataFolder), CRONTAB, dataFolder, LEGACY_CRONTAB);
	}

	/**
	 * SVS 音色角色配置文件。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/svs-voices.json}
	 */
	public static File svsVoices(File dataFolder) {
		return new File(folder(dataFolder), SVS_VOICES);
	}

	/**
	 * 管理员名单文件。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/admin.json}
	 */
	public static File admin(File dataFolder) {
		return new File(folder(dataFolder), ADMIN);
	}

	/**
	 * ming-TTS + SVS 串联朗读链路配置。
	 * <p>
	 * 只有用 {@code -DttsChain=mingsvs} 打开串联链路时才会读取；原来的本机 TTS
	 * 仍走 {@code local-voice.json} / {@code -DttsUrl}，两者互不影响。
	 * </p>
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/tts-chain.json}
	 */
	public static File ttsChain(File dataFolder) {
		return new File(folder(dataFolder), TTS_CHAIN);
	}

	/**
	 * DeepSeek 开放平台充值凭据文件。
	 * <p>
	 * 文件内容形如：
	 * </p>
	 * <pre>
	 * {
	 *   "cookie": "…登录 platform.deepseek.com 后的完整 Cookie…",
	 *   "shumei_device_id": "…数美设备指纹，可留空使用内置默认值…",
	 *   "authorization": "…Bearer token，可只填 token…",
	 *   "max_recharge_amount": 50,
	 *   "max_paid_balance": 25000000
	 * }
	 * </pre>
	 * <p>
	 * {@code authorization} 可选，会作为 {@code Authorization} 请求头发送给 DeepSeek
	 * 的创建支付与查询订单接口；只填 token 时会自动补上 {@code Bearer } 前缀，也可以直接填完整的
	 * {@code Bearer xxx}。未配置时不发送该请求头。
	 * </p>
	 * <p>
	 * 后两个字段可选，分别表示单次充值上限（元）与补充配额总量上限（token）；
	 * 也可以用系统属性 {@code -Ddeepseek_authorization=...}、
	 * {@code -Ddeepseek_max_recharge_amount=...}、
	 * {@code -Ddeepseek_max_paid_balance=...} 覆盖。未配置时使用代码内置默认值。
	 * </p>
	 * <p>
	 * 文件不存在或 cookie 为空时充值功能不可用（页面上的充值入口会返回未配置提示）。
	 * </p>
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/deepseek-payment.json}
	 */
	public static File deepseekPayment(File dataFolder) {
		return locate(folder(dataFolder), DEEPSEEK_PAYMENT, dataFolder, DEEPSEEK_PAYMENT);
	}

	/**
	 * 腾讯文档开放平台凭据文件。
	 * <p>
	 * 供 {@code com.khjxiaogu.aiwuxia.sheet.tencent.TencentSheetApi} 使用，包含应用凭据、
	 * Access Token / Refresh Token、默认在线表格 ID 等；字段说明与示例见
	 * {@code TencentSheetConfig}。文件不存在时在线表格功能不可用（可用 {@code -Dtencent_docs_*}
	 * 启动参数替代）。
	 * </p>
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/tencent-docs.json}
	 */
	public static File tencentDocs(File dataFolder) {
		return new File(folder(dataFolder), TENCENT_DOCS);
	}

	/**
	 * 飞书多维表格凭据文件。
	 * <p>
	 * 供 {@code com.khjxiaogu.aiwuxia.sheet.feishu.FeishuBitableApi} 使用，包含自建应用凭据、
	 * 多维表格 app_token、默认数据表 ID 等；字段说明与示例见 {@code FeishuBitableConfig}。
	 * 文件不存在时该功能不可用（可用 {@code -Dfeishu_*} 启动参数替代）。
	 * </p>
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/feishu-bitable.json}
	 */
	public static File feishuBitable(File dataFolder) {
		return new File(folder(dataFolder), FEISHU_BITABLE);
	}

	/**
	 * 工单看板在线表格配置文件。
	 * <p>
	 * 可选；文件不存在时工单看板不同步。存在时字段说明见
	 * {@code com.khjxiaogu.aiwuxia.ticket.TicketSheetConfig}。
	 * </p>
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/ticket-sheet.json}
	 */
	public static File ticketSheet(File dataFolder) {
		return new File(folder(dataFolder), TICKET_SHEET);
	}

	/**
	 * 模型折扣配置文件。
	 * <p>
	 * 文件内容为模型提示 → 折扣系数的映射，系数取 {@code (0, 1]}，{@code 1} 表示原价：
	 * </p>
	 * <pre>
	 * {
	 *   "volces/ds4.1flash": 0.7,
	 *   "volces/ds4pro": 0.7,
	 *   "volces/ds4.1flash-economy": 0.6
	 * }
	 * </pre>
	 * <p>
	 * 读取方见 {@code com.khjxiaogu.aiwuxia.llm.ModelDiscounts}；未配置的模型按原价计费。
	 * </p>
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/model-discounts.json}
	 */
	public static File modelDiscounts(File dataFolder) {
		return locate(folder(dataFolder), MODEL_DISCOUNTS, dataFolder, MODEL_DISCOUNTS);
	}

	/**
	 * Agent Plan 套餐配置文件。
	 * <p>
	 * 控制套餐提供商是否提供 Seed 系列以外的模型（例如 DeepSeek V4 系列）：
	 * </p>
	 * <pre>
	 * {
	 *   "allowNonSeedModels": false
	 * }
	 * </pre>
	 * <p>
	 * 置为 {@code false} 时，Agent Plan 不再处理这些模型提示，请求会按路由器顺序落到其它
	 * 已配置的提供商（例如火山按量调用）；也可以写成 {@code "seedOnly": true}。
	 * 文件不存在时保持原行为（允许非 Seed 模型）。读取方见
	 * {@code com.khjxiaogu.aiwuxia.llm.providers.arkplan.AgentPlanConfig}。
	 * </p>
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/agent-plan.json}
	 */
	public static File agentPlan(File dataFolder) {
		return locate(folder(dataFolder), AGENT_PLAN, dataFolder, AGENT_PLAN);
	}

	/**
	 * 角色 tag 库文件（SDXL 提示词关键词）。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/sdxl/character-tags.txt}
	 */
	public static File sdxlCharacterTags(File dataFolder) {
		return locate(sdxlFolder(dataFolder), SDXL_CHARACTER_TAGS, dataFolder, LEGACY_SDXL_CHARACTER_TAGS);
	}

	/**
	 * LoRA 配置文件。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/sdxl/loras.json}
	 */
	public static File sdxlLoras(File dataFolder) {
		return locate(sdxlFolder(dataFolder), SDXL_LORAS, dataFolder, LEGACY_SDXL_LORAS);
	}

	/**
	 * 参考图配置文件。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/sdxl/reference-images.json}
	 */
	public static File sdxlReferenceImages(File dataFolder) {
		return locate(sdxlFolder(dataFolder), SDXL_REFERENCE_IMAGES, dataFolder, LEGACY_SDXL_REFERENCE_IMAGES);
	}

	/**
	 * 绘画 agent 提示词目录。
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/sdxl/agent}
	 */
	public static File sdxlAgent(File dataFolder) {
		return locate(sdxlFolder(dataFolder), SDXL_AGENT, dataFolder, LEGACY_SDXL_AGENT);
	}

	/**
	 * 绘画 agent 相关文件可能所在的目录，新位置在前。
	 * <p>
	 * 迁移过程中可能出现“新目录只放了部分文件”的情况，调用方应依次在两个目录中查找目标文件，
	 * 而不是只看 {@link #sdxlAgent(File)} 返回的目录。
	 * </p>
	 *
	 * @param dataFolder 数据目录
	 * @return 候选目录列表，新位置在前，旧位置在后
	 */
	public static List<File> sdxlAgentCandidates(File dataFolder) {
		List<File> candidates = new ArrayList<>(2);
		candidates.add(new File(sdxlFolder(dataFolder), SDXL_AGENT));
		candidates.add(new File(dataFolder, LEGACY_SDXL_AGENT));
		return candidates;
	}

	/**
	 * H3 视频 agent 提示词目录。
	 * <p>
	 * 目录内可选文件与绘画 agent 相同：{@code role.txt}（角色设定）、{@code charaset.txt}
	 * （人物设定）、{@code rules.txt}（生成规则）。文件都不存在时，工具使用内置的默认提示词。
	 * </p>
	 *
	 * @param dataFolder 数据目录
	 * @return {@code config/h3/agent}
	 */
	public static File h3Agent(File dataFolder) {
		return new File(new File(folder(dataFolder), H3_FOLDER), H3_AGENT);
	}

	/**
	 * 取配置文件：优先新位置，其次数据目录根下的旧位置（兼容旧部署），都没有时返回新位置。
	 *
	 * @param targetFolder 新位置所在目录
	 * @param name         新文件名
	 * @param dataFolder   数据目录
	 * @param legacyName   旧位置文件名（位于数据目录根下）
	 * @return 配置路径
	 */
	private static File locate(File targetFolder, String name, File dataFolder, String legacyName) {
		File target = new File(targetFolder, name);
		if (target.exists())
			return target;
		File legacy = new File(dataFolder, legacyName);
		if (legacy.exists()) {
			if (LEGACY_NOTICED.add(legacyName)) {
				System.out.println("[配置] 仍在使用旧位置 " + legacy.getPath()
					+ "，建议移动到 " + target.getPath() + "（新位置生效后旧位置会被忽略）");
			}
			return legacy;
		}
		return target;
	}
}
