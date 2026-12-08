package com.khjxiaogu.aiwuxia.modelproxy.protocol;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * 本地模型通道二进制分块文件协议。
 * <p>
 * 结果文件不再包在文本 JSON 的 Base64 里，而是按下面的二进制帧分块发送，每块内容体最大
 * {@value #DEFAULT_FILE_CHUNK_SIZE} 字节（5 MiB），超过时分成多块：
 * </p>
 * <pre>
 * +--------+----------+--------+-----------+----------+---------+---------+---------+
 * | magic  | reqidLen | reqid  | formatLen | format   | current | total   | content |
 * | 4 'LMF1' | uint16 | UTF-8  | uint16    | UTF-8    | uint32  | uint32  | 剩余字节 |
 * +--------+----------+--------+-----------+----------+---------+---------+---------+
 * </pre>
 * <p>
 * {@code reqid} 与 {@code format} 长度不固定，因此都带长度前缀；{@code current} 从 1 开始，
 * {@code total} 为分包总数。服务端收齐 {@code 1..total} 后才拼接并完成请求，超时或分包不完整
 * 视为失败并丢弃已收到的块（见 {@link FileChunkAssembler}）。
 * </p>
 * <p>
 * 文本报文（请求、响应、进度、能力集合）仍然走 JSON，只有文件内容走本协议。
 * </p>
 * <p>
 * 取消任务也走文本报文：服务器发 {@link #TYPE_CANCEL}，执行方回 {@link #TYPE_CANCEL_RESULT}。
 * 是否可取消由执行方按任务的实际实现决定；取消成功时执行方给出“未消费部分”的返还比例
 * （{@link #FIELD_REFUND}，0~1），服务器据此退还预扣配额，剩余部分视为已经消费、不再退还。
 * 任务还在排队（没有开始调用本地模型）时该比例固定为 {@code 1}。
 * </p>
 */
public final class LocalModelProtocol {

	/** 报文类型字段。 */
	public static final String FIELD_TYPE = "type";
	/** 请求 ID 字段。 */
	public static final String FIELD_REQID = "reqid";
	/** 响应数据（Base64）字段。 */
	public static final String FIELD_DATA = "data";
	/** 响应格式字段。 */
	public static final String FIELD_FORMAT = "format";
	/** 对象存储重定向结果：文件 id（48 位 Base64，可带扩展名）。 */
	public static final String FIELD_FILE_ID = "file_id";
	/** 对象存储重定向结果：对象存储地址（http(s)）。 */
	public static final String FIELD_URL = "url";
	/** 对象存储重定向结果：内容类型（可选）。 */
	public static final String FIELD_CONTENT_TYPE = "content_type";
	/** 对象存储重定向结果：文件大小（可选，字节）。 */
	public static final String FIELD_SIZE = "size";
	/**
	 * 对象存储重定向结果：对象存储费（可选，token）。
	 * <p>
	 * 只在“客户端自行上传对象存储”并以 url/id 方式返回结果时附带；服务端不区分模型类型，
	 * 统一按“对象存储费”记账。按字节回传的结果不会带这个字段。
	 * </p>
	 */
	public static final String FIELD_STORAGE_TOKENS = "storage_tokens";
	/** 错误说明字段。 */
	public static final String FIELD_ERROR = "error";
	/**
	 * 取消结果字段：是否成功取消。
	 * <p>
	 * 只有执行方（本地模型连接器）知道任务当前能不能停：排队阶段没开始消耗可以直接取消，
	 * 已经下发给本地软件的任务则要看该模型的实际实现。{@code false} 表示任务会继续执行，
	 * 服务器不能按“已取消”处理。
	 * </p>
	 */
	public static final String FIELD_SUCCESS = "success";
	/**
	 * 取消结果字段：返还比例（0~1）。
	 * <p>
	 * 取消成功时由执行方给出本次任务<b>未消费部分</b>占预扣配额的比例：服务器按该比例退还预扣
	 * 配额，剩余部分视为已经消费、照常扣除。排队中取消时该比例固定为 {@code 1}（还没有产生
	 * 任何本地模型消费）。
	 * </p>
	 */
	public static final String FIELD_REFUND = "refund";
	/** 取消报文里的说明字段（取消原因或取消结果说明）。 */
	public static final String FIELD_REASON = "reason";
	/** 能力集合字段。 */
	public static final String FIELD_MODEL_TYPES = "model_types";
	/**
	 * 协议能力标记字段（字符串数组）。
	 * <p>
	 * 与 {@link #FIELD_MODEL_TYPES} 并列：模型类型说明“这台机器能跑什么模型”，能力标记说明
	 * “这条连接支持协议的哪些可选部分”。服务器据此决定能不能把大报文/多媒体文件直接塞进报文，
	 * 不需要事先知道连接器是程序还是浏览器。
	 * </p>
	 */
	public static final String FIELD_FLAGS = "flags";
	/**
	 * 能力标记：支持分块收发大报文。
	 * <p>
	 * 声明该标记的连接可以接收按 {@code LMR1} 分块下发的请求，也可以接收/发送按 {@code LMF1}
	 * 分块回传的结果文件；因此服务器可以直接把图片等多媒体内容放进报文，而不是只给一个链接。
	 * </p>
	 */
	public static final String FLAG_CHUNKED = "chunked";
	/**
	 * 能力标记：支持取消任务。
	 * <p>
	 * 声明该标记的连接可以接收 {@code cancel} 报文，并按 {@code cancel.result} 回执“是否取消成功
	 * + 返还比例”。未声明的连接（例如老版本连接器、浏览器接入页）不会收到取消报文，服务器
	 * 直接按“不支持取消”处理，避免发出无人应答的报文。
	 * </p>
	 */
	public static final String FLAG_CANCEL = "cancel";
	/** 已知能力标记（用于文档与校验；未知标记按普通字符串保存，便于将来扩展）。 */
	public static final List<String> KNOWN_FLAGS = java.util.Collections
			.unmodifiableList(java.util.Arrays.asList(FLAG_CHUNKED, FLAG_CANCEL));
	/** 任务状态字段。 */
	public static final String FIELD_STATUS = "status";
	/** 进度比例字段（0~1，可选）。 */
	public static final String FIELD_PROGRESS = "progress";
	/** 预计总耗时字段（毫秒，可选）；没有真实进度时前端据此按 10% 步进到 90%。 */
	public static final String FIELD_ETA = "eta";
	/**
	 * 排队预计时长字段（毫秒，可选）。
	 * <p>
	 * 只用于 {@link #STATUS_QUEUED}：表示“还要等多久才开始执行”，由执行方在任务入队时按
	 * 队列里前面所有任务的预计耗时累计算出；配合 {@link #FIELD_ETA}（本任务预计耗时）可以得到
	 * “任务预计完成”的时间。
	 * </p>
	 */
	public static final String FIELD_QUEUE_ETA = "queue_eta";
	/** 进度说明字段（可选）。 */
	public static final String FIELD_MESSAGE = "message";
	/**
	 * 调用者标识字段（服务器 → 连接器，可选）。
	 * <p>
	 * 服务器为每个真实用户生成一个随机、与真实 uid 无关的标识，只用于连接器做“同类任务按调用者
	 * 公平轮转”的排队；真实用户 ID 与请求来源不会发给连接器。
	 * </p>
	 */
	public static final String FIELD_CALLER = "caller";

	/** 报文类型：进度上报。 */
	public static final String TYPE_PROGRESS = "progress";
	/**
	 * 报文类型：服务器请求取消某个任务。
	 * <p>
	 * 报文形如 {@code {"type":"cancel","reqid":"...","reason":"..."}}。是否真的能取消由执行方
	 * 决定：执行方必须回一条 {@link #TYPE_CANCEL_RESULT} 报文，说明是否取消成功以及未消费部分
	 * 的返还比例。
	 * </p>
	 */
	public static final String TYPE_CANCEL = "cancel";
	/**
	 * 报文类型：执行方返回取消结果。
	 * <p>
	 * 报文形如 {@code {"type":"cancel.result","reqid":"...","success":true,"refund":1,"reason":"..."}}。
	 * </p>
	 */
	public static final String TYPE_CANCEL_RESULT = "cancel.result";
	/** 报文类型：能力集合变更/回执。 */
	public static final String TYPE_CAPABILITIES = "capabilities";
	/** 报文类型：客户端按需拉取附件。 */
	public static final String TYPE_ATTACHMENT_GET = "attachment.get";
	/** 报文类型：附件拉取失败。 */
	public static final String TYPE_ATTACHMENT_ERROR = "attachment.error";
	/**
	 * 报文类型：连接器定期上报的排队状态（当前队列顺序）。
	 * <p>
	 * 报文形如 {@code {"type":"queue_state","queued":["r2","r1"],"running":["r3"]}}：
	 * {@code queued} 是<b>整个节点</b>仍在排队（尚未开始执行）的请求 ID，按计划执行顺序排列
	 * （不按模型类型分组）；{@code running} 给出已经开始执行的任务。服务器据此核对已下发的任务
	 * 是否还在连接器上，连续多次缺失即判定任务失败，不必等超时。
	 * </p>
	 */
	public static final String TYPE_QUEUE_STATE = "queue_state";
	/** 排队状态报文里的排队请求字段（按节点整体排序的请求 ID 数组）。 */
	public static final String FIELD_QUEUED = "queued";
	/** 排队状态报文里的执行中请求字段。 */
	public static final String FIELD_RUNNING = "running";
	/** 附件 ID 字段。 */
	public static final String FIELD_ATTACHMENT_ID = "id";
	/**
	 * 附件拉取失败时给调用方的处理提示。
	 * <p>
	 * 本地模型拿不到附件字节（不存在、已过期、URL 无法下载、超时等）时，把这句话一并放进
	 * 错误说明：提示服务端/AI 改用对象存储图片 id 或一个可以直接 GET 获取的 URL 重新发起调用，
	 * 而不是继续用同一个拉不到的引用重试。
	 * </p>
	 */
	public static final String ATTACHMENT_UNAVAILABLE_HINT = "文件无法获取，请返回图片id或者可直接GET获取的url";

	/** 任务状态：排队中（正在等待本地资源锁）。 */
	public static final String STATUS_QUEUED = "queued";
	/** 任务状态：执行中（请求已经下发给对应的本地软件）。 */
	public static final String STATUS_RUNNING = "running";

	/** 二进制文件分块魔数。 */
	public static final byte[] FILE_MAGIC = { 'L', 'M', 'F', '1' };
	/** 请求分块魔数：服务器把过大的模型请求分块下发给连接器时使用。 */
	public static final byte[] REQUEST_MAGIC = { 'L', 'M', 'R', '1' };
	/** 附件分块魔数：服务器按需把附件字节回传给客户端。 */
	public static final byte[] ATTACHMENT_MAGIC = { 'L', 'M', 'A', '1' };
	/** 每块内容体上限：5 MiB。 */
	public static final int DEFAULT_FILE_CHUNK_SIZE = 5 * 1024 * 1024;
	/**
	 * 请求分块默认大小：1 MiB。
	 * <p>
	 * 请求比结果更“怕大帧”：经过反向代理时单个 WebSocket 帧过大会被拒绝或缓冲，因此请求默认用
	 * 更小的块；可用 {@code -DlocalModelRequestChunkSize} 调整。
	 * </p>
	 */
	public static final int DEFAULT_REQUEST_CHUNK_SIZE = 1024 * 1024;
	/** 请求 ID 的 UTF-8 长度上限。 */
	public static final int MAX_REQID_BYTES = 512;
	/** 格式名的 UTF-8 长度上限。 */
	public static final int MAX_FORMAT_BYTES = 64;

	private LocalModelProtocol() {
	}

	/**
	 * 解析一条文本报文；不是合法 JSON 对象时返回 null（调用方自行忽略）。
	 *
	 * @param raw 原始报文
	 * @return JSON 对象或 null
	 */
	public static JsonObject parse(String raw) {
		if (raw == null || raw.trim().isEmpty()) {
			return null;
		}
		try {
			JsonElement element = JsonParser.parseString(raw);
			return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
		} catch (RuntimeException ex) {
			return null;
		}
	}

	/** 报文类型（{@code type} 字段），没有时返回空串。 */
	public static String typeOf(JsonObject message) {
		if (message == null || !message.has(FIELD_TYPE) || message.get(FIELD_TYPE).isJsonNull()) {
			return "";
		}
		String type = message.get(FIELD_TYPE).getAsString();
		return type == null ? "" : type.trim();
	}

	/** 是否是进度上报报文。 */
	public static boolean isProgress(JsonObject message) {
		return TYPE_PROGRESS.equalsIgnoreCase(typeOf(message));
	}

	/** 是否是能力集合报文（变更或回执）。 */
	public static boolean isCapabilities(JsonObject message) {
		return TYPE_CAPABILITIES.equalsIgnoreCase(typeOf(message));
	}

	/** 是否是“请求取消任务”报文。 */
	public static boolean isCancel(JsonObject message) {
		return TYPE_CANCEL.equalsIgnoreCase(typeOf(message));
	}

	/** 是否是“取消结果”报文。 */
	public static boolean isCancelResult(JsonObject message) {
		return TYPE_CANCEL_RESULT.equalsIgnoreCase(typeOf(message));
	}

	/** 是否是连接器定期上报的排队状态报文。 */
	public static boolean isQueueState(JsonObject message) {
		return TYPE_QUEUE_STATE.equalsIgnoreCase(typeOf(message));
	}

	/** 请求里的调用者标识；没有或为空时返回空串。 */
	public static String caller(JsonObject message) {
		if (message == null || !message.has(FIELD_CALLER) || message.get(FIELD_CALLER).isJsonNull()) {
			return "";
		}
		String caller = message.get(FIELD_CALLER).getAsString();
		return caller == null ? "" : caller.trim();
	}

	/**
	 * 构造排队状态报文。
	 * <p>
	 * 排队顺序是整个节点共享的一条队列（不按模型类型分组）：数组顺序就是节点计划执行顺序。
	 * </p>
	 *
	 * @param queued  仍在该节点排队（尚未开始执行）的请求 ID，按计划执行顺序；可为 null
	 * @param running 已经开始执行的任务 ID；可为 null
	 * @return 报文
	 */
	public static JsonObject queueState(Collection<String> queued, Collection<String> running) {
		JsonObject message = new JsonObject();
		message.addProperty(FIELD_TYPE, TYPE_QUEUE_STATE);
		message.add(FIELD_QUEUED, requestIdArray(queued));
		message.add(FIELD_RUNNING, requestIdArray(running));
		return message;
	}

	/** 把请求 ID 集合转成去空白的 JSON 数组。 */
	private static JsonArray requestIdArray(Collection<String> reqids) {
		JsonArray array = new JsonArray();
		if (reqids != null) {
			for (String reqid : reqids) {
				if (reqid != null && !reqid.trim().isEmpty()) {
					array.add(reqid.trim());
				}
			}
		}
		return array;
	}

	/**
	 * 解析排队状态里的节点排队顺序。
	 * <p>
	 * 兼容早期按模型类型分组的 {@code queues} 报文：没有 {@code queued} 字段时按分组顺序展开成
	 * 一条队列。
	 * </p>
	 *
	 * @param message 报文
	 * @return 排队中的请求 ID（按上报顺序），永不为 null
	 */
	public static List<String> queuedRequests(JsonObject message) {
		if (message == null) {
			return new ArrayList<>();
		}
		List<String> result = readRequestIdArray(message.get(FIELD_QUEUED));
		if (!result.isEmpty()) {
			return result;
		}
		// 兼容旧版：{"queues":[{"type":"sdxl","reqids":[...]}...]}
		JsonElement legacyGroups = message.get("queues");
		if (legacyGroups != null && legacyGroups.isJsonArray()) {
			for (JsonElement group : legacyGroups.getAsJsonArray()) {
				if (group == null || !group.isJsonObject()) {
					continue;
				}
				result.addAll(readRequestIdArray(group.getAsJsonObject().get("reqids")));
			}
		}
		return result;
	}

	/** 读取请求 ID 数组；元素不是字符串或为空时跳过。 */
	private static List<String> readRequestIdArray(JsonElement element) {
		List<String> result = new ArrayList<>();
		if (element == null || !element.isJsonArray()) {
			return result;
		}
		for (JsonElement id : element.getAsJsonArray()) {
			if (id != null && id.isJsonPrimitive()) {
				String reqid = id.getAsString();
				if (reqid != null && !reqid.trim().isEmpty()) {
					result.add(reqid.trim());
				}
			}
		}
		return result;
	}

	/**
	 * 解析排队状态里的执行中请求。
	 *
	 * @param message 报文
	 * @return 执行中的请求 ID，永不为 null
	 */
	public static List<String> runningRequests(JsonObject message) {
		return message == null ? new ArrayList<>() : readRequestIdArray(message.get(FIELD_RUNNING));
	}

	/**
	 * 排队状态里全部“仍在节点上”的请求 ID：排队中的（按上报顺序）+ 执行中的。
	 *
	 * @param message 报文
	 * @return 请求 ID 集合，永不为 null
	 */
	public static Set<String> pendingRequestIds(JsonObject message) {
		Set<String> result = new LinkedHashSet<>(queuedRequests(message));
		result.addAll(runningRequests(message));
		return result;
	}

	/** 请求 ID；没有时返回空串。 */
	public static String reqid(JsonObject message) {
		if (message == null || !message.has(FIELD_REQID) || message.get(FIELD_REQID).isJsonNull()) {
			return "";
		}
		String reqid = message.get(FIELD_REQID).getAsString();
		return reqid == null ? "" : reqid.trim();
	}

	/** 请求里的模型类型（{@code type} 字段），没有或不是纯类型名时返回空串。 */
	public static String requestModelType(JsonObject request) {
		String type = typeOf(request);
		if (type.isEmpty() || TYPE_PROGRESS.equalsIgnoreCase(type) || TYPE_CAPABILITIES.equalsIgnoreCase(type)
				|| TYPE_ATTACHMENT_GET.equalsIgnoreCase(type) || TYPE_ATTACHMENT_ERROR.equalsIgnoreCase(type)
				|| TYPE_CANCEL.equalsIgnoreCase(type) || TYPE_CANCEL_RESULT.equalsIgnoreCase(type)
				|| TYPE_QUEUE_STATE.equalsIgnoreCase(type)) {
			return "";
		}
		return type;
	}

	/**
	 * 构造“请求取消任务”报文。
	 *
	 * @param reqid  要取消的请求 ID
	 * @param reason 取消原因，可为 null
	 * @return 报文
	 */
	public static JsonObject cancel(String reqid, String reason) {
		JsonObject message = new JsonObject();
		message.addProperty(FIELD_TYPE, TYPE_CANCEL);
		message.addProperty(FIELD_REQID, reqid == null ? "" : reqid);
		if (reason != null && !reason.trim().isEmpty()) {
			message.addProperty(FIELD_REASON, reason.trim());
		}
		return message;
	}

	/**
	 * 构造“取消结果”报文。
	 *
	 * @param reqid   请求 ID
	 * @param success 是否取消成功
	 * @param refund  未消费部分的返还比例（0~1）；取消失败时按 0 处理
	 * @param reason  说明，可为 null
	 * @return 报文
	 */
	public static JsonObject cancelResult(String reqid, boolean success, double refund, String reason) {
		JsonObject message = new JsonObject();
		message.addProperty(FIELD_TYPE, TYPE_CANCEL_RESULT);
		message.addProperty(FIELD_REQID, reqid == null ? "" : reqid);
		message.addProperty(FIELD_SUCCESS, success);
		message.addProperty(FIELD_REFUND, clampRatio(success ? refund : 0d));
		if (reason != null && !reason.trim().isEmpty()) {
			message.addProperty(FIELD_REASON, reason.trim());
		}
		return message;
	}

	/**
	 * 取消结果里“是否取消成功”；没有该字段或不是布尔值时按失败处理。
	 *
	 * @param message 报文
	 * @return 是否取消成功
	 */
	public static boolean cancelSuccess(JsonObject message) {
		if (message == null || !message.has(FIELD_SUCCESS) || message.get(FIELD_SUCCESS).isJsonNull()) {
			return false;
		}
		try {
			return message.get(FIELD_SUCCESS).getAsBoolean();
		} catch (RuntimeException ex) {
			return false;
		}
	}

	/**
	 * 取消结果里的返还比例（0~1）；没有该字段或非法时返回 0。
	 * <p>
	 * 取消失败时服务器不会退还任何预扣配额，因此这里不做“默认 1”的兜底：只有执行方明确给出
	 * 比例才退款，避免把协议缺字段误当成全额返还。
	 * </p>
	 *
	 * @param message 报文
	 * @return 返还比例
	 */
	public static double cancelRefund(JsonObject message) {
		if (message == null || !message.has(FIELD_REFUND) || message.get(FIELD_REFUND).isJsonNull()) {
			return 0d;
		}
		try {
			return clampRatio(message.get(FIELD_REFUND).getAsDouble());
		} catch (RuntimeException ex) {
			return 0d;
		}
	}

	/** 取消报文/取消结果里的说明；没有时返回空串。 */
	public static String cancelReason(JsonObject message) {
		if (message == null || !message.has(FIELD_REASON) || message.get(FIELD_REASON).isJsonNull()) {
			return "";
		}
		String reason = message.get(FIELD_REASON).getAsString();
		return reason == null ? "" : reason.trim();
	}

	/** 把返还比例限制在 0~1，NaN 按 0 处理。 */
	private static double clampRatio(double ratio) {
		if (Double.isNaN(ratio)) {
			return 0d;
		}
		return Math.max(0d, Math.min(1d, ratio));
	}

	/** 能力集合转字符串列表。 */
	public static List<String> modelTypes(JsonObject message) {
		List<String> types = new ArrayList<>();
		if (message == null || !message.has(FIELD_MODEL_TYPES) || !message.get(FIELD_MODEL_TYPES).isJsonArray()) {
			return types;
		}
		for (JsonElement element : message.getAsJsonArray(FIELD_MODEL_TYPES)) {
			if (element != null && element.isJsonPrimitive()) {
				String value = element.getAsString();
				if (value != null && !value.trim().isEmpty()) {
					types.add(value.trim());
				}
			}
		}
		return types;
	}

	/**
	 * 报文里的协议能力标记（{@code flags}）。
	 * <p>
	 * 没有该字段时返回空列表：调用方应理解为“对端没有声明”，不要据此清空已知能力
	 * （例如能力集合变更报文可以只更新模型类型）。
	 * </p>
	 *
	 * @param message 报文
	 * @return 能力标记列表，永不为 null
	 */
	public static List<String> flags(JsonObject message) {
		List<String> flags = new ArrayList<>();
		if (message == null || !message.has(FIELD_FLAGS) || !message.get(FIELD_FLAGS).isJsonArray()) {
			return flags;
		}
		for (JsonElement element : message.getAsJsonArray(FIELD_FLAGS)) {
			if (element != null && element.isJsonPrimitive()) {
				String value = element.getAsString();
				if (value != null && !value.trim().isEmpty()) {
					flags.add(value.trim());
				}
			}
		}
		return flags;
	}

	/**
	 * 判断报文是否声明了指定能力标记。
	 *
	 * @param message 报文
	 * @param flag    能力标记，例如 {@link #FLAG_CHUNKED}
	 * @return 声明了该标记时返回 true
	 */
	public static boolean hasFlag(JsonObject message, String flag) {
		return flag != null && flags(message).contains(flag);
	}

	/**
	 * 构造进度报文。
	 *
	 * @param reqid    请求 ID
	 * @param status   状态（{@link #STATUS_QUEUED} / {@link #STATUS_RUNNING}）
	 * @param progress 进度比例，可为 null
	 * @param detail   说明，可为 null
	 * @return 报文
	 */
	public static JsonObject progress(String reqid, String status, Double progress, String detail) {
		return progress(reqid, status, progress, detail, null);
	}

	/**
	 * 构造带预计耗时的进度报文。
	 * <p>
	 * {@code eta} 是本次任务预计要花的总时长（毫秒），不是剩余时间。任务没有真实进度时，
	 * 前端按 {@code startedAt + eta} 每 10% 推进一次，到预计时间时显示 90%，等待真正完成。
	 * </p>
	 *
	 * @param reqid    请求 ID
	 * @param status   状态（{@link #STATUS_QUEUED} / {@link #STATUS_RUNNING}）
	 * @param progress 进度比例，可为 null
	 * @param detail   说明，可为 null
	 * @param etaMs    预计总耗时（毫秒），可为 null
	 * @return 报文
	 */
	public static JsonObject progress(String reqid, String status, Double progress, String detail, Long etaMs) {
		return progress(reqid, status, progress, detail, etaMs, null);
	}

	/**
	 * 构造带预计耗时与排队预计时长的进度报文。
	 * <p>
	 * {@code queueEtaMs} 只在排队状态有意义：它是任务入队时按前面所有任务的预计耗时累加出来的
	 * “还要等多久才开始”。{@code etaMs} 始终表示本任务预计要花的总时长，因此
	 * {@code queueEtaMs + etaMs} 就是任务预计完成时间（从当前时刻算）。
	 * </p>
	 *
	 * @param reqid      请求 ID
	 * @param status     状态（{@link #STATUS_QUEUED} / {@link #STATUS_RUNNING}）
	 * @param progress   进度比例，可为 null
	 * @param detail     说明，可为 null
	 * @param etaMs      本任务预计总耗时（毫秒），可为 null
	 * @param queueEtaMs 排队预计时长（毫秒），可为 null
	 * @return 报文
	 */
	public static JsonObject progress(String reqid, String status, Double progress, String detail, Long etaMs,
			Long queueEtaMs) {
		JsonObject message = new JsonObject();
		message.addProperty(FIELD_TYPE, TYPE_PROGRESS);
		message.addProperty(FIELD_REQID, reqid);
		message.addProperty(FIELD_STATUS, status == null || status.isEmpty() ? STATUS_RUNNING : status);
		if (progress != null) {
			message.addProperty(FIELD_PROGRESS, Math.max(0d, Math.min(1d, progress)));
		}
		if (etaMs != null && etaMs > 0) {
			message.addProperty(FIELD_ETA, etaMs);
		}
		if (queueEtaMs != null && queueEtaMs > 0) {
			message.addProperty(FIELD_QUEUE_ETA, queueEtaMs);
		}
		if (detail != null && !detail.trim().isEmpty()) {
			message.addProperty(FIELD_MESSAGE, detail.trim());
		}
		return message;
	}

	/**
	 * 构造能力集合报文（变更或回执），不带协议能力标记。
	 *
	 * @param modelTypes 模型类型名（小写）
	 * @return 报文
	 */
	public static JsonObject capabilities(Collection<String> modelTypes) {
		return capabilities(modelTypes, null);
	}

	/**
	 * 构造能力集合报文（变更或回执），同时声明协议能力标记。
	 * <p>
	 * 报文形如 {@code {"type":"capabilities","model_types":["sdxl"],"flags":["chunked"]}}。
	 * 模型类型与能力标记分开：前者说明能跑什么模型，后者说明支持协议的哪些可选部分
	 * （例如 {@link #FLAG_CHUNKED} 表示支持分块/大报文）。
	 * </p>
	 *
	 * @param modelTypes 模型类型名（小写）
	 * @param flags      协议能力标记，可为 null
	 * @return 报文
	 */
	public static JsonObject capabilities(Collection<String> modelTypes, Collection<String> flags) {
		JsonObject message = new JsonObject();
		message.addProperty(FIELD_TYPE, TYPE_CAPABILITIES);
		JsonArray array = new JsonArray();
		if (modelTypes != null) {
			for (String type : modelTypes) {
				if (type != null && !type.trim().isEmpty()) {
					array.add(type.trim());
				}
			}
		}
		message.add(FIELD_MODEL_TYPES, array);
		JsonArray flagArray = new JsonArray();
		if (flags != null) {
			for (String flag : flags) {
				if (flag != null && !flag.trim().isEmpty()) {
					flagArray.add(flag.trim());
				}
			}
		}
		message.add(FIELD_FLAGS, flagArray);
		return message;
	}

	/**
	 * 构造成功响应（文本 Base64 形式，旧路径保留用于兼容）。
	 *
	 * @param reqid  请求 ID
	 * @param data   结果字节
	 * @param format 结果格式
	 * @return 报文
	 */
	public static JsonObject reply(String reqid, byte[] data, String format) {
		JsonObject message = new JsonObject();
		message.addProperty(FIELD_REQID, reqid);
		message.addProperty(FIELD_DATA, Base64.getEncoder().encodeToString(data == null ? new byte[0] : data));
		message.addProperty(FIELD_FORMAT, format == null || format.isEmpty() ? "json" : format);
		return message;
	}

	/**
	 * 构造错误响应。
	 *
	 * @param reqid 请求 ID
	 * @param error 错误说明
	 * @return 报文
	 */
	public static JsonObject error(String reqid, String error) {
		JsonObject message = new JsonObject();
		message.addProperty(FIELD_REQID, reqid);
		message.addProperty(FIELD_ERROR, error == null ? "unknown error" : error);
		return message;
	}

	/**
	 * 构造“对象存储重定向”结果报文：只回传文件 id 与对象存储地址，不回传文件字节。
	 * <p>
	 * 服务端收到后先对 url 做 HEAD 形式校验，通过才登记重定向并结束任务；之后按这个 id
	 * 访问文件时直接 302 跳到对象存储。报文形如
	 * {@code {"reqid":"...","file_id":"<48位id>","url":"https://...","format":"mp3","size":12345}}。
	 * </p>
	 *
	 * @param reqid       请求 ID
	 * @param fileId      文件 id（48 位 Base64，可带扩展名）
	 * @param url         对象存储地址（http(s)）
	 * @param format      格式/扩展名，可为空
	 * @param contentType 内容类型，可为空
	 * @param size        文件大小，未知时为 -1
	 * @return 报文
	 */
	public static JsonObject resultUrl(String reqid, String fileId, String url, String format, String contentType,
			long size) {
		return resultUrl(reqid, fileId, url, format, contentType, size, 0L);
	}

	/**
	 * 构造“对象存储重定向”结果报文，并附带对象存储费。
	 * <p>
	 * 费用只在客户端自行上传对象存储时附带，默认按 500 token/MiB 计算；服务端不区分模型类型，
	 * 统一记作“对象存储费”。
	 * </p>
	 *
	 * @param reqid         请求 ID
	 * @param fileId        文件 id
	 * @param url           对象存储地址
	 * @param format        格式/扩展名，可为空
	 * @param contentType   内容类型，可为空
	 * @param size          文件大小，未知时为 -1
	 * @param storageTokens 对象存储费（token），0 表示不带
	 * @return 报文
	 */
	public static JsonObject resultUrl(String reqid, String fileId, String url, String format, String contentType,
			long size, long storageTokens) {
		JsonObject message = new JsonObject();
		message.addProperty(FIELD_REQID, reqid);
		message.addProperty(FIELD_FILE_ID, fileId);
		message.addProperty(FIELD_URL, url);
		if (format != null && !format.isEmpty()) {
			message.addProperty(FIELD_FORMAT, format);
		}
		if (contentType != null && !contentType.isEmpty()) {
			message.addProperty(FIELD_CONTENT_TYPE, contentType);
		}
		if (size > 0L) {
			message.addProperty(FIELD_SIZE, size);
		}
		if (storageTokens > 0L) {
			message.addProperty(FIELD_STORAGE_TOKENS, storageTokens);
		}
		return message;
	}

	/**
	 * 是否是“对象存储重定向”结果报文（没有 data、带 file_id 与 url）。
	 *
	 * @param message 报文
	 * @return 是重定向结果时返回 true
	 */
	public static boolean isUrlResult(JsonObject message) {
		return message != null
				&& !message.has(FIELD_DATA)
				&& message.has(FIELD_FILE_ID) && !message.get(FIELD_FILE_ID).isJsonNull()
				&& message.has(FIELD_URL) && !message.get(FIELD_URL).isJsonNull();
	}

	// ==================== 二进制文件分块 ====================

	/**
	 * 计算文件需要分成多少块。
	 *
	 * @param totalBytes 文件字节数，可为 0
	 * @param chunkSize  每块内容体上限，非正数时使用 {@value #DEFAULT_FILE_CHUNK_SIZE}
	 * @return 分块数，至少 1
	 */
	public static int fileChunkCount(int totalBytes, int chunkSize) {
		int contentMax = chunkSize > 0 ? Math.min(chunkSize, DEFAULT_FILE_CHUNK_SIZE)
				: DEFAULT_FILE_CHUNK_SIZE;
		return totalBytes <= 0 ? 1 : (totalBytes + contentMax - 1) / contentMax;
	}

	/**
	 * 构造单个结果文件分块帧（便于大文件逐块发送，避免一次性持有全部帧）。
	 *
	 * @param reqid   请求 ID
	 * @param format  结果格式
	 * @param data    完整文件字节
	 * @param offset  本块在文件中的偏移
	 * @param length  本块内容长度，必须不超过 5 MiB
	 * @param current 当前块序号，从 1 开始
	 * @param total   总块数
	 * @return 二进制帧
	 * @throws IllegalArgumentException 参数超出协议限制
	 */
	public static byte[] encodeFileChunk(String reqid, String format, byte[] data, int offset, int length,
			int current, int total) {
		return encodeChunk(FILE_MAGIC, reqid, format, data, offset, length, current, total);
	}

	/**
	 * 构造单个“请求分块”帧，用于服务器把过大的模型请求分块下发给连接器。
	 * <p>
	 * 帧结构与结果分块完全相同，只是魔数是 {@link #REQUEST_MAGIC}，接收方据此区分“请求”和“结果”。
	 * </p>
	 *
	 * @param reqid   请求 ID
	 * @param format  请求格式（一般 {@code json}）
	 * @param data    完整请求字节
	 * @param offset  本块偏移
	 * @param length  本块内容长度，必须不超过 5 MiB
	 * @param current 当前块序号，从 1 开始
	 * @param total   总块数
	 * @return 二进制帧
	 * @throws IllegalArgumentException 参数超出协议限制
	 */
	public static byte[] encodeRequestChunk(String reqid, String format, byte[] data, int offset, int length,
			int current, int total) {
		return encodeChunk(REQUEST_MAGIC, reqid, format, data, offset, length, current, total);
	}

	/**
	 * 构造“附件拉取请求”报文。
	 *
	 * @param reqid 请求 ID
	 * @param id    附件 ID
	 * @return 报文
	 */
	public static JsonObject attachmentGet(String reqid, String id) {
		JsonObject json = new JsonObject();
		json.addProperty(FIELD_TYPE, TYPE_ATTACHMENT_GET);
		json.addProperty(FIELD_REQID, reqid == null ? "" : reqid);
		json.addProperty(FIELD_ATTACHMENT_ID, id == null ? "" : id);
		return json;
	}

	/**
	 * 构造“附件拉取失败”报文。
	 *
	 * @param reqid 请求 ID
	 * @param id    附件 ID
	 * @param error 失败原因
	 * @return 报文
	 */
	public static JsonObject attachmentError(String reqid, String id, String error) {
		JsonObject json = new JsonObject();
		json.addProperty(FIELD_TYPE, TYPE_ATTACHMENT_ERROR);
		json.addProperty(FIELD_REQID, reqid == null ? "" : reqid);
		json.addProperty(FIELD_ATTACHMENT_ID, id == null ? "" : id);
		json.addProperty(FIELD_ERROR, error == null ? "" : error);
		return json;
	}

	/**
	 * 构造附件拉取失败的错误说明：技术原因 + 处理提示。
	 * <p>
	 * 原因里已经带上 {@link #ATTACHMENT_UNAVAILABLE_HINT} 时原样返回，避免重复拼接。
	 * </p>
	 *
	 * @param reason 技术原因，可为 null/空
	 * @return 回传给服务端/AI 的错误说明
	 */
	public static String attachmentErrorMessage(String reason) {
		String text = reason == null ? "" : reason.trim();
		if (text.contains(ATTACHMENT_UNAVAILABLE_HINT)) {
			return text;
		}
		return text.isEmpty() ? ATTACHMENT_UNAVAILABLE_HINT : text + "；" + ATTACHMENT_UNAVAILABLE_HINT;
	}

	/** 是否是附件拉取请求。 */
	public static boolean isAttachmentGet(JsonObject message) {
		return TYPE_ATTACHMENT_GET.equalsIgnoreCase(typeOf(message));
	}

	/** 是否是附件拉取失败报文。 */
	public static boolean isAttachmentError(JsonObject message) {
		return TYPE_ATTACHMENT_ERROR.equalsIgnoreCase(typeOf(message));
	}

	/** 附件 ID；没有时返回空串。 */
	public static String attachmentId(JsonObject message) {
		if (message == null || !message.has(FIELD_ATTACHMENT_ID) || message.get(FIELD_ATTACHMENT_ID).isJsonNull()) {
			return "";
		}
		String id = message.get(FIELD_ATTACHMENT_ID).getAsString();
		return id == null ? "" : id.trim();
	}

	/**
	 * 构造单个“附件分块”帧。
	 * <p>
	 * 与结果分块结构相同，魔数为 {@link #ATTACHMENT_MAGIC}；{@code format} 槽位放附件 ID，
	 * 接收方据此把同一次调用里的多个附件区分开。
	 * </p>
	 *
	 * @param reqid   请求 ID
	 * @param id      附件 ID
	 * @param data    完整附件字节
	 * @param offset  本块偏移
	 * @param length  本块长度
	 * @param current 当前块序号（从 1 开始）
	 * @param total   总块数
	 * @return 二进制帧
	 */
	public static byte[] encodeAttachmentChunk(String reqid, String id, byte[] data, int offset, int length,
			int current, int total) {
		return encodeChunk(ATTACHMENT_MAGIC, reqid, id, data, offset, length, current, total);
	}

	/** 解析附件分块帧；不是附件帧时返回 null。 */
	public static FileChunk parseAttachmentChunk(byte[] frame) {
		return parseChunk(ATTACHMENT_MAGIC, frame);
	}

	/** 按指定魔数构造分块帧；结果分块与请求分块共用同一套结构。 */
	private static byte[] encodeChunk(byte[] magic, String reqid, String format, byte[] data, int offset,
			int length, int current, int total) {
		String id = reqid == null ? "" : reqid;
		String fmt = format == null || format.trim().isEmpty() ? "bin" : format.trim();
		byte[] idBytes = id.getBytes(StandardCharsets.UTF_8);
		byte[] fmtBytes = fmt.getBytes(StandardCharsets.UTF_8);
		if (idBytes.length == 0 || idBytes.length > MAX_REQID_BYTES) {
			throw new IllegalArgumentException("reqid 长度非法：" + idBytes.length);
		}
		if (fmtBytes.length > MAX_FORMAT_BYTES) {
			throw new IllegalArgumentException("format 长度非法：" + fmtBytes.length);
		}
		if (total < 1 || total > FileChunkAssembler.MAX_CHUNKS || current < 1 || current > total) {
			throw new IllegalArgumentException("分块序号非法：" + current + "/" + total);
		}
		if (length < 0 || length > DEFAULT_FILE_CHUNK_SIZE) {
			throw new IllegalArgumentException("分块内容长度非法：" + length);
		}
		byte[] payload = data == null ? new byte[0] : data;
		if (offset < 0 || offset + length > payload.length) {
			throw new IllegalArgumentException("分块偏移越界：" + offset + "+" + length);
		}
		int size = magic.length + 2 + idBytes.length + 2 + fmtBytes.length + 4 + 4 + length;
		ByteBuffer buffer = ByteBuffer.allocate(size);
		buffer.put(magic);
		buffer.putShort((short) idBytes.length);
		buffer.put(idBytes);
		buffer.putShort((short) fmtBytes.length);
		buffer.put(fmtBytes);
		buffer.putInt(current);
		buffer.putInt(total);
		if (length > 0) {
			buffer.put(payload, offset, length);
		}
		return buffer.array();
	}

	/**
	 * 把一个结果文件切成若干二进制帧。
	 * <p>
	 * 小文件一般用不到本方法；连接器发送大文件时应按 {@link #fileChunkCount(int, int)} 逐块调用
	 * {@link #encodeFileChunk(String, String, byte[], int, int, int, int)}，避免一次性复制整个文件。
	 * </p>
	 *
	 * @param reqid     请求 ID（UTF-8 不超过 {@value #MAX_REQID_BYTES} 字节）
	 * @param format    结果格式（如 {@code mp4} / {@code png} / {@code mp3} / {@code json}）
	 * @param data      完整文件字节，可为 null/空
	 * @param chunkSize 每块内容体上限，非正数时使用 {@value #DEFAULT_FILE_CHUNK_SIZE}
	 * @return 二进制帧列表，至少一帧
	 * @throws IllegalArgumentException 参数超出协议限制
	 */
	public static List<byte[]> encodeFileChunks(String reqid, String format, byte[] data, int chunkSize) {
		byte[] payload = data == null ? new byte[0] : data;
		if (payload.length > FileChunkAssembler.MAX_TOTAL_BYTES) {
			throw new IllegalArgumentException("文件超过 " + FileChunkAssembler.MAX_TOTAL_BYTES + " 字节上限");
		}
		int contentMax = chunkSize > 0 ? Math.min(chunkSize, DEFAULT_FILE_CHUNK_SIZE)
				: DEFAULT_FILE_CHUNK_SIZE;
		int total = fileChunkCount(payload.length, contentMax);
		List<byte[]> frames = new ArrayList<>(total);
		for (int current = 1; current <= total; current++) {
			int offset = (current - 1) * contentMax;
			int length = Math.min(contentMax, payload.length - offset);
			frames.add(encodeFileChunk(reqid, format, payload, offset, Math.max(0, length), current, total));
		}
		return frames;
	}

	/**
	 * 是否是结果文件分块帧。
	 *
	 * @param frame 二进制报文字节
	 * @return true 表示魔数匹配
	 */
	public static boolean isFileChunk(byte[] frame) {
		return matchesMagic(frame, FILE_MAGIC);
	}

	/**
	 * 是否是请求分块帧（服务器 → 连接器的大请求）。
	 *
	 * @param frame 二进制报文字节
	 * @return true 表示魔数匹配
	 */
	public static boolean isRequestChunk(byte[] frame) {
		return matchesMagic(frame, REQUEST_MAGIC);
	}

	/** 帧头魔数是否匹配。 */
	private static boolean matchesMagic(byte[] frame, byte[] magic) {
		if (frame == null || frame.length < magic.length) {
			return false;
		}
		for (int i = 0; i < magic.length; i++) {
			if (frame[i] != magic[i]) {
				return false;
			}
		}
		return true;
	}

	/**
	 * 解析一条结果文件分块帧；格式非法时返回 null。
	 *
	 * @param frame 二进制报文字节
	 * @return 分块对象或 null
	 */
	public static FileChunk parseFileChunk(byte[] frame) {
		return parseChunk(FILE_MAGIC, frame);
	}

	/**
	 * 解析一条请求分块帧；格式非法时返回 null。
	 *
	 * @param frame 二进制报文字节
	 * @return 分块对象或 null
	 */
	public static FileChunk parseRequestChunk(byte[] frame) {
		return parseChunk(REQUEST_MAGIC, frame);
	}

	/** 按指定魔数解析分块帧。 */
	private static FileChunk parseChunk(byte[] magic, byte[] frame) {
		if (!matchesMagic(frame, magic) || frame.length < magic.length + 2 + 2 + 4 + 4) {
			return null;
		}
		try {
			ByteBuffer buffer = ByteBuffer.wrap(frame);
			buffer.position(magic.length);
			int idLength = Short.toUnsignedInt(buffer.getShort());
			if (idLength <= 0 || idLength > MAX_REQID_BYTES || buffer.remaining() < idLength + 2) {
				return null;
			}
			byte[] idBytes = new byte[idLength];
			buffer.get(idBytes);
			int fmtLength = Short.toUnsignedInt(buffer.getShort());
			if (fmtLength <= 0 || fmtLength > MAX_FORMAT_BYTES || buffer.remaining() < fmtLength + 8) {
				return null;
			}
			byte[] fmtBytes = new byte[fmtLength];
			buffer.get(fmtBytes);
			int current = buffer.getInt();
			int total = buffer.getInt();
			if (current < 1 || total < 1 || current > total || total > FileChunkAssembler.MAX_CHUNKS) {
				return null;
			}
			int contentLength = buffer.remaining();
			if (contentLength > DEFAULT_FILE_CHUNK_SIZE) {
				return null;
			}
			byte[] content = new byte[contentLength];
			buffer.get(content);
			return new FileChunk(new String(idBytes, StandardCharsets.UTF_8),
					new String(fmtBytes, StandardCharsets.UTF_8), current, total, content);
		} catch (RuntimeException ex) {
			return null;
		}
	}

	/** 一个二进制文件分块。 */
	public static final class FileChunk {
		/** 请求 ID。 */
		public final String reqid;
		/** 结果格式。 */
		public final String format;
		/** 当前块序号，从 1 开始。 */
		public final int current;
		/** 总块数。 */
		public final int total;
		/** 内容体。 */
		public final byte[] content;

		/**
		 * @param reqid   请求 ID
		 * @param format  结果格式
		 * @param current 当前块序号
		 * @param total   总块数
		 * @param content 内容体
		 */
		public FileChunk(String reqid, String format, int current, int total, byte[] content) {
			this.reqid = reqid;
			this.format = format;
			this.current = current;
			this.total = total;
			this.content = content == null ? new byte[0] : content;
		}

		/** 是否与另一块的 reqid/format/total 匹配。 */
		public boolean sameFile(FileChunk other) {
			return other != null && reqid.equals(other.reqid) && format.equals(other.format)
					&& total == other.total;
		}

		@Override
		public String toString() {
			return "FileChunk[" + reqid + "," + format + "," + current + "/" + total + ","
					+ content.length + "B]";
		}
	}
}
