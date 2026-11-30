package cineagent;

import java.util.*;
import java.util.regex.Pattern;
import com.fasterxml.jackson.databind.node.*;
import org.springframework.stereotype.Component;

/** Deterministic constraint extraction used before a recommendation tool call. */
@Component
final class ChatConstraints {
    private static final JsonNodeFactory JSON=JsonNodeFactory.instance;
    private static final Map<String,String> GENRES=Map.ofEntries(
        Map.entry("悬疑","Mystery"),Map.entry("恐怖","Horror"),Map.entry("惊悚","Thriller"),
        Map.entry("喜剧","Comedy"),Map.entry("动作","Action"),Map.entry("爱情","Romance"),
        Map.entry("科幻","Sci-Fi"),Map.entry("剧情","Drama"),Map.entry("动画","Animation"),
        Map.entry("犯罪","Crime"),Map.entry("冒险","Adventure"),Map.entry("战争","War"),
        Map.entry("纪录","Documentary"),Map.entry("儿童","Children's"),Map.entry("奇幻","Fantasy"),
        Map.entry("西部","Western"),Map.entry("音乐","Musical"),Map.entry("黑色电影","Film-Noir"));
    private static final Pattern CLAUSE=Pattern.compile("[^，,。；;！!？?]+");
    private static final Pattern NEGATIVE=Pattern.compile("不要|不看|别|不推荐|不喜欢|排除|避免|算了|without|exclude|not\\s");
    private static final Pattern CORRECTION=Pattern.compile("改成|改为|其实|纠正|现在|取消");
    private static final Pattern MEMORY=Pattern.compile("记住|以后|长期|一直");
    private static final Pattern REFERENCE=Pattern.compile("第([0-9一二两三四五六七八九十]+)[部个]");
    private static final String NUM="[0-9一二两三四五六七八九十]+";
    private static final Pattern DURATION=Pattern.compile(
        "("+NUM+")(?:个)?\\s*(小时|钟头|分钟|分)(?:\\s*("+NUM+")\\s*(?:分钟|分))?"
        +"|("+NUM+")(?:个)?半(?:小时|钟头)|半(?:小时|钟头)");

    record Parsed(ObjectNode state,ArrayNode memory,ObjectNode feedback,List<String> warnings,boolean clarification) {}

    Parsed parse(String text,ObjectNode previous,int turn) {
        if(text.isBlank() || text.length()>4000)throw new IllegalArgumentException("Invalid message");
        ObjectNode state=previous.deepCopy();
        if(text.matches("(?is).*?(重新开始|清空条件|reset constraints).*"))state=JSON.objectNode();
        var include=state.withArrayProperty("include_genres");
        var exclude=state.withArrayProperty("exclude_genres");
        var excludedIds=state.withArrayProperty("exclude_ids");
        var sources=state.withObjectProperty("sources");
        var memory=JSON.arrayNode();
        var warnings=new TreeSet<String>();
        if(text.contains("取消时长限制"))state.remove(List.of("min_runtime","max_runtime"));
        if(text.contains("取消导演限制"))state.remove("exclude_director_of");
        var clauses=CLAUSE.matcher(text);
        while(clauses.find()){
            String clause=clauses.group().toLowerCase(Locale.ROOT);
            boolean negative=NEGATIVE.matcher(clause).find();
            var found=new TreeSet<String>();
            GENRES.forEach((label,genre)->{
                if(clause.contains(label)||clause.contains(genre.toLowerCase(Locale.ROOT)))found.add(genre);
            });
            for(String genre:found){
                var selected=negative?exclude:include;
                var opposite=negative?include:exclude;
                String key=negative?"exclude_genres":"include_genres";
                var value=JSON.textNode(genre);
                for(int i=opposite.size()-1;i>=0;i--){
                    if(!opposite.get(i).equals(value))continue;
                    if(CORRECTION.matcher(clause).find())opposite.remove(i);
                    else warnings.add("类型条件冲突："+genre);
                }
                if(!java.util.stream.StreamSupport.stream(selected.spliterator(),false).anyMatch(value::equals))selected.add(value);
                var source=JSON.objectNode().put("turn",turn).put("start",clauses.start()).put("end",clauses.end());
                sources.set(key+":"+genre,source);
                if(MEMORY.matcher(clause).find()){
                    var proposal=source.deepCopy().put("key",key).put("value",genre).put("source_turn",turn);
                    proposal.remove("turn"); memory.add(proposal);
                }
            }
        }
        var runtime=DURATION.matcher(text);
        while(runtime.find()){
            int minutes=30;
            if(runtime.group(4)!=null)minutes=number(runtime.group(4))*60+30;
            else if(runtime.group(1)!=null){
                minutes=number(runtime.group(1))*(runtime.group(2).matches("小时|钟头")?60:1);
                if(runtime.group(3)!=null)minutes+=number(runtime.group(3));
            }
            String[] before=text.substring(0,runtime.start()).split("[，,。；;]",-1);
            String after=text.substring(runtime.end()).split("[，,。；;]",-1)[0];
            String key=before[before.length-1].matches(".*(至少|不少于|长于).*")||after.contains("以上")?"min_runtime":"max_runtime";
            state.put(key,minutes);
            sources.set(key,JSON.objectNode().put("turn",turn).put("start",runtime.start()).put("end",runtime.end()));
        }
        if(state.path("min_runtime").asInt(0)>state.path("max_runtime").asInt(100000))warnings.add("片长上下限冲突");
        if(text.matches("(?s).*(节奏快|烧脑|温暖|治愈).*"))warnings.add("库内没有经过验证的节奏或情绪标签，不能保证此条件");
        var reference=REFERENCE.matcher(text);
        int position=reference.find()?number(reference.group(1)):
            text.matches("(?s).*(最前面|排在首位|第一位|首部).*")?1:0;
        ObjectNode feedback=null;
        if(position>0 && text.matches("(?s).*(看过|换|类似|导演).*")){
            var movie=state.path("last_results").path(position-1);
            if(movie.isIntegralNumber()){
                state.set("similar_to",movie);
                if(text.matches("(?s).*(看过|换).*")&&!java.util.stream.StreamSupport.stream(excludedIds.spliterator(),false).anyMatch(movie::equals))excludedIds.add(movie);
                if(text.contains("看过"))feedback=JSON.objectNode().put("movie_id",movie.asInt()).put("kind","seen");
                if(text.matches("(?s).*(不要.*导演|不同.*导演|不.*同.*导演|导演.*别.*重复|导演.*不.*重复).*"))
                    state.set("exclude_director_of",movie);
            }else warnings.add("无法定位上一轮电影，请先获取推荐或指定有效序号");
        }
        return new Parsed(state,memory,feedback,List.copyOf(warnings),
            warnings.stream().anyMatch(w->w.contains("冲突")||w.contains("无法定位")));
    }

    private static int number(String input){
        if(input.matches("[0-9]+"))return new java.math.BigInteger(input).min(java.math.BigInteger.valueOf(10000)).intValue();
        String digits="零一二三四五六七八九";
        input=input.replace('两','二');
        int tens=input.indexOf('十');
        if(tens<0)return Math.max(0,digits.indexOf(input));
        return (tens==0?1:Math.max(0,digits.indexOf(input.charAt(0))))*10+
            (tens+1==input.length()?0:Math.max(0,digits.indexOf(input.charAt(tens+1))));
    }
}

