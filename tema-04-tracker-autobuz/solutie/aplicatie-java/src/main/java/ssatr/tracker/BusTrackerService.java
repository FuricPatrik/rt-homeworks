package ssatr.tracker;

import com.google.gson.Gson;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import org.eclipse.paho.client.mqttv3.*;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

public class BusTrackerService implements AutoCloseable {
    private static final long VEHICLE_EXPIRE_MS = 90_000; // ignorăm vehicule fără date de > 90s

    private final Config config;
    private final Gson gson = new Gson();

    private Connection rabbitConnection;
    private Channel rabbitChannel;
    private MqttClient mqttClient;
    private ScheduledExecutorService scheduler;

    // Ținta curentă aleasă de utilizator
    private volatile int targetRouteId = -1;
    private volatile String targetTripId = null;
    private volatile String targetLineName = "";
    private volatile CtpApiClient.Stop targetStop = null;
    private volatile boolean trackingActive = false;

    private final Map<Integer, TrackedVehicle> vehicles = new ConcurrentHashMap<>();
    private String lastPrintedSummary = "";

    public BusTrackerService(Config config) {
        this.config = config;
    }

    public void start() throws Exception {
        connectMqtt();
        connectRabbit();

        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleAtFixedRate(this::evaluateAndPublish, 2, 3, TimeUnit.SECONDS);
    }

    public void startTracking(int routeId, String lineName, String tripId, CtpApiClient.Stop stop) {
        this.vehicles.clear();
        this.targetRouteId = routeId;
        this.targetLineName = lineName;
        this.targetTripId = tripId;
        this.targetStop = stop;
        this.trackingActive = true;
        this.lastPrintedSummary = "";

        System.out.printf("%n[tracker] Urmăresc linia %s (route_id=%d, sens=%s) -> stația \"%s\"%n",
                lineName, routeId, tripId, stop.name);
        System.out.println("[tracker] Aștept poziții din RabbitMQ (până la ~20-30s pentru primul ciclu)...");
        publishMqtt("STATE;NO_DATA;-1;" + lineName);
    }

    public void stopTracking() {
        this.trackingActive = false;
        publishMqtt("STOP");
    }

    private void connectMqtt() throws MqttException {
        String clientId = "tracker-java-" + UUID.randomUUID().toString().substring(0, 8);
        mqttClient = new MqttClient(Config.MQTT_BROKER, clientId);
        MqttConnectOptions opts = new MqttConnectOptions();
        opts.setAutomaticReconnect(true);
        opts.setCleanSession(true);

        mqttClient.setCallback(new MqttCallback() {
            @Override
            public void connectionLost(Throwable cause) {
                System.err.println("[mqtt] Conexiune pierdută: " + cause.getMessage());
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                String payload = new String(message.getPayload(), StandardCharsets.UTF_8).trim();
                handleEspEvent(payload);
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {}
        });

        mqttClient.connect(opts);
        mqttClient.subscribe(Config.MQTT_TOPIC_EVENTS, 1);
        System.out.println("[mqtt] Conectat la " + Config.MQTT_BROKER + ", abonat la " + Config.MQTT_TOPIC_EVENTS);
    }

    private void connectRabbit() throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(config.rabbitHost);
        factory.setPort(config.rabbitPort);
        factory.setUsername(config.rabbitUser);
        factory.setPassword(config.rabbitPass);
        factory.setAutomaticRecoveryEnabled(true);

        rabbitConnection = factory.newConnection();
        rabbitChannel = rabbitConnection.createChannel();

        rabbitChannel.exchangeDeclare(Config.RABBIT_EXCHANGE, "fanout");
        String queueName = rabbitChannel.queueDeclare().getQueue();
        rabbitChannel.queueBind(queueName, Config.RABBIT_EXCHANGE, "");

        rabbitChannel.basicConsume(queueName, true, (tag, delivery) -> {
            String json = new String(delivery.getBody(), StandardCharsets.UTF_8);
            onVehicleMessage(json);
        }, tag -> {});

        System.out.println("[rabbit] Conectat la " + config.rabbitHost + ":" + config.rabbitPort +
                ", coada proprie: " + queueName);
    }

