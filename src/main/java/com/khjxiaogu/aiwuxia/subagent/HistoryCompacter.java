package com.khjxiaogu.aiwuxia.subagent;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.AIRequest.Builder;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ReasoningStrength;
import com.khjxiaogu.aiwuxia.llm.AIRequest.TaskType;
import com.khjxiaogu.aiwuxia.llm.LLMConnector;
import com.khjxiaogu.aiwuxia.llm.ModelRouteException;
import com.khjxiaogu.aiwuxia.llm.scheme.UsageIntf;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.message.MessageContent;
import com.khjxiaogu.aiwuxia.state.session.AISession;
import com.khjxiaogu.aiwuxia.utils.MessageReader;

public class HistoryCompacter {
	String system;
	String version;
	boolean directorMode;
	final Gson json=new GsonBuilder().setPrettyPrinting().create();
	public void compactHistory(AISession ostate,Map<String,String> state,String dialog,String charaset,Consumer<UsageIntf<?>> usage) throws ModelRouteException, IOException {
		compactHistory(ostate, state, dialog, charaset, usage, "");
	}

	/**
	 * 按指定模型压缩历史。
	 *
	 * @param modelHint 压缩请求使用的模型；空串表示会话默认模型
	 */
	public void compactHistory(AISession ostate,Map<String,String> state,String dialog,String charaset,
			Consumer<UsageIntf<?>> usage, String modelHint) throws ModelRouteException, IOException {
		if (directorMode) {
			compactDirectorHistory(ostate, state, dialog, usage, modelHint);
			return;
		}
		StringBuilder summary=new StringBuilder();
		summary.append("==故事设定==\n").append(charaset).append("\n");
		
		if(state.containsKey("永久记忆"))
			summary.append("\n==永久记忆==\n").append(state.get("永久记忆").trim()).append("\n\n");
		if(state.containsKey("故事脉络"))
			summary.append("\n==故事脉络==\n").append(state.get("故事脉络").trim()).append("\n\n");
		if(state.containsKey("约定"))
			summary.append("\n==约定==\n").append(state.get("约定").trim());
		if(state.containsKey("角色状态"))
			summary.append("\n==角色状态==\n").append(state.get("角色状态").trim());
		if(state.containsKey("持有物品"))
			summary.append("\n==持有物品==\n").append(state.get("持有物品").trim());
		if(state.containsKey("前情提要"))
			summary.append("\n==前情提要==\n").append(state.get("前情提要").trim());
		summary.append("\n==对话==\n").append(dialog);
		Map<String,String> curSection=null;
		String str=summary.toString();
		System.out.println(str);
		int retries=10;
		while(curSection==null) {
			curSection=splitSections(LLMConnector.call(constructSummaryrequest(ostate,system,str,modelHint)),usage);
			if(curSection==null)
				try {
					retries--;
					Thread.sleep(5000);
				} catch (InterruptedException e) {
					e.printStackTrace();
					Thread.currentThread().interrupt();
				}
			if(retries<0)
				throw new IllegalStateException("Compact history failed");
		}
		if(curSection!=null) {
			StringBuilder permanent=new StringBuilder();
			if(state.containsKey("永久记忆"))
				permanent.append(state.get("永久记忆").trim()).append("\n");
			permanent.append(curSection.get("永久记忆").trim());
			state.put("永久记忆", permanent.toString());
			List<String> stories=new ArrayList<>();
			StringBuilder storyPerk=new StringBuilder();
			
			if(state.containsKey("故事脉络"))
				for(String s:state.get("故事脉络").split("\n")) {
					s=s.trim();
					if(!s.isEmpty()) {
						stories.add(s);
					}
				}
			for(String s:curSection.get("故事脉络").split("\n")) {
				s=s.trim();
				if(!s.isEmpty()) {
					stories.add(s);
				}
			}
			int minSection=Math.max(stories.size()-50, 0);
			for(int j=minSection;j<stories.size();j++)
				storyPerk.append(stories.get(j)).append("\n");
			state.put("故事脉络", storyPerk.toString());
			state.put("约定",curSection.get("约定").trim());
			state.put("角色状态",curSection.get("角色状态").trim());
			state.put("持有物品",curSection.get("持有物品").trim());
			state.put("前情提要",curSection.get("对话摘要").trim());
		}
		
	}
	private void compactDirectorHistory(AISession ostate, Map<String,String> state, String dialog,
			Consumer<UsageIntf<?>> usage, String modelHint) throws ModelRouteException, IOException {
		StringBuilder input = new StringBuilder();
		if (state.containsKey("故事脉络")) {
			input.append("==故事脉络==\n").append(state.get("故事脉络").trim()).append("\n\n");
		}
		if (state.containsKey("玩家画像")) {
			input.append("==玩家画像==\n").append(state.get("玩家画像").trim()).append("\n\n");
		}
		input.append("==对话==\n").append(dialog);
		Map<String,String> curSection = null;
		int retries = 10;
		while (curSection == null) {
			curSection = splitSections(LLMConnector.call(constructSummaryrequest(ostate, system, input.toString(), modelHint)), usage);
			if (curSection != null
					&& (!curSection.containsKey("故事脉络") || !curSection.containsKey("玩家画像"))) {
				curSection = null;
			}
			if (curSection == null) {
				retries--;
				if (retries < 0) {
					throw new IllegalStateException("Compact director history failed");
				}
				try {
					Thread.sleep(5000);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException("Compact director history interrupted", e);
				}
			}
		}
		List<String> stories = new ArrayList<>();
		if (state.containsKey("故事脉络")) {
			for (String line : state.get("故事脉络").split("\n")) {
				line = line.trim();
				if (!line.isEmpty()) {
					stories.add(line);
				}
			}
		}
		for (String line : curSection.get("故事脉络").split("\n")) {
			line = line.trim();
			if (!line.isEmpty()) {
				stories.add(line);
			}
		}
		StringBuilder storyMemory = new StringBuilder();
		int from = Math.max(0, stories.size() - 50);
		for (int i = from; i < stories.size(); i++) {
			storyMemory.append(stories.get(i)).append('\n');
		}
		state.put("故事脉络", storyMemory.toString());
		String profile = curSection.get("玩家画像").trim();
		if (!profile.isEmpty()) {
			state.put("玩家画像", profile);
		}
	}

