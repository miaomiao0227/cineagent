package cineagent;

import java.time.Duration;
import java.util.Map;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class BehaviorController {
    private final BehaviorService behavior;
    private final Identity identity;
    private final RecommendationCache cache;
    private final RestClient legacy;

    BehaviorController(BehaviorService behavior, Identity identity, RecommendationCache cache, @Value("${cineagent.python-url:http://backend:8000}") String url) {
        this.behavior = behavior; this.identity = identity; this.cache = cache;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.legacy = RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    private JsonNode getPython(String path, String authorization, Object... args) {
        try {
            return legacy.get().uri(path, args).header(HttpHeaders.AUTHORIZATION, authorization)
                .retrieve().body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            throw new ResponseStatusException(e.getStatusCode(), "Request rejected");
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Dependency unavailable");
        }
    }

    private int owner(String authorization) { return identity.owner(authorization); }

    @GetMapping("/me/movies/{movie}/behavior")
    Object read(@PathVariable int movie, @RequestHeader(value="Authorization", required=false) String auth) {
        return behavior.read(owner(auth), movie);
    }

    @PutMapping("/me/movies/{movie}/behavior")
    Object write(@PathVariable int movie, @RequestHeader(value="Authorization", required=false) String auth,
            @RequestBody JsonNode body) {
        int uid = owner(auth);
        if (!body.isObject() || body.isEmpty()) throw invalid();
        var fields = body.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            JsonNode value = field.getValue();
            switch (field.getKey()) {
                case "favorite", "seen" -> { if (!value.isBoolean()) throw invalid(); }
                case "rating" -> { if (!value.isNull() && (!value.isIntegralNumber()
                    || !value.canConvertToInt() || value.intValue() < 1 || value.intValue() > 10)) throw invalid(); }
                default -> throw invalid();
            }
        }
        return behavior.write(uid, movie, new BehaviorService.Change(
            body.has("favorite") ? body.get("favorite").booleanValue() : null,
            body.has("seen") ? body.get("seen").booleanValue() : null,
            body.has("rating"), body.hasNonNull("rating") ? body.get("rating").intValue() : null));
    }

    @GetMapping("/me/behaviors")
    Object list(@RequestParam(defaultValue="1") int page,
            @RequestParam(name="page_size", defaultValue="20") int size,
            @RequestParam(defaultValue="all") String kind,
            @RequestHeader(value="Authorization", required=false) String auth) {
        if (page < 1 || size < 1 || size > 100) throw invalid();
        return behavior.list(owner(auth), page, size, kind);
    }

    @GetMapping("/me/recommendations")
    Object recommendations(@RequestParam(defaultValue="6") int limit, @RequestParam(defaultValue="") String q,
            @RequestHeader(value="Authorization", required=false) String auth) {
        if (auth == null || !auth.startsWith("Bearer ")) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in required");
        }
        if (limit < 1 || limit > 20 || q.length() > 200) throw invalid();
        return cache.get(owner(auth), limit, q, () -> (com.fasterxml.jackson.databind.node.ObjectNode) getPython("/api/me/recommendations/compute?limit={limit}&q={q}", auth, limit, q));
    }

    @PostMapping("/ratings")
    @ResponseStatus(HttpStatus.CREATED)
    Object rate(@RequestHeader(value="Authorization", required=false) String auth, @RequestBody JsonNode body) {
        var movie = body.path("movie_id");
        var rating = body.path("rating");
        if (!movie.isIntegralNumber() || !movie.canConvertToInt() || !rating.isIntegralNumber()
                || !rating.canConvertToInt() || rating.intValue() < 1 || rating.intValue() > 10) throw invalid();
        int uid = owner(auth);
        var row = behavior.write(uid, movie.intValue(), new BehaviorService.Change(null, null, true, rating.intValue()));
        return Map.of("user_id", uid, "movie_id", row.movie_id(), "rating", row.rating(),
            "timestamp", row.updated_at().toEpochSecond());
    }

    @GetMapping("/ratings/movie/{movie}")
    Object rating(@PathVariable int movie, @RequestHeader(value="Authorization", required=false) String auth) {
        var row = behavior.read(owner(auth), movie);
        var response = new java.util.LinkedHashMap<String, Object>();
        response.put("rating", row.rating());
        response.put("has_rated", row.rating() != null);
        return response;
    }

    @DeleteMapping("/ratings/movie/{movie}")
    Object clear(@PathVariable int movie, @RequestHeader(value="Authorization", required=false) String auth) {
        behavior.write(owner(auth), movie, new BehaviorService.Change(null, null, true, null));
        return Map.of("message", "Rating removed");
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> error(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("detail", error.getReason()));
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid request");
    }
}



