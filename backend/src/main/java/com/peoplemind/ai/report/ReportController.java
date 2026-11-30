package com.peoplemind.ai.report;

import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.error.TraceIds;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.common.web.PageResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code /api/v1/reports}. */
@RestController
@RequestMapping("/api/v1/reports")
public class ReportController {

    private final ReportService service;
    private final TraceIds traceIds;

    public ReportController(ReportService service, TraceIds traceIds) {
        this.service = service;
        this.traceIds = traceIds;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@AuthenticationPrincipal CurrentUser user,
            @RequestBody(required = false) ReportService.CreateRequest body,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        UUID key = null;
        if (idempotencyKey != null) {
            try {
                key = UUID.fromString(idempotencyKey);
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be a UUID");
            }
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(service.create(user, body, key, traceIds.current()));
    }

    @GetMapping
    public PageResponse<ReportService.ListItem> list(@AuthenticationPrincipal CurrentUser user,
            @RequestParam(required = false) String period, @RequestParam(required = false) String status,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        if (period != null && !period.matches("^[0-9]{4}-(0[1-9]|1[0-2])$")) {
            throw ApiException.badRequest("VALIDATION_FAILED", "period must be YYYY-MM");
        }
        if (status != null && !ReportRepository.STATUSES.contains(status)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "unknown status");
        }
        return service.list(user, period, status, page, size);
    }

    @GetMapping("/scopes")
    public ReportService.Scopes scopes(@AuthenticationPrincipal CurrentUser user) {
        return service.scopes(user);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return service.get(user, id);
    }

    @GetMapping("/{id}/download")
    public ResponseEntity<byte[]> download(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        ReportService.Pdf pdf = service.download(user, id);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(pdf.filename(), StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .body(pdf.content());
    }
}
