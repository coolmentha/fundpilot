package com.fundpilot.backend.importing.application.command.dataimport;

import com.fundpilot.backend.importing.application.gateway.dataimport.DataImportStore;
import com.fundpilot.backend.importing.application.gateway.dataimport.UserAccountGateway;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportBundle;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportUser;
import com.fundpilot.backend.platform.web.error.BusinessException;
import com.fundpilot.backend.platform.web.error.ErrorCode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 管理员迁移包导入：校验包格式，跳过目标实例已存在的用户名，为其余用户创建账号并写入业务数据。
 * 整个导入在同一事务内完成；任何用户写入失败都会回滚全部用户，避免留下半套账本。
 */
@Service
@RequiredArgsConstructor
public class AdminDataImportCommandHandler {

    public static final String FORMAT = "fundpilot-export";
    public static final int SUPPORTED_FORMAT_VERSION = 1;

    private final UserAccountGateway users;
    private final DataImportStore store;

    @Transactional
    public ImportResult importBundle(ExportBundle bundle) {
        validate(bundle);

        List<ImportedUser> imported = new ArrayList<>();
        List<SkippedUser> skipped = new ArrayList<>();
        Set<String> seenUsernames = new HashSet<>();
        for (ExportUser user : bundle.users()) {
            String username = user == null || user.username() == null ? "" : user.username().trim();
            if (username.isEmpty()) {
                skipped.add(new SkippedUser("", "用户名为空"));
                continue;
            }
            if (!seenUsernames.add(username)) {
                skipped.add(new SkippedUser(username, "迁移包内用户名重复"));
                continue;
            }
            if (users.findByUsername(username).isPresent()) {
                skipped.add(new SkippedUser(username, "目标实例已存在同名用户"));
                continue;
            }
            var created = users.create(new UserAccountGateway.CreateUser(
                    username, role(user.role()), user.enabled(), user.email()));
            store.importUserData(created.id(), user);
            imported.add(new ImportedUser(created.username(), created.temporaryPassword()));
        }
        return new ImportResult(FORMAT, SUPPORTED_FORMAT_VERSION, imported.size(), skipped.size(),
                imported, skipped);
    }

    private void validate(ExportBundle bundle) {
        if (bundle == null) {
            throw invalid("导入内容为空");
        }
        if (!FORMAT.equals(bundle.format())) {
            throw invalid("不是 FundPilot 迁移包: " + bundle.format());
        }
        if (bundle.formatVersion() != SUPPORTED_FORMAT_VERSION) {
            throw invalid("不支持的迁移包版本: " + bundle.formatVersion());
        }
        if (bundle.users() == null) {
            throw invalid("迁移包缺少 users");
        }
    }

    private UserAccountGateway.Role role(String role) {
        if (role == null || role.isBlank()) {
            return UserAccountGateway.Role.USER;
        }
        try {
            return UserAccountGateway.Role.valueOf(role);
        } catch (IllegalArgumentException exception) {
            throw invalid("无法识别的用户角色: " + role);
        }
    }

    private BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.DATA_IMPORT_INVALID, message);
    }

    public record ImportResult(String format, int formatVersion, int importedUserCount,
                               int skippedUserCount, List<ImportedUser> importedUsers,
                               List<SkippedUser> skippedUsers) {
    }

    public record ImportedUser(String username, String temporaryPassword) {
    }

    public record SkippedUser(String username, String reason) {
    }
}
