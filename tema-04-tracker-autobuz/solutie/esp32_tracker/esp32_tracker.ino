#include "config.h"
#include "connection.h"

enum Zone {
    ZONE_IDLE,
    ZONE_NO_DATA,
    ZONE_FAR,
    ZONE_APPROACHING,
    ZONE_ARRIVING,
    ZONE_AT_STOP,
    ZONE_BOARDED
};

struct TrackerState {
    Zone zone;
    int distance_m;
    char line[16];
    uint32_t last_update_ms;
};

struct ButtonPress {
    uint32_t at_ms;
};

struct CommandMsg {
    char text[COMMAND_MAX_LEN];
};

static TrackerState g_state = {ZONE_IDLE, -1, "", 0};
static SemaphoreHandle_t g_mutex = NULL;
static QueueHandle_t g_button_queue = NULL;
static QueueHandle_t g_command_queue = NULL;

static Zone parse_zone(const char* name) {
    if (strcmp(name, "AT_STOP") == 0) return ZONE_AT_STOP;
    if (strcmp(name, "ARRIVING") == 0) return ZONE_ARRIVING;
    if (strcmp(name, "APPROACHING") == 0) return ZONE_APPROACHING;
    if (strcmp(name, "FAR") == 0) return ZONE_FAR;
    if (strcmp(name, "NO_DATA") == 0) return ZONE_NO_DATA;
    return ZONE_IDLE;
}

// Task periodic (T = 100 ms): controlează tiparul LED-ului în funcție de zonă
void task_periodic_led(void* pvParameters) {
    (void)pvParameters;
    TickType_t last = xTaskGetTickCount();
    uint32_t tick_count = 0;

    for (;;) {
        uint32_t now = millis();

        xSemaphoreTake(g_mutex, portMAX_DELAY);
        TrackerState s = g_state;
        xSemaphoreGive(g_mutex);

        Zone effective_zone = s.zone;
        if (effective_zone != ZONE_IDLE && effective_zone != ZONE_BOARDED &&
            (now - s.last_update_ms > NO_DATA_TIMEOUT_MS)) {
            effective_zone = ZONE_NO_DATA;
        }

        bool led_on = false;
        switch (effective_zone) {
            case ZONE_IDLE:
            case ZONE_BOARDED:
                led_on = false;
                break;
            case ZONE_AT_STOP:
                led_on = true;  // aprins continuu
                break;
            case ZONE_ARRIVING:
                led_on = ((tick_count / 2) % 2 == 0);   // clipire rapidă (200 ms)
                break;
            case ZONE_APPROACHING:
                led_on = ((tick_count / 5) % 2 == 0);   // clipire medie (500 ms)
                break;
            case ZONE_FAR:
                led_on = ((tick_count / 10) % 2 == 0);  // clipire lentă (1000 ms)
                break;
            case ZONE_NO_DATA:
                led_on = ((tick_count % 20) == 0);      // puls scurt la 2000 ms
                break;
        }

        digitalWrite(LED_PIN, led_on ? LOW : HIGH);  // LED activ pe LOW
        tick_count++;

        xTaskDelayUntil(&last, pdMS_TO_TICKS(LED_PERIOD_MS));
    }
}

// Task sporadic: tratează apăsările butonului BOOT (cu filtrare bounce / inundare)
void task_sporadic_button(void* pvParameters) {
    (void)pvParameters;
    bool any_accepted = false;
    uint32_t last_accepted_ms = 0;
    char payload[96];

    for (;;) {
        ButtonPress p;
        xQueueReceive(g_button_queue, &p, portMAX_DELAY);

        uint32_t since = p.at_ms - last_accepted_ms;
        if (any_accepted && since < MIN_INTERARRIVAL_MS) {
            Serial.printf("[button] Apăsare respinsă (interval %lu ms)\n", (unsigned long)since);
            continue;
        }

        any_accepted = true;
        last_accepted_ms = p.at_ms;

        xSemaphoreTake(g_mutex, portMAX_DELAY);
        g_state.zone = ZONE_BOARDED;
        g_state.last_update_ms = millis();
        xSemaphoreGive(g_mutex);

        int64_t ts = epoch_ms();
        snprintf(payload, sizeof(payload), "BOARDED;%s;%lld", DEVICE_ID, (long long)ts);
        mqtt_publish("events", payload);
        Serial.printf("[button] Confirmare urcare trimisă: %s\n", payload);
    }
}

