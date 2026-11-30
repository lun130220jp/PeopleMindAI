package com.peoplemind.ai.ai;

/** A chat model behind the Model Gateway. Ollama request content requires explicit local-debug opt-in. */
public interface ChatGenerator {

    ModelRouter.Provider provider();

    String modelId();

    /** Cheap availability check used by the router (cached by implementations). */
    boolean available();

    /**
     * @throws ModelUnavailableException when the model cannot be reached, times out or the capacity is exhausted
     */
    Generation generate(GenerationRequest request);

    /**
     * @param system          trusted instructions
     * @param user            question plus untrusted, delimited source blocks
     * @param jsonSchema      JSON schema of the structured answer (null for free text)
     * @param maxOutputTokens generation limit
     */
    record GenerationRequest(String system, String user, String jsonSchema, int maxOutputTokens) {
    }

    record Generation(String text, Integer inputTokens, Integer outputTokens) {
    }
}
