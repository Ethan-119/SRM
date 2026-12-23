package com.srm.config;

import org.springframework.amqp.core.Queue;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 配置：异步任务队列 + JSON 消息转换器。
 */
@Configuration
public class RabbitMqConfig {

    /** RAG 评测任务队列（生产默认值）。 */
    public static final String RAG_EVAL_QUEUE = "srm.rag.eval.queue";
    public static final String RAG_EVAL_QUEUE_EXPRESSION =
            "${srm.rag-eval.queue:" + RAG_EVAL_QUEUE + "}";

    /** RAG 文档向量化队列。 */
    public static final String RAG_DOCUMENT_QUEUE = "srm.rag.document.queue";
    public static final String RAG_DOCUMENT_QUEUE_EXPRESSION =
            "${srm.rag-document.queue:" + RAG_DOCUMENT_QUEUE + "}";

    /** 供应商图谱增量同步队列。 */
    public static final String SUPPLIER_GRAPH_SYNC_QUEUE = "srm.graph.supplier.sync.queue";
    public static final String SUPPLIER_GRAPH_SYNC_QUEUE_EXPRESSION =
            "${srm.supplier-graph-sync.queue:" + SUPPLIER_GRAPH_SYNC_QUEUE + "}";

    /** 资质证书图谱增量同步队列。 */
    public static final String CERT_GRAPH_SYNC_QUEUE = "srm.graph.cert.sync.queue";
    public static final String CERT_GRAPH_SYNC_QUEUE_EXPRESSION =
            "${srm.cert-graph-sync.queue:" + CERT_GRAPH_SYNC_QUEUE + "}";

    @Bean
    public Queue ragEvalQueue(@Value(RAG_EVAL_QUEUE_EXPRESSION) String queueName) {
        return new Queue(queueName, true);
    }

    @Bean
    public Queue ragDocumentQueue(@Value(RAG_DOCUMENT_QUEUE_EXPRESSION) String queueName) {
        return new Queue(queueName, true);
    }

    @Bean
    public Queue supplierGraphSyncQueue(@Value(SUPPLIER_GRAPH_SYNC_QUEUE_EXPRESSION) String queueName) {
        return new Queue(queueName, true);
    }

    @Bean
    public Queue certGraphSyncQueue(@Value(CERT_GRAPH_SYNC_QUEUE_EXPRESSION) String queueName) {
        return new Queue(queueName, true);
    }

    /** JSON 消息转换器（发送端 + 监听端共用） */
    @Bean
    public MessageConverter jacksonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
