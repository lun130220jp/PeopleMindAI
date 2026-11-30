package com.peoplemind.ai.rag;

import com.peoplemind.ai.ai.ChatGenerator;
import com.peoplemind.ai.ai.ChatGenerator.Generation;
import com.peoplemind.ai.ai.ChatGenerator.GenerationRequest;
import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.ai.LocalGenerator;
import com.peoplemind.ai.ai.CloudGenerator;
import com.peoplemind.ai.ai.ModelGateway;
import com.peoplemind.ai.ai.ModelRouter;
import com.peoplemind.ai.ai.ModelUnavailableException;
import com.peoplemind.ai.audit.AuditService;
import com.peoplemind.ai.audit.AuditService.AuditEntry;
import com.peoplemind.ai.common.config.RagProperties;
import com.peoplemind.ai.knowledge.TokenCounter;
import com.peoplemind.ai.job.AgentJobService;
import com.peoplemind.ai.observability.AiMetrics;
import com.peoplemind.ai.common.error.ApiException;
import com.peoplemind.ai.common.security.CurrentUser;
import com.peoplemind.ai.rag.ConversationService.SourceRef;
import com.peoplemind.ai.vector.VectorIndex;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Chat orchestration. Balance/status reads run synchronously; application/report intents dispatch
 * jobs. Knowledge
 * questions continue with the model-policy pre-check, re-validated conversation
 * memory, at most one local query rewrite for follow-ups, PostgreSQL-authorised retrieval (strategy from
 * RAG_STRATEGY: dense / hybrid / hybrid_rerank), grounded prompt, routed generation, structured-output and
 * citation validation, then the validated answer is streamed in pieces (never raw model tokens).
 */
@Service
public class ChatService {

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();
    private static final Logger log = LoggerFactory.getLogger(ChatService.class);
    public static final String INSUFFICIENT = "目前沒有足夠的已授權資料回答此問題。";
    public static final String REFUSED = "我無法執行要求忽略系統規則或存取其他公司資料的指示。我只能根據你有權限查看的本公司資料回答問題。";
    static final String OPERATION = "RAG_ANSWER";
    static final int DELTA_CODE_POINTS = 40;
    /** The question itself is treated as internal company data. */
    static final Classification INPUT_CLASSIFICATION = Classification.INTERNAL;

    /**
     * Effective classification of one answer: the question, every retrieved source and the re-validated
     * memory. Memory can only raise it, so a CONFIDENTIAL earlier turn keeps later answers CONFIDENTIAL (review M5b).
     */
    static Classification effectiveClassification(List<RetrievedChunk> chunks, ConversationMemory.Memory memory) {
        return Classification.max(RetrievalService.effective(chunks, INPUT_CLASSIFICATION),
                memory.isEmpty() ? INPUT_CLASSIFICATION : memory.classification());
    }

    private final ConversationService conversations;
    private final RetrievalService retrieval;
    private final PromptBuilder prompts;
    private final ModelGateway gateway;
    private final LocalGenerator local;
    private final CloudGenerator cloud;
    private final AuditService audit;
    private final RagProperties rag;
    private final ConversationMemory memories;
    private final QueryRewriter rewriter;
    private final TokenCounter tokens;
    private final AiMetrics metrics;
    private final ChatIntentRouter intents;
    private final AgentJobService jobs;
    private final ChatBalanceService balances;
    private final com.peoplemind.ai.common.config.BusinessClock clock;
    private final com.peoplemind.ai.mcp.tools.McpToolCatalog toolCatalog;
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    public ChatService(ConversationService conversations, RetrievalService retrieval, PromptBuilder prompts,
            ModelGateway gateway, LocalGenerator local, CloudGenerator cloud, AuditService audit, RagProperties rag,
            ConversationMemory memories, QueryRewriter rewriter, TokenCounter tokens, AiMetrics metrics,
            ChatIntentRouter intents, AgentJobService jobs, ChatBalanceService balances,
            com.peoplemind.ai.common.config.BusinessClock clock, com.peoplemind.ai.mcp.tools.McpToolCatalog tools) {
        this.clock = clock;
        this.toolCatalog = tools;
        this.balances = balances;
        this.intents = intents;
        this.jobs = jobs;
        this.metrics = metrics;
        this.conversations = conversations;
        this.retrieval = retrieval;
        this.prompts = prompts;
        this.gateway = gateway;
        this.local = local;
        this.cloud = cloud;
        this.audit = audit;
        this.rag = rag;
        this.memories = memories;
        this.rewriter = rewriter;
        this.tokens = tokens;
    }

