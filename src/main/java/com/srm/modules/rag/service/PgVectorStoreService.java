package com.srm.modules.rag.service;

import com.srm.modules.rag.vo.RagSearchFilter;
import com.srm.modules.rag.vo.VectorHit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * pgvector 底层向量服务：只负责「文本 -> 向量」「存向量(doc_id+embedding)」「相似度检索(doc_id+相似度)」。
 * 文档正文在 rag_document 主数据表，由 RagDocumentService 编排。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PgVectorStoreService {

    private static final String DOC_TYPE_EXPRESSION = """
            COALESCE(
                NULLIF(CASE WHEN d.metadata IS NULL OR btrim(d.metadata) = '' THEN NULL
                            ELSE d.metadata::jsonb ->> 'docType' END, ''),
                CASE WHEN d.id LIKE 'supply-%' THEN 'supply'
                     WHEN d.id LIKE 'supplier-%' THEN 'supplier'
                     WHEN d.id LIKE 'cert-%' THEN 'cert'

                     ELSE 'other' END
            )
            """;

    private static final String SUPPLIER_ID_EXPRESSION = """
            COALESCE(
                CASE WHEN d.metadata IS NULL OR btrim(d.metadata) = '' THEN NULL
                     ELSE NULLIF(d.metadata::jsonb ->> 'supplierId', '')::bigint END,
                CASE WHEN d.id ~ '^(supply|supplier)-[0-9]+'
                     THEN split_part(d.id, '-', 2)::bigint ELSE NULL END
            )
            """;

    private final JdbcTemplate pgVectorJdbcTemplate;
    private final EmbeddingModel embeddingModel;

    @Value("${srm.pgvector.table:vector_store}")
    private String table;

    /** 文本 -> 向量 */
    public float[] embed(String text) {
        return embeddingModel.embed(text);
    }

    /** 保存（或更新）文档向量：doc_id + embedding。 */
    public void saveVector(String docId, String content) {
        float[] vec = embed(content);
        String vector = toVectorLiteral(vec);
        log.info("[pgvector] 保存向量: doc_id={}, 内容长度={} 字符, 向量维度={}", docId, content.length(), vec.length);
        String sql = "INSERT INTO " + table + " (doc_id, embedding) VALUES (?, ?::vector) " +
                "ON CONFLICT (doc_id) DO UPDATE SET embedding = EXCLUDED.embedding";
        pgVectorJdbcTemplate.update(sql, docId, vector);
    }

    /** 删除文档向量。 */
    public void deleteVector(String docId) {
        pgVectorJdbcTemplate.update("DELETE FROM " + table + " WHERE doc_id = ?", docId);
    }

    /** 清空向量索引（重建语料用）。 */
    public void clearAll() {
        pgVectorJdbcTemplate.update("DELETE FROM " + table);
    }


    /**
     * 余弦相似度检索，支持在召回阶段直接按文档类型和供应商集合过滤。
     *
     * <p>rag_document 与 vector_store 位于同一个 PostgreSQL 库，因此这里通过 JOIN 使用
     * metadata 进行前置过滤，避免先取 Top-K 再过滤造成有效候选不足。</p>
     */
    public List<VectorHit> search(String query, int topK, RagSearchFilter filter) {
        if (topK <= 0) {
            return List.of();
        }
        RagSearchFilter actualFilter = filter == null ? RagSearchFilter.none() : filter;
        float[] vec = embed(query);
        String vector = toVectorLiteral(vec);

        StringBuilder sql = new StringBuilder("""
                WITH query_vector AS (SELECT ?::vector AS embedding)
                SELECT v.doc_id, 1 - (v.embedding <=> q.embedding) AS similarity
                FROM %s v
                JOIN rag_document d ON d.id = v.doc_id
                CROSS JOIN query_vector q
                WHERE 1 = 1
                """.formatted(table));
        List<Object> params = new ArrayList<>();
        params.add(vector);

        if (actualFilter.hasDocTypeFilter()) {
            List<String> docTypes = new ArrayList<>(actualFilter.allowedDocTypes());
            sql.append(" AND ").append(DOC_TYPE_EXPRESSION).append(" IN (")
                    .append(placeholders(docTypes.size())).append(")");
            params.addAll(docTypes);
        }

        if (actualFilter.hasSupplierFilter()) {
            List<Long> supplierIds = new ArrayList<>(actualFilter.allowedSupplierIds());
            if (supplierIds.isEmpty()) {
                sql.append(" AND ").append(SUPPLIER_ID_EXPRESSION).append(" IS NULL");
            } else {
                sql.append(" AND (").append(SUPPLIER_ID_EXPRESSION).append(" IS NULL OR ")
                        .append(SUPPLIER_ID_EXPRESSION).append(" IN (")
                        .append(placeholders(supplierIds.size())).append("))");
                params.addAll(supplierIds);
            }
        }

        sql.append(" ORDER BY v.embedding <=> q.embedding LIMIT ?");
        params.add(topK);

        log.info("[pgvector] 语义检索: query={}, topK={}, 向量维度={}, supplierFilter={}, docTypes={}",
                query, topK, vec.length,
                actualFilter.hasSupplierFilter() ? actualFilter.allowedSupplierIds().size() : "none",
                actualFilter.hasDocTypeFilter() ? actualFilter.allowedDocTypes() : "none");

        List<VectorHit> hits = pgVectorJdbcTemplate.query(sql.toString(), ps -> {
            for (int i = 0; i < params.size(); i++) {
                Object value = params.get(i);
                int index = i + 1;
                if (value instanceof Long l) {
                    ps.setLong(index, l);
                } else if (value instanceof Integer n) {
                    ps.setInt(index, n);
                } else {
                    ps.setString(index, String.valueOf(value));
                }
            }
        }, (rs, rowNum) -> new VectorHit(
                rs.getString("doc_id"),
                rs.getDouble("similarity")));
        log.info("[pgvector] 检索命中 {} 条", hits.size());
        return hits;
    }

    private String placeholders(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.toString();
    }

    private String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        return sb.append(']').toString();
    }
}
