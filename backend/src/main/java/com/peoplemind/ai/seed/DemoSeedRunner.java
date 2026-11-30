package com.peoplemind.ai.seed;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Runs the demo seeder once the application is ready, only when DEMO_MODE=true and seeding is enabled.
 * A verification failure is logged and rethrown so the failure is visible; existing data is never touched.
 */
@Component
public class DemoSeedRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoSeedRunner.class);
    private final DemoDataSeeder seeder;
    private final KnowledgeSeeder knowledge;
    private final PeopleMindProperties props;

    public DemoSeedRunner(DemoDataSeeder seeder, KnowledgeSeeder knowledge, PeopleMindProperties props) {
        this.seeder = seeder;
        this.knowledge = knowledge;
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        PeopleMindProperties.Seed seed = props.seed();
        if (!props.demoMode() || seed == null || !seed.enabled() || seed.dataPath() == null || seed.dataPath().isBlank()) {
            return;
        }
        Path credentials = seed.credentialsPath() == null || seed.credentialsPath().isBlank()
                ? null : Path.of(seed.credentialsPath());
        try {
            Path dataDir = Path.of(seed.dataPath());
            DemoDataSeeder.Outcome outcome = seeder.seed(dataDir, credentials);
            log.info("demo seed outcome: {}", outcome);
            if (outcome != DemoDataSeeder.Outcome.SKIPPED_NO_CREDENTIALS) {
                // independent, idempotent phase: also adds the corpus to a database seeded before
                knowledge.seed(dataDir, seeder.verifyManifest(dataDir));
            }
        } catch (DemoDataSeeder.SeedException e) {
            log.error("demo seed rejected (fail closed): {}", e.getMessage());
            throw e;
        }
    }
}
