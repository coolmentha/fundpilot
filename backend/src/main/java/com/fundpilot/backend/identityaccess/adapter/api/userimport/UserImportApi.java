package com.fundpilot.backend.identityaccess.adapter.api.userimport;

import com.fundpilot.backend.identityaccess.application.command.userimport.UserImportCommandHandler;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 管理员迁移包导入时使用的账号创建契约。 */
@Component
@RequiredArgsConstructor
public class UserImportApi {

    private final UserImportCommandHandler commands;

    public Optional<ExistingUser> findByUsername(String username) {
        return commands.findByUsername(username)
                .map(user -> new ExistingUser(user.id(), user.username()));
    }

    public CreatedUser create(CreateUser request) {
        var created = commands.create(request.username(),
                request.role() == null ? null : UserImportCommandHandler.Role.valueOf(request.role().name()),
                request.enabled(), request.email());
        return new CreatedUser(created.id(), created.username(), created.temporaryPassword());
    }

    public record CreateUser(String username, Role role, boolean enabled, String email) {
    }

    public record ExistingUser(long id, String username) {
    }

    public record CreatedUser(long id, String username, String temporaryPassword) {
    }

    public enum Role {
        USER,
        ADMIN
    }
}
