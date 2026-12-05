package com.fundpilot.backend.importing.application.gateway.dataimport;

import com.fundpilot.backend.platform.export.AdminDataExportService.ExportUser;

/**
 * 把一个用户的数据写入各业务表。实现位于 infrastructure，使用与导出包一致的稳定键建立
 * 源 ID → 目标 ID 映射；调用方负责账号创建与事务边界。
 */
public interface DataImportStore {

    void importUserData(long ownerId, ExportUser user);
}
