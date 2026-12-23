package com.srm.modules.rag.vo;

import java.util.Set;

/**
 * pgvector 召回前的结构化过滤条件。
 *
 * <p>{@code allowedSupplierIds == null} 表示不限制供应商；空集合表示不允许任何供应商文档。
 * {@code allowedDocTypes == null/empty} 表示不限制文档类型。</p>
 */
public record RagSearchFilter(Set<Long> allowedSupplierIds, Set<String> allowedDocTypes) {

    public RagSearchFilter {
        allowedSupplierIds = allowedSupplierIds == null ? null : Set.copyOf(allowedSupplierIds);
        allowedDocTypes = allowedDocTypes == null || allowedDocTypes.isEmpty() ? null : Set.copyOf(allowedDocTypes);
    }

    public static RagSearchFilter none() {
        return new RagSearchFilter(null, null);
    }

    public boolean hasSupplierFilter() {
        return allowedSupplierIds != null;
    }

    public boolean hasDocTypeFilter() {
        return allowedDocTypes != null;
    }
}
