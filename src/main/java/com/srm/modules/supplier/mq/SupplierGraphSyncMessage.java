package com.srm.modules.supplier.mq;

import java.util.List;

/**
 * 供应商图谱增量同步 MQ 消息。
 *
 * @param action      UPSERT / DELETE
 * @param supplierIds 本次增量同步的供应商 ID 列表
 */
public record SupplierGraphSyncMessage(String action, List<Long> supplierIds) {

    public static final String ACTION_UPSERT = "UPSERT";
    public static final String ACTION_DELETE = "DELETE";

    public static SupplierGraphSyncMessage upsert(List<Long> supplierIds) {
        return new SupplierGraphSyncMessage(ACTION_UPSERT, supplierIds);
    }

    public static SupplierGraphSyncMessage delete(Long supplierId) {
        return new SupplierGraphSyncMessage(ACTION_DELETE, List.of(supplierId));
    }
}
