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
package com.khjxiaogu.aiwuxia.llm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;

import com.khjxiaogu.aiwuxia.llm.toolcall.ToolCallManager;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageProvider;
import com.khjxiaogu.aiwuxia.state.Role;
import com.khjxiaogu.aiwuxia.state.history.HistoryItem;
import com.khjxiaogu.aiwuxia.state.session.AISession;

/**
 * 统一请求实体，封装了向 AI 模型发送请求所需的所有参数。
 * 该类使用 Builder 模式构建，支持设置模型类型、多模态类型、推理强度、任务类型、流式输出等。
 * 请求的核心是一个 JSON 对象，可以根据不同模型的需要扩展字段（如 max_tokens, temperature 等）。
 */
public class AIRequest {

    /**
     * 模型类别，用于区分是否支持推理能力。
     */
    public static enum ModelCategory {
        /** 推理型模型，支持深度思考、思维链等 */
        REASONING,
        /** 非推理型模型，通常为普通生成模型 */
        NON_REASONING
    }

    /**
     * 多模态类型，标识请求中包含的数据类型。
     */
    public static enum MultimodalType {
        /** 纯文本（默认） */
        TEXT_ONLY(true, false, false, false),
        /** 文本 + 图片 */
        TEXT_IMAGE(true, true, false, false),
        /** 文本 + 音频 */
        TEXT_AUDIO(true, false, true, false),
        /** 文本 + 视频 */
        TEXT_VIDEO(true, false, false, true),
        /** 纯图片（用于图生文、图生图等任务） */
        IMAGE_ONLY(false, true, false, false),
        /** 纯音频（用于语音识别、音频理解等） */
        AUDIO_ONLY(false, false, true, false);

        public final boolean text, image, audio, video;

        private MultimodalType(boolean text, boolean image, boolean audio, boolean video) {
            this.text = text;
            this.image = image;
            this.audio = audio;
            this.video = video;
        }

        public boolean canSupport(boolean text, boolean image, boolean audio, boolean video) {
            // 如果枚举要求支持某模态，但实际模型不支持，则返回 false
            if (this.text && !text) return false;
            if (this.image && !image) return false;
            if (this.audio && !audio) return false;
            if (this.video && !video) return false;
            return true;
        }
    }

    /**
     * 推理强度，控制模型在生成回答前进行思考的深度。
     */
    public static enum ReasoningStrength {
        /** 启用推理时使用最小档位 */
        NONE,
        /** 简单推理，适合快速响应 */
        WEAK,
        /** 中等推理，平衡速度与深度 */
        MEDIUM,
        /** 深度思考，适合复杂逻辑问题 */
        STRONG
    }

    /** 会话自定义的思考设置。关闭时仍保留档位，供下次开启使用。 */
    public static final class ThinkingSettings {
        public final boolean override;
        public final boolean enabled;
        public final ReasoningStrength strength;

        public ThinkingSettings(boolean override, boolean enabled, ReasoningStrength strength) {
            this.override = override;
            this.enabled = enabled;
            this.strength = Objects.requireNonNull(strength);
        }
    }

    /**
     * 任务类型，标识用户请求的主要目的。
     */
    public static enum TaskType {
        /** 逻辑推理任务 */
        LOGIC,
        /** 代码生成任务 */
        CODE,
        /** 数据分析任务 */
        ANALYSIS,
        /** 故事创作任务 */
        STORY
    }
    public static enum ResponseFormat{
    	TEXT,JSON
    }


    /** 模型类别（推理型/非推理型） */
    public final ModelCategory category;

    /** 推理强度（当 category 为 REASONING 时有效） */
    public final ReasoningStrength strength;

    /** 多模态类型，标识输入数据的类型组合 */
    public final MultimodalType multimodal;

    /** 任务类型，帮助模型调整生成风格 */
    public final TaskType taskType;

    public final ResponseFormat format;
    
    /** 是否启用流式输出（实时返回生成内容） */
    public final boolean stream;
    
    public final String[] modelHint;
    

