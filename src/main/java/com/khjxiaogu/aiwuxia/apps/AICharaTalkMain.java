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
package com.khjxiaogu.aiwuxia.apps;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import com.google.gson.JsonObject;
import com.khjxiaogu.aiwuxia.llm.AIOutput;
import com.khjxiaogu.aiwuxia.llm.AIRequest;
import com.khjxiaogu.aiwuxia.llm.AIRequest.Builder;
import com.khjxiaogu.aiwuxia.llm.AIRequest.ReasoningStrength;
import com.khjxiaogu.aiwuxia.llm.AIRequest.TaskType;
import com.khjxiaogu.aiwuxia.modelproxy.ModelGenerationResult;
import com.khjxiaogu.aiwuxia.llm.LLMConnector;
import com.khjxiaogu.aiwuxia.scene.SceneSelector;
import com.khjxiaogu.aiwuxia.state.ApplicationStage;
import com.khjxiaogu.aiwuxia.state.GsonHelper;
import com.khjxiaogu.aiwuxia.state.RegenerateNeededException;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.HistoryHolder;
import com.khjxiaogu.aiwuxia.state.history.HistoryItem;
import com.khjxiaogu.aiwuxia.state.history.HistoryWriteContext;
import com.khjxiaogu.aiwuxia.state.session.AISession;
import com.khjxiaogu.aiwuxia.state.status.ApplicationState;
import com.khjxiaogu.aiwuxia.state.status.AttributeValidator;
import com.khjxiaogu.aiwuxia.subagent.HistoryCompacter;
import com.khjxiaogu.aiwuxia.utils.SequentialStateExecutor;
import com.khjxiaogu.aiwuxia.voice.VoiceModelHandler;
import com.khjxiaogu.aiwuxia.voice.VoiceTagger;

public class AICharaTalkMain extends AIApplication {
	String charaname;
	String prelogue="";
	SceneSelector back;
	SceneSelector character;
	Map<String,String> replacements;
	File basePath;
	String volcappid;
	String localChara;
	AttributeValidator validator;
	HistoryCompacter compactor;
	String charaset;
	String system;
	VoiceTagger vtg;
	@SuppressWarnings("unchecked")
	public AICharaTalkMain(File basePath,File modelFolder,String charaname,JsonObject meta) {
		super();
		
		this.charaname=charaname;
		try {
			vtg=new VoiceTagger(basePath);
			this.basePath=basePath;
			File model=modelFolder;
			
			String role = readFile(new File(model, "role.txt"));
			charaset=readFile(new File(model, "charaset.txt"));
			String rules=readFile(new File(model, "rules.txt"));
			system=role + "\n\n=== 角色设定 ===\n" + charaset +"\n" + rules;
			compactor=new HistoryCompacter(readFile(new File(model, "summary.txt")), "1");
			//summary = readFile(new File(model, "summary.txt")) + "\n\n=== 角色设定 ===\n" + charaset;
			prelogue = readFile(new File(model, "prelogue.txt"));
			if(meta.has("volcappid"))
				volcappid = meta.get("volcappid").getAsString();
			if(meta.has("localChara")) {
				localChara = meta.get("localChara").getAsString();
			}
			File validfile=new File(model, "validator.json");
			if(validfile.exists())
				validator=AttributeValidator.fromJson(readFile(validfile));
			File adrp=new File(model, "replacements.json");
			if(adrp.exists())
				replacements = GsonHelper.getStorageGson().fromJson(readFile(adrp), Map.class);
			if(new File(model,"chara.json").exists()) {
				character=GsonHelper.getStorageGson().fromJson(readFile(new File(model,"chara.json")), SceneSelector.class);
				
			}
			if(new File(model,"back.json").exists()) {
				back=GsonHelper.getStorageGson().fromJson(readFile(new File(model,"back.json")), SceneSelector.class);
				
			}
		} catch (IOException e) {
			e.printStackTrace();
		}
		// naming
		handlers.add((state, ret) -> {
			if (state.getStage() == ApplicationStage.NAMING) {
				this.sendNamingPrompt(state);
				state.refillChatBox(ret);
				return null;
			}
			return ret;
		});
		
		// AI response, always valid
		handlers.add((state, ret) -> {
			try (HistoryWriteContext write = state.beginWrite(Role.USER)) {
				write.append(ret, true);
			}
			try (HistoryWriteContext write = state.beginWrite(Role.ASSISTANT)) {
				sendAndProcessResultStreamed(state, write, constructAIrequest(state));
			}
			state.addDialogRow();

			return null;
		});
	}


