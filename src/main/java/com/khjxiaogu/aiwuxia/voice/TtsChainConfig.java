package com.khjxiaogu.aiwuxia.voice;

import java.io.File;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.khjxiaogu.aiwuxia.utils.ConfigPaths;
import com.khjxiaogu.aiwuxia.utils.FileUtil;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;

/**
 * ming-TTS + SVS 串联朗读链路的配置（{@code save/config/tts-chain.json}）。
 * <p>
 * 示例：
 * </p>
 *
 * <pre>
 * {
 *   "mingHost": "127.0.0.1:8199",
 *   "mingVoice": "灵楷",
 *   "svsVoice": "yaofengyi",
 *   "pitch": 0,
 *   "filterRadius": 0,
 *   "protect": 0.33,
 *   "fallbackOnSvsError": true,
 *   "voices": {
 *     "灵小柔": { "mingVoice": "灵小柔" },
 *     "姚枫茜": { "mingVoice": "灵心恬", "svsVoice": "fengqian" }
 *   }
 * }
 * </pre>
 * <p>
 * {@code mingVoice} 是 ming-TTS 的内置音色 id（{@code GET /voices} 里的 {@code plain} 项）；
 * 句子情感会被映射成 {@code 音色_情感} 变体（例如 {@code 灵心恬_悲伤}），该变体不存在时退回基础音色。
 * 没有配置 {@code mingVoice} 时改为按句子 {@code emotion} 控制（ming 的 EMOTION 任务）。
 * {@code svsVoice} 是 localemp.py 的 RVC 模型名（不含 {@code .pth}），留空表示不做变声、直接返回
 * ming 的合成结果。{@code voices} 按朗读请求里的 {@code chara}（角色音色标识）覆盖全局配置。
 * </p>
 * <p>
 * 文件不存在时全部走内置默认值：本机 ming-TTS、不指定音色、不做变声。
 * </p>
 */
public final class TtsChainConfig {

	/** 默认变调（半音）。 */
	public static final int DEFAULT_PITCH = 0;
	/** 默认中值滤波半径。 */
	public static final int DEFAULT_FILTER_RADIUS = 0;
	/**
	 * 默认防撕裂保护。
	 * <p>
	 * 语音是纯人声、没有伴奏，0.33 是 RVC 官方建议的折中值：既保护清音/气声，又不会因为保护过强
	 * 导致音色转换不充分。
	 * </p>
	 */
	public static final double DEFAULT_PROTECT = 0.33d;

	/** 某个角色的音色解析结果。 */
	public static final class Voice {
		/** ming-TTS 音色 id，可为 null（此时按句子情感控制）。 */
		public final String mingVoice;
		/** SVS 目标音色（RVC 模型名），可为 null（不做变声）。 */
		public final String svsVoice;

		private Voice(String mingVoice, String svsVoice) {
			this.mingVoice = mingVoice == null || mingVoice.trim().isEmpty() ? null : mingVoice.trim();
			this.svsVoice = svsVoice == null || svsVoice.trim().isEmpty() ? null : svsVoice.trim();
		}
	}

	/** ming-TTS 地址。 */
	public final String mingHost;
	/** 默认 ming-TTS 音色 id。 */
	public final String mingVoice;
	/** 自然语言语气指令；只在没有配置 ming 音色时生效（ming 的 FREEFORM 任务）。 */
	public final String instruction;
	/** 语气指令语言：{@code zh} / {@code en}。 */
	public final String instructionSchema;
	/** 默认 SVS（RVC）模型名。 */
	public final String svsVoice;
	/** 变调半音。 */
	public final int pitch;
	/** 中值滤波半径。 */
	public final int filterRadius;
	/** 防撕裂保护。 */
	public final double protect;
	/** SVS 失败时是否回退成 ming 合成的原声。 */
	public final boolean fallbackOnSvsError;
	/** 角色覆盖表：{@code chara} → 音色。 */
	public final Map<String, Voice> voices;

	/** 已提示过“配置文件缺失”的标记，避免同一进程里每次加载都刷一条日志。 */
	private static volatile boolean missingFileNoticed;

	private TtsChainConfig(String mingHost, String mingVoice, String instruction, String instructionSchema,
			String svsVoice, int pitch, int filterRadius, double protect, boolean fallbackOnSvsError,
			Map<String, Voice> voices) {
		this.mingHost = trimToNull(mingHost) == null ? MingTtsApi.DEFAULT_HOST : mingHost.trim();
		this.mingVoice = trimToNull(mingVoice);
		this.instruction = trimToNull(instruction);
		this.instructionSchema = trimToNull(instructionSchema) == null ? "zh" : instructionSchema.trim();
		this.svsVoice = trimToNull(svsVoice);
		this.pitch = pitch;
		this.filterRadius = filterRadius;
		this.protect = protect;
		this.fallbackOnSvsError = fallbackOnSvsError;
		this.voices = voices;
	}

