/*
 * Copyright (C) 2014-2018 Lalit Pant <pant.lalit@gmail.com>
 *
 * The contents of this file are subject to the GNU General Public License
 * Version 3 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of
 * the License at http://www.gnu.org/copyleft/gpl.html
 *
 * Wi-Fi / TCP ESP32 / ESP32-S3 port of ka_bridge (core built-ins only;
 * no external libraries required).
 *
 * Wire format:
 *   Command: [payloadLen (2..64)] [ns] [proc] [args...]
 *   Reply:   [payloadLen (3..64)] [retType] [ns] [proc] [value...]
 *            retType: 1=byte(len 4), 2=uint16 LE(len 5),
 *                     3=US-ASCII log(ns=0, proc=255, len 3..64),
 *                     4=uint32 LE(len 7)
 */

#include <WiFi.h>
#include <ESPmDNS.h>
#include <stdint.h>
#include "wifi_config.h"

#define IN_PACK_MAX_SIZE (64)       // payload only -- ns, proc, args
#define OUT_PACK_HDR_SIZE (3)       // ret val type, ns, and proc
#define FRAME_TIMEOUT_MS (1000UL)   // inter-byte timeout for incomplete frames
#define WRITE_TIMEOUT_MS (1500UL)   // max stall time while writing a reply frame
#define ULTRASONIC_TIMEOUT_US (1000000UL)

// Put in a delay of at least 100ms in your Kojo loop if you turn debug on
// #define DEBUG

#ifdef DEBUG
 #define debugLog(x)  sendLog(x)
#else
 #define debugLog(x)
#endif

WiFiServer server(TCP_PORT);
WiFiClient client;
bool clientWasConnected = false;
unsigned long lastReconnectAttemptMs = 0;

uint8_t incoming_packet[IN_PACK_MAX_SIZE];
int counter = 0;
int state = 1; // 1 = waiting for packet length, 2 = reading packet payload
int packetSize = 0;
unsigned long lastByteMs = 0;

// For Ultrasonic sensor
uint8_t triggerPin = 0;
uint8_t echoPin = 0;
bool ultrasonicInitialized = false;

void resetParser() {
  counter = 0;
  state = 1;
  packetSize = 0;
  lastByteMs = 0;
}

void dropClient(const char* reason) {
  if (!client && !clientWasConnected) {
    return;
  }
  if (client) {
    client.stop();
  }
  clientWasConnected = false;
  resetParser();
  Serial.print("Kojo client disconnected (");
  Serial.print(reason);
  Serial.println(").");
}

bool isValidPin(uint8_t pin, bool forOutput) {
#if defined(CONFIG_IDF_TARGET_ESP32S3)
  // GPIO 26-32 are SPI flash; GPIO 33-37 are octal flash / PSRAM on ESP32-S3R2.
  if (pin > 48) return false;
  if (pin >= 26 && pin <= 37) return false;
  (void)forOutput;
  return true;
#elif defined(CONFIG_IDF_TARGET_ESP32)
  // GPIO 6-11 are SPI flash; GPIO 34-39 are input-only.
  if (pin > 39) return false;
  if (pin >= 6 && pin <= 11) return false;
  if (forOutput && pin >= 34) return false;
  return true;
#elif defined(CONFIG_IDF_TARGET_ESP32C3)
  // GPIO 11-17 are SPI flash.
  if (pin > 21) return false;
  if (pin >= 11 && pin <= 17) return false;
  (void)forOutput;
  return true;
#else
  (void)forOutput;
  return pin <= 48;
#endif
}

bool checkPin(uint8_t pin, bool forOutput) {
  if (!isValidPin(pin, forOutput)) {
    sendLog(String("Invalid/reserved GPIO pin: ") + pin);
    return false;
  }
  return true;
}

