package org.workmate.mcp.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class LocalServiceTest {
    @TempDir Path workspace;
    @Test void authenticatedHealthExclusiveOwnershipAndShutdown() throws Exception {
        Path state = workspace.resolve("state");
        URI endpoint;
        String oldInstance;
        try (LocalService service = new LocalService(workspace, state)) {
            var descriptor = new JsonMapper().readTree(Files.readAllBytes(state.resolve("connection.json")));
            endpoint = URI.create(descriptor.path("endpoint").stringValue());
            String token = descriptor.path("token").stringValue();
            oldInstance = descriptor.path("instance_id").stringValue();
            assertEquals("127.0.0.1", endpoint.getHost());
            assertTrue(token.length() >= 40);
            assertThrows(java.io.IOException.class, () -> new LocalService(workspace, state));
            assertEquals(401, post(endpoint, "invalid", null).statusCode());
            assertEquals(403, post(endpoint, token, "https://example.com").statusCode());
            var reply = post(endpoint, token, null);
            assertEquals(200, reply.statusCode());
            var health = new JsonMapper().readTree(reply.body());
            assertTrue(health.path("data").path("ready").booleanValue());
            assertEquals(oldInstance, health.path("data").path("instance_id").stringValue());
            assertEquals(workspace.toRealPath().toString(), health.path("data").path("workspace").stringValue());
            assertFalse(reply.body().contains(token));
            // Test forged Host using a raw connection: HttpClient protects Host headers.
            try (var socket = new java.net.Socket("127.0.0.1", endpoint.getPort())) {
                socket.setSoTimeout(2000);
                socket.getOutputStream().write(("POST /v1/rpc HTTP/1.1\r\nHost: example.com\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                String response = new String(socket.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                assertTrue(response.startsWith("HTTP/1.1 403"));
            }
        }
        assertFalse(Files.exists(state.resolve("connection.json")));
        assertThrows(java.io.IOException.class, () -> post(endpoint, "invalid", null));
        try (LocalService restarted = new LocalService(workspace, state)) {
            var descriptor = new JsonMapper().readTree(Files.readAllBytes(state.resolve("connection.json")));
            assertNotEquals(oldInstance, descriptor.path("instance_id").stringValue());
        }
    }
    private HttpResponse<String> post(URI endpoint, String token, String origin) throws Exception {
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(2))
            .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"api_version\":1,\"action\":\"health\",\"payload\":{}}"));
        if (origin != null) request.header("Origin", origin);
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
            .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
