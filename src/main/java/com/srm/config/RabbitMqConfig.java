package com.srm.config;

import org.springframework.amqp.core.Queue;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 配置：异步任务队列 + JSON 消息转换器。
 */
@Configuration
public class RabbitMqConfig {

    /** RAG 评测任务队列 */
    public static final String RAG_EVAL_QUEUE = "srm.rag.eval.queue";

    /** RAG 文档向量化队列 */
    public static final String RAG_DOCUMENT_QUEUE = "srm.rag.document.queue";

    /** 供应商图谱增量同步队列（单条新增 / 批量新增成功后发送 supplierId 列表） */
    public static final String SUPPLIER_GRAPH_SYNC_QUEUE = "srm.graph.supplier.sync.queue";

    /** 资质证书图谱增量同步队列（PG 写入成功后发送 certNo 列表） */
    public static final String CERT_GRAPH_SYNC_QUEUE = "srm.graph.cert.sync.queue";

    @Bean
    public Queue ragEvalQueue() {
        return new Queue(RAG_EVAL_QUEUE, true);
    }

    @Bean
    public Queue ragDocumentQueue() {
        return new Queue(RAG_DOCUMENT_QUEUE, true);
    }

    @Bean
    public Queue supplierGraphSyncQueue() {
        return new Queue(SUPPLIER_GRAPH_SYNC_QUEUE, true);
    }

    @Bean
    public Queue certGraphSyncQueue() {
        return new Queue(CERT_GRAPH_SYNC_QUEUE, true);
    }

    /** JSON 消息转换器（发送端 + 监听端共用） */
    @Bean
    public MessageConverter jacksonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
