package ssatr.tracker;

import java.util.List;
import java.util.Scanner;

public class TrackerApp {
    public static void main(String[] args) {
        try {
            Config config = Config.load();
            CtpApiClient api = new CtpApiClient(config);

            System.out.println("=== Tracker personal de autobuz (CTP Cluj) ===");
            System.out.println("Încarc lista de linii din API...");
            List<CtpApiClient.LineSummary> allLines = api.getLines();
            System.out.println("S-au încărcat " + allLines.size() + " linii.\n");

            try (BusTrackerService service = new BusTrackerService(config);
                 Scanner scanner = new Scanner(System.in)) {

                service.start();

                while (true) {
                    selectAndTrack(api, service, allLines, scanner);

                    System.out.println("\nComenzi disponibile: 'new' (altă linie/stație), 'stop' (oprește), 'exit' (ieșire)");
                    while (true) {
                        String cmd = scanner.nextLine().trim().toLowerCase();
                        if (cmd.equals("new")) {
                            service.stopTracking();
                            break;
                        } else if (cmd.equals("stop")) {
                            service.stopTracking();
                            System.out.println("[app] Urmărire oprită. Scrie 'new' sau 'exit'.");
                        } else if (cmd.equals("exit")) {
                            System.out.println("[app] La revedere!");
                            return;
                        }
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("Eroare fatală: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private static void selectAndTrack(
            CtpApiClient api,
            BusTrackerService service,
            List<CtpApiClient.LineSummary> allLines,
            Scanner scanner) throws Exception {

        CtpApiClient.LineSummary chosenLine = null;
        while (chosenLine == null) {
            System.out.print("Introdu numărul liniei (ex: 24B, 25, 35, M26): ");
            String query = scanner.nextLine().trim();
            List<CtpApiClient.LineSummary> matches = allLines.stream()
                    .filter(l -> l.line != null && l.line.equalsIgnoreCase(query))
                    .toList();

            if (matches.isEmpty()) {
                System.out.println("Nu am găsit linia '" + query + "'. Încearcă din nou.");
            } else if (matches.size() == 1) {
                chosenLine = matches.get(0);
            } else {
                System.out.println("Există mai multe linii cu acest număr:");
                for (int i = 0; i < matches.size(); i++) {
                    var l = matches.get(i);
                    System.out.printf("  [%d] %s (%s) - %s [route_id=%d]%n", i, l.line, l.type, l.name, l.route_id);
                }
                int idx = readIndex(scanner, matches.size());
                chosenLine = matches.get(idx);
            }
        }

        CtpApiClient.LineDetails details = api.getLineDetails(chosenLine.route_id);
        if (details.directions == null || details.directions.isEmpty()) {
            System.out.println("Linia nu are sensuri disponibile.");
            return;
        }

        System.out.println("\nAlege sensul pentru linia " + details.line + ":");
        for (int i = 0; i < details.directions.size(); i++) {
            var d = details.directions.get(i);
            System.out.printf("  [%d] spre %s (%d stații)%n", i, d.headsign, d.stops.size());
        }
        CtpApiClient.Direction chosenDir = details.directions.get(readIndex(scanner, details.directions.size()));

        System.out.println("\nAlege stația:");
        for (int i = 0; i < chosenDir.stops.size(); i++) {
            System.out.printf("  [%d] %s%n", i, chosenDir.stops.get(i).name);
        }
        CtpApiClient.Stop chosenStop = chosenDir.stops.get(readIndex(scanner, chosenDir.stops.size()));

        service.startTracking(details.route_id, details.line, chosenDir.trip_id, chosenStop);
    }

    private static int readIndex(Scanner scanner, int max) {
        while (true) {
            System.out.print("Alege indexul (0 - " + (max - 1) + "): ");
            try {
                int idx = Integer.parseInt(scanner.nextLine().trim());
                if (idx >= 0 && idx < max) return idx;
            } catch (NumberFormatException ignored) {}
            System.out.println("Index invalid.");
        }
    }
}