package com.peoplemind.ai.mcp.tools;

import com.networknt.schema.Schema;
import com.peoplemind.ai.common.schema.ContractSchemas;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The MCP tool definitions of {@code contracts/mcp-tools.json}: names, descriptions, input / output
 * schemas, required delegation scope and tool availability metadata. The Java tools are generated from
 * this file so the published schema, the validation schema and the Python side can never drift.
 */
@Component
public class McpToolCatalog {

    static final String FILE = "mcp-tools.json";
    /** Tools of later milestones stay contract-only until their milestone implements them. */
    static final Set<String> IMPLEMENTED_MILESTONES = Set.of("M4", "M5", "M6");

    public record ToolContract(String name, String description, String category, String requiredScope,
            String availableFrom, Schema input, Schema output, Map<String, Object> publishedInputSchema,
            Map<String, Object> publishedOutputSchema) {
    }

    private final Map<String, ToolContract> tools = new LinkedHashMap<>();
    private final Set<String> forbiddenInputFields;
    private final Set<String> forbiddenTools;

    public McpToolCatalog(ContractSchemas schemas) {
        JsonNode doc = schemas.document(FILE);
        JsonNode citation = schemas.document("sse-event.schema.json").path("$defs").path("citation");
        JsonNode leaveDraft = standalone(schemas.document(LEAVE_DRAFT));
        JsonNode report = schemas.document(REPORT);
        for (JsonNode t : doc.path("tools")) {
            if (!IMPLEMENTED_MILESTONES.contains(t.path("availableFrom").asString())) {
                continue;
            }
            String name = t.path("name").asString();
            JsonNode in = t.path("inputSchema");
            JsonNode out = t.path("outputSchema");
            tools.put(name, new ToolContract(name, t.path("description").asString(), t.path("category").asString(),
                    t.path("requiredScope").asString(), t.path("availableFrom").asString(),
                    schemas.compile(FILE, in), schemas.compile(FILE, out),
                    toMap(schemas, inline(in, citation, null, report)),
                    toMap(schemas, inline(out, citation, leaveDraft, report))));
        }
        this.forbiddenInputFields = normalized(doc.path("forbiddenInputFields"));
        this.forbiddenTools = normalized(doc.path("forbiddenTools"));
    }

