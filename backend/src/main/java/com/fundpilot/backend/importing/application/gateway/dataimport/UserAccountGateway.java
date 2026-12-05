package com.fundpilot.backend.importing.application.gateway.dataimport;

import java.util.Optional;

/**
 * 数据导入所需的账号查询与创建能力。跨模块实现位于 infrastructure.gateway，
 * 负责调用 identityaccess 的导入 API 并转换为导入模块自己的用语。
 */
public interface UserAccountGateway {

    Optional<ExistingUser> findByUsername(String username);

    CreatedUser create(CreateUser request);

    record CreateUser(String username, Role role, boolean enabled, String email) {
    }

    record ExistingUser(long id, String username) {
    }

    record CreatedUser(long id, String username, String temporaryPassword) {
    }

    enum Role {
        USER,
        ADMIN
    }
}
