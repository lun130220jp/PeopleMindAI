package com.peoplemind.ai.ai;

import java.util.List;

/** Local embedding model. Every vector is checked against the configured dimension. */
public interface EmbeddingService {

    String modelId();

    /** Embeds document chunks (no instruction prefix). */
    List<float[]> embedDocuments(List<String> texts);

    /** Embeds a search query (with the model's query instruction). */
    float[] embedQuery(String query);
}
