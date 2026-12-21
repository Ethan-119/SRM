package com.srm.modules.cert.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.srm.modules.cert.entity.SupplierCert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Mapper
public interface SupplierCertMapper extends BaseMapper<SupplierCert> {

    /**
     * 更新供应商本次提交的证书内容：只允许修改 cert_no、expire_date、update_time，
     * 不允许通过整行 updateById 覆盖 supplier_id / cert_type / issue_date 等字段。
     */
    @Update("""
            UPDATE srm_supplier_cert
            SET cert_no = #{certNo},
                expire_date = #{expireDate},
                update_time = #{updateTime}
            WHERE id = #{id}
              AND is_deleted = 0
            """)
    int updateSubmittedContent(@Param("id") Long id,
                               @Param("certNo") String certNo,
                               @Param("expireDate") LocalDate expireDate,
                               @Param("updateTime") LocalDateTime updateTime);

    /**
     * AI 审核通过后的最小权限更新：数据库层面只允许修改 status 和 update_time 两个字段，
     * 防止 AI 审核流程越权覆盖证书其他字段。
     */
    @Update("""
            UPDATE srm_supplier_cert
            SET status = #{status},
                update_time = #{updateTime}
            WHERE id = #{id}
              AND is_deleted = 0
            """)
    int updateReviewStatus(@Param("id") Long id,
                           @Param("status") String status,
                           @Param("updateTime") LocalDateTime updateTime);
}