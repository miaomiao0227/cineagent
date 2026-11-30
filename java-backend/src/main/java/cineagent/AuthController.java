package cineagent;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/auth")
class AuthController {
    private final JdbcTemplate db;
    private final Identity identity;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();

    AuthController(JdbcTemplate db, Identity identity) {
        this.db = db;
        this.identity = identity;
    }

    @PostMapping("/login")
    Object login(@RequestBody JsonNode body) {
        var email = required(body, "email", 255);
        var password = required(body, "password", 72);
        var matches = db.queryForList("select user_id, hashed_password, is_active from users where email=?", email);
        if (matches.isEmpty() || !(matches.getFirst().get("hashed_password") instanceof String hash)
                || !bcrypt.matches(password, hash)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid email or password");
        }
        var user = matches.getFirst();
        if (!Integer.valueOf(1).equals(user.get("is_active"))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Inactive account");
        }
        return Map.of("access_token", identity.issue(((Number)user.get("user_id")).intValue()), "token_type", "bearer");
    }

    @PostMapping("/signup")
    @ResponseStatus(HttpStatus.CREATED)
    Object signup(@RequestBody JsonNode body) {
        String email = required(body, "email", 100);
        String password = required(body, "password", 72);
        if (!email.matches("[^\\s@]+@[^\\s@]+") || password.length() < 6) throw invalid();
        var genres = body.path("preferred_genres");
        var values = new java.util.ArrayList<String>();
        if (!genres.isMissingNode() && !genres.isNull()) {
            if (!genres.isArray() || genres.size() > 50) throw invalid();
            for (var genre : genres) {
                if (!genre.isTextual() || genre.asText().length() > 100) throw invalid();
                values.add(genre.asText());
            }
        }
        String gender = optional(body, "gender", 1), age = optional(body, "age", 20);
        String occupation = optional(body, "occupation", 100), zip = optional(body, "zip_code", 10);
        try {
            return db.query("""
                insert into users(email,username,hashed_password,is_active,is_superuser,
                    gender,age,occupation,zip_code,preferred_genres,created_at)
                values (?,?,?,1,0,?,?,?,?,?,now())
                returning user_id,email,username,is_superuser,created_at
                """, ps -> {
                    ps.setString(1,email); ps.setString(2,email); ps.setString(3,bcrypt.encode(password));
                    ps.setString(4,gender); ps.setString(5,age); ps.setString(6,occupation); ps.setString(7,zip);
                    ps.setArray(8,ps.getConnection().createArrayOf("varchar", values.toArray()));
                }, (rs,n) -> Map.of("user_id",rs.getInt(1),"email",rs.getString(2),"username",rs.getString(3),
                    "is_superuser",rs.getInt(4),"created_at",rs.getTimestamp(5).toInstant(),
                    "preferred_genres",values)).getFirst();
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Email already registered");
        }
    }

    private static String required(JsonNode body, String field, int maxBytes) {
        String value = optional(body,field,maxBytes);
        if (value == null || value.isBlank()) throw invalid();
        return value;
    }

    private static String optional(JsonNode body, String field, int maxBytes) {
        var node = body.path(field);
        if (node.isNull() || node.isMissingNode()) return null;
        if (!node.isTextual() || node.textValue().getBytes(StandardCharsets.UTF_8).length > maxBytes) throw invalid();
        return node.textValue();
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid account details");
    }

    @ExceptionHandler(ResponseStatusException.class)
    org.springframework.http.ResponseEntity<?> error(ResponseStatusException e) {
        return org.springframework.http.ResponseEntity.status(e.getStatusCode()).body(Map.of("detail",e.getReason()));
    }
}
