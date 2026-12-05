package com.fundpilot.backend.platform.adapter.web.export;

import com.fundpilot.backend.platform.export.AdminDataExportService;
import com.fundpilot.backend.platform.web.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "管理 - 数据导出接口", description = "全量业务数据导出，用于实例间迁移")
@RestController
@RequestMapping("/api/admin/export")
@RequiredArgsConstructor
public class DataExportController {

    private final AdminDataExportService exports;

    @GetMapping
    @Operation(summary = "导出全部用户业务数据（JSON 迁移包）",
            description = "仅管理员可调用；不包含密码、Open API Token 及可重建的行情/收益衍生数据。")
    public ApiResponse<AdminDataExportService.ExportBundle> export() {
        return ApiResponse.ok(exports.export());
    }
}
