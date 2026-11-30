package com.peoplemind.ai.knowledge;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import org.springframework.stereotype.Component;

/**
 * Fixed, verified tokenizer for chunking and the context budget: cl100k_base via jtokkit. The local
 * models use their own tokenizers, so counts are an approximation that is applied consistently; the context
 * budget keeps a safety margin below the model window.
 */
@Component
public class TokenCounter {

    private static final Encoding CL100K = Encodings.newDefaultEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);

    public int count(String text) {
        return text == null || text.isEmpty() ? 0 : CL100K.countTokensOrdinary(text);
    }
}
