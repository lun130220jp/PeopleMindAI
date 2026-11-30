package com.peoplemind.ai.common.schema;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * Structural limits for schemas received from the agent worker (no remote refs, no regular expressions, bounded
 * depth). Property names that collide with a forbidden keyword are rejected too; the worker schemas avoid them.
 * References are limited to {@code #/$defs/<name>} of the root {@code $defs} and must form an acyclic graph: a
 * self-referencing or cyclic schema would make the validator recurse until {@link StackOverflowError}.
 */
public final class SchemaGuard {

    static final int MAX_DEPTH = 12;
    private static final Set<String> FORBIDDEN_KEYWORDS = Set.of("$id", "$schema", "$dynamicRef", "$dynamicAnchor",
            "$recursiveRef", "$vocabulary", "$anchor",
            // regular expressions from the worker could be catastrophic-backtracking patterns (ReDoS)
            "pattern", "patternProperties");

    private SchemaGuard() {
    }

    public static void requireSelfContained(JsonNode schema) {
        if (schema == null || !schema.isObject() || !"object".equals(schema.path("type").asString(""))) {
            throw new IllegalArgumentException("response schema must be an object schema");
        }
        walk(schema, 0, true);
        requireAcyclicRefs(schema);
    }

    private static final String DEFS_PREFIX = "#/$defs/";

    /** Every $ref must name an existing root definition, and definitions must not reach themselves. */
    private static void requireAcyclicRefs(JsonNode schema) {
        JsonNode defs = schema.path("$defs");
        Map<String, List<String>> edges = new HashMap<>();
        if (defs.isObject()) {
            for (Map.Entry<String, JsonNode> d : defs.properties()) {
                edges.put(d.getKey(), refsIn(d.getValue()));
            }
        }
        List<String> rootRefs = new ArrayList<>();
        for (Map.Entry<String, JsonNode> e : schema.properties()) {
            if (!"$defs".equals(e.getKey())) {
                rootRefs.addAll(refsIn(e.getValue()));
            }
        }
        for (String r : rootRefs) {
            if (!edges.containsKey(r)) {
                throw new IllegalArgumentException("$ref target not found");
            }
        }
        Set<String> done = new HashSet<>();
        for (String name : edges.keySet()) {
            visit(name, edges, new HashSet<>(), done);
        }
    }

    private static void visit(String name, Map<String, List<String>> edges, Set<String> path, Set<String> done) {
        if (done.contains(name)) {
            return;
        }
        if (!edges.containsKey(name)) {
            throw new IllegalArgumentException("$ref target not found");
        }
        if (!path.add(name)) {
            throw new IllegalArgumentException("cyclic $ref is not allowed");
        }
        for (String next : edges.get(name)) {
            visit(next, edges, path, done);
        }
        path.remove(name);
        done.add(name);
    }

    private static List<String> refsIn(JsonNode node) {
        List<String> out = new ArrayList<>();
        collectRefs(node, out);
        return out;
    }

    private static void collectRefs(JsonNode node, List<String> out) {
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                if ("$ref".equals(e.getKey())) {
                    out.add(e.getValue().asString("").substring(DEFS_PREFIX.length()));
                } else {
                    collectRefs(e.getValue(), out);
                }
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                collectRefs(child, out);
            }
        }
    }

    private static void walk(JsonNode node, int depth, boolean root) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("response schema too deep");
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                String key = e.getKey();
                if (FORBIDDEN_KEYWORDS.contains(key)) {
                    throw new IllegalArgumentException("response schema keyword not allowed");
                }
                if ("$ref".equals(key)) {
                    String ref = e.getValue().asString("");
                    if (!ref.startsWith(DEFS_PREFIX) || ref.length() == DEFS_PREFIX.length()
                            || ref.indexOf('/', DEFS_PREFIX.length()) >= 0 || ref.contains("~")) {
                        throw new IllegalArgumentException("only #/$defs/<name> references are allowed");
                    }
                }
                if ("$defs".equals(key) && !root) {
                    throw new IllegalArgumentException("$defs is only allowed at the schema root");
                }
                walk(e.getValue(), depth + 1, false);
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                walk(child, depth + 1, false);
            }
        }
    }
}
