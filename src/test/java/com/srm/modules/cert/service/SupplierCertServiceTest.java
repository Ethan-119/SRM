package com.srm.modules.cert.service;

import com.srm.modules.cert.entity.SupplierCert;
import com.srm.modules.cert.mapper.SupplierCertMapper;
import com.srm.modules.cert.mq.CertGraphSyncPublisher;
import com.srm.modules.cert.vo.CertExpiryAlert;
import com.srm.modules.rag.mq.RagDocumentSyncPublisher;
import com.srm.modules.rag.service.RagDocumentFactory;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.mapper.SupplierMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SupplierCertServiceTest {

    private final SupplierCertMapper certMapper = mock(SupplierCertMapper.class);
    private final SupplierMapper supplierMapper = mock(SupplierMapper.class);
    private final CertGraphSyncPublisher graphPublisher = mock(CertGraphSyncPublisher.class);
    private final RagDocumentSyncPublisher ragPublisher = mock(RagDocumentSyncPublisher.class);
    private final RagDocumentFactory ragFactory = mock(RagDocumentFactory.class);
    private final SupplierCertService service = new SupplierCertService(
            certMapper, graphPublisher, ragPublisher, ragFactory, supplierMapper);

    @Test
    void findsExpiringCertsFromPostgres() {
        LocalDate today = LocalDate.now();
        SupplierCert valid = cert(10L, "CE-1", "有效", today.plusDays(10));
        SupplierCert expired = cert(11L, "CE-2", "过期", today.minusDays(1));
        Supplier supplier = new Supplier();
        supplier.setId(10L);
        supplier.setSupplierName("测试供应商");
        when(certMapper.selectList(any())).thenReturn(List.of(valid, expired));
        when(supplierMapper.selectBatchIds(anyCollection())).thenReturn(List.of(supplier));

        List<CertExpiryAlert> alerts = service.findCertsExpiringInDays(30);

        assertThat(alerts).hasSize(1);
        assertThat(alerts.get(0).getSupplierId()).isEqualTo(10L);
        assertThat(alerts.get(0).getSupplierName()).isEqualTo("测试供应商");
        assertThat(alerts.get(0).getCertNo()).isEqualTo("CE-1");
    }

    @Test
    void findsExpiredSupplierIdsFromPostgres() {
        LocalDate today = LocalDate.now();
        when(certMapper.selectList(any())).thenReturn(List.of(
                cert(10L, "CE-1", "过期", today.plusDays(10)),
                cert(11L, "CE-2", "有效", today.minusDays(1)),
                cert(10L, "CE-3", "过期", today.plusDays(10))));

        assertThat(service.findSuppliersWithExpiredCerts()).containsExactly(10L, 11L);
    }

    private SupplierCert cert(Long supplierId, String certNo, String status, LocalDate expireDate) {
        SupplierCert cert = new SupplierCert();
        cert.setSupplierId(supplierId);
        cert.setCertNo(certNo);
        cert.setCertType("CE");
        cert.setStatus(status);
        cert.setExpireDate(expireDate);
        return cert;
    }
}
