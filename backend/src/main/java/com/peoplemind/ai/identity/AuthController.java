package com.peoplemind.ai.identity;

import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.RolePermissions;
import com.peoplemind.ai.common.web.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService auth;
    private final ClientIpResolver ipResolver;

    public AuthController(AuthService auth, ClientIpResolver ipResolver) {
        this.auth = auth;
        this.ipResolver = ipResolver;
    }

    @PostMapping("/login")
    public LoginResponse login(@Valid @RequestBody LoginRequest request, HttpServletRequest http) {
        AuthService.LoginResult result = auth.login(request.tenantCode(), request.username(), request.password(),
                ipResolver.resolve(http));
        return new LoginResponse(result.token().value(), "Bearer", result.token().expiresIn(), Identity.of(result.user()));
    }

    @GetMapping("/me")
    public Identity me(@AuthenticationPrincipal CurrentUser user) {
        return Identity.of(user);
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@AuthenticationPrincipal CurrentUser user) {
        auth.logout(user);
        return ResponseEntity.noContent().build();
    }

    public record LoginRequest(
            @NotBlank @Pattern(regexp = "^[A-Za-z][A-Za-z0-9-]{1,19}$") String tenantCode,
            @NotBlank @Size(max = 100) String username,
            @NotBlank @Size(max = 200) String password) {

        @Override
        public String toString() {
            return "LoginRequest[tenantCode=" + tenantCode + ", username=" + username + ", password=***]";
        }
    }

    public record LoginResponse(String accessToken, String tokenType, long expiresIn, Identity user) {

        @Override
        public String toString() {
            return "LoginResponse[tokenType=" + tokenType + ", expiresIn=" + expiresIn + "]";
        }
    }

    public record Identity(UUID userId, UUID tenantId, String tenantCode, String username, String displayName,
            UUID employeeId, List<String> roles, List<String> permissions) {

        static Identity of(CurrentUser u) {
            return new Identity(u.userId(), u.tenantId(), u.tenantCode(), u.username(), u.displayName(), u.employeeId(),
                    u.roles().stream().map(Enum::name).sorted().toList(),
                    List.copyOf(RolePermissions.of(u.roles())));
        }
    }
}
