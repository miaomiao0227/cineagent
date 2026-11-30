package cineagent;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.io.IOException;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

@RestController
final class LegacyGateway {
    private static final Set<String> REQUEST_HEADERS = Set.of("authorization", "content-type",
        "accept", "if-none-match", "if-modified-since", "range", "x-request-id");
    private static final Set<String> RESPONSE_HEADERS = Set.of("content-type", "content-encoding",
        "cache-control", "etag", "last-modified", "retry-after", "content-range", "x-request-id");
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final String upstream;
    private final String frontend;

    LegacyGateway(@Value("${cineagent.python-url:http://backend:8000}") String upstream,
                  @Value("${cineagent.frontend-url:}") String frontend) {
        this.upstream = upstream;
        this.frontend = frontend;
    }

    @GetMapping("/health")
    Object health() { return java.util.Map.of("service", "cineagent-java", "status", "up"); }

    @RequestMapping("/api/{*remaining}")
    void proxy(HttpServletRequest request, HttpServletResponse response) throws IOException {
        transfer(upstream, request, response, true);
    }

    @GetMapping({"/", "/{*page}"})
    void page(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (frontend.isBlank()) {
            response.sendError(404);
            return;
        }
        transfer(frontend, request, response, false);
    }

    private void transfer(String origin, HttpServletRequest request, HttpServletResponse response, boolean credentials)
            throws IOException {
        String query = request.getQueryString();
        URI target = URI.create(origin + request.getRequestURI() + (query == null ? "" : "?" + query));
        boolean hasBody = request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null;
        var builder = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(40))
            .method(request.getMethod(), hasBody
                ? HttpRequest.BodyPublishers.ofInputStream(() -> {
                    try { return request.getInputStream(); } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
                })
                : HttpRequest.BodyPublishers.noBody());
        for (String name : REQUEST_HEADERS) {
            if (!credentials && name.equals("authorization")) continue;
            String value = request.getHeader(name);
            if (value != null) builder.header(name, value);
        }
        try {
            var result = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            response.setStatus(result.statusCode());
            result.headers().map().forEach((name, values) -> {
                if (RESPONSE_HEADERS.contains(name)) values.forEach(value -> response.addHeader(name, value));
            });
            try (var stream = result.body()) { stream.transferTo(response.getOutputStream()); }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (!response.isCommitted()) response.sendError(503, "Upstream interrupted");
        } catch (IOException e) {
            if (!response.isCommitted()) response.sendError(503, "Upstream unavailable");
        }
    }
}

