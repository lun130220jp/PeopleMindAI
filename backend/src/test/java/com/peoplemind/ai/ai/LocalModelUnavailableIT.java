package com.peoplemind.ai.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.peoplemind.ai.knowledge.IngestionWorker;
import com.peoplemind.ai.support.AbstractIntegrationTest;
import com.peoplemind.ai.support.Api;
import com.peoplemind.ai.support.TestAiConfiguration.ScriptedLocalGenerator;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * E2E-15: the local model is unavailable while a cloud model IS configured and reachable. Sensitive
 * (non-PUBLIC) data must never be re-routed to the cloud: the chat fails closed with MODEL_UNAVAILABLE, the cloud
 * model receives no request and no CLOUD ai_invocations row is written. The same context shows that the cloud model
 * would really be chosen for PUBLIC data when the tenant policy allows the fallback, so the denial comes from the
 * classification policy and not from a missing cloud configuration.
 *
 * <p>The local and cloud models are labelled TEST-ONLY doubles; the routing, retrieval, ACL filtering,
 * the policy rows and the audit / usage records are the real application against real PostgreSQL and Qdrant.
 */
@Import(LocalModelUnavailableIT.CloudDouble.class)
class LocalModelUnavailableIT extends AbstractIntegrationTest {

    static final UUID APEX = UUID.fromString("a4bad9cb-5465-5512-8406-0a09541ccc0a");

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IngestionWorker worker;
    @Autowired
    ScriptedLocalGenerator local;
    @Autowired
    RecordingCloudGenerator cloud;
    @Autowired
    ModelGateway gateway;

    Api api;
    OffsetDateTime started;
    String[] publicPolicy;

    @BeforeEach
    void setUp() {
        api = new Api(port);
        local.reset();
        cloud.requests.clear();
        worker.drain();
        started = jdbc.sql("SELECT now()").query(OffsetDateTime.class).single();
        publicPolicy = jdbc.sql("""
                SELECT allowed_provider, fallback_policy FROM model_policies
                 WHERE tenant_id = :t AND classification = 'PUBLIC'
                """).param("t", APEX).query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).single();
        local.available = false;
    }

    @AfterEach
    void restore() {
        local.reset();
        // restore exactly the values read before the test (the seed's PUBLIC policy)
        jdbc.sql("""
                UPDATE model_policies SET allowed_provider = :p, fallback_policy = :f
                 WHERE tenant_id = :t AND classification = 'PUBLIC'
                """).param("p", publicPolicy[0]).param("f", publicPolicy[1]).param("t", APEX).update();
    }

    static Map<String, Object> ask(String message, String preference) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("message", message);
        if (preference != null) {
            m.put("modelPreference", preference);
        }
        return m;
    }

    long cloudInvocationsSinceStart() {
        return jdbc.sql("""
                SELECT count(*) FROM ai_invocations
                 WHERE tenant_id = :t AND provider = 'CLOUD' AND created_at >= :s AND status <> 'DENIED'
                """).param("t", APEX).param("s", started).query(Long.class).single();
    }

    @Test
    void sensitiveDataIsNeverReroutedToTheCloudWhenTheLocalModelIsDown() {
        // the tenant allows a cloud fallback - for PUBLIC data only (the database forbids it for anything else)
        jdbc.sql("""
                UPDATE model_policies SET allowed_provider = 'LOCAL_OR_CLOUD', fallback_policy = 'CLOUD_IF_ALLOWED'
                 WHERE tenant_id = :t AND classification = 'PUBLIC'
                """).param("t", APEX).update();
        assertThat(cloud.configured()).isTrue();

        // INTERNAL policy (david) and CONFIDENTIAL compensation data (helen, HR), AUTO preference
        for (String[] c : List.of(new String[] {"david", "公司基本年假有多少日？"},
                new String[] {"helen", "What are the compensation salary bands and the compensation review reference code?"})) {
            Api.ChatResult r = api.chat(api.token("apex", c[0]), ask(c[1], null));
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.first("retrieval_completed").data().path("authorizedResultCount").asInt()).isPositive();
            assertThat(r.errorCode()).as(c[0]).isEqualTo("MODEL_UNAVAILABLE");
            assertThat(r.names()).doesNotContain("answer_delta", "completed");
            assertThat(r.raw()).doesNotContain("Exception").doesNotContain("http://");
        }
        // an explicit cloud request for the same sensitive data is denied before retrieval
        Api.ChatResult explicit = api.chat(api.token("apex", "helen"),
                ask("What are the compensation salary bands?", "CLOUD"));
        assertThat(explicit.status()).isEqualTo(403);
        assertThat(explicit.errorCode()).isEqualTo("MODEL_POLICY_DENIED");

        assertThat(cloud.requests).isEmpty();
        assertThat(local.requests).isEmpty();
        assertThat(cloudInvocationsSinceStart()).isZero();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM ai_invocations
                 WHERE tenant_id = :t AND created_at >= :s AND provider = 'LOCAL' AND status = 'DENIED'
                   AND error_code = 'MODEL_UNAVAILABLE'
                """).param("t", APEX).param("s", started).query(Long.class).single()).isEqualTo(2);

        // control: with the same policy rows and the same down local model, PUBLIC data WOULD go to the cloud
        assertThat(gateway.decide(APEX, Classification.PUBLIC, ModelRouter.Preference.AUTO).provider())
                .isEqualTo(ModelRouter.Provider.CLOUD);
        for (Classification c : List.of(Classification.INTERNAL, Classification.CONFIDENTIAL,
                Classification.RESTRICTED)) {
            ModelRouter.Decision d = gateway.decide(APEX, c, ModelRouter.Preference.AUTO);
            assertThat(d.allowed()).as(c.name()).isFalse();
            assertThat(d.errorCode()).isEqualTo("MODEL_UNAVAILABLE");
        }
    }

    @Test
    void thePolicyTableCannotBeChangedToSendSensitiveDataToTheCloud() {
        for (String c : List.of("INTERNAL", "CONFIDENTIAL", "RESTRICTED")) {
            boolean rejected;
            try {
                jdbc.sql("""
                        UPDATE model_policies SET allowed_provider = 'LOCAL_OR_CLOUD', fallback_policy = 'CLOUD_IF_ALLOWED'
                         WHERE tenant_id = :t AND classification = :c
                        """).param("t", APEX).param("c", c).update();
                rejected = false;
            } catch (org.springframework.dao.DataIntegrityViolationException e) {
                rejected = true;
            }
            assertThat(rejected).as(c).isTrue();
        }
    }

    /** TEST-ONLY cloud model double: always configured and available; records the requests it receives. */
    public static final class RecordingCloudGenerator implements CloudGenerator {

        final List<GenerationRequest> requests = Collections.synchronizedList(new ArrayList<>());

        @Override
        public boolean configured() {
            return true;
        }

        @Override
        public ModelRouter.Provider provider() {
            return ModelRouter.Provider.CLOUD;
        }

        @Override
        public String modelId() {
            return "test-recording-cloud";
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public Generation generate(GenerationRequest request) {
            requests.add(request);
            String text = "{\"status\":\"INSUFFICIENT_CONTEXT\",\"answer\":\"\",\"sourceIds\":[]}";
            return new Generation(text, 1, 1);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CloudDouble {
        @Bean
        @Primary
        RecordingCloudGenerator testCloudGenerator() {
            return new RecordingCloudGenerator();
        }
    }
}
