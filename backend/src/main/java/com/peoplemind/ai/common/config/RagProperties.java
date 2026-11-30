package com.peoplemind.ai.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Retrieval, chunking and generation settings, bound from {@code peoplemind.rag}.
 *
 * @param collection          Qdrant collection 
 * @param embeddingDimension  expected vector size; every embedding is checked against it (measured 1024 in)
 * @param denseTopK           dense candidates per query
 * @param finalTopK           sources passed to the model
 * @param maxContextTokens    final context budget re-checked before generation
 * @param maxQueryChars       maximum question length in Unicode code points
 * @param chunkTokens         target chunk size (fixed cl100k tokenizer)
 * @param chunkOverlapTokens  overlap between consecutive chunks of one section
 * @param chunkMinTokens      smaller tail chunks are merged into the previous chunk
 * @param maxConcurrency      concurrent local generations (AI_MAX_CONCURRENCY)
 * @param maxOutputTokens     generation limit
 * @param queryInstruction    Qwen3-Embedding query instruction; documents are embedded without it
 * @param embeddingBatchSize  chunks per embedding request
 */
@ConfigurationProperties(prefix = "peoplemind.rag")
public record RagProperties(String collection, int embeddingDimension, int denseTopK, int finalTopK,
        int maxContextTokens, int maxQueryChars, int chunkTokens, int chunkOverlapTokens, int chunkMinTokens,
        int maxConcurrency, int maxOutputTokens, String queryInstruction, int embeddingBatchSize) {
}
