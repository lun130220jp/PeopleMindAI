package com.peoplemind.ai.rag;

import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.web.PageResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/conversations")
public class ConversationController {

    private final ConversationService conversations;

    public ConversationController(ConversationService conversations) {
        this.conversations = conversations;
    }

    public record CreateConversation(String title) {
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@AuthenticationPrincipal CurrentUser user,
            @RequestBody(required = false) CreateConversation body) {
        ConversationService.ConversationView c = conversations.create(user, body == null ? null : body.title());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Map.of("conversationId", c.id(), "expiresAt", c.expiresAt()));
    }

    @GetMapping
    public PageResponse<ConversationService.ConversationView> list(@AuthenticationPrincipal CurrentUser user,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return conversations.list(user, page, size);
    }

    @GetMapping("/{id}/messages")
    public List<ConversationService.MessageView> messages(@AuthenticationPrincipal CurrentUser user,
            @PathVariable UUID id) {
        return conversations.messages(user, id);
    }
}
