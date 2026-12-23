package com.srm.modules.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.srm.modules.rag.entity.RagRetrievalTraceEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * RAG 检索中间态审计 Mapper。
 */
@Mapper
public interface RagRetrievalTraceMapper extends BaseMapper<RagRetrievalTraceEntity> {
}
