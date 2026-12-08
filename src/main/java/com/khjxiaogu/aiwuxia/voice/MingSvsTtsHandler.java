package com.khjxiaogu.aiwuxia.voice;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.modelproxy.AttachmentFetcher;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.HealthCheck;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.ProgressReporter;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.RequestHandler;
import com.khjxiaogu.aiwuxia.modelproxy.LocalModelClient.Response;
import com.khjxiaogu.aiwuxia.modelproxy.ModelGenerationResult;
import com.khjxiaogu.aiwuxia.modelproxy.api.AudioParams;
import com.khjxiaogu.aiwuxia.modelproxy.api.LocalModelCall;
import com.khjxiaogu.aiwuxia.tools.ResourceLock;
import com.khjxiaogu.aiwuxia.tools.ResourceLock.ResourcePermit;
import com.khjxiaogu.aiwuxia.utils.FileUtil;
import com.khjxiaogu.aiwuxia.utils.JsonConfig;
import com.khjxiaogu.aiwuxia.vision.SvsApi;

/**
 * “ming-TTS 逐句合成 → 拼接 → SVS 变声”的朗读处理器，部署在本地模型服务进程里，
 * 用 {@code -DttsChain=mingsvs} 打开后替代原来的 {@link AudioLocalModelHandler}。
 * <p>
 * 输入与原来的 audio 通道完全一致（服务器下发的朗读请求 JSON：{@code chara} + {@code content}
 * 分段数组，每段带 {@code text} 与 {@code emotion}），处理过程：
 * </p>
 * <ol>
 *   <li><b>逐句合成</b>：按 {@code content} 的顺序逐段调用 ming-TTS 的 {@code POST /tts}。
 *       句子情感会映射成 ming 的情感（{@code 开心→高兴}、{@code 难过→悲伤} 等），并优先使用
 *       {@code 基础音色_情感} 变体（例如 {@code 灵心恬_悲伤}）；该变体不存在时退回基础音色。
 *       没配置 ming 音色时改用 ming 自己的情感控制（EMOTION 任务）。</li>
 *   <li><b>拼接</b>：各段的 WAV 统一解码成 44100 Hz / 16 bit / 单声道后按顺序拼成整段，避免
 *       {@code max_length} 自动分句导致的跨句语气跳变。</li>
 *   <li><b>SVS 变声</b>：中间 WAV 写到 {@value #CACHE_DIR}，通过
 *       {@code /aichat/tts/cache?file=...} 公开给 localemp 下载，再以 {@code do_split=false}
 *       （纯人声、不做伴奏分离）转换成目标音色。结果就是最终回复音频（localemp 回传 mp3）。</li>
 * </ol>
 * <p>
 * 为什么必须走 HTTP：localemp.py 只接受音频 URL（{@code url} 参数），不接受上传字节。
 * 中间文件在同一进程的 HTTP 服务（{@link VoiceModelLocalServer}，默认 8998）上公开，处理结束后
 * 立即删除。
 * </p>
 * <p>
 * 失败策略：{@code svsVoice} 留空表示不做变声（只返回 ming 合成结果）；SVS 转换失败时按
 * {@code fallbackOnSvsError}（默认 true）回退成 ming 原声，保证聊天仍有语音可用，同时在
 * {@code System.err} 打出失败原因。
 * </p>
 */
public final class MingSvsTtsHandler {

	/** 开关系统属性：{@code -DttsChain=mingsvs} 启用本链路；缺省/其它值保留原来的本机 TTS。 */
	public static final String SWITCH_PROPERTY = "ttsChain";
	/** 中间 WAV 公开地址的基址系统属性；缺省用本进程 HTTP 服务（8998）。 */
	public static final String BASE_URL_PROPERTY = "ttsChainBaseUrl";
	/** 中间 WAV 目录：同时被 {@link VoiceModelLocalServer} 用来对外提供下载。 */
	public static final String CACHE_DIR = "save/tts-cache";
	/** 中间 WAV 的公开路径（相对站点根 {@code /aichat}）。 */
	public static final String CACHE_PATH = "/tts/cache";
	/** 默认公开地址：本进程 HTTP 服务 + {@code /aichat}。 */
	public static final String DEFAULT_BASE_URL = "http://127.0.0.1:" + VoiceModelLocalServer.DEFAULT_PORT + "/aichat";
	/** SVS 处理占用的资源份数，与 {@code SvsLocalModelHandler} 保持一致。 */
	private static final int SVS_RESOURCE_AMOUNT = 4;
	/** 拼接统一使用的采样率：ming-TTS 输出即 44.1 kHz，localemp 的 do_split=false 也会重编码到 44.1 kHz。 */
	private static final float MERGE_SAMPLE_RATE = 44100f;