    public final String user;
    public final int maxToken;
    public final float temperature;
    public final String prefix;
    /**
     * 是否让官方在回答时顺带生成会话标题。
     * <p>
     * 开启后，支持该能力的提供商（DeepSeek 官方 API）会在请求体里带上
     * {@code "title":{"enabled":true}}，并在响应结束时把标题放进
     * {@link AIOutput#getTitle()}。官方要求这属于“顺带生成”的附加输出：
     * </p>
     * <ul>
     *   <li>官方标题（{@code deepseek-flash}）不计费，也不需要额外请求；
     *       {@code deepseek-v4-pro} 暂不支持内置工具（标题/搜索/拉取），这类请求改用兜底生成；</li>
     *   <li>兜底生成会产生少量用量（已补记到本次输出，计费不漏）；</li>
     *   <li>官方建议只在会话的<b>第一次请求</b>开启，拿到标题后就不再开启；</li>
     *   <li>响应不一定带标题（例如被拒答或出错），调用方要自行兜底；</li>
     *   <li>其它提供商没有该能力：它们的模型管理类会在整轮结束时用该系列最便宜的非推理模型、
     *       JSON 输出补生成一次标题（见 {@code SessionTitleGenerator}），同样通过
     *       {@link AIOutput#getTitle()} 提供。</li>
     * </ul>
     * <p>
     * 何时开启、标题怎么用（展示、落库、覆盖已有标题）全部由调用方决定。
     * </p>
     */
    public final boolean title;
    /**
     * 本次请求的大致消费预算倍率，以 DeepSeek Flash 为基准 1。
     * <p>
     * 仅在没有模型 {@link #modelHint} 时参与路由：连接器会在支持该请求的提供商中选择
     * {@link ModelProvider#budget(AIRequest)} 最接近本值的提供商。默认 {@code -1} 表示不按预算
     * 选择，按提供商的定义顺序取第一个可用的。
     * </p>
     */
    public final double budget;
    
    public final List<HistoryItem> history;
    /**
     * 本次请求关联的对象存储，可为 null。
     * <p>
     * 历史消息里的图片/音频/视频只保存对象存储 ID，具体在模型调用层解析成可访问的
     * URL/base64；输入消息里的 data URL、http 链接或本地文件也会在模型调用层上传成 ID。
     * 这样业务层不必自己解析附件，也不需要把大段内容写进历史。
     * </p>
     */
    public final ObjectStorageProvider storage;
    /**
     * 工具调用管理器：同时承载本次请求的工具注册表与调用规则（次数、权限、许可）。
     * <p>
     * 由会话/应用提供（{@code session.getToolCallManager()}），提供者不再自行维护
     * 工具列表与规则；为 null 表示本次请求不提供任何工具。
     * 管理器可变，注册工具与调整规则应在本轮生成开始前完成。
     * 单次生成的调用状态由 {@code ToolCallContext.create(toolCallManager, ...)} 承载。
     * </p>
     */
    public final ToolCallManager toolCallManager;
    /**
     * 私有构造函数，通过 Builder 创建实例。
     *
     * @param builder 包含各字段值的 Builder 对象
     * @param request 请求的 JSON 对象
     */
    private AIRequest(Builder builder) {
        ModelCategory category = builder.category;
        ReasoningStrength strength = builder.strength;
        this.taskType = builder.taskType;
        this.stream = builder.stream;
        this.multimodal = builder.multimodal;
        if(builder.modelHint!=null)
        	this.modelHint = builder.modelHint.split("/");
        else
        	this.modelHint = new String[0];
        this.user = builder.user;
        this.maxToken=builder.max_tokens;
        this.temperature=builder.temperature;
        this.history=builder.history;
        this.format=builder.format;
        this.prefix=builder.prefix;
        this.title=builder.title;
        this.budget=builder.budget;
        this.toolCallManager=builder.toolCallManager;
        this.storage=builder.storage;
        ThinkingSettings thinking = builder.thinkingSettings;
        if (thinking != null && thinking.override && thinking.strength != null) {
            category = thinking.enabled ? ModelCategory.REASONING : ModelCategory.NON_REASONING;
            strength = thinking.enabled ? thinking.strength : ReasoningStrength.NONE;
        } else {
            // 旧配置和未自定义的会话继续按原来的模型标识解析思考参数。
            if (hasModelProperty("reasoning")) {
                category = ModelCategory.REASONING;
            } else if (hasModelProperty("non-reasoning")) {
                category = ModelCategory.NON_REASONING;
            }
            for (String segment : modelHint) {
                ReasoningStrength legacy = legacyStrength(segment);
                if (legacy != null) {
                    strength = legacy;
                    break;
                }
            }
        }
        this.category = category;
        this.strength = strength;
    }

