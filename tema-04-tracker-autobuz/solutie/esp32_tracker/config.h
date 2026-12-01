#pragma once

#include <Arduino.h>

// Rețeaua Wi-Fi (ESP32-C3 funcționează doar pe 2.4 GHz)
const char* const WIFI_SSID = "Patrik’ iOS";
const char* const WIFI_PASSWORD = "demo-123";

const char* const BROKER_URI = "mqtt://control.aut.utcluj.ro:11188";
const char* const NTP_SERVER = "pool.ntp.org";
const char* const STUDENT = "furic-patrik";

extern const char* const DEVICE_ID;

// Pinii plăcii ESP32-C3 Super Mini
const int BUTTON_PIN = 9;  // butonul BOOT: LOW când este apăsat (INPUT_PULLUP)
const int LED_PIN = 8;     // LED-ul albastru de pe placă: aprins pe LOW

// Parametri FreeRTOS și timeout-uri
const uint32_t LED_PERIOD_MS = 100;         // perioada taskului periodic de LED
const uint32_t MIN_INTERARRIVAL_MS = 1000;  // interval minim între apăsările butonului BOOT
const uint32_t NO_DATA_TIMEOUT_MS = 60000;  // 60 s fără mesaje -> NO_DATA

// Topic-uri: "ssatr/<STUDENT>/tracker/<kind>" ("commands" / "events")
inline void make_topic(char* buf, size_t size, const char* kind) {
    snprintf(buf, size, "ssatr/%s/tracker/%s", STUDENT, kind);
}