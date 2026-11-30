package com.khjxiaogu.aiwuxia.voice;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 项目原有情感标签 → ming-TTS 情感词表的映射表。
 * <p>
 * 来源：{@code C:\GPTSOVITS\ming-tts\API.md}「内置情感音色速查」。这里有两套**不通用**的词表，
 * 必须分开映射：
 * </p>
 * <ul>
 *   <li><b>音色后缀</b>：内置情感音色 id 形如 {@code 基座名_情感}（例如 {@code 灵心恬_悲伤}），
 *       后缀只有 {@code 高兴 / 悲伤 / 生气 / 恐惧 / 厌恶 / 惊讶 / 中性} 七种；</li>
 *   <li><b>{@code emotion} 字段</b>：{@code /tts} 的情感控制参数，取值是
 *       {@code 高兴 / 悲伤 / 愤怒 / 恐惧 / 厌恶 / 惊讶 / 中性}。注意同一个情绪在两套词表里
 *       写法不同：音色后缀是 {@code 生气}，{@code emotion} 字段是 {@code 愤怒}。</li>
 * </ul>
 * <p>
 * 项目侧（{@link VoiceTagger} 的情感标注）沿用旧词表，映射关系如下：
 * </p>
 * <table border="1">
 *   <caption>情感映射表</caption>
 *   <tr><th>项目情感</th><th>音色后缀（ip）</th><th>emotion 字段</th></tr>
 *   <tr><td>开心</td><td>高兴</td><td>高兴</td></tr>
 *   <tr><td>吃惊</td><td>惊讶</td><td>惊讶</td></tr>
 *   <tr><td>恐惧</td><td>恐惧</td><td>恐惧</td></tr>
 *   <tr><td>难过</td><td>悲伤</td><td>悲伤</td></tr>
 *   <tr><td>生气</td><td>生气</td><td>愤怒</td></tr>
 *   <tr><td>中立</td><td>中性</td><td>中性</td></tr>
 *   <tr><td>厌恶</td><td>厌恶</td><td>厌恶</td></tr>
 * </table>
 * <p>
 * 另外 ming-TTS 的每个基座只支持其中一部分情感（{@code 灵心恬} 支持 7 种，{@code 灵律雅} 只支持
 * 恐惧/生气/高兴），**不能随意组合**。所以本类还提供近似情感的回退顺序
 * （{@link #suffixCandidates(String)}）：优先用目标情感，该基座没有这个变体就换最接近的，
 * 全都没有时调用方退回不带情感的基础音色。
 * </p>
 */
public final class MingEmotionMap {

	/** 音色后缀的合法取值（{@code ip} 里下划线后面的部分）。 */
	public static final Set<String> VOICE_SUFFIXES = Collections.unmodifiableSet(new HashSet<>(
			Arrays.asList("高兴", "悲伤", "生气", "恐惧", "厌恶", "惊讶", "中性")));

	/** {@code /tts} 的 {@code emotion} 字段合法取值。 */
	public static final Set<String> EMOTION_FIELD_VALUES = Collections.unmodifiableSet(new HashSet<>(
			Arrays.asList("高兴", "悲伤", "愤怒", "恐惧", "厌恶", "惊讶", "中性")));

	/** 项目情感 → 音色后缀。 */
	private static final Map<String, String> SUFFIX = new HashMap<>();
	/** 项目情感 → {@code emotion} 字段取值。 */
	private static final Map<String, String> FIELD = new HashMap<>();
	/** 项目情感 → 音色后缀的近似回退顺序（第一项就是目标情感）。 */
	private static final Map<String, List<String>> FALLBACK = new HashMap<>();

	static {
		// 项目情感：开心 / 吃惊 / 恐惧 / 难过 / 生气 / 中立 / 厌恶
		put("开心", "高兴", "高兴", "高兴", "惊讶", "中性");
		put("吃惊", "惊讶", "惊讶", "惊讶", "恐惧", "高兴", "中性");
		put("恐惧", "恐惧", "恐惧", "恐惧", "惊讶", "悲伤", "中性");
		put("难过", "悲伤", "悲伤", "悲伤", "中性", "恐惧");
		put("生气", "生气", "愤怒", "生气", "厌恶", "惊讶", "中性");
		put("中立", "中性", "中性", "中性");
		put("厌恶", "厌恶", "厌恶", "厌恶", "生气", "中性", "惊讶");

		// ming 自己的词表也直接认：配置里手写 "悲伤" / "愤怒" 这类值时不用再查表
		alias("高兴", "高兴", "高兴", "高兴", "惊讶", "中性");
		alias("惊讶", "惊讶", "惊讶", "惊讶", "恐惧", "高兴", "中性");
		alias("悲伤", "悲伤", "悲伤", "悲伤", "中性", "恐惧");
		alias("愤怒", "生气", "愤怒", "生气", "厌恶", "惊讶", "中性");
		alias("中性", "中性", "中性", "中性");
		alias("厌恶", "厌恶", "厌恶", "厌恶", "生气", "中性", "惊讶");
	}

	private MingEmotionMap() {
	}

	/**
	 * 登记一条映射。
	 *
	 * @param emotion       项目情感
	 * @param suffix        音色后缀
	 * @param field         {@code emotion} 字段取值
	 * @param suffixFallback 音色后缀的回退顺序（第一项必须是 {@code suffix}）
	 */
	private static void put(String emotion, String suffix, String field, String... suffixFallback) {
		SUFFIX.put(emotion, suffix);
		FIELD.put(emotion, field);
		FALLBACK.put(emotion, Collections.unmodifiableList(Arrays.asList(suffixFallback)));
	}

	/** ming 原生词表的别名，映射到与项目情感相同的目标。 */
	private static void alias(String emotion, String suffix, String field, String... suffixFallback) {
		put(emotion, suffix, field, suffixFallback);
	}

	/**
	 * 项目情感 → ming 情感音色后缀（{@code ip} 里下划线后面的部分）。
	 *
	 * @param emotion 项目情感标签，可为 null
	 * @return 音色后缀；无法识别时返回 null
	 */
	public static String voiceSuffix(String emotion) {
		return lookup(SUFFIX, emotion);
	}

	/**
	 * 项目情感 → {@code /tts} 的 {@code emotion} 字段取值。
	 * <p>
	 * 与音色后缀不是一回事：{@code 生气} 在这里要写成 {@code 愤怒}，混用会被 ming 判为 422。
	 * </p>
	 *
	 * @param emotion 项目情感标签，可为 null
	 * @return {@code emotion} 字段取值；无法识别时返回 null
	 */
	public static String emotionField(String emotion) {
		return lookup(FIELD, emotion);
	}

	/**
	 * 音色后缀候选顺序：目标情感在前，其后是该基座没有这个变体时可以接受的最接近的情感。
	 * <p>
	 * 调用方按顺序逐个拼 {@code 基座_后缀} 试，命中第一个就够；一个都不命中时退回基础音色
	 * （不带情感后缀的那种），不要强行组合出 ming 不存在的 id。
	 * </p>
	 *
	 * @param emotion 项目情感标签，可为 null
	 * @return 候选后缀列表（可能为空），永不为 null
	 */
	public static List<String> suffixCandidates(String emotion) {
		String key = emotion == null ? null : emotion.trim();
		if (key == null || key.isEmpty()) {
			return Collections.emptyList();
		}
		List<String> candidates = FALLBACK.get(key);
		return candidates == null ? Collections.emptyList() : candidates;
	}

	/**
	 * 判断一个音色 id 是否已经是带情感后缀的变体（形如 {@code 基座_后缀}）。
	 *
	 * @param voiceId 音色 id
	 * @return 带合法情感后缀时返回 true
	 */
	public static boolean isEmotionalVoiceId(String voiceId) {
		if (voiceId == null) {
			return false;
		}
		int index = voiceId.lastIndexOf('_');
		return index > 0 && index < voiceId.length() - 1
				&& VOICE_SUFFIXES.contains(voiceId.substring(index + 1));
	}

	/**
	 * 取音色 id 的基座名（去掉情感后缀）；不带情感后缀时原样返回。
	 *
	 * @param voiceId 音色 id，可为 null
	 * @return 基座名，入参为 null 时返回 null
	 */
	public static String baseOf(String voiceId) {
		if (!isEmotionalVoiceId(voiceId)) {
			return voiceId;
		}
		return voiceId.substring(0, voiceId.lastIndexOf('_'));
	}

	/**
	 * 取音色 id 的情感后缀。
	 *
	 * @param voiceId 音色 id，可为 null
	 * @return 情感后缀；不是情感变体时返回 null
	 */
	public static String suffixOf(String voiceId) {
		return isEmotionalVoiceId(voiceId) ? voiceId.substring(voiceId.lastIndexOf('_') + 1) : null;
	}

	/** 全部已登记的项目情感（调试与日志用）。 */
	public static List<String> projectEmotions() {
		return Collections.unmodifiableList(new ArrayList<>(Arrays.asList("开心", "吃惊", "恐惧", "难过", "生气", "中立",
				"厌恶")));
	}

	/**
	 * 把映射表压成一行文本用于启动日志，方便部署时核对是否与预期一致。
	 *
	 * @return 形如 {@code 开心→高兴、…、生气→生气(emotion=愤怒)…} 的说明
	 */
	public static String describe() {
		StringBuilder text = new StringBuilder();
		for (String emotion : projectEmotions()) {
			if (text.length() > 0) {
				text.append('、');
			}
			String suffix = voiceSuffix(emotion);
			String field = emotionField(emotion);
			text.append(emotion).append('→').append(suffix);
			if (field != null && !field.equals(suffix)) {
				// 音色后缀与 emotion 字段词表不同的项（生气/愤怒）单独标出来，避免部署时混用
				text.append("(emotion=").append(field).append(')');
			}
		}
		return text.toString();
	}

	private static String lookup(Map<String, String> table, String emotion) {
		if (emotion == null) {
			return null;
		}
		String key = emotion.trim();
		return key.isEmpty() ? null : table.get(key);
	}
}
