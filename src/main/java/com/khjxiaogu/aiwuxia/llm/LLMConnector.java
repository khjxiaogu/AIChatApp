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

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import com.khjxiaogu.aiwuxia.llm.providers.arkplan.AgentPlanModelProvider;
import com.khjxiaogu.aiwuxia.llm.providers.deepseek.DeepseekModelProvider;
import com.khjxiaogu.aiwuxia.llm.providers.grok.GrokModelProvider;
import com.khjxiaogu.aiwuxia.llm.providers.mimo.MimoModelProvider;
import com.khjxiaogu.aiwuxia.llm.providers.openrouter.OpenRouterModelProvider;
import com.khjxiaogu.aiwuxia.llm.providers.siliconflow.SiliconFlowModelProvider;
import com.khjxiaogu.aiwuxia.llm.providers.volcano.VolcanoModelProvider;
import com.khjxiaogu.aiwuxia.objectstorage.ObjectStorageProvider;
/**
 * LLM（大语言模型）连接器，提供统一的静态入口来调用 AI 模型。
 * 该类通过 {@link ModelRouter} 路由请求到合适的 {@link ModelProvider}，
 * 并执行模型调用。初始化时需要根据系统属性配置可用的模型提供商。
 * 设计为工具类，禁止实例化。
 */
public class LLMConnector {
	public static class LLMThreadFactory implements ThreadFactory {
		AtomicInteger id=new AtomicInteger();
	    public Thread newThread(Runnable r) {
	    	Thread th=new Thread(r,"llm-thread-"+id.incrementAndGet());
	    	th.setDaemon(true);
	    	return th;
	    };
	}
    /** 模型路由器实例，负责根据请求选择合适的模型提供商 */
    private static ModelRouter router;
    
    private static ExecutorService exec=Executors.newFixedThreadPool(16,new LLMThreadFactory());
    /**
     * 私有构造函数，防止外部实例化。
     */
    private LLMConnector() {}

    /**
     * 初始化默认的模型提供商和路由器。
     * 该方法检查系统属性，并根据属性是否存在添加对应的模型提供商：
     * <ul>
     *   <li>如果系统属性 "deepseektoken" 存在，则添加 {@link DeepseekModelProvider}。</li>
     *   <li>如果系统属性 "agentplantoken" 存在，则添加 {@link AgentPlanModelProvider}（方舟 Agent Plan 订阅）。</li>
     *   <li>如果系统属性 "volcmodeltoken" 存在，则添加 {@link VolcanoModelProvider}。</li>
     *   <li>如果系统属性 "openrouterApiKey" 存在，则添加 {@link OpenRouterModelProvider}。</li>
     * </ul>
     * 然后使用 {@link DefaultModelRouter} 包装这些提供商作为默认路由器。
     * 该方法应在应用启动时调用一次，以确保路由器已初始化。
     */
    public static void initDefault() {
        List<ModelProvider> providers = new ArrayList<>();
        if (hasToken("deepseektoken"))
            providers.add(new DeepseekModelProvider());
        if (hasToken("mimotoken"))
            providers.add(new MimoModelProvider());
        // 套餐 Key 配了就把 volces 提示排在按量调用前面：路由器取第一个匹配的提供商，
        // 这样订阅额度先被消耗；要强制走按量调用时不配 agentplantoken 即可
        if (hasToken(AgentPlanModelProvider.TOKEN_PROPERTY))
            providers.add(new AgentPlanModelProvider());
        if (hasToken("volcmodeltoken"))
            providers.add(new VolcanoModelProvider());
        if (hasToken("groktoken"))
            providers.add(new GrokModelProvider());

        if (hasToken("silicontoken"))
            providers.add(new SiliconFlowModelProvider());

        if (hasToken(OpenRouterModelProvider.KEY_PROPERTY))
            providers.add(new OpenRouterModelProvider());
        
        router = new DefaultModelRouter(providers);
    }

    /**
     * 是否配置了非空的模型凭证。
     * <p>
     * 只判断 {@code != null} 会把 {@code -Dvolcmodeltoken=} 这种空值也当成已配置，
     * 于是请求带着 {@code Bearer } 发出，服务端可能在请求体写完前就断开连接，
     * 表现为 {@code java.io.IOException: Error writing to server}。
     * </p>
     *
     * @param property 系统属性名
     * @return 属性存在且非空白
     */
    private static boolean hasToken(String property) {
        String value = System.getProperty(property);
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 调用 AI 模型，返回输出结果。
     * 该方法首先通过路由器选择合适的模型提供商，然后调用其 {@code execute} 方法执行请求。
     *
     * @param request 包含所有必要参数的 AI 请求对象
     * @return AI 模型的输出对象 {@link AIOutput}
     * @throws ModelRouteException 如果没有找到能够处理该请求的模型提供商
     * @throws IOException 如果在执行模型调用过程中发生 I/O 错误
     */
    public static AIOutput call(AIRequest request) throws ModelRouteException, IOException {
        return call(request, null);
    }

    /**
     * 调用 AI 模型，并为本次调用指定对象存储。
     * <p>
     * 设置对象存储后，模型层会解析历史消息里的附件 ID，并把输入消息里未入库的
     * data URL / http 链接 / 本地文件上传成对象存储 ID 后再提交。业务层因此只需在消息里
     * 保存 ID，不必自己把附件解析成链接或 base64。
     * </p>
     *
     * @param request 包含所有必要参数的 AI 请求对象
     * @param storage 本次调用使用的对象存储，可为 null（沿用请求里已配置的存储）
     * @return AI 模型的输出对象 {@link AIOutput}
     * @throws ModelRouteException 如果没有找到能够处理该请求的模型提供商
     * @throws IOException 如果在执行模型调用过程中发生 I/O 错误
     */
    public static AIOutput call(AIRequest request, ObjectStorageProvider storage)
            throws ModelRouteException, IOException {
        AIRequest actual = storage == null ? request : request.withStorage(storage);
        return router.route(actual).execute(exec, actual);
    }
}