	/** 链路配置。 */
	private final TtsChainConfig config;
	/** ming-TTS 客户端。 */
	private final MingTtsApi ming;
	/** localemp（SVS）客户端。 */
	private final SvsApi svs;
	/** 与其它本地模型共享的资源锁。 */
	private final ResourceLock lock;
	/** 中间文件的公开基址（不带结尾斜杠）。 */
	private final String baseUrl;

	private MingSvsTtsHandler(TtsChainConfig config, ResourceLock lock, String svsHost) {
		this.config = config;
		this.ming = new MingTtsApi(config.mingHost);
		this.svs = new SvsApi(svsHost);
		this.lock = lock == null ? new ResourceLock(SVS_RESOURCE_AMOUNT) : lock;
		this.baseUrl = resolveBaseUrl();
	}

	/**
	 * 是否启用串联链路。
	 * <p>
	 * 只有 {@code -DttsChain=mingsvs}（大小写不敏感，也接受 {@code ming-svs} / {@code ming} /
	 * {@code chain}）才启用；缺省、{@code off}/{@code local}/{@code audio} 等都保持原来的本机 TTS。
	 * 开关是显式的：配置文件不存在不会自动启用，避免意外改变老部署的行为。
	 * </p>
	 *
	 * @return 启用返回 true
	 */
	public static boolean isEnabled() {
		String raw = System.getProperty(SWITCH_PROPERTY, "");
		String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
		if (value.isEmpty()) {
			return false;
		}
		switch (value) {
		case "mingsvs":
		case "ming-svs":
		case "ming":
		case "chain":
		case "on":
		case "true":
		case "yes":
		case "1":
			return true;
		default:
			return false;
		}
	}

	/**
	 * 创建处理器。
	 *
	 * @param lock       与其它本地模型共享的资源锁，可为 null
	 * @param dataFolder 运行数据目录（save/），用于读取 {@code config/tts-chain.json}
	 * @param svsHost    localemp.py 地址，空串表示按 {@code -DsvsHost} / 默认地址
	 * @return 请求处理器
	 */
	public static RequestHandler create(ResourceLock lock, File dataFolder, String svsHost) {
		TtsChainConfig config = TtsChainConfig.load(dataFolder);
		config.logSummary();
		System.out.println("[TTS-Chain] 情感映射（音色后缀）：" + MingEmotionMap.describe());
		MingSvsTtsHandler handler = new MingSvsTtsHandler(config, lock, svsHost);
		return new RequestHandler() {
			@Override
			public Response handle(JsonObject request) {
				return handler.handle(request, ProgressReporter.NOOP);
			}

			@Override
			public Response handle(JsonObject request, ProgressReporter progress) {
				return handler.handle(request, progress);
			}

			@Override
			public Response handle(LocalModelCall<?> call, ProgressReporter progress, AttachmentFetcher fetcher) {
				return handler.handle(call, progress);
			}

			@Override
			public long estimateEtaMs(LocalModelCall<?> call) {
				// 串联链路：ming-TTS 逐句合成 + SVS 变声，预计耗时为两段估计之和
				return Math.max(0L, Long.getLong("ttsEtaMs", 8000L))
						+ Math.max(0L, Long.getLong("svsEtaMs", 60000L));
			}
		};
	}

