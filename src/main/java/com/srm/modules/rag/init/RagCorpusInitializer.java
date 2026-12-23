package com.srm.modules.rag.init;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.srm.modules.cert.entity.SupplierCert;
import com.srm.modules.cert.mapper.SupplierCertMapper;
import com.srm.modules.graph.repository.GraphRepository;
import com.srm.modules.rag.dto.RagDocumentDTO;
import com.srm.modules.rag.entity.RagDocument;
import com.srm.modules.rag.mapper.RagDocumentMapper;
import com.srm.modules.rag.service.PgVectorStoreService;
import com.srm.modules.rag.service.RagDocumentFactory;
import com.srm.modules.rag.service.RagDocumentService;
import com.srm.modules.supplier.entity.Supplier;
import com.srm.modules.supplier.mapper.SupplierMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Record;
import org.neo4j.driver.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * RAG 真实语料灌库器：用真实业务数据（供应商 / 资质证书 / 物料供应）重建知识库。
 *
 * <p>仅在 {@code srm.rag.ingest-on-startup=true} 时启动执行。执行前先清空旧语料
 * （{@code rag_document} + {@code vector_store}），再按固定 ID 规则灌入：</p>
 * <ul>
 *   <li>{@code supplier-{id}}：供应商档案（来自 PostgreSQL）</li>
 *   <li>{@code cert-{certNo}}：资质证书（来自 PostgreSQL）</li>
 *   <li>{@code supply-{supplierId}-{materialId}}：物料供应（来自 Neo4j SUPPLIES）</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "srm.rag.ingest-on-startup", havingValue = "true")
public class RagCorpusInitializer implements CommandLineRunner {

    private final SupplierMapper supplierMapper;
    private final SupplierCertMapper supplierCertMapper;
    private final GraphRepository graphRepository;
    private final RagDocumentMapper ragDocumentMapper;
    private final PgVectorStoreService pgVectorStoreService;
    private final RagDocumentService ragDocumentService;
    private final RagDocumentFactory documentFactory;

    @Override
    public void run(String... args) {
        clearOldCorpus();
        int supplierCount = ingestSuppliers();
        int certCount = ingestCerts();
        int supplyCount = ingestSupplies();
        log.info("RAG 真实语料灌库完成：供应商 {} 条、证书 {} 条、物料供应 {} 条",
                supplierCount, certCount, supplyCount);
    }

    private void clearOldCorpus() {
        // 注意：BlockAttackInnerInterceptor 拦截无条件 DELETE，需显式带 WHERE 才允许全表清空
        ragDocumentMapper.delete(new QueryWrapper<RagDocument>().isNotNull("id"));
        pgVectorStoreService.clearAll();
        log.info("已清空旧语料（rag_document + vector_store）");
    }

    private int ingestSuppliers() {
        List<Supplier> suppliers = supplierMapper.selectList(null);
        for (Supplier supplier : suppliers) {
            RagDocumentDTO doc = documentFactory.supplierDoc(supplier);
            ragDocumentService.add(doc.getId(), doc.getTitle(), doc.getContent(), doc.getSource(), doc.getMetadata());
        }
        return suppliers.size();
    }

    private int ingestCerts() {
        Map<Long, String> nameMap = supplierMapper.selectList(null).stream()
                .collect(Collectors.toMap(Supplier::getId, Supplier::getSupplierName));
        List<SupplierCert> certs = supplierCertMapper.selectList(null);
        for (SupplierCert cert : certs) {
            String supplierName = nameMap.getOrDefault(cert.getSupplierId(), "未知供应商");
            RagDocumentDTO doc = documentFactory.certDoc(cert, supplierName);
            ragDocumentService.add(doc.getId(), doc.getTitle(), doc.getContent(), doc.getSource(), doc.getMetadata());
        }
        return certs.size();
    }

    private int ingestSupplies() {
        String cypher = "MATCH (s:Supplier)-[r:SUPPLIES]->(m:Material) "
                + "RETURN s.id AS supplierId, s.name AS supplierName, m.id AS materialId, "
                + "m.name AS materialName, m.category AS category, m.unit AS unit, "
                + "r.price AS price, r.moq AS moq, r.leadTime AS leadTime, r.currency AS currency";
        List<Record> records = graphRepository.query(cypher);
        for (Record rec : records) {
            long supplierId = rec.get("supplierId").asLong();
            String supplierName = rec.get("supplierName").asString();
            String materialId = rec.get("materialId").asString();
            String materialName = rec.get("materialName").asString();
            String category = rec.get("category").asString();
            String unit = rec.get("unit").asString();
            double price = rec.get("price").asDouble();
            int moq = rec.get("moq").asInt();
            int leadTime = rec.get("leadTime").asInt();
            String currency = textOrDefault(rec.get("currency"), "CNY");
            RagDocumentDTO doc = documentFactory.supplyDoc(
                    supplierId, supplierName, materialId, materialName,
                    category, unit, price, moq, leadTime, currency);
            ragDocumentService.add(doc.getId(), doc.getTitle(), doc.getContent(), doc.getSource(), doc.getMetadata());
        }
        return records.size();
    }

    private String textOrDefault(Value value, String defaultValue) {
        return value == null || value.isNull() || value.asString().isBlank() ? defaultValue : value.asString();
    }
}