    public Optional<ToolContract> tool(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    public List<ToolContract> all() {
        return List.copyOf(tools.values());
    }

    public Set<String> forbiddenTools() {
        return forbiddenTools;
    }

    /**
     * Recursively looks for an identity / permission field in the arguments (the tool input never
     * carries userId, tenantId, role or permission - identity comes from the delegation token). Matching ignores
     * case, '_' and '-' so {@code user_id} or {@code UserID} are rejected too.
     */
    public Optional<String> findForbiddenField(JsonNode node) {
        if (node == null) {
            return Optional.empty();
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                if (forbiddenInputFields.contains(normalize(e.getKey()))) {
                    return Optional.of(e.getKey());
                }
                Optional<String> nested = findForbiddenField(e.getValue());
                if (nested.isPresent()) {
                    return nested;
                }
            }
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                Optional<String> nested = findForbiddenField(item);
                if (nested.isPresent()) {
                    return nested;
                }
            }
        }
        return Optional.empty();
    }

    static String normalize(String key) {
        return key.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
    }

    private static Set<String> normalized(JsonNode array) {
        Set<String> out = new java.util.HashSet<>();
        array.forEach(n -> out.add(normalize(n.asString())));
        return Set.copyOf(out);
    }

    /**
     * MCP clients receive self-contained schemas: the shared citation reference is inlined so a client never has
     * to resolve a file reference.
     */
    static JsonNode inline(JsonNode schema, JsonNode citation) {
        return inline(schema, citation, null, null);
    }

    static final String LEAVE_DRAFT = "leave-draft.schema.json";
    static final String REPORT = "report.schema.json";
    private static final String CITATION_REF = "sse-event.schema.json#/$defs/citation";

    /**
     * As {@link #inline(JsonNode, JsonNode)}; an output schema that is exactly a reference to leave-draft.schema.json
     * (prepare_leave_draft) is replaced by that document, and references into report.schema.json (report
     * tools) are replaced by the referenced definition, recursively including its own local references. Any other
     * file reference is a contract error.
     */
    static JsonNode inline(JsonNode schema, JsonNode citation, JsonNode leaveDraft, JsonNode report) {
        if (schema.isObject() && schema.has("$ref") && LEAVE_DRAFT.equals(schema.path("$ref").asString())) {
            if (schema.size() != 1 || leaveDraft == null) {
                throw new IllegalStateException("unsupported root reference in mcp-tools.json");
            }
            return leaveDraft.deepCopy();
        }
        if (schema.isObject() && schema.has("$ref")) {
            throw new IllegalStateException("unsupported root reference in mcp-tools.json");
        }
        JsonNode copy = schema.deepCopy();
        replaceRefs(copy, citation, report, false, 0);
        return copy;
    }

    private static JsonNode resolve(String ref, JsonNode citation, JsonNode report, boolean inReport, int depth) {
        if (depth > 16) {
            throw new IllegalStateException("reference nesting too deep in mcp-tools.json");
        }
        JsonNode target;
        boolean targetInReport;
        if (CITATION_REF.equals(ref) && !inReport) {
            target = citation;
            targetInReport = false;
        } else if (report != null && ref.startsWith(REPORT + "#/") && !inReport) {
            target = report.at(ref.substring(REPORT.length() + 1));
            targetInReport = true;
        } else if (report != null && inReport && ref.startsWith("#/")) {
            target = report.at(ref.substring(1));
            targetInReport = true;
        } else {
            throw new IllegalStateException("unsupported reference in mcp-tools.json: " + ref);
        }
        if (target == null || target.isMissingNode() || !target.isObject()) {
            throw new IllegalStateException("unresolved reference in mcp-tools.json: " + ref);
        }
        JsonNode copy = target.deepCopy();
        replaceRefs(copy, citation, report, targetInReport, depth + 1);
        return copy;
    }

    private static void replaceRefs(JsonNode node, JsonNode citation, JsonNode report, boolean inReport, int depth) {
        if (node.isObject()) {
            ObjectNode obj = (ObjectNode) node;
            Map<String, JsonNode> replacements = new HashMap<>();
            for (Map.Entry<String, JsonNode> e : obj.properties()) {
                JsonNode v = e.getValue();
                if (v.isObject() && v.has("$ref")) {
                    JsonNode resolved = resolve(v.path("$ref").asString(), citation, report, inReport, depth);
                    if (v.size() > 1) {
                        // sibling keywords next to $ref (e.g. a narrowed status): merge them over the definition
                        ObjectNode merged = (ObjectNode) resolved;
                        for (Map.Entry<String, JsonNode> s : v.properties()) {
                            if (!"$ref".equals(s.getKey())) {
                                JsonNode sib = s.getValue().deepCopy();
                                replaceRefs(sib, citation, report, inReport, depth + 1);
                                merged.set(s.getKey(), sib);
                            }
                        }
                    }
                    replacements.put(e.getKey(), resolved);
                } else {
                    replaceRefs(v, citation, report, inReport, depth);
                }
            }
            replacements.forEach(obj::set);
        } else if (node.isArray()) {
            tools.jackson.databind.node.ArrayNode arr = (tools.jackson.databind.node.ArrayNode) node;
            for (int i = 0; i < arr.size(); i++) {
                JsonNode item = arr.get(i);
                if (item.isObject() && item.has("$ref")) {
                    if (item.size() != 1) {
                        throw new IllegalStateException("unsupported reference position in mcp-tools.json");
                    }
                    arr.set(i, resolve(item.path("$ref").asString(), citation, report, inReport, depth));
                } else {
                    replaceRefs(item, citation, report, inReport, depth);
                }
            }
        }
    }

    /** A contract document without its $id / $schema, for embedding in a published tool schema. */
    private static JsonNode standalone(JsonNode doc) {
        ObjectNode copy = (ObjectNode) doc.deepCopy();
        copy.remove("$id");
        copy.remove("$schema");
        return copy;
    }

    private static Map<String, Object> toMap(ContractSchemas schemas, JsonNode node) {
        return schemas.mapper().convertValue(node, new TypeReference<Map<String, Object>>() { });
    }

    /** Names of the tools loaded for the implemented milestones. */
    public Set<String> names() {
        return tools.values().stream().map(ToolContract::name).collect(Collectors.toUnmodifiableSet());
    }
}
