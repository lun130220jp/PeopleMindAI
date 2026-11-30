package com.peoplemind.ai.knowledge;

import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.web.PageResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Knowledge REST API. Authorisation is enforced in {@link KnowledgeService}. */
@RestController
@RequestMapping("/api/v1")
public class KnowledgeController {

    private final KnowledgeService knowledge;

    public KnowledgeController(KnowledgeService knowledge) {
        this.knowledge = knowledge;
    }

    @GetMapping("/knowledge-bases")
    public PageResponse<KnowledgeService.KnowledgeBaseView> knowledgeBases(@AuthenticationPrincipal CurrentUser user,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return knowledge.listKnowledgeBases(user, PageResponse.clampPage(page), PageResponse.clampSize(size));
    }

    @PostMapping("/knowledge-bases")
    public ResponseEntity<Map<String, UUID>> createKnowledgeBase(@AuthenticationPrincipal CurrentUser user,
            @Valid @RequestBody CreateKnowledgeBaseRequest r) {
        UUID id = knowledge.createKnowledgeBase(user, r.name(), r.description(), r.visibility(), r.classification());
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("knowledgeBaseId", id));
    }

    @GetMapping("/knowledge-bases/{id}/documents")
    public PageResponse<KnowledgeService.DocumentSummary> documents(@AuthenticationPrincipal CurrentUser user,
            @PathVariable UUID id, @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return knowledge.listDocuments(user, id, PageResponse.clampPage(page), PageResponse.clampSize(size));
    }

    @PostMapping(path = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<KnowledgeService.UploadResult> upload(@AuthenticationPrincipal CurrentUser user,
            @RequestPart("file") MultipartFile file, @RequestParam UUID knowledgeBaseId,
            @RequestParam(required = false) String aclMode, @RequestParam(required = false) String title,
            @RequestParam(required = false) String classification) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(knowledge.upload(user, knowledgeBaseId, aclMode, title,
                classification, file.getOriginalFilename(), bytes(file)));
    }

    @PostMapping(path = "/documents/{id}/versions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<KnowledgeService.UploadResult> uploadVersion(@AuthenticationPrincipal CurrentUser user,
            @PathVariable UUID id, @RequestPart("file") MultipartFile file,
            @RequestParam(required = false) String classification) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(
                knowledge.uploadVersion(user, id, classification, file.getOriginalFilename(), bytes(file)));
    }

    @GetMapping("/documents/{id}")
    public KnowledgeService.DocumentView document(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return knowledge.document(user, id);
    }

    @GetMapping("/documents/{id}/download")
    public ResponseEntity<byte[]> download(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        KnowledgeService.Download d = knowledge.download(user, id);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(d.mimeType()))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(d.filename(), StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox; default-src 'none'")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(d.content());
    }

    @DeleteMapping("/documents/{id}")
    public Map<String, String> delete(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        knowledge.delete(user, id);
        return Map.of("status", "DELETED");
    }

    @GetMapping("/documents/{id}/grants")
    public List<KnowledgeService.GrantView> grants(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return knowledge.grants(user, id);
    }

    @PostMapping("/documents/{id}/grants")
    public ResponseEntity<Map<String, UUID>> addGrant(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @Valid @RequestBody GrantRequest r) {
        UUID grantId = knowledge.addGrant(user, id, r.principalType(), r.principalId(), r.permission());
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("grantId", grantId));
    }

    @DeleteMapping("/documents/{id}/grants/{grantId}")
    public Map<String, String> revokeGrant(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @PathVariable UUID grantId) {
        knowledge.revokeGrant(user, id, grantId);
        return Map.of("status", "REVOKED");
    }

    @GetMapping("/documents/{id}/versions/{versionId}/chunks/{chunkIndex}")
    public KnowledgeService.ChunkSource chunk(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
            @PathVariable UUID versionId, @PathVariable @PositiveOrZero int chunkIndex) {
        return knowledge.chunkSource(user, id, versionId, chunkIndex);
    }

    private static byte[] bytes(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (IOException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UPLOAD_FAILED", "The upload could not be read");
        }
    }

    public record CreateKnowledgeBaseRequest(@NotBlank @Size(max = 120) String name, @Size(max = 500) String description,
            @NotBlank String visibility, @NotBlank String classification) {
    }

    public record GrantRequest(@NotBlank String principalType, @NotNull UUID principalId, @NotBlank String permission) {
    }
}
