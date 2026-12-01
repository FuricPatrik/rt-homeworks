package ssatr.tracker;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

public class Config {
    public static final String STUDENT = "furic-patrik";
    public static final String MQTT_BROKER = "tcp://control.aut.utcluj.ro:11188";
    public static final String MQTT_TOPIC_COMMANDS = "ssatr/" + STUDENT + "/tracker/commands";
    public static final String MQTT_TOPIC_EVENTS = "ssatr/" + STUDENT + "/tracker/events";
    public static final String RABBIT_EXCHANGE = "cluj.vehicles";

    public final String apiUrl;
    public final String apiKey;
    public final String rabbitHost;
    public final int rabbitPort;
    public final String rabbitUser;
    public final String rabbitPass;

    private Config(Properties props) {
        this.apiUrl = get(props, "API_URL", "https://control.aut.utcluj.ro/publictransport");
        this.apiKey = getRequired(props, "API_KEY");
        this.rabbitHost = get(props, "RABBIT_HOST", "control.aut.utcluj.ro");
        this.rabbitPort = Integer.parseInt(get(props, "RABBIT_PORT", "11156"));
        this.rabbitUser = getRequired(props, "RABBIT_USER");
        this.rabbitPass = getRequired(props, "RABBIT_PASS");
    }

    public static Config load() throws IOException {
        Properties props = new Properties();
        try (InputStream in = new FileInputStream("secrets.properties")) {
            props.load(in);
        } catch (IOException e) {
            System.out.println("[config] Nu am găsit secrets.properties, încerc variabilele de mediu...");
        }
        return new Config(props);
    }

    private static String get(Properties props, String key, String defaultVal) {
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) return env;
        String val = props.getProperty(key);
        return (val != null && !val.isBlank()) ? val.trim() : defaultVal;
    }

    private static String getRequired(Properties props, String key) {
        String val = get(props, key, null);
        if (val == null) {
            throw new IllegalStateException("Lipsește setarea obligatorie: " + key);
        }
        return val;
    }
}