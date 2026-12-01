package ssatr.tracker;

import com.google.gson.Gson;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

public class CtpApiClient {
    private final String baseUrl;
    private final String apiKey;
    private final HttpClient http;
    private final Gson gson = new Gson();

    public CtpApiClient(Config config) {
        this.baseUrl = config.apiUrl;
        this.apiKey = config.apiKey;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public List<LineSummary> getLines() throws Exception {
        String body = get("/api/lines");
        LinesResponse resp = gson.fromJson(body, LinesResponse.class);
        return resp.lines;
    }

    public LineDetails getLineDetails(int routeId) throws Exception {
        String body = get("/api/line?route_id=" + routeId);
        return gson.fromJson(body, LineDetails.class);
    }

    private String get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("X-API-Key", apiKey)
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();

        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new RuntimeException("Eroare API " + response.statusCode() + " pentru " + path + ": " + response.body());
        }
        return response.body();
    }

    // Modele JSON
    public static class LinesResponse {
        public List<LineSummary> lines;
    }

    public static class LineSummary {
        public int route_id;
        public String line;
        public String name;
        public String type;
    }

    public static class LineDetails {
        public int route_id;
        public String line;
        public List<Direction> directions;
    }

    public static class Direction {
        public String trip_id;
        public int direction_id;
        public String headsign;
        public List<Stop> stops;
    }

    public static class Stop {
        public int id;
        public String name;
        public double lat;
        public double lon;
    }
}