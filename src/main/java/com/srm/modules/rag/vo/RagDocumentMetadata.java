package com.srm.modules.rag.vo;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;

/**
 * 从 RAG 文档元数据中读取结构化字段。元数据缺失时按固定文档 ID 规则回退，
 * 保证旧语料在重新灌库前也能使用前置过滤。
 */
public final class RagDocumentMetadata {

    private RagDocumentMetadata() {
    }

    public static String docType(VectorDocument doc) {
        JSONObject metadata = parse(doc == null ? null : doc.metadata());
        String type = metadata.getStr("docType");
        if (type != null && !type.isBlank()) {
            return type;
        }
        String id = doc == null ? null : doc.id();
        if (id == null) {
            return "other";
        }
        if (id.startsWith("supply-")) {
            return "supply";
        }
        if (id.startsWith("supplier-")) {
            return "supplier";
        }
        if (id.startsWith("cert-")) {
            return "cert";
        }

        return "other";
    }

    public static Long supplierId(VectorDocument doc) {
        JSONObject metadata = parse(doc == null ? null : doc.metadata());
        Long id = metadata.getLong("supplierId");
        if (id != null) {
            return id;
        }
        String docId = doc == null ? null : doc.id();
        if (docId == null) {
            return null;
        }
        if (!docId.startsWith("supply-") && !docId.startsWith("supplier-")) {
            return null;
        }
        String[] parts = docId.split("-");
        if (parts.length < 2) {
            return null;
        }
        try {
            return Long.parseLong(parts[1]);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static String materialId(VectorDocument doc) {
        JSONObject metadata = parse(doc == null ? null : doc.metadata());
        return metadata.getStr("materialId");
    }

    public static Double price(VectorDocument doc) {
        JSONObject metadata = parse(doc == null ? null : doc.metadata());
        return metadata.getDouble("price");
    }

    private static JSONObject parse(String metadata) {
        if (metadata == null || metadata.isBlank()) {
            return new JSONObject();
        }
        try {
            return JSONUtil.parseObj(metadata);
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }
}
