package com.fundpilot.backend.importing.adapter.web.dataimport;

import com.fundpilot.backend.importing.application.command.dataimport.AdminDataImportCommandHandler;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportBundle;
import com.fundpilot.backend.platform.web.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "管理 - 数据导入接口", description = "从迁移包恢复实例用户与业务数据")
@RestController
@RequestMapping("/api/admin/import")
@RequiredArgsConstructor
public class AdminDataImportController {

    private final AdminDataImportCommandHandler commands;

    @PostMapping
    @Operation(summary = "导入 JSON 迁移包",
            description = "仅管理员可调用；已存在的用户名整体跳过，其余用户自动建号并返回一次性临时密码。")
    public ApiResponse<AdminDataImportCommandHandler.ImportResult> importBundle(
            @RequestBody ExportBundle bundle) {
        return ApiResponse.ok(commands.importBundle(bundle));
    }
}
