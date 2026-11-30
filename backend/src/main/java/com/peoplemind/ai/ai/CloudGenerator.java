package com.peoplemind.ai.ai;

/** The optional cloud chat model; only PUBLIC data may ever be sent to it. */
public interface CloudGenerator extends ChatGenerator {

    /** CLOUD_ENABLED=true and an API key is configured. */
    boolean configured();
}
