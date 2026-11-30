package com.peoplemind.ai.common.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

/** Binds the RAG, retrieval, memory and document storage settings. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({RagProperties.class, StorageProperties.class, RetrievalProperties.class,
        MemoryProperties.class})
public class KnowledgeConfig {

    /**
     * Fails startup if the upload limits disagree: the validator limit must equal the multipart
     * file limit, and the request limit must leave room for the multipart framing. Otherwise changing
     * {@code MAX_UPLOAD_MB} would silently have no effect or give inconsistent 400 / 413 responses.
     */
    @Bean
    InitializingBean uploadLimitCheck(StorageProperties storage,
            @Value("${spring.servlet.multipart.max-file-size}") DataSize maxFile,
            @Value("${spring.servlet.multipart.max-request-size}") DataSize maxRequest) {
        return () -> checkUploadLimits(storage.maxUploadSize(), maxFile, maxRequest);
    }

    static void checkUploadLimits(DataSize validator, DataSize maxFile, DataSize maxRequest) {
        if (validator == null || validator.toBytes() <= 0 || validator.toBytes() != maxFile.toBytes()) {
            throw new IllegalStateException("peoplemind.storage.max-upload-size must equal "
                    + "spring.servlet.multipart.max-file-size (both come from MAX_UPLOAD_MB)");
        }
        if (maxRequest.toBytes() <= maxFile.toBytes()) {
            throw new IllegalStateException("spring.servlet.multipart.max-request-size (MAX_UPLOAD_REQUEST_MB) must be "
                    + "larger than the file limit (MAX_UPLOAD_MB)");
        }
    }
}