	/**
	 * 本压缩器负责维护的摘要字段。
	 * <p>
	 * 压缩事务的后台线程只在会话状态的工作副本上改这些键，提交时按同一组键合并回会话状态：
	 * 与摘要无关的键（模型选择、用户名、背景等）不会被后台结果覆盖。
	 * </p>
	 *
	 * @return 摘要字段名数组
	 */
	private String[] summaryKeys() {
		if (directorMode) {
			return new String[] { "故事脉络", "玩家画像" };
		}
		return new String[] { "永久记忆", "故事脉络", "约定", "角色状态", "持有物品", "前情提要" };
	}

	/**
	 * 把后台工作副本里由压缩生成/更新的摘要字段合并回真正的会话状态。
	 * <p>
	 * 供压缩事务提交时使用（见 {@code utils.HistoryCompaction}）：后台线程只改工作副本，
	 * 提交时才由会话命令线程调用本方法把摘要相关键写回，避免后台线程与请求处理并发写同一个状态表。
	 * 工作副本里缺失的摘要键会从目标状态中移除，与压缩算法“按当前状态重建摘要”的语义一致。
	 * </p>
	 *
	 * @param target 真正的会话历史状态（可为 null，此时不做任何事）
	 * @param work   后台摘要使用的工作副本（可为 null，此时不做任何事）
	 */
	public void applySummaryState(Map<String, String> target, Map<String, String> work) {
		if (target == null || work == null) {
			return;
		}
		for (String key : summaryKeys()) {
			String value = work.get(key);
			if (value == null) {
				target.remove(key);
			} else {
				target.put(key, value);
			}
		}
	}

