package cineagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.concurrent.atomic.AtomicInteger;

public final class ChatToolsSmoke {
    public static void main(String[] args) {
        var json=new ObjectMapper();
        var calls=new AtomicInteger();
        var payload=json.createObjectNode().put("query","想看悬疑").put("request_id","fixture");
        var initial=json.createObjectNode().put("max_runtime",120);
        var result=ChatTools.run(json,initial,payload,(route,body)->switch(route){
            case "/api/chat/provider-step" -> {
                int step=calls.incrementAndGet();
                var tool=json.createObjectNode().put("id","call-"+step).put("type","function");
                tool.putObject("function").put("name",step==1?"recommend_movies":"finish").put("arguments","{}");
                var provider=json.createObjectNode().put("request_id","fixture-"+step);
                provider.putObject("response").putArray("choices").addObject().putObject("message")
                    .putArray("tool_calls").add(tool);
                yield provider;
            }
            case "/api/chat/tool-constraints" -> json.createObjectNode().set("state",initial.deepCopy());
            case "/api/chat/compute" -> computed(json);
            default -> throw new AssertionError(route);
        });
        if(!result.usedModel()||calls.get()!=2||result.result().path("items").size()!=1
                ||result.state().path("max_runtime").asInt()!=120)throw new AssertionError("Tool loop");
        var fallback=ChatTools.run(json,initial,payload,(route,body)->{
            if(route.endsWith("provider-step"))throw new IllegalStateException("simulated outage");
            return computed(json);
        });
        if(fallback.usedModel()||fallback.result().path("degradation").size()!=1)throw new AssertionError("Fallback");
        System.out.println("Java tool loop and provider outage fallback passed with simulated responses");
    }

    private static ObjectNode computed(ObjectMapper json){
        var result=json.createObjectNode().put("eligible_count",1);
        result.putArray("items").addObject().put("movie_id",318);
        result.putArray("warnings");
        return result;
    }
}
