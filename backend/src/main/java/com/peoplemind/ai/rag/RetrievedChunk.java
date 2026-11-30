package com.peoplemind.ai.rag;

import com.peoplemind.ai.ai.Classification;
import java.util.UUID;

/** A chunk that passed the authorisation recheck; its text comes from PostgreSQL, never from Qdrant. */
public record RetrievedChunk(UUID chunkId, UUID documentId, UUID versionId, int versionNumber, int chunkIndex,
        String title, String sectionPath, Integer pageNumber, String language, String text, int tokenCount,
        String contentHash, float score, Classification classification) {
}
