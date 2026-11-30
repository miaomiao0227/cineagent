package cineagent;

import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin/jobs")
class JobController {
    private static final String FIELDS = """
        id,state,attempts,payload->'movie_ids' as movie_ids,
        result,error_class,created_at,updated_at
        """;
    private final JdbcTemplate db;
    private final Identity identity;
    private final com.fasterxml.jackson.databind.ObjectMapper json;

    JobController(JdbcTemplate db, Identity identity, com.fasterxml.jackson.databind.ObjectMapper json) {
        this.db = db;
        this.identity = identity;
        this.json = json;
    }

    private int admin(String authorization) {
        int uid = identity.owner(authorization);
        if (!Integer.valueOf(1).equals(db.queryForObject(
            "select is_superuser from users where user_id=?", Integer.class, uid))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Administrator required");
        }
        return uid;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Transactional
    public Map<String, Object> create(@RequestHeader(value="Authorization", required=false) String auth,
                                      @RequestBody JsonNode body) {
        int owner = admin(auth);
        UUID key;
        try { key = UUID.fromString(body.path("request_id").asText()); }
        catch (IllegalArgumentException ex) { throw invalid(); }
        var ids = body.path("movie_ids");
        if (!body.isObject() || body.size() != 2 || !ids.isArray() || ids.isEmpty() || ids.size() > 100) throw invalid();
        var normalized = new TreeSet<Integer>();
        for (var id : ids) {
            if (!id.isIntegralNumber() || !id.canConvertToInt()) throw invalid();
            normalized.add(id.intValue());
        }
        for (int id : normalized) {
            if (!Boolean.TRUE.equals(db.queryForObject(
                    "select exists(select 1 from movies where movie_id=?)", Boolean.class, id))) throw invalid();
        }
        String payload = "{\"movie_ids\":" + json.valueToTree(normalized) + "}";
        db.update("""
            insert into background_jobs(id,owner_id,request_key,payload,state,attempts)
            values (?,?,?,cast(? as jsonb),'queued',0)
            on conflict (owner_id,request_key) do nothing
            """, UUID.randomUUID(), owner, key, payload);
        var row = db.queryForMap("select " + FIELDS + ", payload=cast(? as jsonb) as same " +
            "from background_jobs where owner_id=? and request_key=?", payload, owner, key);
        if (!Boolean.TRUE.equals(row.remove("same"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Request ID already used");
        }
        return decode(row);
    }

    @GetMapping
    Object list(@RequestHeader(value="Authorization", required=false) String auth,
                @RequestParam(defaultValue="1") int page,
                @RequestParam(name="page_size", defaultValue="20") int size) {
        int owner = admin(auth);
        if (page < 1 || size < 1 || size > 100) throw invalid();
        var items = db.queryForList("select " + FIELDS + " from background_jobs where owner_id=? " +
            "order by created_at desc,id limit ? offset ?", owner, size, (page-1L)*size);
        return Map.of("items", items.stream().map(this::decode).toList(), "page", page, "page_size", size);
    }

    @GetMapping("/{id}")
    Object detail(@RequestHeader(value="Authorization", required=false) String auth, @PathVariable UUID id) {
        int owner = admin(auth);
        var rows = db.queryForList("select " + FIELDS + " from background_jobs where owner_id=? and id=?", owner, id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Job not found");
        return decode(rows.getFirst());
    }

    private Map<String, Object> decode(Map<String, Object> row) {
        try {
            for (var field : new String[]{"movie_ids", "result"}) {
                if (row.get(field) != null) row.put(field, json.readTree(row.get(field).toString()));
            }
            return row;
        } catch (java.io.IOException error) {
            throw new IllegalStateException("Invalid stored job JSON", error);
        }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid job request");
    }
}
