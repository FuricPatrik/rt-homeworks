# Tema 04 – Tracker personal de autobuz (CTP Cluj)

Sistem IoT distribuit construit cu **Java 17+** și **ESP32-C3 Super Mini (FreeRTOS)** care urmărește în timp real poziția vehiculelor CTP Cluj, semnalizează vizual apropierea autobuzului față de stația aleasă prin LED-ul plăcii și permite confirmarea urcării din butonul fizic **BOOT**.

---

## 1. Arhitectura sistemului

Sistemul conectează două mecanisme de mesagerie: **RabbitMQ** (pentru fluxul de poziții GPS în timp real de la serverul CTP Cluj live) și **MQTT** (pentru comunicarea ușoară, bidirecțională, cu microcontrolerul ESP32-C3).

```mermaid
flowchart LR
    API["CTP Cluj API REST<br/>/api/lines, /api/line"]
    RMQ(("RabbitMQ<br/>control.aut.utcluj.ro:11156<br/>exchange: cluj.vehicles"))
    JAVA["Aplicația Java<br/>(aplicatie-java)"]
    MQTT(("Broker MQTT<br/>control.aut.utcluj.ro:11188"))

    subgraph ESP["ESP32-C3 Super Mini (FreeRTOS)"]
        MQTT_CB["command_received()"]
        T_MQTT["Task aperiodic<br/>MQTT_Task (prio 3)"]
        ISR["ISR buton BOOT<br/>button_isr (IRAM_ATTR)"]
        T_BTN["Task sporadic<br/>Button_Task (prio 4)"]
        STATE[("TrackerState<br/>(Mutex)")]
        T_LED["Task periodic<br/>LED_Task (T=100ms, prio 4)"]

        MQTT_CB -- "g_command_queue" --> T_MQTT
        ISR -- "g_button_queue" --> T_BTN
        T_MQTT --> STATE
        T_BTN --> STATE
        STATE --> T_LED
    end

    API -- "linii, sensuri, stații" --> JAVA
    RMQ -- "coadă proprie temporară" --> JAVA
    JAVA -- "ssatr/furic-patrik/tracker/commands" --> MQTT
    MQTT --> MQTT_CB
    T_BTN -- "ssatr/furic-patrik/tracker/events" --> MQTT
    MQTT --> JAVA
```

### Împărțirea responsabilităților

* **Aplicația Java (`aplicatie-java`)**:
  * **Selecție din date reale**: interoghează API-ul REST (`/api/lines` și `/api/line?route_id=N`, cu autentificare prin headerul `X-API-Key`) pentru a permite alegerea liniei, a sensului (`trip_id`) și a stației dorite.
  * **Consum flux live RabbitMQ**: creează o coadă temporară proprie și o leagă de exchange-ul fanout nedurabil `cluj.vehicles`, astfel încât să primească toate pozițiile vehiculelor fără a interfera cu alți consumatori.
  * **Tratarea imperfecțiunilor datelor reale**: păstrează într-un `ConcurrentHashMap` ultima poziție a fiecărui vehicul de pe `route_id`-ul ales, elimină vehiculele care nu au mai raportat poziții de peste `90 s` și tratează sigur câmpurile lipsă (`null`), păstrând ca fallback vehiculele care nu raportează `trip_id`.
  * **Calcul de proximitate și publicare MQTT**: calculează la fiecare `3 s` distanța **Haversine** până la stația aleasă, determină cel mai apropiat vehicul și zona de proximitate, apoi trimite starea spre ESP32 prin MQTT.
  * **Recepție confirmări**: ascultă topic-ul `events` pentru confirmarea urcării (`BOARDED`) trimisă de placă și oprește urmărirea curentă.

* **Placa ESP32-C3 (`esp32_tracker`)**:
  * **Semnalizare vizuală autonomă**: traduce zona primită prin MQTT în tipare de clipire pe LED-ul albastru al plăcii (`GPIO 8`) și trece automat în `NO_DATA` dacă nu a primit actualizări de peste `60 s`.
  * **Confirmare hardware**: detectează apăsarea butonului **BOOT** (`GPIO 9`) printr-o rutină de întrerupere (ISR), filtrează contactele imperfecte (bounce), stinge LED-ul și publică confirmarea urcării spre aplicația Java.