void startNetwork() {
#ifdef WIFI_AP_MODE
  uint64_t mac = ESP.getEfuseMac();
  uint16_t suffix = (uint16_t)((mac >> 32) & 0xFFFF);
  char apSsid[32];
  snprintf(apSsid, sizeof(apSsid), "Kojo-ESP32-%04X", suffix);
  const int channels[] = {1, 6, 11};
  int channel = channels[suffix % 3];

  WiFi.mode(WIFI_AP);
  WiFi.softAP(apSsid, AP_PASS, channel);
  Serial.println();
  Serial.println("Wi-Fi AP started.");
  Serial.print("SSID: ");
  Serial.println(apSsid);
  Serial.print("Password: ");
  Serial.println(AP_PASS);
  Serial.print("IP: ");
  Serial.println(WiFi.softAPIP());
#else
  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false); // keep TCP latency low
  WiFi.begin(WIFI_SSID, WIFI_PASS);

  Serial.println();
  Serial.print("Connecting to Wi-Fi: ");
  Serial.println(WIFI_SSID);
  while (WiFi.status() != WL_CONNECTED) {
    delay(500);
    Serial.print(".");
  }
  Serial.println();
  Serial.println("Wi-Fi connected!");
  Serial.print("IP address: ");
  Serial.println(WiFi.localIP());

  if (MDNS.begin(MDNS_NAME)) {
    MDNS.addService("kojo-bridge", "tcp", TCP_PORT);
    Serial.print("mDNS: ");
    Serial.print(MDNS_NAME);
    Serial.println(".local");
  }
#endif

  server.begin();
  server.setNoDelay(true);
  Serial.print("Kojo TCP bridge listening on port ");
  Serial.println(TCP_PORT);
}

void setup() {
  Serial.begin(115200);
  delay(200);
  resetParser();
  startNetwork();
}

void loop() {
#ifndef WIFI_AP_MODE
  if (WiFi.status() != WL_CONNECTED) {
    unsigned long now = millis();
    if (now - lastReconnectAttemptMs >= 5000) {
      lastReconnectAttemptMs = now;
      Serial.println("Wi-Fi disconnected; reconnecting...");
      WiFi.reconnect();
    }
  }
#endif

  if (server.hasClient()) {
    WiFiClient newClient = server.available();
    if (newClient) {
      if (client) {
        client.stop();
      }
      client = newClient;
      client.setNoDelay(true);
      clientWasConnected = true;
      resetParser();
      Serial.print("Kojo client connected from ");
      Serial.println(client.remoteIP());
    }
  }

  if (client && client.connected()) {
    // Expire incomplete frames even when no further bytes arrive
    if (state == 2 && (millis() - lastByteMs >= FRAME_TIMEOUT_MS)) {
      sendLog("Incomplete frame timeout; closing connection.");
      dropClient("incomplete frame timeout");
      return;
    }
    processClient();
  } else if (clientWasConnected) {
    dropClient("peer closed");
  }
}

void processClient() {
  while (client && client.connected() && client.available() > 0) {
    int raw = client.read();
    if (raw < 0) {
      break;
    }
    lastByteMs = millis();

    switch (state) {
      case 1: // new packet
        packetSize = raw;
        if (packetSize < 2 || packetSize > IN_PACK_MAX_SIZE) {
          sendLog("Invalid packet size; closing connection.");
          dropClient("invalid packet size");
          return;
        } else {
          counter = 0;
          state = 2;
        }
        break;
      case 2: // reading packet
        if (counter >= IN_PACK_MAX_SIZE) {
          sendLog("Packet buffer overflow; closing connection.");
          dropClient("packet overflow");
          return;
        }
        incoming_packet[counter++] = (uint8_t)raw;
        if (counter == packetSize) {
          counter = 0;
          dispatchProc();
          if (!client || !client.connected()) {
            return;
          }
          counter = 0;
          packetSize = 0;
          state = 1;
        }
        break;
    }
  }
}

bool writeFrame(const uint8_t* frame, size_t len) {
  if (!client || !client.connected()) {
    return false;
  }
  size_t written = 0;
  unsigned long lastProgressMs = millis();
  while (written < len && client.connected()) {
    size_t n = client.write(frame + written, len - written);
    if (n > 0) {
      written += n;
      lastProgressMs = millis();
    } else {
      if (millis() - lastProgressMs >= WRITE_TIMEOUT_MS) {
        dropClient("write timeout");
        return false;
      }
      yield();
    }
  }
  if (written < len) {
    dropClient("partial write");
    return false;
  }
  return true;
}