	@Override
	public String getRoleName(AISession state,Role role) {
		switch(role) {
		// 玩家显示名与“对话标题”是两回事：标题走 getBrief，这里用会话里的用户名
		case USER:String name=state.getUserName();return name==null?"我":name ;
		case ASSISTANT:return charaname;
		default:return role.getName();
		}
	}


	public void provideNames(AISession state) {
		if (state.getStage() == ApplicationStage.NAMING) {
			state.removeLast();
			// state.removeLast();
		} 


	}


	public ApplicationState sendAndProcessResultStreamed(AISession state, HistoryWriteContext write, AIRequest req) throws IOException {
		//System.out.println(AIApplication.ppgs.toJson(req));
		AIOutput resp=null;
		int i=0;
		while(i<8) {//最多尝试5次，否则认为是提示词问题
			try {
				resp = LLMConnector.call(req);
				resp.addUsageListener(state::addUsage);
				ApplicationState oldstate = precessResponse(resp, state, write);
				write.setLastState(oldstate);
				return oldstate;
			}catch(RegenerateNeededException ex) {
				resp.interrupt();
				state.getState().set(ex.oldState);
				i++;
				if(i==4)
					try {
						Thread.sleep(2000);
					} catch (InterruptedException e) {
						// TODO Auto-generated catch block
						e.printStackTrace();
						Thread.currentThread().interrupt();
						break;
					}
			}
		}
		// 反复重试都没能得到可用的回复：撤回本次写入（只剩思维链，尚未提交进历史），
		// 再按原来的规则把用户输入退回输入框
		write.rollback();
		if(state.getLast().getRole()==Role.USER) {
			HistoryItem hi=state.removeLast();
			state.refillChatBox(hi.getContextContent());
		}
		state.minDialogRow();
		// 上一次写入已经撤回，没有需要记录的状态快照
		return null;
		
	}

	public class MessageAndRole {
		String role;
		CharSequence message;

		public MessageAndRole(String role, CharSequence charSequence) {
			super();
			this.role = role;
			this.message = charSequence;
		}

	}

	public String constructNameState(String name){
		return "用户是主角，姓名为"+name+"，请直接用姓名称呼主角，不要用“主角”二字指代主角。";
	}
	@Override
	protected ReasoningStrength defaultReplyStrength() {
		return ReasoningStrength.WEAK;
	}

	public AIRequest constructAIrequest(AISession state) throws IOException {
		Builder b=replyRequest(state).taskType(TaskType.STORY).temperature(1.3f).maxTokens(1000);
		b.addHistoryItem(Role.SYSTEM, system+constructNameState(state.getUserName()));

		// if (status != null&&!status.isEmpty())
		// b.object().add("role", "system").add("content", "目前对话轮次："+row).end();
		HistoryHolder history = state.getHistory();
		if (history != null && !history.isEmpty()) {
			// 本轮请求只用“完整历史 + 上一版摘要”构建：压缩不再在这里同步等摘要模型，
			// 而是在请求构建完之后触发后台压缩（见下面 triggerHistoryCompaction），轮末统一提交
			String lastSummary=state.getLastSummary();
			if(lastSummary!=null) {
				b.addHistoryItem(Role.SYSTEM, lastSummary);
			}
			Iterator<HistoryItem> it=history.validContextIterator();
			while(it.hasNext()) {
				HistoryItem hi=it.next();
				b.addHistoryItem(hi);
			}
		}
		b.prefix("==对话==");
		AIRequest request=b.build();
		// 请求已构建、尚未发出：触发后台历史压缩（与主请求并行），压缩结果下一轮生效
		Map<String,String> workState=new LinkedHashMap<>(state.getHistoryState());
		triggerHistoryCompaction(state, history, 150000, 20000, t->getRoleName(state,t)+"：",
				compacterSummaryTask(compactor, state, workState, charaset, history, ""));
		return request;

	}

