package com.peoplemind.ai.rag;

import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.config.RagProperties;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Retrieval-ranking evaluation API used by {@code scripts/benchmark.sh}. Disabled unless
 * EVALUATION_API_ENABLED=true (404 otherwise). It runs the configured strategy as the authenticated user, so the
 * corpus, ACL and tenant isolation are exactly those of the chat; it returns ranking metadata only - document /
 * version ids, chunk index, title, ranks and scores - never chunk text, and it calls no chat model.
 * <p>
 * It is deliberately not restricted to ADMIN: the benchmark must probe as ordinary employees to prove the ACL.
 * Abuse is bounded instead: disabled by default, one probe in flight per user and
 * {@value #MAX_CONCURRENT} in total (otherwise 429 EVALUATION_BUSY), and every probe is audited
 * (EVALUATION_RETRIEVAL_PROBE, query length only - never the query text).
 */
@RestController
@RequestMapping("/api/v1/evaluation")
public class EvaluationController {

    static final int MAX_RESULTS = 40;
    static final int MAX_CONCURRENT = 2;

    private final RetrievalService retrieval;
    private final RagProperties rag;
    private final AuditService audit;
    private final boolean enabled;
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();
    private final Semaphore slots = new Semaphore(MAX_CONCURRENT);

    public EvaluationController(RetrievalService retrieval, RagProperties rag, AuditService audit,
            @Value("${peoplemind.evaluation.api-enabled:false}") boolean enabled) {
        this.retrieval = retrieval;
        this.rag = rag;
        this.audit = audit;
        this.enabled = enabled;
    }

    public record RetrievalProbe(String query) {
    }

    @PostMapping("/retrieval")
    public Map<String, Object> retrieval(@AuthenticationPrincipal CurrentUser user,
            @RequestBody(required = false) RetrievalProbe body) {
        if (!enabled) {
            throw ApiException.notFound();
        }
        String query = InputGuard.clean(body == null ? null : body.query(), rag.maxQueryChars());
        if (!inFlight.add(user.userId())) {
            throw busy();
        }
        try {
            if (!slots.tryAcquire()) {
                throw busy();
            }
            try {
                return probe(user, query);
            } finally {
                slots.release();
            }
        } finally {
            inFlight.remove(user.userId());
        }
    }

    private static ApiException busy() {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "EVALUATION_BUSY",
                "Another evaluation probe is still running; please retry");
    }

    /** Audited after retrieval so the result reflects the outcome; query length only. */
    private void auditProbe(CurrentUser user, String query, String result) {
        audit.recordIndependent(AuditEntry.user(user.tenantId(), user.userId(), "EVALUATION_RETRIEVAL_PROBE",
                "EVALUATION", null, result, null, Map.of("queryLength", query.codePointCount(0, query.length()))));
    }

    private Map<String, Object> probe(CurrentUser user, String query) {
        RetrievalService.Retrieval r;
        try {
            r = retrieval.retrieve(user, query);
        } catch (RuntimeException e) {
            auditProbe(user, query, "FAILURE");
            throw e;
        }
        auditProbe(user, query, "SUCCESS");
        List<Map<String, Object>> results = new ArrayList<>();
        int rank = 0;
        for (RetrievalService.Ranked c : r.ranking()) {
            if (++rank > MAX_RESULTS) {
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rank", rank);
            m.put("documentId", c.documentId());
            m.put("documentVersionId", c.versionId());
            m.put("chunkIndex", c.chunkIndex());
            m.put("title", c.title());
            m.put("denseRank", c.denseRank());
            m.put("lexicalRank", c.lexicalRank());
            m.put("fusedScore", c.fusedScore());
            m.put("rerankScore", c.rerankScore());
            m.put("selected", c.selected());
            results.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategy", r.strategy().id());
        out.put("degraded", r.degraded());
        out.put("authorizedCandidates", r.authorizedCandidates());
        out.put("selectedCount", r.chunks().size());
        out.put("timingsMs", r.timingsMs());
        out.put("results", results);
        return out;
    }
}
