package com.srm.common;

/**
 * Redis Key 前缀常量。
 *
 * <p>统一约定：数据缓存使用 {@code srm:{module}:{domain}:{resource}:{identifier}}，
 * 分布式锁使用 {@code srm:lock:{module}:{domain}:{resource}:{identifier}}。</p>
 */
public final class CacheConstants {

    private CacheConstants() {}

    /** 字典数据 — 按 dictType 分组 */
    public static final String DICT_TYPE_KEY = "srm:dict:type:";

    /** 供应商详情 */
    public static final String SUPPLIER_INFO_KEY = "srm:supplier:info:";

    /** 订单状态 */
    public static final String ORDER_STATUS_KEY = "srm:order:status:";

    /** 订单创建分布式锁 — 按 userId 防重 */
    public static final String LOCK_ORDER_CREATE = "srm:lock:order:create:";

    // ========== TTL ==========

    /** 字典缓存 — 24 小时 */
    public static final long DICT_TTL_HOURS = 24;

    /** 供应商缓存 — 1 小时 */
    public static final long SUPPLIER_TTL_HOURS = 1;

    /** 订单状态缓存 — 30 分钟 */
    public static final long ORDER_STATUS_TTL_MINUTES = 30;

    /** 防重锁 — 5 秒 */
    public static final long LOCK_TTL_SECONDS = 5;

    // ========== 缓存防护 ==========

    /** 空值缓存 TTL — 5 分钟，防缓存穿透 */
    public static final long NULL_CACHE_TTL_MINUTES = 5;

    /** TTL 随机偏移上限 — 600 秒，防缓存雪崩 */
    public static final int TTL_JITTER_MAX_SECONDS = 600;

    /** 供应商详情互斥锁 — 防缓存击穿 */
    public static final String LOCK_SUPPLIER_INFO = "srm:lock:supplier:info:";

    /** 字典类型互斥锁 — 防缓存击穿 */
    public static final String LOCK_DICT_TYPE = "srm:lock:dict:type:";

    // ========== Agent 会话记忆 ==========

    /** Redis 原始消息热窗口（LIST）：仅缓存近期未摘要消息，长期原文在 PG srm_agent_message */
    public static final String AGENT_HISTORY_KEY = "srm:agent:memory:history:";

    /** Redis 摘要生成中的待压缩批次（LIST），摘要成功后删除 */
    public static final String AGENT_SUMMARY_PENDING_KEY = "srm:agent:memory:summary:pending:";

    /** Redis 最近一次滚动摘要缓存（STRING），长期摘要快照在 PG srm_agent_memory_summary */
    public static final String AGENT_SUMMARY_KEY = "srm:agent:memory:summary:";

    /** Agent 会话历史分布式锁 — 按「用户 + 会话」粒度 */
    public static final String LOCK_AGENT_HISTORY = "srm:lock:agent:memory:history:";

    /** Agent 会话摘要分布式锁 — 避免同一会话重复生成摘要 */
    public static final String LOCK_AGENT_SUMMARY = "srm:lock:agent:memory:summary:";

    // ========== 供应商图谱风险评分 ==========

    /** 供应商图谱综合风险评分缓存 */
    public static final String SUPPLIER_GRAPH_SCORE_KEY = "srm:graph:supplier:score:";


    /** 全图供应商 PageRank 缓存 */
    public static final String GRAPH_PAGERANK_CACHE_KEY = "srm:graph:pagerank:suppliers";

    /** 全图供应商 PageRank 刷新锁 */
    public static final String LOCK_GRAPH_PAGERANK = "srm:lock:graph:pagerank";

    /** 供应商 LLM 风险分缓存 */
    public static final String GRAPH_LLM_SCORE_KEY = "srm:graph:supplier:llm-score:";

    /** Neo4j 增量同步失败重试队列（Redis Hash） */
    public static final String NEO4J_SYNC_RETRY_KEY = "srm:graph:sync:neo4j:retry";
}
