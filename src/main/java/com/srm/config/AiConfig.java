package com.srm.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring AI 基础客户端配置。
 *
 * <p>这里只创建不带默认工具的基础 ChatClient；Agent 工具由 AgentService
 * 在每次对话请求时按需挂载，避免工具反向依赖 ChatClient 形成循环依赖，
 * 也避免摘要、评测、审核等内部 LLM 调用误带 Agent 工具。</p>
 */
@Configuration
public class AiConfig {

    @Bean
    public ChatClient chatClient(ChatModel chatModel) {
        return ChatClient.builder(chatModel).build();
    }
}
