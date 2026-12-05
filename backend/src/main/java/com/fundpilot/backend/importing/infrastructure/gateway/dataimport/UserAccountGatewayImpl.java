package com.fundpilot.backend.importing.infrastructure.gateway.dataimport;

import com.fundpilot.backend.identityaccess.adapter.api.userimport.UserImportApi;
import com.fundpilot.backend.importing.application.gateway.dataimport.UserAccountGateway;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class UserAccountGatewayImpl implements UserAccountGateway {

    private final UserImportApi users;

    @Override
    public Optional<ExistingUser> findByUsername(String username) {
        return users.findByUsername(username)
                .map(user -> new ExistingUser(user.id(), user.username()));
    }

    @Override
    public CreatedUser create(CreateUser request) {
        var created = users.create(new UserImportApi.CreateUser(
                request.username(), toTargetRole(request.role()), request.enabled(), request.email()));
        return new CreatedUser(created.id(), created.username(), created.temporaryPassword());
    }

    private static UserImportApi.Role toTargetRole(Role role) {
        return role == null ? null : UserImportApi.Role.valueOf(role.name());
    }
}