void sendLog(const String& msg) {
  if (!client || !client.connected()) {
    return;
  }
  int textLen = min((int)msg.length(), 61); // 64-byte payload minus 3-byte header
  uint8_t frame[1 + OUT_PACK_HDR_SIZE + 61];
  frame[0] = (uint8_t)(OUT_PACK_HDR_SIZE + textLen);
  frame[1] = 3;   // log reply type
  frame[2] = 0;   // ns
  frame[3] = 255; // proc
  for (int i = 0; i < textLen; i++) {
    frame[4 + i] = (uint8_t)msg[i];
  }
  writeFrame(frame, (size_t)(1 + OUT_PACK_HDR_SIZE + textLen));
}

uint8_t readByte() {
  if (counter >= packetSize || counter >= IN_PACK_MAX_SIZE) {
    return 0;
  }
  return incoming_packet[counter++];
}

uint16_t readInt() {
  uint8_t lo = readByte();
  uint8_t hi = readByte();
  return (uint16_t)(((uint16_t)hi << 8) | lo);
}

int16_t readSignedInt() {
  return (int16_t)readInt();
}

void returnByte(uint8_t ns, uint8_t proc, uint8_t byteRet) {
  uint8_t frame[1 + OUT_PACK_HDR_SIZE + 1];
  frame[0] = OUT_PACK_HDR_SIZE + 1;
  frame[1] = 1;
  frame[2] = ns;
  frame[3] = proc;
  frame[4] = byteRet;
  writeFrame(frame, sizeof(frame));
}

void returnInt(uint8_t ns, uint8_t proc, uint16_t intRet) {
  uint8_t frame[1 + OUT_PACK_HDR_SIZE + 2];
  frame[0] = OUT_PACK_HDR_SIZE + 2;
  frame[1] = 2;
  frame[2] = ns;
  frame[3] = proc;
  frame[4] = (uint8_t)(intRet & 0x00FF);
  frame[5] = (uint8_t)((intRet >> 8) & 0x00FF);
  writeFrame(frame, sizeof(frame));
}

void returnLong(uint8_t ns, uint8_t proc, uint32_t longRet) {
  uint8_t frame[1 + OUT_PACK_HDR_SIZE + 4];
  frame[0] = OUT_PACK_HDR_SIZE + 4;
  frame[1] = 4;
  frame[2] = ns;
  frame[3] = proc;
  frame[4] = (uint8_t)(longRet & 0x000000FFUL);
  frame[5] = (uint8_t)((longRet >> 8) & 0x000000FFUL);
  frame[6] = (uint8_t)((longRet >> 16) & 0x000000FFUL);
  frame[7] = (uint8_t)((longRet >> 24) & 0x000000FFUL);
  writeFrame(frame, sizeof(frame));
}

bool expectArgs(int argBytes) {
  if (packetSize != 2 + argBytes) {
    sendLog("Invalid argument length.");
    return false;
  }
  return true;
}