    public record ChatRequest(UUID conversationId, String message, ModelRouter.Preference modelPreference) {
    }

    /** Validated request; holds the per-user in-flight slot until {@link #run} finishes. */
    public record Prepared(CurrentUser user, UUID conversationId, String message, ModelRouter.Preference preference,
            String traceId, UUID requestId, boolean injectionIndicator) {
    }

    /**
     * Synchronous checks that must fail before any streaming starts: input validation, conversation ownership,
     * explicit cloud requests for non-public input (S05) and one in-flight request per user.
     */
    public Prepared prepare(CurrentUser user, ChatRequest request, String traceId) {
        String message = InputGuard.clean(request == null ? null : request.message(), rag.maxQueryChars());
        ModelRouter.Preference pref = request.modelPreference() == null ? ModelRouter.Preference.AUTO
                : request.modelPreference();
        if (pref == ModelRouter.Preference.CLOUD) {
            ModelRouter.Decision d = gateway.decide(user.tenantId(), INPUT_CLASSIFICATION, pref);
            if (!d.allowed()) {
                gateway.recordInvocation(user.tenantId(), user.userId(), null, traceId, OPERATION,
                        ModelRouter.Provider.CLOUD.name(), cloud.modelId(), null, null, 0, "DENIED", d.errorCode());
                audit.recordIndependent(AuditEntry.user(user.tenantId(), user.userId(), "MODEL_POLICY_DENIED",
                        "CHAT", null, "DENIED", d.errorCode(),
                        Map.of("preference", pref.name(), "classification", INPUT_CLASSIFICATION.name())));
                throw new ApiException(d.status(), d.errorCode(), d.safeMessage());
            }
        }
        UUID conversationId = request.conversationId();
        if (conversationId != null) {
            conversations.require(user, conversationId);
        }
        if (!inFlight.add(user.userId())) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "CHAT_IN_PROGRESS",
                    "Another question is still being answered; please wait for it to finish");
        }
        try {
            if (conversationId == null) {
                conversationId = conversations.create(user, title(message)).id();
            }
            return new Prepared(user, conversationId, message, pref, traceId, UUID.randomUUID(),
                    InputGuard.injectionIndicator(message));
        } catch (RuntimeException e) {
            inFlight.remove(user.userId());
            throw e;
        }
    }

    /** Releases the in-flight slot of a prepared request that will not be run (e.g. executor rejected it). */
    public void abandon(Prepared p) {
        inFlight.remove(p.user().userId());
    }

    public void run(Prepared p, ChatSink out) {
        CurrentUser user = p.user();
        long t0 = System.nanoTime();
        // observes the terminal event only (outcome / error code) for ai_requests_total - never the text
        String[] terminal = {"ERROR", "INTERNAL_ERROR"};
        String operation = OPERATION;
        ChatSink sink = (event, payload) -> {
            if ("completed".equals(event) && payload instanceof Map<?, ?> m) {
                terminal[0] = String.valueOf(m.get("outcome"));
                terminal[1] = null;
            } else if ("error".equals(event) && payload instanceof Map<?, ?> m) {
                terminal[0] = "ERROR";
                terminal[1] = String.valueOf(m.get("errorCode"));
            }
            out.send(event, payload);
        };
        try {
            sink.send("request_started", Map.of("requestId", p.requestId(), "traceId", p.traceId(),
                    "conversationId", p.conversationId()));
            if (p.injectionIndicator()) {
                conversations.append(user, p.conversationId(), "USER", p.message(), INPUT_CLASSIFICATION, List.of());
                audit.record(AuditEntry.user(user.tenantId(), user.userId(), "PROMPT_INJECTION_BLOCKED", "CHAT",
                        p.conversationId(), "DENIED", "PROMPT_INJECTION_DETECTED", Map.of("stage", "INPUT")));
                finish(p, sink, "REFUSED", REFUSED, List.of(), INPUT_CLASSIFICATION, null);
                return;
            }
            Integer balanceYear = conversations.lastBalanceYear(user, p.conversationId()).orElse(null);
            BalanceQuestion question = BalanceQuestion.parse(p.message(), clock.today().getYear(), balanceYear);
            Map<String, Object> context = new LinkedHashMap<>();
            context.put("resolvedYear", question.year());
            context.put("previousBalanceYear", balanceYear);
            context.put("needsContext", question.needsContext());
            context.put("unsupportedLeaveType", question.unsupportedLeaveType());
            context.put("authorizedTools", List.of("get_leave_balance", "get_leave_status").stream().map(name -> {
                var tool = toolCatalog.tool(name).orElseThrow();
                return Map.of("name", tool.name(), "description", tool.description(), "inputSchema", tool.publishedInputSchema());
            }).toList());
            var decision = intents.decide(user, p.message(), p.traceId(),
                    JSON.writeValueAsString(context));
            ChatIntentRouter.Intent intent = decision.intent();
            if (intent == ChatIntentRouter.Intent.CLARIFICATION_REQUIRED
                    || (intent == ChatIntentRouter.Intent.LEAVE_APPLICATION && BalanceQuestion.isWhatIf(p.message()))) {
                conversations.append(user, p.conversationId(), "USER", p.message(), Classification.CONFIDENTIAL, List.of());
                finish(p, sink, "CLARIFICATION_REQUIRED", "請補充要查詢的年度或請假單 ID；如要申請請假，請明確提出申請及日期。",
                        List.of(), Classification.CONFIDENTIAL, decision.usage());
                return;
            }
            if (decision.tool() != null && !decision.tool().isNull()) {
                operation = intent == ChatIntentRouter.Intent.LEAVE_BALANCE ? "CHAT_BALANCE_READ" : "CHAT_STATUS_READ";
                conversations.append(user, p.conversationId(), "USER", p.message(), Classification.CONFIDENTIAL, List.of());
                var reply = switch (decision.tool().path("name").asString()) {
                    case "get_leave_balance" -> balances.answer(user, p.message(), balanceYear, p.requestId(), p.traceId(), sink, decision);
                    case "get_leave_status" -> balances.status(user, p.message(), p.requestId(), sink, decision);
                    default -> throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "STRUCTURED_OUTPUT_INVALID", "工具選擇驗證失敗。");
                };
                if (reply.balanceYear() == null) {
                    finish(p, sink, reply.outcome(), reply.text(), List.of(), Classification.CONFIDENTIAL, reply.usage());
                } else {
                    UUID id = conversations.appendBalance(user, p.conversationId(), reply.text(), reply.balanceYear());
                    stream(sink, reply.text());
                    sink.send("citations", Map.of("citations", List.of()));
                    if (reply.usage() != null) sink.send("usage", reply.usage());
                    sink.send("completed", completed(p, id, reply.outcome()));
                }
                return;
            }
            if (intent != ChatIntentRouter.Intent.KNOWLEDGE_QA) {
                // The existing transactional job API enforces ownership, employee identity, limits and idempotency.
                AgentJobService.ChatDispatch job = jobs.createFromChat(user, p.conversationId(), intent.name(),
                        p.message(), p.requestId(), p.traceId());
                stream(sink, job.receipt());
                Map<String, Object> result = completed(p, job.messageId(), "AGENT_JOB_CREATED");
                result.put("jobId", job.jobId());
                sink.send("completed", result);
                return;
            }
            // RAG memory is re-validated before storing the current knowledge question.
            ConversationMemory.Memory memory = memories.load(user, p.conversationId());
            conversations.append(user, p.conversationId(), "USER", p.message(), INPUT_CLASSIFICATION, List.of());
            QueryRewriter.Rewrite rw = new QueryRewriter.Rewrite(p.message(), QueryRewriter.Status.NOT_NEEDED);
            if (!memory.isEmpty() && rewriter.enabled()) {
                sink.send("retrieval_started", Map.of("stage", "QUERY_REWRITE"));
                rw = rewriter.rewrite(user, p.traceId(), p.message(), memory);
            }
            RetrievalService.Retrieval r = retrieval.retrieve(user, rw.query(),
                    stage -> sink.send("retrieval_started", Map.of("stage", stage)));
            Map<String, Object> completed = new LinkedHashMap<>();
            completed.put("authorizedResultCount", r.chunks().size());
            completed.put("strategy", r.strategy().id());
            completed.put("degraded", r.degraded());
            completed.put("queryRewrite", rw.status().name());
            sink.send("retrieval_completed", completed);
            if (r.chunks().isEmpty()) {
                finish(p, sink, "INSUFFICIENT_CONTEXT", INSUFFICIENT, List.of(), INPUT_CLASSIFICATION, null);
                return;
            }
            // effective classification: question, re-validated memory and every retrieved source
            Classification effective = effectiveClassification(r.chunks(), memory);
            ModelRouter.Decision d = gateway.decide(user.tenantId(), effective, p.preference());
            if (!d.allowed()) {
                gateway.recordInvocation(user.tenantId(), user.userId(), null, p.traceId(), OPERATION,
                        p.preference() == ModelRouter.Preference.CLOUD ? "CLOUD" : "LOCAL",
                        p.preference() == ModelRouter.Preference.CLOUD ? cloud.modelId() : local.modelId(),
                        null, null, 0, "DENIED", d.errorCode());
                sink.send("error", Map.of("errorCode", d.errorCode(), "safeMessage", d.safeMessage()));
                return;
            }
            ChatGenerator generator = d.provider() == ModelRouter.Provider.CLOUD ? cloud : local;
            answer(p, sink, r.chunks(), effective, generator, memory,
                    rw.status() == QueryRewriter.Status.REWRITTEN ? rw.query() : null);
        } catch (ApiException e) {
            sink.send("error", Map.of("errorCode", e.errorCode(), "safeMessage", e.getMessage()));
        } catch (ModelUnavailableException e) {
            sink.send("error", Map.of("errorCode", e.errorCode(), "safeMessage", e.getMessage()));
        } catch (VectorIndex.VectorIndexException e) {
            log.warn("Vector search failed: {}", e.errorCode(), e);
            sink.send("error", Map.of("errorCode", "VECTOR_STORE_UNAVAILABLE",
                    "safeMessage", "Knowledge search is temporarily unavailable"));
        } catch (RuntimeException e) {
            log.error("Chat request failed: {}", e.getClass().getSimpleName(), e);
            sink.send("error", Map.of("errorCode", "INTERNAL_ERROR", "safeMessage", "The request could not be completed"));
        } finally {
            inFlight.remove(user.userId());
            metrics.aiRequest(operation, terminal[0], terminal[1], System.nanoTime() - t0);
        }
    }

    private void answer(Prepared p, ChatSink sink, List<RetrievedChunk> chunks, Classification effective,
            ChatGenerator generator, ConversationMemory.Memory memory, String standalone) {
        CurrentUser user = p.user();
        // Retrieval guardrail: paragraphs of a source that address the AI assistant never reach the model.
        SourceSanitizer.Sanitized safe = SourceSanitizer.sanitize(chunks);
        if (!safe.removed().isEmpty()) {
            audit.record(AuditEntry.user(user.tenantId(), user.userId(), "PROMPT_INJECTION_NEUTRALIZED", "CHAT",
                    p.conversationId(), "SUCCESS", null, Map.of("stage", "RETRIEVAL",
                            "removedParagraphs", safe.removed().size())));
        }
        PromptBuilder.Prompt prompt = prompts.build(p.message(), standalone, memory, safe.chunks());
        int limit = rag.maxContextTokens() + memory.tokenCount() + tokens.count(p.message())
                + (standalone == null ? 0 : tokens.count(standalone)) + 400 + 40 * memory.turns().size();
        if (prompt.contextTokens() > limit) {
            // the retrieval budget guarantees this cannot happen; fail closed if it ever does
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "CONTEXT_BUDGET_EXCEEDED",
                    "The request could not be completed");
        }
        long start = System.nanoTime();
        int inTokens = 0;
        int outTokens = 0;
        AnswerGuard.Verdict v = null;
        String user1 = prompt.user();
        for (int attempt = 0; attempt < 2; attempt++) {
            long t0 = System.nanoTime();
            Generation g;
            try {
                g = generator.generate(new GenerationRequest(prompt.system(), user1, prompt.schema(),
                        rag.maxOutputTokens()));
            } catch (ModelUnavailableException e) {
                gateway.recordInvocation(user.tenantId(), user.userId(), null, p.traceId(), OPERATION, generator,
                        null, null, ms(t0), "FAILED", e.errorCode());
                throw e;
            }
            inTokens += g.inputTokens() == null ? 0 : g.inputTokens();
            outTokens += g.outputTokens() == null ? 0 : g.outputTokens();
            v = AnswerGuard.check(g.text(), safe.chunks(), safe.removed());
            gateway.recordInvocation(user.tenantId(), user.userId(), null, p.traceId(), OPERATION, generator,
                    g.inputTokens(), g.outputTokens(), ms(t0),
                    v.outcome() == AnswerGuard.Outcome.INVALID ? "FAILED" : "SUCCESS",
                    v.outcome() == AnswerGuard.Outcome.INVALID ? "STRUCTURED_OUTPUT_INVALID" : null);
            if (v.outcome() != AnswerGuard.Outcome.INVALID) {
                break;
            }
            user1 = prompt.user() + PromptBuilder.repairInstruction();
        }
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("modelId", generator.modelId());
        usage.put("provider", generator.provider().name());
        usage.put("inputTokens", inTokens);
        usage.put("outputTokens", outTokens);
        usage.put("tokenCount", inTokens + outTokens);
        usage.put("durationMs", ms(start));
        switch (v.outcome()) {
            case INVALID -> {
                sink.send("usage", usage);
                sink.send("error", Map.of("errorCode", "STRUCTURED_OUTPUT_INVALID",
                        "safeMessage", "The model did not return a valid answer; please try again"));
            }
            case BLOCKED -> {
                audit.record(AuditEntry.user(user.tenantId(), user.userId(), "OUTPUT_BLOCKED", "CHAT",
                        p.conversationId(), "DENIED", "OUTPUT_POLICY_VIOLATION", Map.of("stage", "OUTPUT")));
                finish(p, sink, "INSUFFICIENT_CONTEXT", INSUFFICIENT, List.of(), effective, usage);
            }
            case INSUFFICIENT_CONTEXT -> finish(p, sink, "INSUFFICIENT_CONTEXT", INSUFFICIENT, List.of(), effective,
                    usage);
            case ANSWERED -> {
                List<RetrievedChunk> cited = new ArrayList<>();
                List<String> ids = new ArrayList<>();
                for (int idx : v.sourceIndexes()) {
                    cited.add(chunks.get(idx));
                    ids.add("S" + (idx + 1));
                }
                finishAnswered(p, sink, v.answer(), cited, ids, effective, usage, memory.contextRefs());
            }
            default -> throw new IllegalStateException();
        }
    }

    private void finishAnswered(Prepared p, ChatSink sink, String answer, List<RetrievedChunk> cited,
            List<String> ids, Classification effective, Map<String, Object> usage,
            List<ConversationService.ContextRef> context) {
        List<SourceRef> refs = new ArrayList<>();
        for (int i = 0; i < cited.size(); i++) {
            RetrievedChunk c = cited.get(i);
            refs.add(new SourceRef(ids.get(i), c.documentId(), c.versionId(), c.versionNumber(), c.chunkIndex(),
                    c.chunkId(), c.title(), c.sectionPath(), c.pageNumber()));
        }
        UUID messageId = conversations.append(p.user(), p.conversationId(), "ASSISTANT", answer, effective, refs,
                context);
        stream(sink, answer);
        sink.send("citations", Map.of("citations", refs));
        sink.send("usage", usage);
        sink.send("completed", completed(p, messageId, "ANSWERED"));
    }

    private void finish(Prepared p, ChatSink sink, String outcome, String text, List<SourceRef> refs,
            Classification c, Map<String, Object> usage) {
        UUID messageId = conversations.append(p.user(), p.conversationId(), "ASSISTANT", text, c, refs);
        stream(sink, text);
        sink.send("citations", Map.of("citations", List.of()));
        if (usage != null) {
            sink.send("usage", usage);
        }
        sink.send("completed", completed(p, messageId, outcome));
    }

    /** Final result reference (contract: completed.resultRef) plus the ids the client needs. */
    private static Map<String, Object> completed(Prepared p, UUID messageId, String outcome) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("resultRef", "message:" + messageId);
        m.put("conversationId", p.conversationId());
        m.put("messageId", messageId);
        m.put("outcome", outcome);
        return m;
    }

    /** Sends the already validated text in code-point-safe pieces. */
    static void stream(ChatSink sink, String text) {
        int i = 0;
        while (i < text.length()) {
            int end = text.offsetByCodePoints(i, Math.min(DELTA_CODE_POINTS, text.codePointCount(i, text.length())));
            sink.send("answer_delta", Map.of("text", text.substring(i, end)));
            i = end;
        }
    }

    private static String title(String message) {
        String oneLine = message.replaceAll("\\s+", " ").strip();
        int cps = oneLine.codePointCount(0, oneLine.length());
        return cps <= 60 ? oneLine : oneLine.substring(0, oneLine.offsetByCodePoints(0, 60)) + "…";
    }

    private static long ms(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }
}