	public String constructBackLog(AISession state) {
		StringBuilder sb = new StringBuilder("");
		for (HistoryItem hs : state.getHistory()) {
			sb.append(getRoleName(state,hs.getRole())).append("：").append(hs.getDisplayContent())
				.append("\n");
		}

		return sb.toString();

	}
	public void sendNamingPrompt(AISession state) {
		state.requestUserInput("name", "请输入玩家姓名，名称不得多于6字符",(ret)->{
			if (state.getStage() == ApplicationStage.NAMING) {
				if(ret.length()>6) {
					sendNamingPrompt(state);
				}else {
					state.setUserName(ret);
					state.setStage(ApplicationStage.STARTED);
					try (HistoryWriteContext write = state.beginWrite(Role.SYSTEM)) {
						write.appendDisplayOnly("已输入姓名为"+ret+"，可以开始对话了！\n"+prelogue);
					}
				}
			}
		});
	}
	public void provideInitial(AISession state) {
		if(state.getStage()!=ApplicationStage.STARTED) {
			state.setStage(ApplicationStage.NAMING);
			this.sendNamingPrompt(state);
		}
	}

	public ApplicationState precessResponse(AIOutput resp, AISession state, HistoryWriteContext write) throws IOException {
		boolean isWaiting = true;
		
		ApplicationState oldstate = new ApplicationState(state.getState());
		BufferedReader reader=new BufferedReader(resp.getContentReader());
		String last;
		StringBuilder sendContent=new StringBuilder();
		StringBuilder content=new StringBuilder();
		String oldchara=state.getCharacter();
		String oldbg=state.getBackground();
		String audioId=null;

		SequentialStateExecutor status=new SequentialStateExecutor(null,null,null,()->{

			if(!state.getState().perks.isEmpty()){
				sendContent.append("==场景==\n");
				for(Entry<String, String> i:state.getState().perks.entrySet())
					sendContent.append(i.getKey()).append("=").append(i.getValue()).append("\n");
			}
		});
		CompletableFuture<Boolean> cf=null;
		// 思维链改为后台异步读流写入本轮记录，正文可以立刻开始处理
		CompletableFuture<Void> reasoner=handleReasonerContent(resp,state,write);
		if(back!=null)
		oldbg=back.getSceneData(state.getState().perks);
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
			
			if (status.isValue(0)) {//处理主要剧情
				if(last.startsWith("==对话==")) {
					status.setValue(1);
				}else{//对话部分错误，督促AI重新生成一份
					sendContent.append("==对话==").append("\n");
					content.append(last).append("\n");
					status.setValue(1);
				}

			}else if(status.isValue(1)) {//处理演出
				if (last.startsWith("==场景==")) {
					status.setValue(3);
					if(state.isAudioSession()&&audioId==null) {
						audioId=UUID.randomUUID().toString();
						cf=this.generateVoice(state, content.toString(), audioId);
					}
					continue;
				}
				content.append(last).append("\n");
				
			} else if (status.isValue(3)) {
				
					
				if(last.contains("=")) {
					String[] lasts=last.split("=");
					if(lasts.length==2) {
						String key=lasts[0].trim();
						String value=lasts[1].trim();
						if(validator!=null&&!validator.validate(key, value))
							continue;
						state.getState().perks.put(key,value);
					}
					continue;
				}
				continue;
			}
			sendContent.append(last).append("\n");
		}
		if(status.isValue(0)) {//truncated
			logger.info("regenerate as truncated");
			throw new RegenerateNeededException(oldstate);
		}
		if(state.getState().perks.isEmpty()){//truncated
			logger.info("regenerate as no scene");
			throw new RegenerateNeededException(oldstate);
		}
			
		status.setValue(4);
		if(state.isAudioSession()&&audioId==null) {
			audioId=UUID.randomUUID().toString();
			cf=this.generateVoice(state, content.toString(), audioId);
		}
		String pos=state.getState().perks.get("位置");
		String chara=null;
		if(character!=null)
			chara=character.getSceneData(state.getState().perks);
		if(chara==null)
			chara=oldchara;
		if(chara!=null) {
			switch(pos) {
			case "前":
				state.sendSceneContent("front", chara);
				state.sendSceneContent("side", "");
				break;
			case "侧":
				state.sendSceneContent("front", "");
				state.sendSceneContent("side", chara);
				break;
			default:
				state.sendSceneContent("front", "");
				state.sendSceneContent("side", "");
				break;
			}
		}else {
			state.sendSceneContent("front", "");
			state.sendSceneContent("side", "");
		}
		
