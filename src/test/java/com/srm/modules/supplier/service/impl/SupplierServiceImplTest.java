package com.srm.modules.supplier.service.impl;

import com.srm.common.exception.BusinessException;
import com.srm.modules.graph.service.Neo4jSyncRetryService;
import com.srm.modules.graph.service.Neo4jSyncService;
import com.srm.modules.rag.dto.RagDocumentDTO;
import com.srm.modules.rag.mq.RagDocumentSyncPublisher;
import com.srm.modules.rag.service.RagDocumentFactory;
import com.srm.modules.supplier.mq.SupplierGraphSyncPublisher;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.mapper.SupplierMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 供应商写路径单元测试：新增候选态校验 + 更新时的图谱字段分级同步。
 */
@ExtendWith(MockitoExtension.class)
class SupplierServiceImplTest {

    @Mock
    private SupplierMapper supplierMapper;
    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private Neo4jSyncService neo4jSyncService;
    @Mock
    private Neo4jSyncRetryService neo4jSyncRetryService;
    @Mock
    private SupplierGraphSyncPublisher supplierGraphSyncPublisher;
    @Mock
    private RagDocumentSyncPublisher ragDocumentSyncPublisher;
    @Mock
    private RagDocumentFactory ragDocumentFactory;

    private SupplierServiceImpl supplierService;

    @BeforeEach
    void setUp() {
        supplierService = new SupplierServiceImpl(
                stringRedisTemplate, redissonClient, neo4jSyncService,
                neo4jSyncRetryService, supplierGraphSyncPublisher,
                ragDocumentSyncPublisher, ragDocumentFactory);
        ReflectionTestUtils.setField(supplierService, "baseMapper", supplierMapper);
    }

    // ==================== validateInitialStatus ====================

    @Test
    void validateInitialStatus_setsRegisterWhenNull() {
        Supplier s = new Supplier();
        supplierService.validateInitialStatus(s);
        assertEquals(0, s.getStatus());
    }

    @Test
    void validateInitialStatus_allowsCandidateStatus() {
        Supplier s = new Supplier();
        s.setStatus(0);
        supplierService.validateInitialStatus(s);
        s.setStatus(1);
        supplierService.validateInitialStatus(s);
    }

    @Test
    void validateInitialStatus_rejectsActiveStatus() {
        Supplier s = new Supplier();
        s.setStatus(2);
        assertThrows(BusinessException.class, () -> supplierService.validateInitialStatus(s));
    }

    @Test
    void validateInitialStatus_rejectsFrozenAndBlacklist() {
        for (int status : new int[]{3, 4, 5}) {
            Supplier s = new Supplier();
            s.setStatus(status);
            assertThrows(BusinessException.class, () -> supplierService.validateInitialStatus(s));
        }
    }

    @Test
    void validateInitialStatus_ignoresNullEntity() {
        supplierService.validateInitialStatus(null);
    }

    // ==================== graphFieldsChanged ====================

    @Test
    void graphFieldsChanged_trueWhenGraphFieldChanges() {
        Supplier before = baseSupplier();
        Supplier after = baseSupplier();

        after.setSupplierName("新名称");
        assertTrue(supplierService.graphFieldsChanged(before, after));

        after = baseSupplier();
        after.setStatus(2);
        assertTrue(supplierService.graphFieldsChanged(before, after));

        after = baseSupplier();
        after.setQualificationLevel(3);
        assertTrue(supplierService.graphFieldsChanged(before, after));

        after = baseSupplier();
        after.setRegion("华南");
        assertTrue(supplierService.graphFieldsChanged(before, after));

        after = baseSupplier();
        after.setMainCategory("机械");
        assertTrue(supplierService.graphFieldsChanged(before, after));
    }

    @Test
    void graphFieldsChanged_falseWhenOnlyNonGraphFieldChanges() {
        Supplier before = baseSupplier();
        Supplier after = baseSupplier();

        after.setContactPerson("李四");
        assertFalse(supplierService.graphFieldsChanged(before, after));

        after = baseSupplier();
        after.setContactPhone("222");
        assertFalse(supplierService.graphFieldsChanged(before, after));

        after = baseSupplier();
        after.setEmail("new@example.com");
        assertFalse(supplierService.graphFieldsChanged(before, after));

        after = baseSupplier();
        after.setAddress("新地址");
        assertFalse(supplierService.graphFieldsChanged(before, after));

        after = baseSupplier();
        after.setRemark("备注");
        assertFalse(supplierService.graphFieldsChanged(before, after));
    }

