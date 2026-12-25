package com.khjxiaogu.aiwuxia.apps;

import java.util.ArrayList;
import java.util.List;

import com.khjxiaogu.aiwuxia.llm.AIRequest;

public class ApplicationAttributes {

	/** 应用可见性：不在任何列表中显示，也不允许新建对话（已存在的对话仍可按对话ID打开） */
	public static final String ACCESS_HIDDEN="hidden";
	/** 应用可见性：仅对权限表（permission.state='1'）中已授权的用户可见、可新建对话 */
	public static final String ACCESS_PERMISSION="permission";
	/** 应用可见性：对所有用户公开可见、可新建对话 */
	public static final String ACCESS_PUBLIC="public";

	public boolean paidOnly=false;
	public boolean freeNow=false;
	public List<String> models=new ArrayList<>();
	/** 应用默认模型标识，为空时回退到 {@link #models} 的第一项 */
	public String defaultModel=null;
	public String url=null;
	public AIApplication app;
	public String appid;
	public String ui;
	/**
	 * 应用可见性，取值见 {@link #ACCESS_HIDDEN}、{@link #ACCESS_PERMISSION}、{@link #ACCESS_PUBLIC}。
	 * <p>
	 * 由 meta.json 的 {@code access} 字段配置；为兼容旧配置，未配置时按旧的 {@code trial}
	 * 字段推断（trial 为真等价于公开可见，否则仅权限可见）。
	 * </p>
	 */
	public String access=ACCESS_PERMISSION;
	public ApplicationAttributes(AIApplication app,String appid) {
		this.app=app;
		this.appid=appid;
	}
	public String getName() {
		return app.getName();
	}

	/** GPT 绘画复用绘画会话协议，仅替换图片生成工具。 */
	public boolean isGptPainter() {
		return "painter-gpt".equals(ui);
	}

	/** 是否对所有用户公开可见 */
	public boolean isPublic() {
		return ACCESS_PUBLIC.equals(access);
	}

	/** 是否对所有用户不可见（仅保留已存在对话的按ID访问） */
	public boolean isHidden() {
		return ACCESS_HIDDEN.equals(access);
	}

	/** 是否仅对已授权用户可见 */
	public boolean isPermissionOnly() {
		return !isPublic()&&!isHidden();
	}

	/**
	 * 规范化 meta.json 中配置的可见性取值。
	 * <p>
	 * 接受 {@code hidden}/{@code permission}/{@code public} 及其常见同义写法（大小写不敏感），
	 * 无法识别时回退到 {@link #ACCESS_PERMISSION}。
	 * </p>
	 *
	 * @param raw 配置原文，可为 null
	 * @return 规范化后的可见性取值
	 */
	public static String normalizeAccess(String raw) {
		if(raw==null)
			return ACCESS_PERMISSION;
		switch(raw.trim().toLowerCase().replace('-','_')) {
		case ACCESS_HIDDEN:
		case "none":
		case "invisible":
		case "private":
			return ACCESS_HIDDEN;
		case ACCESS_PUBLIC:
		case "open":
		case "all":
		case "trial":
			return ACCESS_PUBLIC;
		case ACCESS_PERMISSION:
		case "limited":
		case "auth":
			return ACCESS_PERMISSION;
		default:
			return ACCESS_PERMISSION;
		}
	}

	/**
	 * 获取本应用的默认模型标识。
	 * <p>
	 * 优先取 {@code meta.json} 的 {@code defaultModel}；未配置、为空或该标识不在
	 * {@link #models} 白名单里时回退到白名单第一项。会话未显式选择模型时使用该值，
	 * 前端模型选择器顶部的“默认模型”一项即指向它。
	 * </p>
	 *
	 * @return 默认模型标识，应用没有配置模型时返回空字符串
	 */
	public String getDefaultModelHint() {
		if(models==null||models.isEmpty())
			return "";
		if(defaultModel!=null&&!defaultModel.isEmpty()&&models.contains(defaultModel))
			return defaultModel;
		return models.get(0);
	}

	/**
	 * {@code defaultModel} 是否配置了但不在 {@link #models} 白名单内。
	 * <p>加载配置时用它决定是否打印告警（不合法时按 {@link #getDefaultModelHint()} 回退）。</p>
	 *
	 * @return 配置不合法时返回 true
	 */
	public boolean hasInvalidDefaultModel() {
		return models!=null&&!models.isEmpty()
				&&defaultModel!=null&&!defaultModel.isEmpty()
				&&!models.contains(defaultModel);
	}

	/** 解析模型选择。纯模型标识优先匹配原配置，兼容只配置了旧思考后缀的模型。 */
	public static String modelHintForChoice(List<String> models, String requested, String defaultHint) {
		if (requested.isEmpty() || models.contains(requested)) {
			return requested;
		}
		if (requested.equals(AIRequest.modelIdentifier(defaultHint))) {
			return defaultHint;
		}
		for (String model : models) {
			if (requested.equals(AIRequest.modelIdentifier(model))) {
				return model;
			}
		}
		return null;
	}

}