// Task aperiodic: procesează actualizările primite din aplicația Java prin MQTT
void task_aperiodic_mqtt(void* pvParameters) {
    (void)pvParameters;
    CommandMsg cmd;

    for (;;) {
        xQueueReceive(g_command_queue, &cmd, portMAX_DELAY);

        // Curățăm eventualele \r sau \n
        char* ptr = cmd.text;
        while (*ptr) {
            if (*ptr == '\r' || *ptr == '\n') *ptr = '\0';
            ptr++;
        }

        if (strcmp(cmd.text, "STOP") == 0) {
            xSemaphoreTake(g_mutex, portMAX_DELAY);
            g_state.zone = ZONE_IDLE;
            g_state.distance_m = -1;
            g_state.line[0] = '\0';
            g_state.last_update_ms = millis();
            xSemaphoreGive(g_mutex);
            Serial.println("[mqtt] Urmărire oprită (IDLE).");
            continue;
        }

        char zone_str[16] = {0};
        int dist = -1;
        char line_str[16] = {0};
        if (sscanf(cmd.text, "STATE;%15[^;];%d;%15s", zone_str, &dist, line_str) >= 2) {
            Zone z = parse_zone(zone_str);
            xSemaphoreTake(g_mutex, portMAX_DELAY);
            g_state.zone = z;
            g_state.distance_m = dist;
            strncpy(g_state.line, line_str, sizeof(g_state.line) - 1);
            g_state.line[sizeof(g_state.line) - 1] = '\0';
            g_state.last_update_ms = millis();
            xSemaphoreGive(g_mutex);

            Serial.printf("[tracker] Linia %s | dist=%d m | zona=%s\n", line_str, dist, zone_str);
        }
    }
}

// Rutină de întrerupere pentru butonul BOOT
void IRAM_ATTR button_isr(void) {
    ButtonPress p = {(uint32_t)(xTaskGetTickCountFromISR() * portTICK_PERIOD_MS)};
    BaseType_t woken = pdFALSE;
    xQueueSendFromISR(g_button_queue, &p, &woken);
    portYIELD_FROM_ISR(woken);
}

// Callback MQTT (non-blocant)
void command_received(const char* text) {
    CommandMsg msg;
    strncpy(msg.text, text, sizeof(msg.text) - 1);
    msg.text[sizeof(msg.text) - 1] = '\0';
    xQueueSend(g_command_queue, &msg, 0);
}

void setup() {
    Serial.begin(115200);
    Serial.setTxTimeoutMs(0);
    uint32_t t = millis();
    while (!Serial && millis() - t < 3000) delay(10);
    delay(200);
    Serial.println();
    Serial.printf("=== tema 04: Tracker autobuz | STUDENT %s, DEVICE_ID %s ===\n", STUDENT, DEVICE_ID);

    pinMode(LED_PIN, OUTPUT);
    digitalWrite(LED_PIN, HIGH);  // LED stins
    pinMode(BUTTON_PIN, INPUT_PULLUP);

    wifi_connect();
    time_sync();

    g_mutex = xSemaphoreCreateMutex();
    g_button_queue = xQueueCreate(10, sizeof(ButtonPress));
    g_command_queue = xQueueCreate(10, sizeof(CommandMsg));

    if (g_mutex == NULL || g_button_queue == NULL || g_command_queue == NULL) {
        Serial.println("Eroare fatala la crearea resurselor FreeRTOS!");
        while (1) delay(1000);
    }

    mqtt_start();

    xTaskCreate(task_periodic_led, "LED_Task", 4096, NULL, 4, NULL);
    xTaskCreate(task_sporadic_button, "Button_Task", 4096, NULL, 4, NULL);
    xTaskCreate(task_aperiodic_mqtt, "MQTT_Task", 4096, NULL, 3, NULL);

    attachInterrupt(digitalPinToInterrupt(BUTTON_PIN), button_isr, FALLING);
}

void loop() {
    delay(1000);
}