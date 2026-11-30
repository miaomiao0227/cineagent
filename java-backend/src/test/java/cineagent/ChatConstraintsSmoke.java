package cineagent;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;

public final class ChatConstraintsSmoke {
    public static void main(String[] args) {
        var parser = new ChatConstraints();
        var previous = JsonNodeFactory.instance.objectNode();
        var first = parser.parse("想看悬疑，不要恐怖，最多一小时三十分钟", previous, 1);
        require(first.state().path("include_genres").toString().contains("Mystery"));
        require(first.state().path("exclude_genres").toString().contains("Horror"));
        require(first.state().path("max_runtime").asInt() == 90);
        require(previous.isEmpty());
        first.state().putArray("last_results").add(318);
        var second = parser.parse("第一部看过，换一部", first.state(), 2);
        require(second.feedback().path("movie_id").asInt() == 318);
        require(second.state().path("exclude_ids").path(0).asInt() == 318);
        require(parser.parse("想看恐怖", first.state(), 2).clarification());
        require(parser.parse("纠正，改成恐怖", first.state(), 2).state().path("exclude_genres").isEmpty());
        require(parser.parse("记住，我以后不要喜剧", previous, 1).memory().size() == 1);
        require(parser.parse("至少两小时，最多九十分钟", previous, 1).clarification());
        System.out.println("10 Java constraint parser assertions passed");
    }

    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("Constraint parser invariant failed");
    }
}