    private void onVehicleMessage(String json) {
        if (!trackingActive) return;

        try {
            VehicleMsg v = gson.fromJson(json, VehicleMsg.class);
            if (v == null || v.id == null || v.route_id == null || v.lat == null || v.lon == null) {
                return;
            }
            if (v.route_id != targetRouteId) {
                return;
            }
            // Dacă vehiculul raportează trip_id și nu coincide cu sensul ales, îl ignorăm.
            // Dacă trip_id lipsește (imperfecțiune a datelor reale), îl păstrăm ca fallback.
            if (v.trip_id != null && !v.trip_id.isBlank() && targetTripId != null && !v.trip_id.equals(targetTripId)) {
                return;
            }
            vehicles.put(v.id, new TrackedVehicle(v, System.currentTimeMillis()));
        } catch (Exception ignored) {
            // Ignorăm mesajele JSON malformate
        }
    }

    private void evaluateAndPublish() {
        if (!trackingActive || targetStop == null) return;

        long now = System.currentTimeMillis();
        vehicles.entrySet().removeIf(e -> now - e.getValue().receivedAtMs > VEHICLE_EXPIRE_MS);

        TrackedVehicle closest = null;
        double minDistance = Double.MAX_VALUE;

        for (TrackedVehicle tv : vehicles.values()) {
            double dist = haversineMeters(tv.msg.lat, tv.msg.lon, targetStop.lat, targetStop.lon);
            if (dist < minDistance) {
                minDistance = dist;
                closest = tv;
            }
        }

        if (closest == null) {
            String summary = "[tracker] Niciun vehicul activ detectat încă pe linia " + targetLineName;
            if (!summary.equals(lastPrintedSummary)) {
                System.out.println(summary);
                lastPrintedSummary = summary;
            }
            publishMqtt("STATE;NO_DATA;-1;" + targetLineName);
            return;
        }

        int distMeters = (int) Math.round(minDistance);
        String zone = computeZone(distMeters);
        String payload = String.format("STATE;%s;%d;%s", zone, distMeters, targetLineName);
        publishMqtt(payload);

        String label = closest.msg.label != null ? closest.msg.label : String.valueOf(closest.msg.id);
        String summary = String.format("[tracker] Linia %s (#%s) -> %d m de \"%s\" | Zonă: %s",
                targetLineName, label, distMeters, targetStop.name, zone);
        if (!summary.equals(lastPrintedSummary)) {
            System.out.println(summary);
            lastPrintedSummary = summary;
        }
    }

    private void handleEspEvent(String payload) {
        if (payload.startsWith("BOARDED;")) {
            trackingActive = false;
            System.out.println("\n========================================================");
            System.out.println("[ESP32] Confirmare primită (buton BOOT): AI URCAT ÎN AUTOBUZ!");
            System.out.println("        Mesaj brut: " + payload);
            System.out.println("        Urmărirea s-a oprit. Tastează 'new' pentru altă linie sau 'exit'.");
            System.out.println("========================================================\n");
        } else {
            System.out.println("[ESP32] Eveniment: " + payload);
        }
    }

    private void publishMqtt(String payload) {
        try {
            if (mqttClient != null && mqttClient.isConnected()) {
                MqttMessage msg = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
                msg.setQos(0);
                mqttClient.publish(Config.MQTT_TOPIC_COMMANDS, msg);
            }
        } catch (MqttException e) {
            System.err.println("[mqtt] Eroare la publicare: " + e.getMessage());
        }
    }

    private static String computeZone(int distMeters) {
        if (distMeters <= 80) return "AT_STOP";
        if (distMeters <= 300) return "ARRIVING";
        if (distMeters <= 1000) return "APPROACHING";
        return "FAR";
    }

    private static double haversineMeters(double lat1, double lon1, double lat2, double lon2) {
        final double R = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return R * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    @Override
    public void close() {
        if (scheduler != null) scheduler.shutdownNow();
        try {
            stopTracking();
            if (mqttClient != null && mqttClient.isConnected()) mqttClient.disconnect();
            if (mqttClient != null) mqttClient.close();
        } catch (Exception ignored) {}
        try {
            if (rabbitChannel != null && rabbitChannel.isOpen()) rabbitChannel.close();
            if (rabbitConnection != null && rabbitConnection.isOpen()) rabbitConnection.close();
        } catch (Exception ignored) {}
    }

    private static class VehicleMsg {
        Integer id;
        String label;
        Integer route_id;
        String trip_id;
        Double lat;
        Double lon;
        Double speed;
        String timestamp;
    }

    private record TrackedVehicle(VehicleMsg msg, long receivedAtMs) {}
}