		String bg=null;
		if(back!=null)
			bg=back.getSceneData(state.getState().perks);
		if(bg==null)
			bg=oldbg;
		if(bg!=null)
			state.sendSceneContent("back", bg);
		else
			state.sendSceneContent("back", "");
		state.setCharacter(chara);
		state.setBackground(bg);
		// 等待后台思维链读完，读流失败在这里按原来的方式抛出
		reasoner.join();
		// 显示内容用剧情正文，上下文内容用包含场景等信息的完整文本
		write.setContextContent(sendContent.toString().trim());
		write.append(content.toString().trim(), false);
		
		if(cf!=null) {
			try {
				if(cf.get()) {
					write.setAudioId(audioId);	
					state.postAudioComplete(state.getLast().getIdentifier(), audioId);
				}
			} catch (InterruptedException | ExecutionException e) {
				e.printStackTrace();
			}
		}
		return oldstate;
	}
	@Override
	public boolean supportsVoice() {
		// 角色对话是内置类型里唯一带朗读服务的应用
		return true;
	}
	@Override
	public CompletableFuture<Boolean> generateVoice(AISession state,String orgText,String audioId){
		
		//
		if(replacements!=null)
			for(Entry<String, String> ent:replacements.entrySet()) {
				orgText=orgText.replaceAll(ent.getKey(), ent.getValue());
			}
		orgText=orgText.trim();
		if(orgText.isEmpty())
			return CompletableFuture.completedFuture(false);
		final String faudioId=audioId;
		final String ftext=orgText;

		return CompletableFuture.supplyAsync
		(()->{
			try {
				logger.info("正在生成语音："+ftext);
				File aud=new File(basePath,"voice");
				aud.mkdirs();
				// 分说话人的语音模型选择：该角色的单独选择优先，否则用会话默认模型
				CompletableFuture<ModelGenerationResult> data=VoiceModelHandler.getAudioData(state.getVoiceModelHint(getRoleName(state, Role.ASSISTANT)),getRoleName(state, Role.ASSISTANT),state.user, ftext, faudioId, state::addUsage);
				
				ModelGenerationResult rslt=data.get();
				byte[] audio = rslt == null ? null : rslt.data();
				if (audio == null || audio.length == 0) {
					return false;
				}
				try(FileOutputStream fos=new FileOutputStream(new File(aud,faudioId+".mp3"))){
					fos.write(audio);
				};
				return true;
			} catch (Exception e) {
				e.printStackTrace();
			}
			return false;
		});
		
	}


	public void prepareScene(AISession state) {
		String chara=state.getCharacter();
		String bg=state.getBackground();
		String pos=state.getState().perks.get("位置");
		if(chara!=null&&pos!=null
				) {
			switch(pos) {
			case "前":
				state.sendSceneContent("front", chara);
				state.sendSceneContent("side", "");
				break;
			case "侧":
				state.sendSceneContent("front", "");
				state.sendSceneContent("side", chara);
				break;
			default:
				state.sendSceneContent("front", "");
				state.sendSceneContent("side", "");
				break;
			}
		}else {
			state.sendSceneContent("front", "");
			state.sendSceneContent("side", "");
		}
		if(bg!=null)
			state.sendSceneContent("back", bg);
		else
			state.sendSceneContent("back", "");
	};
	public String constructSystem(ApplicationState state) {
		if (state == null || state.perks.isEmpty())
			return "";
		StringBuilder sb = new StringBuilder("==场景==\n");
		for (Entry<String, String> intf : state.perks.entrySet())
			sb.append(intf.getKey()).append("=").append(intf.getValue()).append("\n");
		//sb.append("【叙事轨迹】\n");
		/*for (Entry<String, String> p : state.getState().perks.entrySet()) {
			sb.append(p.getKey()).append(". ").append(p.getValue()).append("\n");
		}*/

		return sb.toString();

	}

	@Override
	public String getName() {
		return charaname;
	}
	@Override
	public String getMemory(AISession state) {
		return state.getLastSummary();
	}
	@Override
	public String getBrief(AISession state) {
		return state.getUserName();
	}
}
