package com.peoplemind.ai.rag;

/** Receives the ordered chat events of one request. Implementations assign sequence numbers. */
public interface ChatSink {

    void send(String event, Object payload);
}