    @Test
    void graphFieldsChanged_nullSafety() {
        assertFalse(supplierService.graphFieldsChanged(null, null));
        assertTrue(supplierService.graphFieldsChanged(null, baseSupplier()));
        assertTrue(supplierService.graphFieldsChanged(baseSupplier(), null));
    }

    // ==================== save ====================

    @Test
    void save_setsRegisterStatusAndPublishesUpsert() {
        Supplier s = new Supplier();
        s.setSupplierName("测试供应商");
        RagDocumentDTO ragDoc = new RagDocumentDTO();
        ragDoc.setId("supplier-1");
        when(supplierMapper.insert(any(Supplier.class))).thenAnswer(inv -> {
            inv.<Supplier>getArgument(0).setId(1L);
            return 1;
        });
        when(ragDocumentFactory.supplierDoc(any(Supplier.class))).thenReturn(ragDoc);

        assertTrue(supplierService.save(s));
        assertEquals(0, s.getStatus());
        verify(supplierGraphSyncPublisher).publishUpsert(List.of(1L));
        verify(ragDocumentSyncPublisher).publishUpsert(ragDoc);
    }

    @Test
    void save_rejectsActiveStatusBeforeInsert() {
        Supplier s = new Supplier();
        s.setStatus(2);

        assertThrows(BusinessException.class, () -> supplierService.save(s));
        verify(supplierMapper, never()).insert(any(Supplier.class));
    }

    // ==================== batchCreate ====================

    @Test
    void batchCreate_returnsZeroForNullOrEmpty() {
        assertEquals(0, supplierService.batchCreate(null));
        assertEquals(0, supplierService.batchCreate(List.of()));
    }

    @Test
    void batchCreate_rejectsActiveStatus() {
        Supplier s = new Supplier();
        s.setStatus(3);
        assertThrows(BusinessException.class, () -> supplierService.batchCreate(List.of(s)));
    }

    // ==================== updateById ====================

    @Test
    void updateById_syncsWhenGraphFieldChanged() {
        Supplier before = baseSupplier();
        before.setId(1L);
        Supplier after = baseSupplier();
        after.setId(1L);
        after.setSupplierName("改名后");

        Supplier entity = new Supplier();
        entity.setId(1L);
        entity.setSupplierName("改名后");

        when(supplierMapper.selectById(1L)).thenReturn(before, after);
        when(supplierMapper.updateById(any(Supplier.class))).thenReturn(1);

        assertTrue(supplierService.updateById(entity));
        verify(neo4jSyncService).syncSupplier(1L);
    }

    @Test
    void updateById_skipsSyncWhenOnlyContactChanged() {
        Supplier before = baseSupplier();
        before.setId(1L);
        Supplier after = baseSupplier();
        after.setId(1L);
        after.setContactPhone("13800000000");

        Supplier entity = new Supplier();
        entity.setId(1L);
        entity.setContactPhone("13800000000");

        when(supplierMapper.selectById(1L)).thenReturn(before, after);
        when(supplierMapper.updateById(any(Supplier.class))).thenReturn(1);

        assertTrue(supplierService.updateById(entity));
        verify(neo4jSyncService, never()).syncSupplier(any(Long.class));
    }

    @Test
    void updateById_syncsWhenBeforeMissing() {
        Supplier after = baseSupplier();
        after.setId(1L);

        Supplier entity = new Supplier();
        entity.setId(1L);

        when(supplierMapper.selectById(1L)).thenReturn(null, after);
        when(supplierMapper.updateById(any(Supplier.class))).thenReturn(1);

        assertTrue(supplierService.updateById(entity));
        verify(neo4jSyncService).syncSupplier(1L);
    }

    private Supplier baseSupplier() {
        Supplier s = new Supplier();
        s.setSupplierName("A供应商");
        s.setStatus(1);
        s.setQualificationLevel(2);
        s.setRegion("华东");
        s.setMainCategory("电子");
        s.setContactPerson("张三");
        s.setContactPhone("111");
        return s;
    }
}