void dispatchProc() {
  uint8_t b1, b2;
  uint16_t i1, i2;
  uint8_t ns = readByte();
  uint8_t proc = readByte();

  switch (ns) {
    case 0: // meta
      switch (proc) {
        case 1: // kojo ping
          if (!expectArgs(0)) break;
          sendLog("Board Ready (Wi-Fi)");
          returnInt(0, 1, 0xF0F0);
          break;
        default:
          sendLog("Unknown meta command.");
          break;
      }
      break;

    case 1: // inbuilt
      switch (proc) {
        case 1: { // pinMode
          if (!expectArgs(2)) break;
          b1 = readByte();
          b2 = readByte();
          // Map Kojo/AVR constants (0=INPUT, 1=OUTPUT, 2=INPUT_PULLUP) to ESP32 constants
          uint8_t mode;
          bool forOutput = false;
          switch (b2) {
            case 0: mode = INPUT; break;
            case 1: mode = OUTPUT; forOutput = true; break;
            case 2: mode = INPUT_PULLUP; break;
            default:
              sendLog("Unsupported pinMode.");
              return;
          }
          if (!checkPin(b1, forOutput)) break;
          debugLog(String("pinMode(") + b1 + ", " + b2 + ")");
          pinMode(b1, mode);
          break;
        }
        case 2: // digitalWrite
          if (!expectArgs(2)) break;
          b1 = readByte();
          b2 = readByte();
          if (b2 > 1) {
            sendLog("Invalid digitalWrite value.");
            break;
          }
          if (!checkPin(b1, true)) break;
          debugLog(String("digitalWrite(") + b1 + ", " + b2 + ")");
          digitalWrite(b1, b2 ? HIGH : LOW);
          break;
        case 3: // digitalRead
          if (!expectArgs(1)) break;
          b1 = readByte();
          if (!checkPin(b1, false)) break;
          debugLog(String("digitalRead(") + b1 + ")");
          returnByte(1, 3, digitalRead(b1) ? 1 : 0);
          break;
        case 4: // analogRead
          if (!expectArgs(1)) break;
          b1 = readByte();
          if (!checkPin(b1, false)) break;
          debugLog(String("analogRead(") + b1 + ")");
          returnInt(1, 4, (uint16_t)analogRead(b1));
          break;
        case 5: // tone(pin, freq)
          if (!expectArgs(3)) break;
          b1 = readByte();
          i1 = readInt();
          if (!checkPin(b1, true)) break;
          if (i1 == 0) {
            sendLog("tone() frequency must be > 0.");
            break;
          }
          tone(b1, i1);
          break;
        case 6: // noTone(pin)
          if (!expectArgs(1)) break;
          b1 = readByte();
          if (!checkPin(b1, true)) break;
          noTone(b1);
          break;
        case 7: // analogWrite(pin, value)
          if (!expectArgs(2)) break;
          b1 = readByte();
          b2 = readByte();
          if (!checkPin(b1, true)) break;
          debugLog(String("analogWrite(") + b1 + ", " + b2 + ")");
          analogWrite(b1, b2);
          break;
        case 8: // tone(pin, freq, duration)
          if (!expectArgs(5)) break;
          b1 = readByte();
          i1 = readInt();
          i2 = readInt();
          if (!checkPin(b1, true)) break;
          if (i1 == 0) {
            sendLog("tone() frequency must be > 0.");
            break;
          }
          tone(b1, i1, i2);
          break;
        default:
          sendLog("Unknown inbuilt command.");
          break;
      }
      break;

    case 4: // Ultrasonic sensor (built-in GPIO + pulseIn only)
      switch (proc) {
        case 1: { // init
          if (!expectArgs(2)) break;
          uint8_t trig = readByte();
          uint8_t echo = readByte();
          if (!checkPin(trig, true) || !checkPin(echo, false)) break;
          triggerPin = trig;
          echoPin = echo;
          debugLog(String("Ultrasonic.init(") + triggerPin + ", " + echoPin + ")");
          pinMode(triggerPin, OUTPUT);
          pinMode(echoPin, INPUT);
          ultrasonicInitialized = true;
          break;
        }
        case 2: // pingMicroSecs
          if (!expectArgs(0)) break;
          if (!ultrasonicInitialized) {
            sendLog("Ultrasonic not initialized.");
            break;
          }
          debugLog("Ultrasonic.pingMicroSecs()");
          digitalWrite(triggerPin, LOW);
          delayMicroseconds(2);
          digitalWrite(triggerPin, HIGH);
          delayMicroseconds(10);
          digitalWrite(triggerPin, LOW);
          returnLong(4, 2, (uint32_t)pulseIn(echoPin, HIGH, ULTRASONIC_TIMEOUT_US));
          break;
        default:
          sendLog("Unknown ultrasonic command.");
          break;
      }
      break;

    default:
      sendLog(String("Unsupported namespace on ESP32 Wi-Fi bridge: ") + ns);
      break;
  }
}
