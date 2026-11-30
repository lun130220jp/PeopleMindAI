package com.peoplemind.ai.ai;

import com.peoplemind.ai.common.config.RagProperties;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Local {@code qwen3-embedding:0.6b} through Spring AI. Documents are embedded as-is; queries get the Qwen3
 * instruction prefix ({@code Instruct: ...\nQuery:}) recommended for asymmetric retrieval. The vector size is
 * verified on every call; a mismatch stops ingestion / retrieval instead of writing unusable vectors.
 */
@Component
public class OllamaEmbeddingService implements EmbeddingService {

    private static final Logger log = LoggerFactory.getLogger(OllamaEmbeddingService.class);

    private final OllamaEmbeddingModel model;
    private final RagProperties rag;
    private final String modelId;

    public OllamaEmbeddingService(OllamaEmbeddingModel model, RagProperties rag,
            @Value("${spring.ai.ollama.embedding.model}") String modelId) {
        this.model = model;
        this.rag = rag;
        this.modelId = modelId;
    }

    @Override
    public String modelId() {
        return modelId;
    }

    @Override
    public List<float[]> embedDocuments(List<String> texts) {
        List<float[]> out = new ArrayList<>(texts.size());
        int batch = Math.max(1, rag.embeddingBatchSize());
        for (int i = 0; i < texts.size(); i += batch) {
            out.addAll(call(texts.subList(i, Math.min(texts.size(), i + batch))));
        }
        return out;
    }

    @Override
    public float[] embedQuery(String query) {
        return call(List.of(rag.queryInstruction() + query)).getFirst();
    }

    private List<float[]> call(List<String> texts) {
        List<float[]> vectors;
        try {
            vectors = model.embed(texts);
        } catch (RuntimeException e) {
            log.warn("embedding call failed: {}", e.getClass().getName());
            throw new ModelUnavailableException("EMBEDDING_UNAVAILABLE", "The embedding model is currently unavailable", e);
        }
        if (vectors.size() != texts.size()) {
            throw new ModelUnavailableException("EMBEDDING_INVALID", "The embedding model returned an invalid result");
        }
        for (float[] v : vectors) {
            if (v.length != rag.embeddingDimension()) {
                log.error("embedding dimension {} does not match the configured {}", v.length, rag.embeddingDimension());
                throw new ModelUnavailableException("EMBEDDING_DIMENSION_MISMATCH",
                        "The embedding model returned vectors of an unexpected size");
            }
        }
        return vectors;
    }
}
