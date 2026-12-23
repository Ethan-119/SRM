package com.srm.modules.cert.vo;

import lombok.Data;

import java.time.LocalDate;

/**
 * 资质到期提醒（来自 PostgreSQL srm_supplier_cert 权威数据）。
 */
@Data
public class CertExpiryAlert {

    private Long supplierId;
    private String supplierName;
    private String certType;
    private String certNo;
    private LocalDate expireDate;
}