---

## 2. Protocolul MQTT

Comunicarea se face prin brokerul `control.aut.utcluj.ro:11188`, sub prefixul `ssatr/furic-patrik/tracker/`:

| Topic | Direcție | Format mesaj | Exemplu |
| :--- | :--- | :--- | :--- |
| `ssatr/furic-patrik/tracker/commands` | Java → ESP32 | `STATE;<zona>;<distanta_m>;<linie>` sau `STOP` | `STATE;APPROACHING;450;24B` |
| `ssatr/furic-patrik/tracker/events` | ESP32 → Java | `BOARDED;<deviceId>;<timestamp_ms>` | `BOARDED;esp32-1d526c;1764619200000` |

* **`STATE;...`**: actualizează zona curentă, distanța în metri și numărul liniei urmărite.
* **`STOP`**: oprește urmărirea curentă și trece placa în starea `IDLE` (LED stins).
* **`BOARDED;...`**: confirmare trimisă de placă la apăsarea butonului **BOOT**, cu ID-ul plăcii și ora exactă sincronizată prin SNTP (`epoch_ms()`).

---

## 3. Semnificația LED-ului și a butonului

### LED-ul albastru (`GPIO 8`, activ pe `LOW`)

| Zonă | Distanță până la stație | Comportament LED | Semnificație pentru utilizator |
| :--- | :--- | :--- | :--- |
| `IDLE` / `BOARDED` | – | **Stins** | Nicio linie urmărită sau urcarea a fost confirmată |
| `NO_DATA` | – (sau > 60 s fără date) | **Puls scurt** (100 ms aprins la 2 s) | Niciun vehicul activ detectat încă / date expirate |
| `FAR` | > 1000 m | **Clipire lentă** (1000 ms) | Autobuzul este departe |
| `APPROACHING` | 301 – 1000 m | **Clipire medie** (500 ms) | Autobuzul se apropie — momentul să pornești spre stație |
| `ARRIVING` | 81 – 300 m | **Clipire rapidă** (200 ms) | Autobuzul ajunge imediat în stație |
| `AT_STOP` | ≤ 80 m | **Aprins continuu** | Autobuzul este în stație |

### Butonul BOOT (`GPIO 9`, `INPUT_PULLUP`)

Apăsarea butonului **BOOT** confirmă urcarea utilizatorului în autobuz:
1. Starea plăcii trece imediat în `BOARDED`, iar LED-ul se stinge.
2. Placa publică mesajul `BOARDED;<deviceId>;<timestamp_ms>` pe topic-ul `events`.
3. Aplicația Java primește confirmarea, afișează notificarea în consolă și oprește urmărirea liniei curente.

---

## 4. Proiectarea task-urilor FreeRTOS pe ESP32-C3

Aplicația de pe microcontroler separă achiziția de evenimente, procesarea mesajelor și controlul ieșirii în trei task-uri FreeRTOS și o rutină de întrerupere, sincronizate printr-un **mutex** (`g_mutex`) și două **cozi** (`g_button_queue`, `g_command_queue`).

| Activitate | Tip | Eliberare / Parametri | Prioritate | Stivă | Rol și justificare |
| :--- | :--- | :--- | :---: | :---: | :--- |
| `button_isr` | ISR (`IRAM_ATTR`) | Front `FALLING` pe `GPIO 9` | Hardware | – | Citește timestamp-ul (`xTaskGetTickCountFromISR`) și îl pune în `g_button_queue` cu `xQueueSendFromISR`. Este minimă, fără `Serial` sau mutex. |
| `Button_Task` | Sporadic | `g_button_queue`, `MIN_INTERARRIVAL_MS = 1000 ms` | 4 | 4096 B | Reacționează imediat la apăsarea butonului, filtrează bounce-ul și apăsările repetate, actualizează starea în `BOARDED` (sub mutex) și publică pe `events`. |
| `LED_Task` | Periodic | `T = 100 ms` (`xTaskDelayUntil`) | 4 | 4096 B | Copiază starea partajată sub mutex, verifică timeout-ul de `60 s` pentru `NO_DATA` și generează tiparele de clipire fără derivă temporală. |
| `MQTT_Task` | Aperiodic | `g_command_queue` (din `command_received`) | 3 | 4096 B | Decuplează callback-ul MQTT (care doar pune mesajul în coadă cu timeout `0`) de parsarea textului și actualizarea stării partajate sub mutex. |

