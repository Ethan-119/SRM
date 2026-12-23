package com.srm.modules.rag.service;

import com.srm.modules.cert.entity.SupplierCert;
import com.srm.modules.cert.mapper.SupplierCertMapper;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.mapper.SupplierMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SupplierEligibilityServiceTest {

    @Test
    void keepsOnlyActiveSuppliersWithoutExpiredCertificates() {
        SupplierMapper supplierMapper = mock(SupplierMapper.class);
        SupplierCertMapper certMapper = mock(SupplierCertMapper.class);
        when(supplierMapper.selectList(any())).thenReturn(List.of(
                supplier(1L, 3),
                supplier(2L, 2),
                supplier(3L, 3)));
        when(certMapper.selectList(any())).thenReturn(List.of(
                cert(1L, "有效", LocalDate.now().plusYears(1)),
                cert(2L, "有效", LocalDate.now().minusDays(1)),
                cert(3L, "过期", LocalDate.now().plusYears(1))));

        SupplierEligibilityService service = new SupplierEligibilityService(supplierMapper, certMapper);

        assertThat(service.findEligibleSupplierIds()).containsExactly(1L);
    }

    @Test
    void returnsEmptyWhenNoActiveSuppliers() {
        SupplierMapper supplierMapper = mock(SupplierMapper.class);
        SupplierCertMapper certMapper = mock(SupplierCertMapper.class);
        when(supplierMapper.selectList(any())).thenReturn(List.of(supplier(1L, 4)));
        SupplierEligibilityService service = new SupplierEligibilityService(supplierMapper, certMapper);

        assertThat(service.findEligibleSupplierIds()).isEmpty();
    }

    private Supplier supplier(Long id, int status) {
        Supplier supplier = new Supplier();
        supplier.setId(id);
        supplier.setStatus(status);
        return supplier;
    }

    private SupplierCert cert(Long supplierId, String status, LocalDate expireDate) {
        SupplierCert cert = new SupplierCert();
        cert.setSupplierId(supplierId);
        cert.setStatus(status);
        cert.setExpireDate(expireDate);
        return cert;
    }
}
