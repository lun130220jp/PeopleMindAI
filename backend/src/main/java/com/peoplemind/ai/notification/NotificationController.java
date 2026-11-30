package com.peoplemind.ai.notification;

import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.web.PageResponse;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Application inbox of the signed-in user: only the caller's own notifications are visible. */
@RestController
@RequestMapping("/api/v1/notifications")
public class NotificationController {

    private final NotificationService service;

    public NotificationController(NotificationService service) {
        this.service = service;
    }

    @GetMapping
    public NotificationService.Inbox list(@AuthenticationPrincipal CurrentUser user,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size,
            @RequestParam(defaultValue = "false") boolean unreadOnly) {
        return service.inbox(user, PageResponse.clampPage(page), PageResponse.clampSize(size), unreadOnly);
    }

    @PatchMapping("/{id}/read")
    public NotificationService.NotificationView read(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return service.markRead(user, id);
    }
}
