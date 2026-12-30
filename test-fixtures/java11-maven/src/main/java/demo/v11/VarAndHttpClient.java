package demo.v11;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

public class VarAndHttpClient {

    public HttpRequest buildRequest(String endpoint, int timeoutSeconds) {
        var client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutSeconds))
                .build();
        var uri = URI.create(endpoint);
        var request = HttpRequest.newBuilder(uri)
                .GET()
                .header("Accept", "application/json")
                .build();
        if (client.version() == HttpClient.Version.HTTP_2) {
            return request;
        }
        return request;
    }

    public List<String> cleanLines(String rawText) {
        var lines = rawText.lines()
                .map(String::strip)
                .filter(s -> !s.isBlank())
                .collect(Collectors.toList());
        BiFunction<String, String, String> joiner = (@Deprecated var left, var right) -> left + ":" + right;
        var summary = joiner.apply("count", String.valueOf(lines.size()));
        var metadata = Map.of("summary", summary);
        return List.of(metadata.get("summary"));
    }

    public static void main(String[] args) {
        var demo = new VarAndHttpClient();
        var req = demo.buildRequest("https://example.com", 5);
        var out = demo.cleanLines(" alpha \n\n beta ");
        System.out.println(req.uri() + "|" + out);
    }
}
