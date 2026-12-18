package com.systemdesign.ratelimiter.gateway;

import com.sun.net.httpserver.HttpServer;
import com.systemdesign.ratelimiter.ApiKeyRegistry;
import com.systemdesign.ratelimiter.ratelimit.Decision;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class GatewayControllerTest {

    @Test
    void doesNotRelayTheBackendsFramingHeaders(@TempDir Path dir) throws Exception {
        Path keys = Files.writeString(dir.resolve("keys.yaml"), "k: FREE\n");
        HttpServer backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("X-From-Backend", "yes");
            exchange.sendResponseHeaders(200, 0); // length 0 = chunked
            try (var out = exchange.getResponseBody()) {
                out.write("hi".getBytes());
            }
        });
        backend.start();
        try {
            var controller = new GatewayController(
                    new ApiKeyRegistry(keys.toString()),
                    (key, tier) -> new Decision(true, 60, 59, 0, 0),
                    new SimpleMeterRegistry(),
                    "http://127.0.0.1:" + backend.getAddress().getPort());
            var request = new MockHttpServletRequest("GET", "/hello");
            request.addHeader("X-API-Key", "k");

            var headers = controller.handle(request, null).getHeaders();

            assertNull(headers.getFirst("Transfer-Encoding"));
            assertEquals("yes", headers.getFirst("X-From-Backend"));
            assertEquals("59", headers.getFirst("X-RateLimit-Remaining"));
        } finally {
            backend.stop(0);
        }
    }
}