	/** 去空白；空串按“未配置”处理（null）。 */
	private static String trimToNull(String value) {
		if (value == null) {
			return null;
		}
		String trimmed = value.trim();
		return trimmed.isEmpty() ? null : trimmed;
	}

	/**
	 * 读取配置；文件不存在或格式错误时使用默认值。
	 *
	 * @param dataFolder 运行数据目录（save/）
	 * @return 配置，永不为 null
	 */
	public static TtsChainConfig load(File dataFolder) {
		JsonObject root = new JsonObject();
		File file = ConfigPaths.ttsChain(dataFolder);
		if (file != null && file.isFile()) {
			try {
				JsonElement parsed = JsonParser.parseString(FileUtil.readString(file));
				if (parsed != null && parsed.isJsonObject()) {
					root = parsed.getAsJsonObject();
				}
			} catch (Throwable ex) {
				System.err.println("[TTS-Chain] 读取 " + file.getPath() + " 失败，使用默认配置：" + ex.getMessage());
			}
		} else if (file != null && !missingFileNoticed) {
			missingFileNoticed = true;
			System.out.println("[TTS-Chain] 未找到 " + file.getPath() + "，使用默认配置（ming-TTS "
					+ MingTtsApi.DEFAULT_HOST + "，不做变声）");
		}
		String host = JsonConfig.getNonBlankString(root, "mingHost", MingTtsApi.DEFAULT_HOST);
		String mingVoice = JsonConfig.getNonBlankString(root, "mingVoice", "");
		String instruction = JsonConfig.getNonBlankString(root, "instruction", "");
		String schema = JsonConfig.getNonBlankString(root, "instructionSchema",
				JsonConfig.getNonBlankString(root, "instruction_schema", "zh"));
		String svsVoice = JsonConfig.getNonBlankString(root, "svsVoice", "");
		int pitch = clamp(JsonConfig.getInt(root, "pitch", DEFAULT_PITCH), -24, 24);
		int filterRadius = clamp(JsonConfig.getInt(root, "filterRadius",
				JsonConfig.getInt(root, "filter_radius", DEFAULT_FILTER_RADIUS)), 0, 7);
		double protect = clamp(JsonConfig.getDouble(root, "protect", DEFAULT_PROTECT), 0d, 1d);
		boolean fallback = JsonConfig.getBool(root, "fallbackOnSvsError", true);
		return new TtsChainConfig(host, mingVoice, instruction, schema, svsVoice, pitch, filterRadius, protect,
				fallback, loadVoices(root, mingVoice, svsVoice));
	}

	/** 解析 {@code voices} 覆盖表；格式错误的项直接跳过。 */
	private static Map<String, Voice> loadVoices(JsonObject root, String defaultMing, String defaultSvs) {
		JsonObject overrides = JsonConfig.getObject(root, "voices");
		if (overrides == null || overrides.size() == 0) {
			return Collections.emptyMap();
		}
		Map<String, Voice> voices = new LinkedHashMap<>();
		for (Map.Entry<String, JsonElement> entry : overrides.entrySet()) {
			String chara = entry.getKey() == null ? "" : entry.getKey().trim();
			JsonElement value = entry.getValue();
			if (chara.isEmpty() || value == null || !value.isJsonObject()) {
				continue;
			}
			JsonObject item = value.getAsJsonObject();
			voices.put(chara, new Voice(JsonConfig.getNonBlankString(item, "mingVoice", defaultMing),
					JsonConfig.getNonBlankString(item, "svsVoice", defaultSvs)));
		}
		return Collections.unmodifiableMap(voices);
	}

	/**
	 * 取某个角色实际使用的音色。
	 *
	 * @param chara 朗读请求里的角色音色标识，可为 null
	 * @return 音色解析结果，永不为 null
	 */
	public Voice forChara(String chara) {
		if (chara != null) {
			Voice override = voices.get(chara.trim());
			if (override != null) {
				return override;
			}
		}
		return new Voice(mingVoice, svsVoice);
	}

	/** 启动日志：一眼看出这条链路会怎么跑。 */
	public void logSummary() {
		String ming = mingVoice == null ? (instruction != null ? "按语气指令（" + instruction + "）" : "按句子情感控制")
				: mingVoice;
		System.out.println("[TTS-Chain] ming-TTS=" + mingHost + " 音色=" + ming + "；SVS="
				+ (svsVoice == null ? "未配置（只做 ming 合成）" : svsVoice) + "，pitch=" + pitch + " filterRadius="
				+ filterRadius + " protect=" + protect + " do_split=false"
				+ (fallbackOnSvsError ? "，SVS 失败时回退原声" : "")
				+ (voices.isEmpty() ? "" : "，角色覆盖 " + voices.size() + " 项"));
	}

	private static int clamp(int value, int min, int max) {
		return value < min ? min : value > max ? max : value;
	}

	private static double clamp(double value, double min, double max) {
		return value < min ? min : value > max ? max : value;
	}
}
