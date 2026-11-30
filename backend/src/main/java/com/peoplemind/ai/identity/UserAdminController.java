package com.peoplemind.ai.identity;

import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.security.RoleCode;
import com.peoplemind.ai.common.web.PageResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Tenant user administration. The tenant always comes from the caller's identity; no tenantId parameter exists. */
@RestController
@RequestMapping("/api/v1")
@PreAuthorize("hasRole('ADMIN')")
public class UserAdminController {

    private final UserAdminService users;

    public UserAdminController(UserAdminService users) {
        this.users = users;
    }

    @GetMapping("/users")
    public PageResponse<UserAdminService.UserView> list(@AuthenticationPrincipal CurrentUser admin,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return users.list(admin, PageResponse.clampPage(page), PageResponse.clampSize(size));
    }

    @PostMapping("/users")
    public ResponseEntity<Map<String, UUID>> create(@AuthenticationPrincipal CurrentUser admin,
            @Valid @RequestBody CreateUserRequest request) {
        UUID id = users.create(admin, request.username(), request.password(), request.displayName(), request.roles());
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("userId", id));
    }

    @PatchMapping("/users/{id}/roles")
    public UserAdminService.UserView roles(@AuthenticationPrincipal CurrentUser admin, @PathVariable UUID id,
            @Valid @RequestBody RolesRequest request) {
        return users.replaceRoles(admin, id, request.roleIds());
    }

    @PatchMapping("/users/{id}/status")
    public UserAdminService.UserView status(@AuthenticationPrincipal CurrentUser admin, @PathVariable UUID id,
            @Valid @RequestBody StatusRequest request) {
        return users.setEnabled(admin, id, request.enabled());
    }

    @GetMapping("/roles")
    public List<UserAdminService.RoleView> roles(@AuthenticationPrincipal CurrentUser admin) {
        return users.roles(admin);
    }

    public record CreateUserRequest(
            @NotNull @Pattern(regexp = "^[a-z0-9._-]{3,50}$") String username,
            @NotNull @Size(min = 12, max = 200) String password,
            @NotBlank @Size(max = 120) String displayName,
            @NotEmpty @Size(max = 6) List<@NotNull RoleCode> roles) {

        @Override
        public String toString() {
            return "CreateUserRequest[username=" + username + ", password=***]";
        }
    }

    public record RolesRequest(@NotNull @Size(max = 10) List<@NotNull UUID> roleIds) {
    }

    public record StatusRequest(@NotNull Boolean enabled) {
    }
}
