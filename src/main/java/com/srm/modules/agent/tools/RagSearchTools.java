package com.srm.modules.agent.tools;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.srm.modules.rag.pipeline.FullRetrievalPipeline;
import com.srm.modules.rag.service.RagRetrievalTraceService;
import com.srm.modules.rag.vo.RagRetrievalResult;
import com.srm.modules.rag.vo.VectorDocument;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 知识库语义检索工具：把 {@link FullRetrievalPipeline}（前置合规过滤 + pgvector + Neo4j 风险分析 + 排序）
 * 包装成 Agent 可调用的工具，让对话在「基于已上传文档/资料回答」时真正走向量检索链路。
 *
 * <p>与 {@code SupplierTools.searchSuppliers}（对供应商关系表做关键词匹配）区分：
 * 本工具面向已上传文档等非结构化语料的语义检索。</p>
 */
@Component
@RequiredArgsConstructor
public class RagSearchTools {

    /** 精排后返回给 LLM 的片段数（向量召回候选数由 FullRetrievalPipeline 内部放大，不在此控制）。 */
    private static final int DEFAULT_TOPK = 5;

    /** 单个片段正文截断长度，避免长文档撑爆上下文。 */
    private static final int SNIPPET_MAX = 500;

    private final FullRetrievalPipeline fullRetrievalPipeline;
    private final RagRetrievalTraceService ragRetrievalTraceService;

    @Tool(description = "在已上传的知识库文档中做语义检索（前置合规过滤 + 向量召回 + 图谱风险分析 + 排序），返回最相关的文档片段。"
            + "适合用户询问「根据我们上传的资料/招标文件…」等需要基于自有文档内容回答的问题；"
            + "若用户问的是供应商/物料/价格等结构化业务数据，请改用供应商检索或价格工具。")
    public String searchKnowledgeBase(@ToolParam(description = "检索问题或关键词") String query) {
        RagRetrievalResult result = fullRetrievalPipeline.execute(query, DEFAULT_TOPK);
        ragRetrievalTraceService.record(
                RagRetrievalTraceService.SCENE_AGENT_TOOL, null, null, "FULL",
                query, DEFAULT_TOPK, result);
        List<VectorDocument> docs = result.documents();
        if (docs == null || docs.isEmpty()) {
            return "知识库中没有检索到与「" + (query == null ? "" : query.trim()) + "」相关的内容。";
        }

        StringBuilder sb = new StringBuilder("知识库语义检索结果（按相关度降序）：\n");
        for (int i = 0; i < docs.size(); i++) {
            VectorDocument d = docs.get(i);
            String fileName = fileName(d.metadata());
            sb.append(i + 1).append(". ");
            if (!fileName.isBlank()) {
                sb.append('[').append(fileName).append("] ");
            }
            sb.append("相关度 ").append(String.format("%.4f", d.similarity())).append('\n');
            sb.append(snippet(d.content())).append('\n');
        }
        return sb.toString();
    }

    /** 从 metadata JSON 串里尽力取 fileName，供 LLM 引用出处；取不到返回空串。 */
    private String fileName(String metadata) {
        if (metadata == null || metadata.isBlank()) {
            return "";
        }
        try {
            JSONObject obj = JSONUtil.parseObj(metadata);
            return obj.getStr("fileName", "");
        } catch (Exception ignored) {
            return "";
        }
    }

    private String snippet(String content) {
        if (content == null) {
            return "";
        }
        String t = content.trim();
        return t.length() <= SNIPPET_MAX ? t : t.substring(0, SNIPPET_MAX) + "…";
    }
}