### Sincronizare și protecția stării
* **Starea partajată (`TrackerState`)** reține zona curentă, distanța, linia și momentul ultimei actualizări (`millis()`, timp monoton).
* **Mutexul (`g_mutex`)** este ținut strict pe durata citirii/scrierii câmpurilor din `TrackerState`; operațiile lente (`mqtt_publish`, `Serial.printf`) se execută întotdeauna după eliberarea mutexului.
* **Prioritățile** (între 3 și 4, peste `loopTask` și sub task-urile de sistem Wi-Fi/TCP) asigură prioritate mai mare pentru task-ul periodic cu perioadă scurtă (`LED_Task`) și pentru reacția la buton (`Button_Task`) față de parsarea mesajelor MQTT (`MQTT_Task`).

---

## 5. Structura proiectului

```text
tema-04-tracker-autobuz/
└── solutie/
    ├── README.md
    ├── aplicatie-java/
    │   ├── .gitignore                 # exclude target/ și secrets.properties
    │   ├── pom.xml                    # dependențe: amqp-client, paho-mqtt, gson
    │   └── src/main/java/ssatr/tracker/
    │       ├── Config.java            # încărcare credențiale și constante MQTT/RabbitMQ
    │       ├── CtpApiClient.java      # client HTTP REST pentru /api/lines și /api/line
    │       ├── BusTrackerService.java # consumator RabbitMQ, Haversine, client MQTT
    │       └── TrackerApp.java        # interfață consolă pentru alegerea liniei și stației
    └── esp32_tracker/
        ├── config.h                   # setări Wi-Fi, broker, pini, perioade, topic-uri
        ├── connection.h               # declarații Wi-Fi, SNTP, MQTT
        ├── connection.cpp             # implementare comunicație (refolosită din temele 02-03)
        └── esp32_tracker.ino          # task-urile FreeRTOS, ISR, mutex și cozi
```

---

## 6. Configurare și rulare

### A. Aplicația Java (`aplicatie-java`)

1. În folderul `tema-04-tracker-autobuz/solutie/aplicatie-java/`, creează fișierul `secrets.properties` (ignorat de Git):
   ```properties
   API_URL=https://control.aut.utcluj.ro/publictransport
   API_KEY=<cheia_api_primita_la_laborator>
   RABBIT_HOST=control.aut.utcluj.ro
   RABBIT_PORT=11156
   RABBIT_USER=<user_rabbit>
   RABBIT_PASS=<parola_rabbit>
   ```
   *(Alternativ, aceleași chei pot fi definite ca variabile de mediu.)*

2. Pornește aplicația cu Maven (Java 17+):
   ```bash
   cd tema-04-tracker-autobuz/solutie/aplicatie-java
   mvn -q compile exec:java
   ```

3. Introdu numărul liniei (ex. `24B`, `25`, `35`), apoi selectează sensul și stația din listele afișate. Comenzi disponibile în timpul rulării: `new` (altă linie/stație), `stop` (oprește urmărirea), `exit` (închide aplicația și conexiunile).

### B. Placa ESP32-C3 (`esp32_tracker`)

1. Deschide `tema-04-tracker-autobuz/solutie/esp32_tracker/esp32_tracker.ino` în **Arduino IDE**.
2. Selectează placa **ESP32C3 Dev Module** cu **USB CDC On Boot: Enabled**.
3. Configurează `WIFI_SSID` și `WIFI_PASSWORD` (rețea 2.4 GHz) în `config.h` și încarcă schița pe placă.
4. Deschide **Serial Monitor** la `115200` baud pentru a urmări actualizările primite și apasă butonul **BOOT** pentru a testa confirmarea urcării.

> **Notă de securitate:** În repository-ul Git nu sunt incluse cheia API, parola RabbitMQ și parola rețelei personale Wi-Fi (`secrets.properties` este exclus prin `.gitignore`, iar în `config.h` rămân valorile generice de laborator).