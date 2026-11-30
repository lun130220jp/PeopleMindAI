package com.peoplemind.ai.support;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * TEST-ONLY stand-in for the n8n webhook endpoints the outbox dispatcher calls. It records every request
 * (path, credential header, body) and answers 200 unless a status was programmed for that event id. It does not
 * create notifications: the ITs call the internal Workflow Notification endpoint themselves, exactly as the
 * real WF-01 / WF-02 HTTP Request node does (the real workflows are exercised by scripts/n8n-workflow-check.sh).
 */
public final class FakeN8n {

    /** {@code upgradeHeader}: the real n8n hangs on an h2c upgrade request, so the dispatcher must never send one. */
    public record Received(String path, String secretHeader, String eventIdHeader, String upgradeHeader, String body) {
    }

    private static final List<Received> RECEIVED = new CopyOnWriteArrayList<>();
    private static final Map<String, Integer> STATUS_BY_EVENT = new ConcurrentHashMap<>();
    private static HttpServer server;

    private FakeN8n() {
    }

    public static synchronized String baseUrl() {
        if (server == null) {
            try {
                server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            server.createContext("/webhook/", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String eventId = exchange.getRequestHeaders().getFirst("X-PeopleMind-Event-Id");
                RECEIVED.add(new Received(exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst("X-PeopleMind-Webhook-Secret"), eventId,
                        exchange.getRequestHeaders().getFirst("Upgrade"), body));
                int status = eventId == null ? 200 : STATUS_BY_EVENT.getOrDefault(eventId, 200);
                byte[] reply = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, reply.length);
                exchange.getResponseBody().write(reply);
                exchange.close();
            });
            server.start();
        }
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Makes the webhook answer {@code status} for one event id (null restores 200). */
    public static void respond(String eventId, Integer status) {
        if (status == null) {
            STATUS_BY_EVENT.remove(eventId);
        } else {
            STATUS_BY_EVENT.put(eventId, status);
        }
    }

    public static List<Received> receivedFor(String eventId) {
        return RECEIVED.stream().filter(r -> eventId.equals(r.eventIdHeader())).toList();
    }
}
