package cineagent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
class ChatController {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Identity identity;
    private final ChatConstraints parser;
    private final BehaviorService behavior;
    private final RestClient model;
    private final String bridgeSecret;

    ChatController(JdbcTemplate db,ObjectMapper json,Identity identity,ChatConstraints parser,
                   BehaviorService behavior,@Value("${cineagent.python-url:http://backend:8000}") String url,
                   @Value("${cineagent.jwt-secret}") String bridgeSecret) {
        this.db=db;this.json=json;this.identity=identity;this.parser=parser;this.behavior=behavior;this.bridgeSecret=bridgeSecret;
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(40));
        model=RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    @PostMapping("/api/chat/message")
    @Transactional(rollbackFor=Exception.class)
    public Object message(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody ObjectNode body)
            throws Exception {
        if(auth==null)throw error(HttpStatus.UNAUTHORIZED,"登录或访客凭证已失效");
        String mode=body.path("mode").asText("offline");

        if(!mode.equals("offline") && !mode.equals("deepseek"))throw error(HttpStatus.UNPROCESSABLE_ENTITY,"未知模式");
        long start=System.nanoTime();
        String requestId=uuid(body.path("request_id"));
        String message=body.path("message").asText("");
        if(!body.path("message").isTextual() || message.isBlank() || message.length()>4000)
            throw error(HttpStatus.UNPROCESSABLE_ENTITY,"消息必须为1至4000个字符");
        var principal=post("/api/chat/compute-identity",auth,json.createObjectNode());
        String owner=principal.path("owner").asText();
        int uid=principal.path("user_id").asInt();
        if(uid>0 && identity.owner(auth)!=uid)throw error(HttpStatus.UNAUTHORIZED,"凭证无效");

        db.query("select pg_advisory_xact_lock(hashtextextended(?,0))",rs->{},owner);
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(json.writeValueAsString(new java.util.TreeMap<>(json.convertValue(body,
                new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}))).getBytes(StandardCharsets.UTF_8)));
        var old=db.queryForList("select body_sha256,response::text from ca_requests where owner=? and request_id=?",owner,requestId);
        if(!old.isEmpty()){
            var record=old.getFirst();
            if(!digest.equals(record.get("body_sha256")))throw error(HttpStatus.CONFLICT,"请求 ID 已用于不同内容");
            return json.readTree(record.get("response").toString());
        }
        boolean existing=body.hasNonNull("conversation_id");
        String conversation=existing?uuid(body.path("conversation_id")):UUID.randomUUID().toString();
        var state=json.createObjectNode();
        if(existing){
            var rows=db.queryForList("select state::text from ca_conversations where id=? and owner=? for update",
                String.class,conversation,owner);
            if(rows.isEmpty())throw error(HttpStatus.NOT_FOUND,"会话不存在");
            state=(ObjectNode)json.readTree(rows.getFirst());
        }
        int turn=state.path("turn_count").asInt(0)+1;
        if(turn>100)throw error(HttpStatus.UNPROCESSABLE_ENTITY,"会话达到100轮");
        var parsed=parser.parse(message,state,turn);
        state=parsed.state();
        var originalExclusions=state.withArrayProperty("exclude_genres").deepCopy();
        var exclusions=state.withArrayProperty("exclude_ids");
        var ids=new java.util.TreeSet<Integer>();
        exclusions.forEach(x->ids.add(x.asInt()));
        ids.addAll(db.queryForList("select distinct movie_id from ca_feedback where owner=?",Integer.class,owner));
        exclusions.removeAll();ids.forEach(exclusions::add);
        var preferences=json.createArrayNode();
        if(body.path("use_memory").asBoolean(true)){
            for(var row:db.queryForList("""
                select key,value::text as value from ca_preferences
                where owner=? and status='active' and (expires_at is null or expires_at>now())
                """,owner)){
                String key=row.get("key").toString();
                var value=json.readTree(row.get("value").toString());
                preferences.add(json.createObjectNode().put("key",key).set("value",value));
                if(key.equals("exclude_genres") && !contains(state.withArrayProperty("include_genres"),value)
                        && !contains(state.withArrayProperty("exclude_genres"),value))
                    state.withArrayProperty("exclude_genres").add(value);
            }
        }

        ObjectNode result=json.createObjectNode();
        boolean usedModel=false;
        if(!parsed.clarification()){
            var payload=json.createObjectNode().put("query",message).put("request_id",requestId);
            payload.set("state",state);
            payload.set("preferences",preferences);
            if(mode.equals("deepseek")){
                var outcome=ChatTools.run(json,state,payload,(route,data)->post(route,auth,data));
                result=outcome.result();
                state=outcome.state();
                usedModel=outcome.usedModel();
            }else result=(ObjectNode)post("/api/chat/compute",auth,payload);
        }
        var items=result.withArrayProperty("items");
        var warnings=result.withArrayProperty("warnings");
        parsed.warnings().forEach(warnings::add);
        var constraints=state.deepCopy();
        constraints.remove(java.util.List.of("sources","last_results","turn_count"));
        state.set("exclude_genres",originalExclusions);
        var last=state.putArray("last_results");
        items.forEach(x->last.add(x.path("movie_id").asInt()));
        state.put("turn_count",turn);

        if(!existing)db.update("insert into ca_conversations(id,owner,state,created_at) values (?,?,cast(? as jsonb),now())",
            conversation,owner,state.toString());
        else db.update("update ca_conversations set state=cast(? as jsonb) where id=?",state.toString(),conversation);
        db.update("insert into ca_turns(id,conversation_id,owner,number,text,created_at) values (?,?,?,?,?,now())",
            UUID.randomUUID().toString(),conversation,owner,turn,message);

        int saved=0;
        if(!parsed.clarification()){
            for(var proposal:parsed.memory()){
                String key=proposal.path("key").asText();
                String value=proposal.path("value").toString();
                if(message.matches("(?s).*(纠正|改成|改为|其实).*"))
                    db.update("update ca_preferences set status='revoked' where owner=? and key<>? and value=cast(? as jsonb) and status='active'",
                        owner,key,value);
                saved+=db.update("""
                    insert into ca_preferences(id,owner,key,value,source_conversation,source_turn,scope,status,created_at)
                    select ?,?,?,cast(? as jsonb),?,?,'long_term','active',now()
                    where not exists(select 1 from ca_preferences where owner=? and key=? and value=cast(? as jsonb)
                      and status='active' and (expires_at is null or expires_at>now()))
                    """,UUID.randomUUID().toString(),owner,key,value,conversation,turn,owner,key,value);
            }
            if(parsed.feedback()!=null){
                int mid=parsed.feedback().path("movie_id").asInt();
                if(uid>0)behavior.write(uid,mid,new BehaviorService.Change(null,true,false,null));
                db.update("""
                    insert into ca_feedback(id,owner,request_id,movie_id,kind,source_conversation,source_turn,created_at)
                    values (?,?,?,?,'seen',?,?,now()) on conflict do nothing
                    """,UUID.randomUUID().toString(),owner,requestId,mid,conversation,turn);
            }
        }
        result.put("request_id",requestId).put("conversation_id",conversation).put("turn",turn)
            .put("mode",parsed.clarification()?"clarification":usedModel?"deepseek_tools":"offline_rules")
            .put("message",items.isEmpty()?"需要调整或澄清条件后再推荐。":"已根据库内信息筛选并排序。")
            .put("memory_proposals_saved",saved).put("elapsed_ms",(System.nanoTime()-start)/1e6);
        if(!result.has("eligible_count"))result.put("eligible_count",0);
        result.set("constraints",constraints);
        result.set("memory_used",preferences);
        result.set("versions",json.createObjectNode().put("agent",mode.equals("deepseek")?"java-tools-v1":"java-offline-v1").put("model","rec-v1"));
        var summary=json.createObjectNode().put("version","structured-v1").put("through_turn",turn);
        summary.set("constraints",constraints); summary.set("sources",state.path("sources"));summary.set("last_results",last);
        result.set("summary",summary);
        for(String field:java.util.List.of("trace","degradation","evidence_checks","relaxation_suggestions"))
            result.withArrayProperty(field);
        db.update("""
            insert into ca_requests(id,owner,request_id,body_sha256,response,created_at)
            values (?,?,?,?,cast(? as jsonb),now())
            """,UUID.randomUUID().toString(),owner,requestId,digest,result.toString());
        return result;
    }

    private String chatOwner(String auth){
        if(auth==null)throw error(HttpStatus.UNAUTHORIZED,"登录或访客凭证已失效");
        return post("/api/chat/compute-identity",auth,json.createObjectNode()).path("owner").asText();
    }

    @GetMapping("/api/chat/preferences")
    Object preferences(@RequestHeader(value="Authorization",required=false) String auth) throws Exception{
        var items=json.createArrayNode();
        for(var row:db.queryForList("""
            select id,key,value::text as value,scope,source_conversation,source_turn,created_at,expires_at
            from ca_preferences where owner=? and status='active' and
            (expires_at is null or expires_at>now()) order by created_at,id
            """,chatOwner(auth))){
            row.put("value",json.readTree(row.get("value").toString()));
            items.add(json.valueToTree(row));
        }
        return Map.of("items",items);
    }

    @PostMapping("/api/chat/preferences/{id}/revoke")
    @Transactional
    public Object revoke(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable UUID id){
        changePreference(chatOwner(auth),id.toString(),false);
        return Map.of("revoked",true);
    }

    @DeleteMapping("/api/chat/preferences/{id}")
    @Transactional
    public Object deletePreference(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable UUID id){
        changePreference(chatOwner(auth),id.toString(),true);
        return Map.of("deleted",true);
    }

    private void changePreference(String owner,String id,boolean delete){
        int count=db.update(delete?"delete from ca_preferences where id=? and owner=?":
            "update ca_preferences set status='revoked' where id=? and owner=?",id,owner);
        if(count==0)throw error(HttpStatus.NOT_FOUND,"偏好不存在");
        db.update("""
            insert into ca_preference_audit(id,owner,preference_id,action,request_id,created_at)
            values (?,?,?,?,?,now())
            """,UUID.randomUUID().toString(),owner,id,delete?"delete":"revoke",UUID.randomUUID().toString());
    }

    @PostMapping("/api/chat/feedback")
    @Transactional(rollbackFor=Exception.class)
    public Object feedback(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody ObjectNode body)
            throws Exception {
        if(auth==null)throw error(HttpStatus.UNAUTHORIZED,"登录或访客凭证已失效");
        var principal=post("/api/chat/compute-identity",auth,json.createObjectNode());
        String owner=principal.path("owner").asText();
        int uid=principal.path("user_id").asInt();
        String id=uuid(body.path("conversation_id")), request=uuid(body.path("request_id"));
        String kind=body.path("kind").asText();
        var movie=body.path("movie_id");
        if(!movie.isIntegralNumber()||!movie.canConvertToInt()||!(kind.equals("seen")||kind.equals("dislike")))
            throw error(HttpStatus.UNPROCESSABLE_ENTITY,"反馈无效");
        var rows=db.queryForList("select state::text from ca_conversations where id=? and owner=? for update",
            String.class,id,owner);
        if(rows.isEmpty())throw error(HttpStatus.NOT_FOUND,"会话不存在");
        var state=json.readTree(rows.getFirst());
        if(!(state.path("last_results") instanceof com.fasterxml.jackson.databind.node.ArrayNode last)||!contains(last,movie))
            throw error(HttpStatus.UNPROCESSABLE_ENTITY,"只能反馈当前推荐中的电影");
        int count=db.update("""
            insert into ca_feedback(id,owner,request_id,movie_id,kind,source_conversation,source_turn,created_at)
            values (?,?,?,?,?,?,?,now()) on conflict do nothing
            """,UUID.randomUUID().toString(),owner,request,movie.asInt(),kind,id,state.path("turn_count").asInt());
        if(count>0 && uid>0 && kind.equals("seen"))behavior.write(uid,movie.asInt(),new BehaviorService.Change(null,true,false,null));
        return Map.of("saved",true,"replayed",count==0);
    }

    @DeleteMapping("/api/chat/conversations/{id}")
    @Transactional
    public Object deleteConversation(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable UUID id){
        String owner=chatOwner(auth), conversation=id.toString();
        if(db.update("delete from ca_conversations where id=? and owner=?",conversation,owner)==0)
            throw error(HttpStatus.NOT_FOUND,"会话不存在");
        db.update("delete from ca_turns where conversation_id=? and owner=?",conversation,owner);
        db.update("delete from ca_requests where owner=? and response->>'conversation_id'=?",owner,conversation);
        return Map.of("deleted",true);
    }

    private JsonNode post(String route,String auth,ObjectNode body) {
        try{
                        var request=model.post().uri(route).header(HttpHeaders.AUTHORIZATION,auth);
            if(!route.equals("/api/chat/message"))request.header("X-CineAgent-Bridge",bridgeSecret);
            return request
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(JsonNode.class);
        }catch(HttpClientErrorException ex){
            throw new ResponseStatusException(ex.getStatusCode(),"请求未通过校验");
        }catch(RestClientException ex){
            throw error(HttpStatus.SERVICE_UNAVAILABLE,"推荐服务暂不可用");
        }
    }

    private static boolean contains(com.fasterxml.jackson.databind.node.ArrayNode array,JsonNode value){
        for(var item:array)if(item.equals(value))return true;
        return false;
    }

    private static String uuid(JsonNode input) {
        try{return UUID.fromString(input.asText()).toString();}
        catch(IllegalArgumentException e){throw error(HttpStatus.UNPROCESSABLE_ENTITY,"无效的请求或会话 ID");}
    }

    private static ResponseStatusException error(HttpStatus status,String detail){
        return new ResponseStatusException(status,detail);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> handle(ResponseStatusException ex){
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("detail",ex.getReason()));
    }
}



