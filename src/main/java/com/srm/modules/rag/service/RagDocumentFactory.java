package com.srm.modules.rag.service;

import com.srm.modules.cert.entity.SupplierCert;
import com.srm.modules.rag.dto.RagDocumentDTO;
import com.srm.modules.supplier.entity.Supplier;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把业务实体投影成 RAG 知识库文档。
 *
 * <p>批量灌库与增量同步共用同一套文本模板和元数据，保证文档 ID、正文和 metadata
 * 不会因为入口不同而不一致。</p>
 */
@Service
public class RagDocumentFactory {

    private static final String[] STATUS_NAMES = {"注册", "待审核", "已准入", "合作中", "冻结", "黑名单"};
    private static final String[] QUAL_NAMES = {"未知", "初级", "中级", "高级"};

    public RagDocumentDTO supplierDoc(Supplier supplier) {
        String statusName = statusName(supplier.getStatus());
        String qualName = qualName(supplier.getQualificationLevel());
        RagDocumentDTO dto = new RagDocumentDTO();
        dto.setId("supplier-" + supplier.getId());
        dto.setTitle(supplier.getSupplierName());
        dto.setSource("supplier");
        dto.setContent("供应商：" + nvl(supplier.getSupplierName())
                + "（供应商编码 " + nvl(supplier.getSupplierCode()) + "），位于" + nvl(supplier.getRegion())
                + "，主营品类：" + nvl(supplier.getMainCategory())
                + "，资质等级：" + qualName
                + "，当前状态：" + statusName
                + "，地址：" + nvl(supplier.getAddress())
                + (isBlank(supplier.getRemark()) ? "。" : "，备注：" + supplier.getRemark() + "。"));
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("docType", "supplier");
        metadata.put("supplierId", supplier.getId());
        metadata.put("statusCode", supplier.getStatus());
        metadata.put("statusName", statusName);
        metadata.put("qualificationLevel", supplier.getQualificationLevel());
        metadata.put("qualificationName", qualName);
        dto.setMetadata(metadata);
        return dto;
    }

    public RagDocumentDTO certDoc(SupplierCert cert, String supplierName) {
        RagDocumentDTO dto = new RagDocumentDTO();
        dto.setId("cert-" + cert.getCertNo());
        dto.setTitle(cert.getCertType());
        dto.setSource("cert");
        dto.setContent("供应商 " + nvl(supplierName) + " 持有 " + nvl(cert.getCertType())
                + " 证书（证书编号 " + nvl(cert.getCertNo()) + "），签发日期 " + nvl(cert.getIssueDate())
                + "，有效期至 " + nvl(cert.getExpireDate()) + "，证书状态：" + nvl(cert.getStatus()) + "。");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("docType", "cert");
        metadata.put("supplierId", cert.getSupplierId());
        metadata.put("certNo", cert.getCertNo());
        metadata.put("certType", cert.getCertType());
        metadata.put("certStatus", cert.getStatus());
        metadata.put("expireDate", cert.getExpireDate() == null ? null : cert.getExpireDate().toString());
        dto.setMetadata(metadata);
        return dto;
    }

    public RagDocumentDTO supplyDoc(Long supplierId,
                                    String supplierName,
                                    String materialId,
                                    String materialName,
                                    String category,
                                    String unit,
                                    double price,
                                    int moq,
                                    int leadTime,
                                    String currency) {
        RagDocumentDTO dto = new RagDocumentDTO();
        dto.setId("supply-" + supplierId + "-" + materialId);
        dto.setTitle(materialName);
        dto.setSource("supply");
        dto.setContent("供应商 " + nvl(supplierName) + " 供应物料 " + nvl(materialName)
                + "（物料编码：" + nvl(materialId) + "，品类：" + nvl(category) + "，单位：" + nvl(unit)
                + "），单价 " + price + " " + nvl(currency)
                + "，最小起订量 " + moq + "，交货期 " + leadTime + " 天。");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("docType", "supply");
        metadata.put("supplierId", supplierId);
        metadata.put("supplierName", supplierName);
        metadata.put("materialId", materialId);
        metadata.put("materialName", materialName);
        metadata.put("price", price);
        metadata.put("moq", moq);
        metadata.put("leadTime", leadTime);
        metadata.put("currency", currency);
        dto.setMetadata(metadata);
        return dto;
    }

    private static String statusName(Integer code) {
        return code != null && code >= 0 && code < STATUS_NAMES.length ? STATUS_NAMES[code] : "未知";
    }

    private static String qualName(Integer level) {
        return level != null && level >= 0 && level < QUAL_NAMES.length ? QUAL_NAMES[level] : "未知";
    }

    private String nvl(Object value) {
        return value == null || String.valueOf(value).isBlank() ? "未知" : String.valueOf(value);
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
