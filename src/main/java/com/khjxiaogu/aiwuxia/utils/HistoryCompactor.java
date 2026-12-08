package com.khjxiaogu.aiwuxia.utils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Function;

import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.HistoryHolder;
import com.khjxiaogu.aiwuxia.state.history.HistoryItem;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContents;
import com.khjxiaogu.aiwuxia.state.history.message.ToolContent;

/**
 * 历史上下文压缩：统计 token、选出要移出上下文的对话块、拼出待摘要文本，并交给摘要模型。
 * <p>
 * 压缩有多种调用方式，语义从同步到完全异步：
 * </p>
 * <ul>
 *   <li>{@link #prepare(String, HistoryHolder, int, int, Function, HistoryCompaction.SummaryTask)}：
 *       <b>同步准备 + 后台摘要</b>，返回一个 {@link HistoryCompaction} 事务。聊天类应用在请求构建完、
 *       发出前调用它，摘要与主请求并行，轮末再统一提交（见 {@code AISession#commitCompactions()}）；
 *       压缩结果从下一轮请求开始生效。</li>
 *   <li>{@link #compact(HistoryHolder, int, int, Function, DoHistoryCompact)}：<b>同步完成</b>的旧入口，
 *       供「##清理上下文」这类要求即刻生效的管理指令使用。</li>
 * </ul>
 * <p>
 * 两种入口共用同一套压缩算法、阈值、提示词与分段规则，只是摘要模型在哪个线程上调用不同。
 * </p>
 */
public class HistoryCompactor {

	/**
	 * 同步摘要回调：直接在当前线程里调用摘要模型并把结果写回会话状态。
	 * <p>只在 {@link #compact} 这类同步入口里使用。</p>
	 */
	public static interface DoHistoryCompact {
		void compact(String str) throws IOException;
	}

	/**
	 * 只取条目里的纯文本内容。
	 * <p>
	 * 图片、音频、视频、工具调用/工具结果等非文本段一律跳过：这些内容要么体积很大
	 * （例如图片的 base64 data URL），要么不适合写进摘要提示词。摘要只压对话文本，
	 * 避免摘要请求本身超出模型的上下文上限。
	 * </p>
	 *
	 * @param contents 条目内容，可为 null
	 * @return 纯文本拼接结果，不为 null
	 */
	private static String plainTextOnly(MessageContents contents) {
		if (contents == null) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (MessageContent content : contents) {
			if (content != null && content.isPlainText()) {
				sb.append(content.toText());
			}
		}
		return sb.toString();
	}

	/**
	 * 准备一次后台压缩：同步完成 token 统计与选块，摘要交给后台线程，返回事务对象。
	 * <p>
	 * 准备阶段保持同步是刻意的（见方案 3.4）：选块与“是否隐藏”决定本轮之后、下一轮之前历史的状态，
	 * 必须是确定的；这部分又只是遍历与字符串拼接（毫秒级），真正耗时的摘要调用在后台。
	 * </p>
	 * <p>
	 * 未达到阈值时不压缩，返回 {@code null}。
	 * </p>
	 *
	 * @param label        事务标签（日志用，通常是应用名）
	 * @param history      历史容器
	 * @param limit        触发压缩的 token 阈值
	 * @param min          压缩后保留到 min 以下的 token 数
	 * @param roleNameTag  角色名标签（例如“我：”）
	 * @param summarizer   后台摘要任务
	 * @return 压缩事务；不需要压缩或无法启动时返回 {@code null}
	 */
	public static HistoryCompaction prepare(String label, HistoryHolder history, int limit, int min,
			Function<Role, String> roleNameTag, HistoryCompaction.SummaryTask summarizer) {
		if (history == null || summarizer == null) {
			return null;
		}
		int len = 0;
		int reasoning = 0;
		Iterator<HistoryItem> it = history.validContextIterator();
		while (it.hasNext()) {
			HistoryItem hi = it.next();
			long tokenLen = hi.getTokenLength();
			if (tokenLen == 0) {
				boolean shouldContainReasoner = false;
				if (hi.getReasoningContent() != null && !hi.getReasoningContent().isEmpty()) {
					for (MessageContent msgc : hi.getReasoningContent()) {
						if (msgc instanceof ToolContent) {
							shouldContainReasoner = true;
							break;
						}
					}
					if (shouldContainReasoner) {
						for (MessageContent msgc : hi.getReasoningContent()) {
							tokenLen += (TextCounter.countTokens(msgc.toText()));

						}
					}
				}
				tokenLen += TextCounter.countTokens(hi.getContextContent());
				history.setTokenLength(hi, tokenLen);
			}
			len += tokenLen;
			if (hi.maySendReasoner() && hi.getRole() == Role.ASSISTANT)
				reasoning++;
		}
		if (reasoning > 30) {
			it = history.validContextIterator();
			while (it.hasNext()) {
				HistoryItem hi = it.next();
				if (hi.maySendReasoner() && hi.getRole() == Role.ASSISTANT) {
					history.setSendReasoner(hi, false);
					reasoning--;
					if (reasoning <= 10)
						break;
				}
			}
		}
		if (len < limit) {
			return null;
		}
		StringBuilder summery = new StringBuilder();
		List<HistoryItem> his = new ArrayList<>();
		it = history.validContextIterator();
		while (it.hasNext()) {
			HistoryItem hi = it.next();
			len -= hi.getTokenLength();
			if (hi.getRole() != Role.SYSTEM) {
				// 只用纯文本：图片等非文本内容不进入摘要（显示内容里可能带完整 base64）
				String text = plainTextOnly(hi.getDisplayContent());
				if (!text.trim().isEmpty()) {
					summery.append(roleNameTag.apply(hi.getRole()));
					summery.append(text).append("\n");
				}
			}
			his.add(hi);

			if (hi.getRole() == Role.ASSISTANT) {
				if (len <= min) {
					break;
				}
			}
		}
		try {
			return HistoryCompaction.start(label, history, his, summarizer, summery.toString());
		} catch (Throwable ex) {
			// 线程池拒绝等情况：压缩失败不能影响本轮请求
			System.out.println("[历史压缩] " + label + "：无法启动后台摘要，本轮不压缩：" + ex);
			return null;
		}
	}

	/**
	 * 同步压缩：在同一线程里完成选块、调用摘要模型并移出条目（旧行为）。
	 * <p>
	 * 会让调用方等待摘要模型返回，因此只用于要求“即刻完成清理”的管理指令等场景；
	 * 普通请求路径请使用 {@link #prepare} + 轮末提交。
	 * </p>
	 *
	 * @param history      历史容器
	 * @param limit        触发压缩的 token 阈值
	 * @param min          压缩后保留到 min 以下的 token 数
	 * @param roleNameTag  角色名标签
	 * @param compactor    同步摘要回调
	 * @return 是否真的执行并提交了压缩
	 * @throws IOException 保留声明以兼容旧签名；摘要失败不再抛出（整份事务作废，历史零改动）
	 */
	public static boolean compact(HistoryHolder history, int limit, int min,
			Function<Role, String> roleNameTag,
			DoHistoryCompact compactor) throws IOException {
		HistoryCompaction transaction = prepare("同步清理", history, limit, min, roleNameTag, dialog -> {
			compactor.compact(dialog);
			return null;
		});
		if (transaction == null) {
			return false;
		}
		// 同步入口：一直等到摘要结束（与旧行为一致），失败则历史零改动
		return transaction.commit(0);
	}
}
