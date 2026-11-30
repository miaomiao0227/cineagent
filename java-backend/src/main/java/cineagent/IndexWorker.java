package cineagent;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name="cineagent.java-worker",havingValue="true")
class IndexWorker {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final URI bulkUrl;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    IndexWorker(JdbcTemplate db,ObjectMapper json,@Value("${cineagent.search-url:http://elasticsearch:9200}") String search) {
        this.db=db;this.json=json;this.bulkUrl=URI.create(search+"/_bulk?refresh=wait_for");
    }

    @Scheduled(fixedDelay=2000)
    void tick() {
        db.update("""
            update background_jobs set state='failed', error_class='AttemptLimit',updated_at=now()
            where attempts>=3 and state='running' and lease_until<=now()
            """);
        String claim=UUID.randomUUID().toString();
        var rows=db.queryForList("""
            with candidate as (
              select id from background_jobs
              where attempts<3 and ((state in ('queued','dispatched') and next_run<=now())
                or (state='running' and lease_until<=now()))
              order by next_run,id for update skip locked limit 1
            )
            update background_jobs j set state='running', attempts=j.attempts+1,
                claim=?,lease_until=now()+interval '75 seconds',updated_at=now()
            from candidate where j.id=candidate.id returning j.id,j.payload,j.attempts
            """,claim);
        if(rows.isEmpty())return;
        var row=rows.getFirst();
        var id=row.get("id");
        int attempts=((Number)row.get("attempts")).intValue();
        try {
            int count=index(row.get("payload").toString());
            db.update("""
                update background_jobs set state='succeeded',result=cast(? as jsonb),error_class=null,
                    lease_until=null,updated_at=now() where id=? and claim=?
                """,json.writeValueAsString(Map.of("index","movies","indexed_count",count)),id,claim);
        } catch(Exception error) {
            if(error instanceof InterruptedException)Thread.currentThread().interrupt();
            db.update("""
                update background_jobs set state=?,error_class=?,lease_until=null,updated_at=now(),
                    next_run=now()+make_interval(secs=>?) where id=? and claim=?
                """,attempts>=3?"failed":"queued",error.getClass().getSimpleName(),1<<attempts,id,claim);
        }
    }

    private int index(String payload) throws Exception {
        var ids=json.readTree(payload).path("movie_ids");
        var body=new StringBuilder();
        for(var id:ids) {
            var doc=db.queryForMap("""
                select movie_id,title,year,to_json(genres)::text as genres,description,imdb_id,avg_rating,
                    imdb_rating,rating_count,imdb_votes,runtime_minutes,title_type from movies where movie_id=?
                """,id.intValue());
            if(doc.get("genres")!=null)doc.put("genres",json.readTree(doc.get("genres").toString()));
            body.append(json.writeValueAsString(Map.of("index",Map.of("_index","movies","_id",id.asText())))).append('\n');
            body.append(json.writeValueAsString(doc)).append('\n');
        }
        var request=HttpRequest.newBuilder(bulkUrl).timeout(Duration.ofSeconds(8))
            .header("Content-Type","application/x-ndjson").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        var response=client.send(request,HttpResponse.BodyHandlers.ofString());
        if(response.statusCode()!=200 || json.readTree(response.body()).path("errors").asBoolean(true))
            throw new java.io.IOException("Bulk index failed");
        return ids.size();
    }
}
