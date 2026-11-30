package com.peoplemind.ai.common.schema;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * JSON Schema 2020-12 validation against the shared Java / Python contracts. The contract files are
 * byte-identical copies of {@code contracts/} on the classpath (checked by ContractCopiesTest and
 * validate_contracts.py). Remote schema fetching is disabled, so a schema can never make the backend open a network
 * connection; format assertions (uuid, date) are enabled.
 */
@Component
public class ContractSchemas {

    public static final String BASE = "https://peoplemind.local/contracts/";
    static final List<String> FILES = List.of("mcp-tools.json", "agent-result.schema.json", "sse-event.schema.json",
            "agent-job.schema.json", "leave-draft.schema.json", "report.schema.json", "outbox-event.schema.json",
            "chat-balance-selection.schema.json", "chat-decision.schema.json");

    private final JsonMapper json;
    private final SchemaRegistry registry;
    private final Map<String, JsonNode> documents = new HashMap<>();
    private final Schema agentResult;
    private final Schema agentJobClaim;
    private final Schema outboxEvent;
    private final java.util.concurrent.atomic.AtomicLong inlineCounter = new java.util.concurrent.atomic.AtomicLong();

    public ContractSchemas() {
        this(JsonMapper.builder().build());
    }

    ContractSchemas(JsonMapper json) {
        this.json = json;
        Map<String, String> sources = new HashMap<>();
        for (String f : FILES) {
            String content = read("contracts/" + f);
            sources.put(BASE + f, content);
            documents.put(f, json.readTree(content));
        }
        SchemaRegistryConfig config = SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build();
        this.registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12, b -> b
                .schemaRegistryConfig(config)
                .schemas(sources)
                .schemaLoader(l -> l.fetchRemoteResources(false)));
        this.agentResult = registry.getSchema(SchemaLocation.of(BASE + "agent-result.schema.json"));
        this.agentJobClaim = registry.getSchema(SchemaLocation.of(BASE + "agent-job.schema.json"));
        this.outboxEvent = registry.getSchema(SchemaLocation.of(BASE + "outbox-event.schema.json"));
    }

    private static String read(String path) {
        try (InputStream in = new ClassPathResource(path).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("missing contract " + path, e);
        }
    }

    public JsonNode document(String file) {
        return documents.get(file);
    }

    /** Compiles a sub-schema of a contract file; relative $refs resolve against the contracts base. */
    public Schema compile(String file, JsonNode schemaNode) {
        ObjectNode copy = (ObjectNode) schemaNode.deepCopy();
        if (!copy.has("$id")) {
            // a sibling URI of the contract files, so relative references (sse-event.schema.json#/...) resolve
            copy.put("$id", BASE + "inline-" + inlineCounter.incrementAndGet() + "-" + file);
        }
        return registry.getSchema(copy);
    }

    /**
     * Compiles an untrusted schema supplied by the agent worker (Model Gateway response schema). Only local
     * references are allowed; the caller has already bounded its size.
     */
    public Schema compileUntrusted(JsonNode schemaNode) {
        SchemaGuard.requireSelfContained(schemaNode);
        return registry.getSchema(schemaNode);
    }

    public List<String> validateAgentResult(JsonNode instance) {
        return messages(agentResult.validate(instance));
    }

    /** Self-check of the claim payload Spring hands to the worker (fail closed on a server-side contract bug). */
    public List<String> validateAgentJobClaim(JsonNode instance) {
        return messages(agentJobClaim.validate(instance));
    }

    /** Self-check of the webhook body the outbox dispatcher sends to n8n (fail closed on a contract bug). */
    public List<String> validateOutboxEvent(JsonNode instance) {
        return messages(outboxEvent.validate(instance));
    }

    public static List<String> messages(List<Error> errors) {
        // instance location + keyword only: the message text may quote the (possibly confidential) value
        return errors.stream().limit(20)
                .map(e -> e.getInstanceLocation() + ":" + e.getKeyword()).toList();
    }

    public JsonMapper mapper() {
        return json;
    }
}
