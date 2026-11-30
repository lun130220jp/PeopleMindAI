package com.peoplemind.ai.seed;

import com.peoplemind.ai.ai.Classification;
import com.peoplemind.ai.knowledge.FileStorage;
import com.peoplemind.ai.knowledge.IngestionJobs;
import com.peoplemind.ai.knowledge.KnowledgeRepository;
import com.peoplemind.ai.knowledge.UploadValidator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Demo knowledge phase: model policies, knowledge bases, ACL grants and the synthetic document
 * corpus. Runs after the identity/HR seed and independently of it, so an existing database gains the corpus.
 * <ul>
 *   <li>Only files listed in the checksum-verified manifest are read (the caller passes the verified map).</li>
 *   <li>Every file goes through the same {@link UploadValidator} as a user upload (fail closed).</li>
 *   <li>Documents are queued for the normal ingestion worker; nothing is embedded here.</li>
 *   <li>Idempotent: a tenant that already has knowledge bases is left unchanged.</li>
 * </ul>
 */
@Service
public class KnowledgeSeeder {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeSeeder.class);
    static final Pattern KNOWLEDGE_FILE = Pattern.compile("^knowledge/[a-z]+/[a-z0-9-]+\\.(pdf|docx|md|txt)$");
    private static final Pattern PRINCIPAL = Pattern.compile("^(ROLE|GROUP|USER):(.+)$");
    private static final long LOCK_KEY = 0x504d_4b4e_4f57_4c44L; // "PMKNOWLD"

    private final JdbcClient jdbc;
    private final KnowledgeRepository repo;
    private final FileStorage storage;
    private final UploadValidator validator;
    private final IngestionJobs jobs;
    private final TransactionTemplate tx;
    private final JsonMapper json = JsonMapper.builder().build();

    public KnowledgeSeeder(JdbcClient jdbc, KnowledgeRepository repo, FileStorage storage, UploadValidator validator,
            IngestionJobs jobs, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.repo = repo;
        this.storage = storage;
        this.validator = validator;
        this.jobs = jobs;
        this.tx = new TransactionTemplate(txManager);
    }

    /** @return number of documents queued */
    public int seed(Path dataDir, Map<String, Path> verifiedFiles) {
        seedModelPolicies();
        Path catalogue = verifiedFiles.get("seed/knowledge.json");
        if (catalogue == null) {
            log.info("no knowledge catalogue in the manifest; knowledge seed skipped");
            return 0;
        }
        JsonNode root = read(catalogue);
        if (!DemoDataSeeder.SUPPORTED_SCHEMA.equals(root.path("schemaVersion").asString(""))) {
            throw new DemoDataSeeder.SeedException("unsupported knowledge.json schemaVersion");
        }
        int queued = 0;
        for (JsonNode tenant : root.get("tenants")) {
            queued += seedTenant(dataDir, verifiedFiles, tenant);
        }
        return queued;
    }

    /** One row per classification and tenant; only PUBLIC may use the cloud (also enforced by a DB check). */
    void seedModelPolicies() {
        jdbc.sql("""
                INSERT INTO model_policies (tenant_id, classification, allowed_provider, fallback_policy)
                SELECT t.id, c.classification, CASE WHEN c.classification = 'PUBLIC' THEN 'LOCAL_OR_CLOUD' ELSE 'LOCAL' END,
                       CASE WHEN c.classification = 'PUBLIC' THEN 'CLOUD_IF_ALLOWED' ELSE 'DENY' END
                  FROM tenants t
                 CROSS JOIN (VALUES ('PUBLIC'), ('INTERNAL'), ('CONFIDENTIAL'), ('RESTRICTED')) AS c (classification)
                ON CONFLICT (tenant_id, classification) DO NOTHING
                """).update();
    }

    private int seedTenant(Path dataDir, Map<String, Path> verifiedFiles, JsonNode tenant) {
        String code = tenant.get("tenantCode").asString();
        List<String> storedKeys = new ArrayList<>();
        try {
            Integer n = tx.execute(s -> {
                jdbc.sql("SELECT pg_advisory_xact_lock(:k)").param("k", LOCK_KEY).query((rs, i) -> 1).single();
                UUID tenantId = jdbc.sql("SELECT id FROM tenants WHERE code = :c").param("c", code)
                        .query(UUID.class).optional().orElse(null);
                if (tenantId == null) {
                    return 0;
                }
                long existing = jdbc.sql("SELECT count(*) FROM knowledge_bases WHERE tenant_id = :t")
                        .param("t", tenantId).query(Long.class).single();
                if (existing > 0) {
                    return 0;
                }
                return insertTenant(dataDir, verifiedFiles, tenantId, code, tenant, storedKeys);
            });
            if (n != null && n > 0) {
                log.info("demo knowledge seeded: tenant={} documents={}", code, n);
            }
            return n == null ? 0 : n;
        } catch (RuntimeException e) {
            storedKeys.forEach(storage::delete);
            throw e;
        }
    }

    private int insertTenant(Path dataDir, Map<String, Path> verifiedFiles, UUID tenantId, String code,
            JsonNode tenant, List<String> storedKeys) {
        Map<UUID, Classification> kbClassification = new HashMap<>();
        for (JsonNode kb : tenant.get("knowledgeBases")) {
            UUID kbId = UUID.fromString(kb.get("id").asString());
            UUID owner = user(tenantId, kb.get("owner").asString());
            String cls = Classification.valueOf(kb.get("classification").asString()).name();
            repo.insertKnowledgeBase(kbId, tenantId, kb.get("name").asString(), null, owner,
                    kb.get("visibility").asString(), cls);
            kbClassification.put(kbId, Classification.valueOf(cls));
            for (JsonNode g : kb.get("grants")) {
                grant(tenantId, "KNOWLEDGE_BASE", kbId, g, owner);
            }
        }
        int docs = 0;
        for (JsonNode d : tenant.get("documents")) {
            String rel = d.get("file").asString();
            if (!KNOWLEDGE_FILE.matcher(rel).matches() || !rel.startsWith("knowledge/" + code + "/")) {
                throw new DemoDataSeeder.SeedException("unsafe knowledge file path");
            }
            Path file = verifiedFiles.get("seed/" + rel);
            if (file == null) {
                throw new DemoDataSeeder.SeedException("knowledge file not covered by the manifest checksum");
            }
            UUID kbId = UUID.fromString(d.get("knowledgeBaseId").asString());
            Classification kbCls = kbClassification.get(kbId);
            Classification cls = Classification.valueOf(d.get("classification").asString());
            if (kbCls == null || !cls.atLeast(kbCls)) {
                throw new DemoDataSeeder.SeedException("document classification below its knowledge base");
            }
            byte[] content = bytes(file);
            UploadValidator.ValidatedFile valid = validator.validate(file.getFileName().toString(), content);
            String key = storage.store(tenantId, content);
            storedKeys.add(key);
            UUID docId = UUID.fromString(d.get("id").asString());
            UUID versionId = UUID.randomUUID();
            UUID owner = user(tenantId, d.get("owner").asString());
            repo.insertDocument(docId, tenantId, kbId, owner, d.get("title").asString(), d.get("aclMode").asString());
            repo.insertVersion(versionId, tenantId, docId, kbId, 1, key, valid.safeFilename(), valid.sha256(),
                    valid.type().mimeType(), valid.size(), cls.name(), owner);
            for (JsonNode g : d.get("documentGrants")) {
                grant(tenantId, "DOCUMENT", docId, g, owner);
            }
            jobs.enqueue(tenantId, owner, docId, versionId);
            docs++;
        }
        repo.bumpPermissionVersion(tenantId);
        jdbc.sql("""
                INSERT INTO audit_logs (tenant_id, actor_type, action, result, details)
                VALUES (:t, 'SYSTEM', 'DEMO_KNOWLEDGE_SEED', 'SUCCESS', CAST(:d AS jsonb))
                """).param("t", tenantId).param("d", json.writeValueAsString(Map.of("documents", docs))).update();
        return docs;
    }

    private void grant(UUID tenantId, String resourceType, UUID resourceId, JsonNode g, UUID createdBy) {
        var m = PRINCIPAL.matcher(g.get("principal").asString());
        if (!m.matches()) {
            throw new DemoDataSeeder.SeedException("invalid grant principal");
        }
        String type = m.group(1);
        String name = m.group(2);
        UUID principal = switch (type) {
            case "ROLE" -> jdbc.sql("SELECT id FROM roles WHERE tenant_id = :t AND code = :n")
                    .param("t", tenantId).param("n", name).query(UUID.class).optional().orElse(null);
            case "GROUP" -> jdbc.sql("SELECT id FROM groups WHERE tenant_id = :t AND name = :n")
                    .param("t", tenantId).param("n", name).query(UUID.class).optional().orElse(null);
            default -> user(tenantId, name);
        };
        if (principal == null) {
            throw new DemoDataSeeder.SeedException("grant principal not found in tenant");
        }
        String perm = g.get("permission").asString();
        if (!List.of("READ", "WRITE", "MANAGE").contains(perm)) {
            throw new DemoDataSeeder.SeedException("invalid grant permission");
        }
        repo.insertGrant(UUID.randomUUID(), tenantId, resourceType, resourceId, type, principal, perm, createdBy);
    }

    private UUID user(UUID tenantId, String username) {
        return jdbc.sql("SELECT id FROM users WHERE tenant_id = :t AND username = :u")
                .param("t", tenantId).param("u", username).query(UUID.class).optional()
                .orElseThrow(() -> new DemoDataSeeder.SeedException("knowledge owner not found in tenant"));
    }

    private JsonNode read(Path p) {
        try {
            return json.readTree(Files.readString(p, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] bytes(Path p) {
        try {
            return Files.readAllBytes(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