	public void clearHistoryState(Map<String,String> state) {
		if (directorMode) {
			state.remove("故事脉络");
			state.remove("玩家画像");
			return;
		}
		state.remove("永久记忆");
		state.remove("故事脉络");
		state.remove("约定");
		state.remove("角色状态");
		state.remove("持有物品");
		state.remove("前情提要");
		
	}
	public String constructHistory(Map<String,String> state) {
		StringBuilder summary=new StringBuilder();
		if (directorMode) {
			if (state.containsKey("故事脉络")) {
				summary.append("\n==故事脉络==\n").append(state.get("故事脉络").trim()).append("\n\n");
			}
			if (state.containsKey("玩家画像")) {
				summary.append("\n==玩家画像==\n").append(state.get("玩家画像").trim());
			}
			return summary.toString();
		}
		if(state.containsKey("永久记忆"))
			summary.append("\n==永久记忆==\n").append(state.get("永久记忆").trim()).append("\n\n");
		if(state.containsKey("故事脉络"))
			summary.append("\n==故事脉络==\n").append(state.get("故事脉络").trim()).append("\n\n");
		if(state.containsKey("约定"))
			summary.append("\n==约定==\n").append(state.get("约定").trim());
		if(state.containsKey("角色状态"))
			summary.append("\n==角色状态==\n").append(state.get("角色状态").trim());
		if(state.containsKey("持有物品"))
			summary.append("\n==持有物品==\n").append(state.get("持有物品").trim());
		if(state.containsKey("前情提要"))
			summary.append("\n==前情提要==\n").append(state.get("前情提要").trim());
		return summary.toString();
	}
	public static String printAndCollectContent(MessageReader output) throws IOException {
		StringBuilder sb=new StringBuilder();
		// 同 FileUtil：reader 可能已经结束但缓冲区仍有内容，必须读到 read() 返回 null
		MessageContent content;
		while((content=output.read())!=null) {
			System.out.print(content.toText());
			sb.append(content.toText());
		}
		System.out.println();
		return sb.toString();
	}
	public static Map<String,String> splitSections(AIOutput resp,Consumer<UsageIntf<?>> usage) throws IOException {
		boolean isWaiting = true;
		BufferedReader reader=new BufferedReader(resp.getContentReader());
		String last;
		Map<String,String> section=new LinkedHashMap<>();
		resp.addUsageListener(usage);
		printAndCollectContent(resp.getReasoner());
		String currentSection="";
		StringBuilder currentContent=null;
		while (true) {
			last=reader.readLine();
			if(last==null) {
				break;
			}
			if (isWaiting && last.isEmpty()) {
				continue;
			}
			if (isWaiting) {
				isWaiting = false;
			}
			System.out.println(last);
			if(last.startsWith("==")&&last.endsWith("==")) {
				if(currentContent!=null)
					section.put(currentSection, currentContent.toString().trim());
				currentSection=last.substring(2,last.length()-2);
				currentContent=new StringBuilder();
			}else
			if(currentContent!=null)
				currentContent.append(last.trim()).append("\n");
		}
		if(currentContent!=null)
			section.put(currentSection, currentContent.toString().trim());
		return section.isEmpty()?null:section;
	}
	public static AIRequest constructSummaryrequest(AISession state,String prompt,String input) {
		return constructSummaryrequest(state, prompt, input, "");
	}

	/** 用指定模型构造摘要请求；{@code modelHint} 为空表示会话默认模型。 */
	public static AIRequest constructSummaryrequest(AISession state,String prompt,String input,String modelHint) {
		// 摘要请求与主请求现在是并行的：清掉工具管理器，避免两个请求并发共用同一份可变的管理器，
		// 也避免摘要模型误调工具污染“==分段==”格式（摘要只要正文）
		Builder b=AIRequest.builder(state).thinking(null).modelHint(modelHint == null ? "" : modelHint)
				.taskType(TaskType.STORY).strength(ReasoningStrength.STRONG).temperature(1.3f).maxTokens(16384)
				.toolCallManager(null);
		b.addHistoryItem(Role.SYSTEM, prompt);
			// if (status != null&&!status.isEmpty())
		b.addHistoryItem(Role.USER, input);


		// b.object().add("role", "assistant").add("content", "你选择：").add("prefix",
		// true);
		return b.build();

	}
	public HistoryCompacter(String system, String version) {
		this(system, version, false);
	}

	public HistoryCompacter(String system, String version, boolean directorMode) {
		super();
		this.system = system;
		this.version = version;
		this.directorMode = directorMode;
	}
}
