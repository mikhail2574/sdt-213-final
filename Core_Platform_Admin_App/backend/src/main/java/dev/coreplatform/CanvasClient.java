package dev.coreplatform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Minimal Canvas LMS REST client (https://canvas.instructure.com/doc/api/).
 * Authenticates with one server-side access token, follows Canvas' Link-header pagination only on the configured
 * origin, and never writes the token to logs or exception messages.
 */
@Component
public class CanvasClient {
    static final int MAX_PAGES = 50;
    private static final Pattern NEXT = Pattern.compile("<([^>]+)>\\s*;\\s*rel=\"next\"");
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json;
    private final String base;
    private final String token;
    private final String problem;

    public CanvasClient(ObjectMapper json, @Value("${app.canvas.base-url:}") String base, @Value("${app.canvas.token:}") String token) {
        this.json = json;
        this.token = token.strip();
        String cleaned = base.strip().replaceAll("/+$", "");
        String issue = null;
        if (cleaned.isEmpty() || this.token.isEmpty()) issue = "Set CANVAS_BASE_URL and CANVAS_API_TOKEN to connect Canvas.";
        else {
            try {
                URI uri = URI.create(cleaned);
                boolean local = "http".equals(uri.getScheme()) && Set.of("127.0.0.1", "localhost").contains(uri.getHost());
                if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null || !("https".equals(uri.getScheme()) || local))
                    issue = "CANVAS_BASE_URL must be an HTTPS origin (HTTP only for localhost).";
            } catch (IllegalArgumentException e) { issue = "CANVAS_BASE_URL is not a valid URL."; }
        }
        this.base = cleaned;
        this.problem = issue;
    }

    public boolean configured() { return problem == null; }
    /** Why Canvas is not connected, or null. */
    public String problem() { return problem; }
    public String baseUrl() { return base; }

    public static final class CanvasException extends RuntimeException {
        final int status;
        CanvasException(int status, String message) { super(message, null, false, false); this.status = status; }
        public int status() { return status; }
    }

    /** Every item of a paginated Canvas list endpoint. {@code path} starts with /api/v1. */
    public List<JsonNode> list(String path) {
        requireConfigured();
        var items = new ArrayList<JsonNode>();
        URI next = URI.create(base + path);
        for (int page = 0; next != null; page++) {
            if (page == MAX_PAGES) throw new CanvasException(0, "Canvas returned more than " + MAX_PAGES + " pages for " + strip(path));
            var response = exchange(HttpRequest.newBuilder(next).GET(), path);
            JsonNode body = read(response, path);
            if (!body.isArray()) throw new CanvasException(response.statusCode(), "Canvas returned an unexpected response for " + strip(path));
            body.forEach(items::add);
            next = nextPage(response);
        }
        return items;
    }

    public JsonNode get(String path) {
        requireConfigured();
        return read(exchange(HttpRequest.newBuilder(URI.create(base + path)).GET(), path), path);
    }

    public JsonNode send(String method, String path, Object body) {
        requireConfigured();
        try {
            var request = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
            return read(exchange(request, path), path);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new CanvasException(0, "Could not encode the Canvas request"); }
    }

    private void requireConfigured() { if (problem != null) throw new CanvasException(0, problem); }

    private HttpResponse<byte[]> exchange(HttpRequest.Builder request, String path) {
        try {
            var response = http.send(request.timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + token).header("Accept", "application/json").build(),
                HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 401) throw new CanvasException(401, "Canvas rejected the access token");
            if (response.statusCode() == 403) throw new CanvasException(403, "The Canvas token may not access " + strip(path));
            if (response.statusCode() == 404) throw new CanvasException(404, "Canvas could not find " + strip(path));
            if (response.statusCode() >= 300) throw new CanvasException(response.statusCode(), "Canvas answered HTTP " + response.statusCode() + " for " + strip(path));
            return response;
        } catch (IOException e) { throw new CanvasException(0, "Canvas is unreachable at " + base); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new CanvasException(0, "Canvas request interrupted"); }
    }

    private JsonNode read(HttpResponse<byte[]> response, String path) {
        if (response.body().length == 0) return json.createObjectNode();
        try { return json.readTree(response.body()); }
        catch (IOException e) { throw new CanvasException(response.statusCode(), "Canvas returned invalid JSON for " + strip(path)); }
    }

    /** Canvas' rel="next" link, only when it stays on the configured Canvas origin. */
    URI nextPage(HttpResponse<?> response) {
        for (String link : response.headers().allValues("Link")) {
            var match = NEXT.matcher(link);
            if (!match.find()) continue;
            URI next = URI.create(match.group(1));
            URI origin = URI.create(base);
            if (!Objects.equals(next.getScheme(), origin.getScheme()) || !Objects.equals(next.getHost(), origin.getHost()) || next.getPort() != origin.getPort())
                throw new CanvasException(0, "Canvas pagination left the configured origin");
            return next;
        }
        return null;
    }

    private static String strip(String path) { int q = path.indexOf('?'); return q < 0 ? path : path.substring(0, q); }
}
