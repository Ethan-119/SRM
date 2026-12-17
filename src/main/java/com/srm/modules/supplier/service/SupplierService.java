package com.srm.modules.supplier.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.srm.modules.supplier.dto.SupplierPageDTO;
import com.baomidou.mybatisplus.extension.service.IService;
import com.srm.modules.supplier.entity.Supplier;

import java.util.List;

public interface SupplierService extends IService<Supplier> {

    IPage<Supplier> pageList(SupplierPageDTO queryDTO);

    /** 批量新增供应商：PG 批量写入后发送一条 MQ 增量同步消息。 */
    int batchCreate(List<Supplier> suppliers);
}
