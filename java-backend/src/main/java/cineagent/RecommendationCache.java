package cineagent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@Service
class RecommendationCache {
    private final StringRedisTemplate redis;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ReentrantLock[] locks = new ReentrantLock[64];

    RecommendationCache(StringRedisTemplate redis, JdbcTemplate db, ObjectMapper json) {
        this.redis=redis; this.db=db; this.json=json;
        for (int i=0;i<locks.length;i++) locks[i]=new ReentrantLock();
    }

    private int version(int uid) {
        return db.queryForObject("select coalesce((select version from online_behavior_versions where user_id=?),0)", Integer.class, uid);
    }

    ObjectNode get(int uid,int limit,String q,java.util.function.Supplier<ObjectNode> compute) {
        int version=version(uid);
        String key="ca:java:rec:v1:"+uid+":"+version+":"+limit+":"+digest(q);
        var hit=read(key,version);
        if(hit!=null)return hit;
        var lock=locks[Math.floorMod(key.hashCode(),locks.length)];
        try {
            if(!lock.tryLock(600,TimeUnit.MILLISECONDS))
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Recommendation in progress");
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Recommendation interrupted");
        }
        try {
            hit=read(key,version);
            if(hit!=null)return hit;
            var result=compute.get();
            result.put("cache_status","miss");
            if(result.path("behavior_version").asInt(-1)==version && version(uid)==version
                    && result.path("degradation").isEmpty() && result.path("items").isArray()){
                try {redis.opsForValue().set(key,result.toString(),Duration.ofSeconds(120));}
                catch(DataAccessException e){result.put("cache_status","unavailable");}
            }
            return result;
        } finally {lock.unlock();}
    }

    private ObjectNode read(String key,int version) {
        try {
            String raw=redis.opsForValue().get(key);
            if(raw!=null && json.readTree(raw) instanceof ObjectNode object
                    && object.path("behavior_version").asInt(-1)==version && object.path("items").isArray()){
                return object.put("cache_status","hit");
            }
        } catch(DataAccessException | java.io.IOException ignored) {
            // Redis is optional. Continue to the model service.
        }
        return null;
    }

    private static String digest(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
}
