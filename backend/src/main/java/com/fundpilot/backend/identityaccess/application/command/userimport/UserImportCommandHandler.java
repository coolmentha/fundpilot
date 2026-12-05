package com.fundpilot.backend.identityaccess.application.command.userimport;

import com.fundpilot.backend.identityaccess.application.command.authentication.EmailPolicy;
import com.fundpilot.backend.identityaccess.application.gateway.authentication.PasswordHashGateway;
import com.fundpilot.backend.identityaccess.domain.user.User;
import com.fundpilot.backend.identityaccess.domain.user.UserRepository;
import com.fundpilot.backend.identityaccess.domain.user.UserRole;
import com.fundpilot.backend.platform.web.error.BusinessException;
import com.fundpilot.backend.platform.web.error.ErrorCode;
import java.security.SecureRandom;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 数据迁移专用的账号创建入口。与管理员手工建号不同，这里允许显式指定启用状态和邮箱，
 * 并返回一次性临时密码供管理员分发；密码哈希仍由统一的 {@link PasswordHashGateway} 生成。
 */
@Service
@RequiredArgsConstructor
public class UserImportCommandHandler {

    private static final int TEMPORARY_PASSWORD_LENGTH = 20;
    private static final char[] PASSWORD_ALPHABET =
            "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789!@#$%^&*".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserRepository users;
    private final PasswordHashGateway passwords;
    private final EmailPolicy emailPolicy;

    @Transactional(readOnly = true)
    public Optional<UserSummary> findByUsername(String username) {
        if (username == null || username.isBlank()) {
            return Optional.empty();
        }
        return users.findByUsername(username.trim())
                .map(user -> new UserSummary(user.id(), user.username()));
    }

    @Transactional
    public CreatedUser create(String username, Role role, boolean enabled, String email) {
        String normalizedUsername = username == null ? "" : username.trim();
        if (normalizedUsername.isEmpty()) {
            throw new BusinessException(ErrorCode.USER_ACCOUNT_INVALID, "用户名不能为空");
        }
        if (users.findByUsername(normalizedUsername).isPresent()) {
            throw new BusinessException(ErrorCode.USER_ACCOUNT_INVALID,
                    "用户名已存在: " + normalizedUsername);
        }
        String normalizedEmail = emailPolicy.normalize(email);
        if (normalizedEmail != null && users.findByEmailIgnoreCase(normalizedEmail).isPresent()) {
            throw new BusinessException(ErrorCode.USER_EMAIL_INVALID,
                    "邮箱已被其他账号使用: " + normalizedEmail);
        }

        String temporaryPassword = generateTemporaryPassword();
        User user = User.create(normalizedUsername, passwords.hash(temporaryPassword),
                role == null ? UserRole.USER : UserRole.valueOf(role.name()));
        user.changeEnabled(enabled);
        user.changeEmail(normalizedEmail);
        User saved = users.save(user);
        return new CreatedUser(saved.id(), saved.username(), temporaryPassword);
    }

    private static String generateTemporaryPassword() {
        StringBuilder password = new StringBuilder(TEMPORARY_PASSWORD_LENGTH);
        for (int index = 0; index < TEMPORARY_PASSWORD_LENGTH; index++) {
            password.append(PASSWORD_ALPHABET[RANDOM.nextInt(PASSWORD_ALPHABET.length)]);
        }
        return password.toString();
    }

    public record UserSummary(long id, String username) {
    }

    public record CreatedUser(long id, String username, String temporaryPassword) {
    }

    public enum Role {
        USER,
        ADMIN
    }
}