    private static ReasoningStrength legacyStrength(String segment) {
        if (!segment.endsWith("-strength")) {
            return null;
        }
        try {
            return ReasoningStrength.valueOf(segment.substring(0, segment.indexOf('-')).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /** 给网页模型选择器使用的标识，去除旧的思考模式和档位片段。 */
    public static String modelIdentifier(String hint) {
        if (hint == null || hint.isEmpty()) {
            return "";
        }
        StringJoiner id = new StringJoiner("/");
        for (String segment : hint.split("/")) {
            if (!segment.isEmpty() && !"reasoning".equals(segment) && !"non-reasoning".equals(segment)
                    && legacyStrength(segment) == null) {
                id.add(segment);
            }
        }
        return id.toString();
    }

    /**
     * 复制请求并替换对象存储，供 {@link LLMConnector#call(AIRequest, ObjectStorageProvider)} 使用。
     */
    private AIRequest(AIRequest source, ObjectStorageProvider storage) {
        this.category = source.category;
        this.strength = source.strength;
        this.multimodal = source.multimodal;
        this.taskType = source.taskType;
        this.format = source.format;
        this.stream = source.stream;
        this.modelHint = source.modelHint;
        this.user = source.user;
        this.maxToken = source.maxToken;
        this.temperature = source.temperature;
        this.prefix = source.prefix;
        this.title = source.title;
        this.budget = source.budget;
        this.history = source.history;
        this.toolCallManager = source.toolCallManager;
        this.storage = storage;
    }

    /**
     * 返回使用指定对象存储的请求副本；相同存储或传入 null 时返回当前实例。
     *
     * @param storage 对象存储，可为 null
     * @return 请求实例
     */
    public AIRequest withStorage(ObjectStorageProvider storage) {
        if (storage == null || storage == this.storage) {
            return this;
        }
        return new AIRequest(this, storage);
    }

    /**
     * 本次请求关联的对象存储，未配置时为 null。
     */
    public ObjectStorageProvider getStorage() {
        return storage;
    }
    public boolean isModelNamed(String name) {
    	return modelHint.length>0&&modelHint[0].equals(name);
    }
    /**
     * 获取本次请求的工具调用管理器，未提供时为 null。
     */
    public ToolCallManager getToolCallManager() {
    	return toolCallManager;
    }
    /**
     * 获取本次请求可用的工具表（名称 → 工具）。
     * <p>未提供管理器时返回空表，便于提供者统一处理“无工具”的情况。</p>
     */
    public Map<String,ToolData> getTools() {
    	return toolCallManager==null?Collections.emptyMap():toolCallManager.getTools();
    }
    /**
     * 工具调用轮次上限，等同 {@link ToolCallManager#getMaxRounds()}。
     *
     * @deprecated 请通过 {@link #getToolCallManager()} 与 {@code ToolCallContext} 统一管理调用次数。
     */
    @Deprecated
    public int getMaxToolCall() {
    	return toolCallManager==null?ToolCallManager.DEFAULT_MAX_ROUNDS:toolCallManager.getMaxRounds();
    }
    public String getModelName() {
    	return modelHint.length>0?modelHint[0]:"";
    }
    /**
     * 本次请求是否明确指定了模型。
     * <p>
     * 指定后路由器优先按模型路由，{@link #budget} 不再参与选择；只有按提示找不到可用提供商时，
     * 才回退到预算选择。
     * </p>
     *
     * @return 存在非空的模型提示时返回 true
     */
    public boolean hasModelHint() {
        return modelHint.length > 0 && modelHint[0] != null && !modelHint[0].isEmpty();
    }
    public boolean hasModelProperty(String name) {
    	for(String s:modelHint) {
    		if(name.equals(s))
    			return true;
    	}
    	return false;
    }
    /**
     * 基于会话创建 Builder：工具调用管理器直接取用会话持有的
     * {@link AISession#getToolCallManager()}（其中已集成工具注册表与调用次数、权限、许可规则）。
     * <p>
     * 模型标识统一取自 {@link AISession#getModelHint()}：会话未指定模型时由会话实现决定默认模型。
     * 会话的自定义思考设置优先于应用默认与旧模型标识中的思考参数。
     * </p>
     *
     * @param session 会话
     * @return Builder 对象
     */
    public static Builder builder(AISession session) {
        Builder builder = new Builder(session.user).modelHint(session.getModelHint())
                .thinking(session.getExtraData().thinkingSettings)
                .toolCallManager(session.getToolCallManager())
                .storage(session.getObjectStorage());
        // 会话级系统提示词：放在请求历史最开头，不写进持久化历史
        String leading = session.getLeadingSystemPrompt();
        if (leading != null && !leading.trim().isEmpty()) {
            builder.addHistoryItem(Role.SYSTEM, leading);
        }
        return builder;
    }
	public static Builder builder(String user) {
		return new Builder(user);
	}

    /**
     * 返回该请求的字符串表示，便于调试。
     *
     * @return 包含所有字段值的字符串
     */
    @Override
    public String toString() {
        return "AIRequest [ category=" + category + ", strength=" + strength + ", multimodal="
                + multimodal + ", taskType=" + taskType + ", stream=" + stream + ", budget=" + budget + "]";
    }

    /**
     * AIRequest 的 Builder 类，用于链式设置各参数并最终构建不可变的 AIRequest 对象。
     */
    public static class Builder {
        /** 模型类别，默认为 NON_REASONING */
        private ModelCategory category = ModelCategory.NON_REASONING;
        /** 推理强度，默认为 NONE */
        private ReasoningStrength strength = ReasoningStrength.NONE;
        private ThinkingSettings thinkingSettings;
        /** 任务类型，默认为 ANALYSIS */
        private TaskType taskType = TaskType.ANALYSIS;
        /** 是否流式输出，默认为 false */
        private boolean stream = false;
        /** 多模态类型，默认为 TEXT_ONLY */
        private MultimodalType multimodal = MultimodalType.TEXT_ONLY;
        private ResponseFormat format = ResponseFormat.TEXT;
        private List<HistoryItem> history=new ArrayList<>(200);
        /** 工具调用管理器（工具注册表 + 调用次数/权限/许可规则），为 null 表示不提供工具 */
        private ToolCallManager toolCallManager;
        /** 对象存储：用于把消息里的附件 ID 解析成模型可访问的地址，并上传未入库的附件 */
        private ObjectStorageProvider storage;
        private int max_tokens=1024;
        private float temperature=2.0f;
        private String modelHint=null;
        private String user="";
        private String prefix;
        /** 是否请求官方顺带生成会话标题 */
        private boolean title=false;
        /** 消费预算倍率，-1 表示不按预算路由 */
        private double budget=-1;
        Builder(String user){
        	this.user=user;
        }
        /**
         * 设置模型类别。
         *
         * @param category 模型类别枚举值
         * @return 当前 Builder 实例
         */
        public Builder category(ModelCategory category) {
            this.category = category;
            return this;
        }

        /**
         * 设置推理强度，并自动将模型类别设置为 REASONING。
         * 若需使用推理能力，推荐直接调用此方法。
         *
         * @param strength 推理强度枚举值
         * @return 当前 Builder 实例
         */
        public Builder strength(ReasoningStrength strength) {
            this.strength = strength;
            this.category = ModelCategory.REASONING;
            return this;
        }

        /** 设置独立的思考开关与档位。传入 null 使用应用与旧模型标识的默认行为。 */
        public Builder thinking(ThinkingSettings settings) {
            this.thinkingSettings = settings;
            return this;
        }
        /**
         * 设置工具调用管理器（工具注册表 + 调用次数/权限/许可规则）。
         * <p>
         * 工具与规则全部由管理器负责，请求本身不再维护工具列表；
         * 会话场景下无需调用本方法，{@link #builder(AISession)} 已直接取用会话持有的管理器。
         * </p>
         *
         * @param manager 工具调用管理器，为 null 表示不提供工具
         * @return 当前 Builder 实例
         */
        public Builder toolCallManager(ToolCallManager manager) {
            this.toolCallManager = manager;
            return this;
        }

        /**
         * 设置对象存储。
         * <p>
         * 设置后，模型调用层会用它解析历史消息里的附件 ID（图片/音频/视频），
         * 并把输入消息里未入库的 data URL、http 链接或本地文件上传成对象存储 ID。
         * 会话构建器 {@link AIRequest#builder(AISession)} 会自动取
         * {@link AISession#getObjectStorage()}。
         * </p>
         *
         * @param storage 对象存储，可为 null
         * @return 当前 Builder 实例
         */
        public Builder storage(ObjectStorageProvider storage) {
            this.storage = storage;
            return this;
        }

        /**
         * 设置任务类型。
         *
         * @param taskType 任务类型枚举值
         * @return 当前 Builder 实例
         */
        public Builder taskType(TaskType taskType) {
            this.taskType = taskType;
            return this;
        }

        /**
         * 设置是否流式输出。
         *
         * @param stream true 为流式输出，false 为一次性输出
         * @return 当前 Builder 实例
         */
        public Builder stream(boolean stream) {
            this.stream = stream;
            return this;
        }
        public Builder modelHint(String modelHint) {
            this.modelHint = modelHint;
            return this;
        }
        public Builder maxTokens(int maxToken) {
            this.max_tokens = maxToken;
            return this;
        }
        public Builder temperature(float value) {
            this.temperature = value;
            return this;
        }
        /**
         * 设置多模态类型。
         *
         * @param multimodal 多模态类型枚举值
         * @return 当前 Builder 实例
         */
        public Builder multimodal(MultimodalType multimodal) {
            this.multimodal = multimodal;
            return this;
        }

        /**
         * 便捷方法：开启深度思考模式。
         * 将模型类别设置为 REASONING，推理强度设置为 STRONG。
         *
         * @return 当前 Builder 实例
         */
        public Builder enableDeepThink() {
            this.category = ModelCategory.REASONING;
            this.strength = ReasoningStrength.STRONG;
            return this;
        }
        public Builder format(ResponseFormat format) {
            this.format = format;
            return this;
        }
        public Builder prefix(String prefix) {
            this.prefix = prefix;
            return this;
        }
        /**
         * 设置是否请求官方顺带生成会话标题。
         * <p>
         * 开启后支持该能力的提供商会在回答时顺带返回一个简短标题，调用方通过
         * {@link AIOutput#getTitle()} 读取。官方建议只在会话的第一次请求开启；
         * 官方标题不计费，其它提供商没有该能力时会用该系列最便宜的模型、关闭思维链、
         * JSON 输出兜底生成（会产生少量用量，且可能缺失），需要调用方兜底。详见 {@link AIRequest#title}。
         * </p>
         *
         * @param title true 表示请求标题
         * @return 当前 Builder 实例
         */
        public Builder title(boolean title) {
            this.title = title;
            return this;
        }
        /**
         * 便捷方法：请求官方顺带生成会话标题（等同 {@code title(true)}）。
         *
         * @return 当前 Builder 实例
         */
        public Builder enableTitle() {
            return title(true);
        }
        /**
         * 设置消费预算倍率（以 DeepSeek Flash 为基准 1）。
         * <p>
         * 没有模型提示时，连接器按本值选择价格最接近的提供商；设为负数（默认 -1）表示
         * 不按预算选择，按提供商的定义顺序路由。明确指定了模型时本值不生效。
         * </p>
         *
         * @param budget 预算倍率，-1 表示不启用
         * @return 当前 Builder 实例
         */
        public Builder budget(double budget) {
            this.budget = budget;
            return this;
        }
        /**
         * 构建 AIRequest 实例。
         *
         * @param request 请求的 JSON 对象，不能为 null
         * @return 构建好的 AIRequest 对象
         * @throws IllegalArgumentException 如果 request 为 null
         */
        public AIRequest build() {
            return new AIRequest(this);
        }
        public Builder addHistoryItem(HistoryItem hi) {
        	history.add(hi);
        	return this;
        } 
        public Builder addHistoryItem(Role role,String content) {
        	history.add(new DirectHistoryItem(role,content));
        	return this;
        }
        /**
         * 便捷方法：设置流式输出为 true。
         *
         * @return 当前 Builder 实例
         */
        public Builder streamed() {
            stream(true);
            return this;
        }
    }


}