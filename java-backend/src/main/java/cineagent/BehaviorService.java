package cineagent;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class BehaviorService {
    record State(int movie_id, boolean favorite, boolean seen, Integer rating, OffsetDateTime updated_at) {}
    record Change(Boolean favorite, Boolean seen, boolean ratingProvided, Integer rating) {}
    record Mutation(int movie_id, boolean favorite, boolean seen, Integer rating,
                    OffsetDateTime updated_at, int behavior_version) {}
    private final JdbcTemplate db;

    BehaviorService(JdbcTemplate db) { this.db = db; }

    State read(int user, int movie) {
        if (!Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from movies where movie_id=?)", Boolean.class, movie))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Movie not found");
        }
        List<State> rows = db.query("""
            select favorite, seen, rating, updated_at from online_behaviors
            where user_id=? and movie_id=?
            """, (rs, n) -> new State(movie, rs.getBoolean(1), rs.getBoolean(2),
                rs.getObject(3, Integer.class), rs.getObject(4, OffsetDateTime.class)), user, movie);
        return rows.isEmpty() ? new State(movie, false, false, null, null) : rows.getFirst();
    }

    @Transactional
    public Mutation write(int user, int movie, Change change) {
        db.update("""
            insert into online_behavior_versions(user_id,version) values (?,0)
            on conflict (user_id) do nothing
            """, user);
        int version = db.queryForObject("""
            select version from online_behavior_versions where user_id=? for update
            """, Integer.class, user);
        State previous = read(user, movie);
        boolean favorite = change.favorite == null ? previous.favorite : change.favorite;
        boolean seen = change.seen == null ? previous.seen : change.seen;
        Integer rating = change.ratingProvided ? change.rating : previous.rating;
        if (previous.updated_at == null || favorite != previous.favorite || seen != previous.seen
                || !Objects.equals(rating, previous.rating)) {
            db.update("""
                insert into online_behaviors(user_id,movie_id,favorite,seen,rating,updated_at)
                values (?,?,?,?,?,clock_timestamp())
                on conflict (user_id,movie_id) do update set favorite=excluded.favorite,
                seen=excluded.seen,rating=excluded.rating,updated_at=excluded.updated_at
                """, user, movie, favorite, seen, rating);
            version = db.queryForObject("""
                update online_behavior_versions set version=version+1 where user_id=? returning version
                """, Integer.class, user);
            previous = read(user, movie);
        }
        return new Mutation(movie, favorite, seen, rating, previous.updated_at, version);
    }

    Map<String, Object> list(int user, int page, int size, String kind) {
        String condition = switch (kind) {
            case "all" -> "";
            case "favorite" -> " and b.favorite";
            case "seen" -> " and b.seen";
            case "rated" -> " and b.rating is not null";
            default -> throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid kind");
        };
        String where = " where b.user_id=?" + condition;
        return Map.of("items", db.queryForList("""
            select b.movie_id,b.favorite,b.seen,b.rating,b.updated_at,m.title
            from online_behaviors b join movies m on m.movie_id=b.movie_id
            """ + where + " order by b.updated_at desc,b.movie_id desc limit ? offset ?",
            user, size, (page - 1L) * size),
            "total", db.queryForObject("select count(*) from online_behaviors b" + where, Long.class, user),
            "page", page, "page_size", size);
    }
}
