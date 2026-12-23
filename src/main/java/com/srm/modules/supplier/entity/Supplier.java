package com.srm.modules.supplier.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.srm.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 供应商
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("srm_supplier")
public class Supplier extends BaseEntity {

    /** 供应商编码 */
    private String supplierCode;

    /** 供应商名称 */
    private String supplierName;

    /** 联系人 */
    private String contactPerson;

    /** 联系电话 */
    private String contactPhone;

    /** 邮箱 */
    private String email;

    /** 所属地区 */
    private String region;

    /** 主营品类 */
    private String mainCategory;

    /** 资质等级: 1-初级 2-中级 3-高级 */
    private Integer qualificationLevel;

    /** 状态: 0-注册 1-待审核 2-已准入 3-合作中 4-冻结 5-黑名单 */
    private Integer status;

    /** 地址 */
    private String address;

    /** 备注 */
    private String remark;

    /** 综合风险分（0~1，越高风险越高） */
    private Double riskScore;

    /** 供应商质量分（0~1，越高越好） */
    private Double riskSupplierScore;

    /** HHI 供应集中度风险分（0~1） */
    private Double riskHhiScore;

    /** graphPageRank 风险分（0~1） */
    private Double riskPageRankScore;

    /** 关联风险穿透风险分（0~1） */
    private Double riskRelationScore;

    /** HHI 风险权重 */
    private Double riskHhiWeight;

    /** graphPageRank 风险权重 */
    private Double riskPageRankWeight;

    /** 关联风险穿透权重 */
    private Double riskRelationWeight;

    /** LLM 风险权重 */
    private Double riskLlmWeight;

    /** LLM 定性风险分（0~1） */
    private Double riskLlmScore;

    /** 风险等级：低风险 / 中风险 / 高风险 */
    private String riskLevel;

    /** LLM 风险评分说明 */
    private String riskLlmReason;

    /** LLM 风险分是否使用规则兜底 */
    private Boolean riskLlmFallback;

    /** 风险评分计算时间 */
    private LocalDateTime riskComputedAt;

    /** 风险评分缓存失效时间 */
    private LocalDateTime riskExpireAt;
}
