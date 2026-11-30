package cineagent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class Identity {
    private final byte[] key;
    private final ObjectMapper json;
    private final JdbcTemplate db;

    Identity(@Value("${cineagent.jwt-secret}") String secret, ObjectMapper json, JdbcTemplate db) {
        if (secret.isBlank()) throw new IllegalArgumentException("JWT secret is required");
        this.key = secret.getBytes(StandardCharsets.UTF_8);
        this.json = json;
        this.db = db;
    }

    String issue(int userId) {
        try {
            var encoder = Base64.getUrlEncoder().withoutPadding();
            String header = encoder.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            String payload = encoder.encodeToString(json.writeValueAsBytes(java.util.Map.of(
                "sub", Integer.toString(userId), "exp", Instant.now().plusSeconds(604800).getEpochSecond())));
            String unsigned = header + "." + payload;
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return unsigned + "." + encoder.encodeToString(mac.doFinal(unsigned.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException("Token signing failed", e);
        }
    }


    int owner(String authorization) {
        int id;
        try {
            if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 8192) {
                throw new IllegalArgumentException();
            }
            String[] parts = authorization.substring(7).split("\\.", -1);
            if (parts.length != 3) throw new IllegalArgumentException();
            var decoder = Base64.getUrlDecoder();
            var header = json.readTree(decoder.decode(parts[0]));
            if (!"HS256".equals(header.path("alg").asText())) throw new IllegalArgumentException();
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] tag = mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!MessageDigest.isEqual(tag, decoder.decode(parts[2]))) throw new IllegalArgumentException();
            var claims = json.readTree(decoder.decode(parts[1]));
            var exp = claims.path("exp");
            if (!exp.isIntegralNumber() || exp.asLong() <= Instant.now().getEpochSecond()
                    || claims.has("kind") || !claims.path("sub").isTextual()) throw new IllegalArgumentException();
            id = Integer.parseInt(claims.path("sub").asText());
        } catch (Exception error) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or expired credentials");
        }
        var users = db.queryForList("select is_active from users where user_id=?", Integer.class, id);
        if (users.isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unknown account");
        if (!Integer.valueOf(1).equals(users.getFirst())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Inactive account");
        }
        return id;
    }
}