	/**
	 * 启动时判断是否具备朗读能力：ming-TTS 可达才算可用。
	 * <p>
	 * 不可用时先不向服务器声明 {@code audio}，之后由 {@link #healthCheck()} 在 ming-TTS 上线后
	 * 自动补报。
	 * </p>
	 *
	 * @param dataFolder 运行数据目录
	 * @return ming-TTS 可达时返回 true
	 */
	public static boolean available(File dataFolder) {
		TtsChainConfig config = TtsChainConfig.load(dataFolder);
		return new MingTtsApi(config.mingHost).isHealthy();
	}

	/**
	 * audio 能力的健康检查：ming-TTS 可达即健康。
	 *
	 * @return 健康检查，永不为 null
	 */
	public HealthCheck healthCheck() {
		return ming::isHealthy;
	}

	/**
	 * 按数据目录创建健康检查（供 {@code LocalModelConnectionService} 注册用），
	 * 与 {@link #healthCheck()} 的区别是不需要先建出处理器实例。
	 *
	 * @param dataFolder 运行数据目录
	 * @return 健康检查，永不为 null
	 */
	public static HealthCheck healthCheck(File dataFolder) {
		TtsChainConfig config = TtsChainConfig.load(dataFolder);
		MingTtsApi ming = new MingTtsApi(config.mingHost);
		return ming::isHealthy;
	}

	/** 新协议的入口：拿到类型化的 {@link AudioParams}。 */
	private Response handle(LocalModelCall<?> call, ProgressReporter progress) {
		AudioParams params = call.requireParams(AudioParams.class);
		return run(params.chara, params.content, call.reqid, progress);
	}

