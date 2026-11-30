package com.peoplemind.ai.knowledge;

import com.peoplemind.ai.common.config.RagProperties;
import com.peoplemind.ai.common.config.StorageProperties;

/** Production limits from application.yml, for plain unit tests. */
final class KnowledgeTestLimits {

    static final StorageProperties STORAGE = new StorageProperties("/tmp/unused", org.springframework.util.unit.DataSize.ofBytes(10_485_760), 100, 500_000, 1000,
            52_428_800, 100);
    static final RagProperties RAG = new RagProperties("peoplemind_chunks_v1", 1024, 20, 5, 3500, 2000, 400, 80, 50,
            1, 768, "Instruct: test\nQuery:", 16);

    private KnowledgeTestLimits() {
    }
}
