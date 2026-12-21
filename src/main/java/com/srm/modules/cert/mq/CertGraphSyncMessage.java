package com.srm.modules.cert.mq;

import java.util.List;

/**
 * 资质证书图谱增量同步 MQ 消息。
 *
 * @param action  UPSERT / DELETE
 * @param certNos 本次变更的证书编号列表
 */
public record CertGraphSyncMessage(String action, List<String> certNos) {

    public static final String ACTION_UPSERT = "UPSERT";
    public static final String ACTION_DELETE = "DELETE";

    public static CertGraphSyncMessage upsert(List<String> certNos) {
        return new CertGraphSyncMessage(ACTION_UPSERT, certNos);
    }

    public static CertGraphSyncMessage delete(String certNo) {
        return new CertGraphSyncMessage(ACTION_DELETE, List.of(certNo));
    }
}