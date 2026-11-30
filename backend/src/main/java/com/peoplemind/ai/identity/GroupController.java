package com.peoplemind.ai.identity;

import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.web.PageResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/groups")
@PreAuthorize("hasRole('ADMIN')")
public class GroupController {

    private final GroupService groups;

    public GroupController(GroupService groups) {
        this.groups = groups;
    }

    @GetMapping
    public PageResponse<GroupService.GroupView> list(@AuthenticationPrincipal CurrentUser admin,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return groups.list(admin, PageResponse.clampPage(page), PageResponse.clampSize(size));
    }

    @PostMapping
    public ResponseEntity<Map<String, UUID>> create(@AuthenticationPrincipal CurrentUser admin,
            @Valid @RequestBody CreateGroupRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("groupId", groups.create(admin, request.name())));
    }

    @PutMapping("/{id}/members")
    public GroupService.GroupView members(@AuthenticationPrincipal CurrentUser admin, @PathVariable UUID id,
            @Valid @RequestBody MembersRequest request) {
        return groups.replaceMembers(admin, id, request.userIds());
    }

    public record CreateGroupRequest(@NotBlank @Size(max = 100) String name) {
    }

    public record MembersRequest(@NotNull @Size(max = 500) List<@NotNull UUID> userIds) {
    }
}
