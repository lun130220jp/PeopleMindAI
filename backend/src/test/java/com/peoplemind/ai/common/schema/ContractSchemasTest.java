package com.peoplemind.ai.common.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Contract copies, the agent result schema and the untrusted-schema guard. */
class ContractSchemasTest {

    final ContractSchemas schemas = new ContractSchemas();

    @Test
    void classpathCopiesAreByteIdenticalToTheSharedContracts() throws Exception {
        for (String f : ContractSchemas.FILES) {
            byte[] shared = Files.readAllBytes(Path.of("..", "contracts", f));
            byte[] copy = Files.readAllBytes(Path.of("src", "main", "resources", "contracts", f));
            assertThat(copy).as(f + " differs from contracts/" + f + " (copy it again)").isEqualTo(shared);
        }
    }

    @Test
    void exampleResultIsValidAndExtraFieldsAreRejected() throws Exception {
        JsonNode example = schemas.mapper().readTree(
                Files.readString(Path.of("..", "contracts", "examples", "agent-result-leave-balance.json")));
        assertThat(schemas.validateAgentResult(example)).isEmpty();

        ObjectNode extra = (ObjectNode) example.deepCopy();
        extra.put("approve", true);
        assertThat(schemas.validateAgentResult(extra)).isNotEmpty();

        ObjectNode badData = (ObjectNode) example.deepCopy();
        ((ObjectNode) badData.path("data")).put("userId", "x");
        assertThat(schemas.validateAgentResult(badData)).isNotEmpty();

        ObjectNode badKind = (ObjectNode) example.deepCopy();
        ((ObjectNode) badKind.path("data")).put("availableDays", "12");
        assertThat(schemas.validateAgentResult(badKind)).isNotEmpty();
    }

    @Test
    void validationMessagesNeverQuoteTheValue() {
        ObjectNode result = schemas.mapper().createObjectNode();
        result.put("schemaVersion", "1.0");
        result.put("message", "secret-salary-123456");
        result.put("intent", "secret-salary-123456");
        assertThat(String.join(" ", schemas.validateAgentResult(result))).doesNotContain("secret-salary");
    }

    @Test
    void untrustedSchemasMustBeSelfContainedObjects() {
        assertThatThrownBy(() -> schemas.compileUntrusted(json("{\"type\":\"string\"}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> schemas.compileUntrusted(json(
                "{\"type\":\"object\",\"properties\":{\"a\":{\"$ref\":\"https://evil.example/x.json\"}}}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> schemas.compileUntrusted(json(
                "{\"type\":\"object\",\"$id\":\"https://evil.example/x.json\"}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> schemas.compileUntrusted(json(
                "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\",\"pattern\":\"(a+)+$\"}}}")))
                .isInstanceOf(IllegalArgumentException.class);
        StringBuilder deep = new StringBuilder("{\"type\":\"object\",\"properties\":{\"a\":");
        for (int i = 0; i < 15; i++) {
            deep.append("{\"type\":\"object\",\"properties\":{\"a\":");
        }
        deep.append("{}").append("}}".repeat(16));
        assertThatThrownBy(() -> schemas.compileUntrusted(json(deep.toString())))
                .isInstanceOf(IllegalArgumentException.class);

        var ok = schemas.compileUntrusted(json("""
                {"type":"object","additionalProperties":false,"required":["intent"],
                 "properties":{"intent":{"enum":["A","B"]},"n":{"$ref":"#/$defs/n"}},
                 "$defs":{"n":{"type":"integer"}}}
                """));
        assertThat(ok.validate(json("{\"intent\":\"A\",\"n\":3}"))).isEmpty();
        assertThat(ok.validate(json("{\"intent\":\"C\"}"))).isNotEmpty();
        assertThat(ok.validate(json("{\"intent\":\"A\",\"x\":1}"))).isNotEmpty();
    }

    @Test
    void untrustedSchemaRefsMustBeAcyclicRootDefinitions() {
        // these used to pass the guard and overflow the validator's stack
        for (String bad : List.of(
                "{\"type\":\"object\",\"properties\":{\"a\":{\"$ref\":\"#/properties/a\"}}}",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"$ref\":\"#\"}}}",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"$ref\":\"#/$defs/x\"}},"
                        + "\"$defs\":{\"x\":{\"$ref\":\"#/$defs/x\"}}}",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"$ref\":\"#/$defs/x\"}},"
                        + "\"$defs\":{\"x\":{\"properties\":{\"b\":{\"$ref\":\"#/$defs/y\"}}},"
                        + "\"y\":{\"items\":{\"$ref\":\"#/$defs/x\"}}}}",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"$ref\":\"#/$defs/missing\"}}}",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"$ref\":\"#/$defs/x/properties/b\"}},"
                        + "\"$defs\":{\"x\":{\"type\":\"object\"}}}",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"$defs\":{\"x\":{}},\"$ref\":\"#/$defs/x\"}}}")) {
            assertThatThrownBy(() -> schemas.compileUntrusted(json(bad)))
                    .as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        // an acyclic chain of definitions is still accepted
        var ok = schemas.compileUntrusted(json("""
                {"type":"object","properties":{"a":{"$ref":"#/$defs/x"}},
                 "$defs":{"x":{"type":"object","properties":{"b":{"$ref":"#/$defs/y"}}},"y":{"type":"integer"}}}
                """));
        assertThat(ok.validate(json("{\"a\":{\"b\":1}}"))).isEmpty();
        assertThat(ok.validate(json("{\"a\":{\"b\":\"x\"}}"))).isNotEmpty();
    }

    JsonNode json(String s) {
        return schemas.mapper().readTree(s);
    }
}
