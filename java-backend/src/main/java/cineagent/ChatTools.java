package cineagent;

import java.util.HashSet;
import java.util.function.BiFunction;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

final class ChatTools {
    record Outcome(ObjectNode result,ObjectNode state,boolean usedModel) {}

    static Outcome run(ObjectMapper json, ObjectNode state, ObjectNode payload,
                       BiFunction<String,ObjectNode,JsonNode> bridge) {
        var trace=json.createArrayNode();
        var messages=json.createArrayNode();
        messages.add(json.createObjectNode().put("role","system").put("content",
            "Call recommend_movies with catalog constraints. Preserve all server constraints. "
            +"Do not invent movie IDs or attributes. Call finish after recommendation. Context: "+payload));
        messages.add(json.createObjectNode().put("role","user").put("content",payload.path("query").asText()));
        var working=state.deepCopy();
        ObjectNode result=null;
        int count=0;
        var previous=new HashSet<String>();
        try {
            boolean finished=false;
            for(int step=1;step<=2&&!finished;step++){
                var invocation=json.createObjectNode().put("request_id",payload.path("request_id").asText());
                invocation.set("messages",messages);
                invocation.set("state",state);
                JsonNode provider=bridge.apply("/api/chat/provider-step",invocation);
                JsonNode response=provider.path("response");
                JsonNode reply=response.path("choices").path(0).path("message");
                JsonNode calls=reply.path("tool_calls");
                if(!calls.isArray()||calls.isEmpty())throw new IllegalArgumentException("Missing tool calls");
                trace.add(json.createObjectNode().put("tool","llm").put("step",step)
                    .put("provider_request_id",provider.path("request_id").asText()).set("usage",response.path("usage")));
                var assistant=json.createObjectNode().put("role","assistant");
                assistant.set("content",reply.path("content"));
                assistant.set("tool_calls",calls);
                messages.add(assistant);
                for(var call:calls){
                    if(++count>6)throw new IllegalArgumentException("Tool limit");
                    var function=call.path("function");
                    String name=function.path("name").asText();
                    JsonNode args=json.readTree(function.path("arguments").asText());
                    if(!args.isObject()||!previous.add(name+args))throw new IllegalArgumentException("Invalid or repeated tool");
                    JsonNode output;
                    switch(name){
                        case "recommend_movies" -> {
                            var validation=json.createObjectNode();
                            validation.set("arguments",args);
                            validation.set("authoritative",state);
                            validation.set("current",working);
                            working=(ObjectNode)bridge.apply("/api/chat/tool-constraints",validation).path("state");
                            payload.set("state",working);
                            result=(ObjectNode)bridge.apply("/api/chat/compute",payload);
                            var summary=json.createObjectNode();
                            for(String field:new String[]{"items","eligible_count","warnings"})summary.set(field,result.path(field));
                            output=summary;
                        }
                        case "movie_details" -> {
                            var request=json.createObjectNode();
                            request.set("arguments",args);
                            output=bridge.apply("/api/chat/tool-details",request);
                        }
                        case "finish" -> {
                            if(result==null||!args.isEmpty())throw new IllegalArgumentException("Invalid finish");
                            finished=true;
                            output=json.createObjectNode().put("finished",true);
                        }
                        default -> throw new IllegalArgumentException("Unknown tool");
                    }
                    trace.add(json.createObjectNode().put("tool",name).put("step",step).put("ok",true));
                    messages.add(json.createObjectNode().put("role","tool").put("tool_call_id",call.path("id").asText())
                        .put("content",output.toString()));
                }
            }
            if(result==null)throw new IllegalArgumentException("No recommendation");
            trace.addAll(result.withArrayProperty("trace"));
            result.set("trace",trace);
            return new Outcome(result,working,true);
        }catch(Exception error){
            payload.set("state",working);
            result=(ObjectNode)bridge.apply("/api/chat/compute",payload);
            result.withArrayProperty("degradation").add("llm:"+error.getClass().getSimpleName()+":offline_recommendation");
            trace.addAll(result.withArrayProperty("trace"));
            result.set("trace",trace);
            return new Outcome(result,working,false);
        }
    }

    private ChatTools(){}
}