	/** 旧报文（字段平铺）的入口。 */
	private Response handle(JsonObject request, ProgressReporter progress) {
		String chara = JsonConfig.getTrimmed(request, "chara");
		String reqid = JsonConfig.getTrimmed(request, "reqid");
		List<Map<String, String>> content = new ArrayList<>();
		JsonArray array = JsonConfig.getArray(request, "content");
		if (array != null) {
			for (JsonElement element : array) {
				Map<String, String> segment = new LinkedHashMap<>();
				if (element != null && element.isJsonObject()) {
					for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
						JsonElement value = entry.getValue();
						if (value != null && value.isJsonPrimitive()) {
							segment.put(entry.getKey(), value.getAsString());
						}
					}
				}
				content.add(segment);
			}
		}
		return run(chara, content, reqid, progress);
	}

	/** 串起“逐句合成 → 拼接 → 变声”整条链路。 */
	private Response run(String chara, List<Map<String, String>> content, String reqid, ProgressReporter progress) {
		List<String> texts = new ArrayList<>();
		List<String> emotions = new ArrayList<>();
		if (content != null) {
			for (Map<String, String> segment : content) {
				if (segment == null) {
					continue;
				}
				String text = segment.get("text");
				if (text == null || text.trim().isEmpty()) {
					continue;
				}
				texts.add(text.trim());
				emotions.add(segment.get("emotion"));
			}
		}
		if (texts.isEmpty()) {
			throw new IllegalArgumentException("朗读内容为空，没有可合成的句子");
		}
		TtsChainConfig.Voice voice = config.forChara(chara);
		// 1) 逐句合成：按服务器给的 JSON 分段顺序一句一请求，语气/情感跟着分段走
		List<byte[]> segments = new ArrayList<>(texts.size());
		for (int i = 0; i < texts.size(); i++) {
			String emotion = emotions.get(i);
			progress.running("ming-TTS 合成第 " + (i + 1) + "/" + texts.size() + " 句",
					Long.getLong("ttsEtaMs", 0L));
			try {
				segments.add(ming.synthesize(buildRequest(voice, texts.get(i), emotion)));
			} catch (IOException ex) {
				throw new IllegalStateException("第 " + (i + 1) + " 句合成失败：" + ex.getMessage(), ex);
			}
		}
		// 2) 拼接成整段：不拼接会让 SVS 逐句变声，跨句音色/语气更跳
		byte[] merged = merge(segments);
		if (voice.svsVoice == null) {
			System.out.println("[TTS-Chain] ming 合成完成（未配置 SVS 音色，直接返回原声）：chara=" + chara
					+ " 句数=" + texts.size() + " 大小=" + merged.length + "B");
			return new Response(merged, "wav");
		}
		// 3) SVS 变声：中间文件公开给 localemp 下载，处理完立刻删除
		File intermediate = null;
		try {
			intermediate = publish(merged, reqid);
			String url = baseUrl + CACHE_PATH + "?file=" + intermediate.getName();
			byte[] converted = convert(url, voice.svsVoice, reqid, progress);
			System.out.println("[TTS-Chain] 链路完成：chara=" + chara + " 句数=" + texts.size() + " SVShost="
					+ svs.getHost() + " 输出=" + converted.length + "B");
			return new Response(converted, "mp3");
		} catch (Exception ex) {
			if (!config.fallbackOnSvsError) {
				throw new IllegalStateException("SVS 变声失败：" + rootMessage(ex), ex);
			}
			System.err.println("[TTS-Chain] SVS 变声失败，回退为 ming 原声：" + rootMessage(ex));
			ex.printStackTrace();
			return new Response(merged, "wav");
		} finally {
			if (intermediate != null && intermediate.exists() && !intermediate.delete()) {
				System.out.println("[TTS-Chain] 中间文件删除失败（下次启动可安全清理）：" + intermediate.getPath());
			}
		}
	}

	/** 拼一句的 ming-TTS 请求体：ip / instruction / emotion 三者互斥，同时传会被 ming 判为参数冲突。 */
	private JsonObject buildRequest(TtsChainConfig.Voice voice, String text, String emotion) {
		JsonObject body = new JsonObject();
		body.addProperty("text", text);
		if (voice.mingVoice != null) {
			// 内置音色优先级最高：ming 会忽略其它控制项，情感只能写进 {音色}_{情感} 变体
			body.addProperty("ip", emotionVariant(voice.mingVoice, emotion));
		} else if (config.instruction != null) {
			body.addProperty("instruction", config.instruction);
			body.addProperty("instruction_schema",
					"en".equalsIgnoreCase(config.instructionSchema) ? "en" : "zh");
		} else {
			String mapped = MingEmotionMap.emotionField(emotion);
			if (mapped != null) {
				body.addProperty("emotion", mapped);
			}
		}
		return body;
	}

	/**
	 * 把句子情感拼成 ming 的情感音色变体（{@code 基座名_情感}）。
	 * <p>
	 * ming 的每个基座只支持一部分情感，不能随意组合，所以按
	 * {@link MingEmotionMap#suffixCandidates(String)} 给出的顺序逐个试：目标情感优先，
	 * 该基座没有就换最接近的，全都没有时退回不带情感后缀的基础音色。
	 * </p>
	 *
	 * @param base    基础音色 id（也可能本身就是情感变体）
	 * @param emotion 句子情感（{@link VoiceTagger} 的中文标签）
	 * @return 可用的音色 id
	 */
	private String emotionVariant(String base, String emotion) {
		// 配置里直接写了 {基座}_{情感} 的完整 id 时不再叠加
		if (MingEmotionMap.isEmotionalVoiceId(base)) {
			return base;
		}
		List<String> suffixes = MingEmotionMap.suffixCandidates(emotion);
		if (suffixes.isEmpty()) {
			return base;
		}
		Set<String> ids = ming.voiceIds();
		if (ids.isEmpty()) {
			// 拿不到音色列表（ming 未就绪或接口变化）：不猜组合，直接用基础音色
			return base;
		}
		for (String suffix : suffixes) {
			String candidate = base + "_" + suffix;
			if (ids.contains(candidate)) {
				return candidate;
			}
		}
		return base;
	}

	/**
	 * 把各段 WAV 拼成一段 44100 Hz / 16 bit / 单声道音频。
	 * <p>
	 * 采样率或声道数不同的段先转换成统一格式再拼，避免直接拼字节导致时长/音高错乱；
	 * 某一段解码失败时按“整条链路失败”上报，交给上层回退逻辑处理。
	 * </p>
	 */
	private static byte[] merge(List<byte[]> segments) {
		AudioFormat target = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, MERGE_SAMPLE_RATE, 16, 1, 2,
				MERGE_SAMPLE_RATE, false);
		ByteArrayOutputStream pcm = new ByteArrayOutputStream();
		for (byte[] wav : segments) {
			try (AudioInputStream in = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))) {
				AudioInputStream source = in;
				AudioInputStream converted = null;
				if (!target.matches(in.getFormat())) {
					converted = AudioSystem.getAudioInputStream(target, in);
					source = converted;
				}
				pcm.write(FileUtil.readAll(source));
				if (converted != null) {
					converted.close();
				}
			} catch (UnsupportedAudioFileException | IOException ex) {
				throw new IllegalStateException("ming-TTS 返回的音频无法解析：" + rootMessage(ex), ex);
			}
		}
		PcmToWavConverter converter = new PcmToWavConverter(Math.round(MERGE_SAMPLE_RATE));
		converter.addPcm(pcm.toByteArray());
		try {
			return converter.saveAsWav();
		} catch (IOException ex) {
			throw new IllegalStateException("拼接音频失败：" + rootMessage(ex), ex);
		}
	}

	/** 把中间 WAV 写到公开目录，返回文件句柄。 */
	private File publish(byte[] wav, String reqid) {
		File dir = new File(CACHE_DIR);
		if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
			throw new IllegalStateException("无法创建中间音频目录：" + dir.getAbsolutePath());
		}
		String name = UUID.randomUUID().toString() + ".wav";
		File file = new File(dir, name);
		try {
			FileUtil.transfer(wav, file);
		} catch (IOException ex) {
			throw new IllegalStateException("写入中间音频失败：" + rootMessage(ex), ex);
		}
		System.out.println("[TTS-Chain] 中间音频已公开：" + baseUrl + CACHE_PATH + "?file=" + name + "（reqid=" + reqid
				+ "）");
		return file;
	}

	/**
	 * 调 localemp 做 SVS 变声（{@code do_split=false}：纯人声，不做伴奏分离与混音）。
	 * <p>
	 * 与 {@code SvsLocalModelHandler} 一致：先拿资源锁再下发，避免和生图/视频抢显存。
	 * </p>
	 *
	 * @param url   中间音频的公开地址
	 * @param voice 目标 RVC 模型名
	 * @param reqid 原请求 ID（只用于拼装回调 ID 与日志）
	 * @return 变声后的音频（localemp 回传 mp3）
	 * @throws Exception 资源等待被中断、localemp 失败或回调没有音频
	 */
	private byte[] convert(String url, String voice, String reqid, ProgressReporter progress) throws Exception {
		try (ResourcePermit permit = lock.acquire(SVS_RESOURCE_AMOUNT, ProgressReporter.arrivalTimeOf(progress))) {
			progress.running("SVS 变声（split=false）", Long.getLong("svsEtaMs", 60000L));
			ModelGenerationResult result = svs.convert(url, voice, null, config.pitch, config.filterRadius,
					config.protect, false, reqid);
			byte[] data = result == null ? null : result.data();
			if (data == null || data.length == 0) {
				throw new IllegalStateException("localemp 没有返回变声音频");
			}
			return data;
		}
	}

	/** 中间文件的公开基址：{@code -DttsChainBaseUrl} 优先，缺省用本进程 HTTP 服务。 */
	private static String resolveBaseUrl() {
		String value = System.getProperty(BASE_URL_PROPERTY, "");
		value = value == null ? "" : value.trim();
		if (value.isEmpty()) {
			value = DEFAULT_BASE_URL;
		}
		while (value.endsWith("/")) {
			value = value.substring(0, value.length() - 1);
		}
		return value;
	}

	/** 取最内层异常的消息。 */
	private static String rootMessage(Throwable ex) {
		Throwable cause = ex;
		while (cause != null && cause.getCause() != null && cause.getCause() != cause) {
			cause = cause.getCause();
		}
		if (cause == null) {
			return "未知错误";
		}
		String message = cause.getMessage();
		return message == null || message.trim().isEmpty() ? cause.getClass().getSimpleName() : message;
	}
}
