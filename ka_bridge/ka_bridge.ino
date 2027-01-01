/*
 * Copyright (C) 2014-2018 Lalit Pant <pant.lalit@gmail.com>
 *
 * The contents of this file are subject to the GNU General Public License
 * Version 3 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of
 * the License at http://www.gnu.org/copyleft/gpl.html
 *
 * Kojo-Arduino USB-Serial bridge firmware.
 *
 * Wire format:
 *   Command: [payloadLen (2..64)] [ns] [proc] [args...]
 *   Reply:   [payloadLen (3..64)] [retType] [ns] [proc] [value...]
 *            retType: 1=byte(len 4), 2=uint16 LE(len 5),
 *                     3=US-ASCII log(ns=0, proc=255, len 3..64),
 *                     4=uint32 LE(len 7)
 *   String commands carry a uint16 LE length followed by up to 60 ASCII bytes.
 */

#include <stdint.h>
#include <avr/pgmspace.h>

#define IN_PACK_MAX_SIZE (64)       // payload only -- ns, proc, args; string commands allow 60 text bytes
#define OUT_PACK_HDR_SIZE (3)       // ret val type, ns, and proc
#define FRAME_TIMEOUT_MS (1000UL)   // inter-byte timeout for incomplete frames
#define WRITE_TIMEOUT_MS (1500UL)   // max stall time while writing a reply frame
#define ULTRASONIC_TIMEOUT_US (1000000UL)

// Put in a delay of at least 100ms in your Kojo loop if you turn debug on
// #define DEBUG
// #define ZUMO

#ifdef DEBUG
 #define debugLog(x)  sendLog(x)
#else
 #define debugLog(x)
#endif

uint8_t incoming_packet[IN_PACK_MAX_SIZE];
int counter = 0;
int state = 1; // 1 = waiting for length, 2 = reading payload, 3 = framing fault (reset required)
int packetSize = 0;
unsigned long lastByteMs = 0;

// Include libs here
#include <Servo.h>
#include <SoftwareSerial.h>
#ifdef ZUMO
#include <ZumoShield.h>
#endif
#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>

#define SCREEN_WIDTH 128 // OLED display width, in pixels
#define SCREEN_HEIGHT 64 // OLED display height, in pixels

// Declaration for an SSD1306 display connected to I2C (SDA, SCL pins)
Adafruit_SSD1306 display(SCREEN_WIDTH, SCREEN_HEIGHT, &Wire, -1);
bool oledInitialized = false;

Servo servo;
bool servoAttached = false;

#define softSerial_RX 10
#define softSerial_TX 11
SoftwareSerial *softSerial = NULL;

#ifdef ZUMO
ZumoMotors *zumoMotors = NULL;
#endif

// For Ultrasonic sensor
uint8_t triggerPin = 0;
uint8_t echoPin = 0;
bool ultrasonicInitialized = false;

void setup() {
  Serial.begin(115200);
  delay(10);
  counter = 0;
  state = 1;
  packetSize = 0;
  lastByteMs = 0;
}

void loop() {
  // Expire incomplete frames even when no further bytes arrive
  if (state == 2 && (millis() - lastByteMs >= FRAME_TIMEOUT_MS)) {
    state = 3;
    counter = 0;
    packetSize = 0;
    sendLog(F("Incomplete frame timeout; reset board."));
  }
  processSerial();
}

void processSerial() {
  while (Serial.available() > 0) {
    int raw = Serial.read();
    if (raw < 0) {
      break;
    }
    lastByteMs = millis();

    switch (state) {
      case 1: // new packet
        packetSize = raw;
        if (packetSize < 2 || packetSize > IN_PACK_MAX_SIZE) {
          // A bad length may mean lost framing. Discard input until reset.
          state = 3;
          counter = 0;
          packetSize = 0;
          sendLog(F("Invalid packet size; reset board."));
        } else {
          counter = 0;
          state = 2;
        }
        break;
      case 3: // framing fault; board reset required
        break;
      case 2: // reading packet
        if (counter >= IN_PACK_MAX_SIZE) {
          state = 3;
          counter = 0;
          packetSize = 0;
          sendLog(F("Packet buffer overflow; reset board."));
          break;
        }
        incoming_packet[counter++] = (uint8_t)raw;
        if (counter == packetSize) {
          counter = 0;
          dispatchProc();
          counter = 0;
          packetSize = 0;
          state = 1;
        }
        break;
    }
  }
}

bool writeFrame(const uint8_t* frame, size_t len) {
  size_t written = 0;
  unsigned long lastProgressMs = millis();
  while (written < len) {
    size_t n = Serial.write(frame + written, len - written);
    if (n > 0) {
      written += n;
      lastProgressMs = millis();
    } else {
      if (millis() - lastProgressMs >= WRITE_TIMEOUT_MS) {
        return false;
      }
    }
  }
  return true;
}

void sendLog(const __FlashStringHelper* msg) {
  int available = Serial.availableForWrite();
  int overhead = 1 + OUT_PACK_HDR_SIZE; // length + reply header
  if (available <= overhead) {
    return; // no room for text
  }

  PGM_P p = reinterpret_cast<PGM_P>(msg);
  int maxText = min(available - overhead, 61); // 64-byte payload minus reply header
  uint8_t frame[1 + OUT_PACK_HDR_SIZE + 61];
  int textLen = 0;
  while (textLen < maxText) {
    uint8_t c = pgm_read_byte(p + textLen);
    if (c == 0) break;
    frame[4 + textLen] = c;
    textLen++;
  }
  frame[0] = (uint8_t)(OUT_PACK_HDR_SIZE + textLen);
  frame[1] = 3;   // log reply type
  frame[2] = 0;   // ns
  frame[3] = 255; // proc
  writeFrame(frame, (size_t)(1 + OUT_PACK_HDR_SIZE + textLen));
}

#ifdef DEBUG
void sendLog(const String& msg) {
  int available = Serial.availableForWrite();
  int overhead = 1 + OUT_PACK_HDR_SIZE; // length + reply header
  if (available <= overhead) {
    return;
  }

  int textLen = min((int)msg.length(), available - overhead);
  textLen = min(textLen, 61);

  uint8_t frame[1 + OUT_PACK_HDR_SIZE + 61];
  frame[0] = (uint8_t)(OUT_PACK_HDR_SIZE + textLen);
  frame[1] = 3;
  frame[2] = 0;
  frame[3] = 255;
  for (int i = 0; i < textLen; i++) {
    frame[4 + i] = (uint8_t)msg[i];
  }
  writeFrame(frame, (size_t)(1 + OUT_PACK_HDR_SIZE + textLen));
}
#endif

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

char* readString() {
  // Reused by sequential commands; 60 text bytes plus the terminating NUL.
  static char buf[IN_PACK_MAX_SIZE - 4 + 1];
  if (packetSize - counter < 2) {
    sendLog(F("Missing string length."));
    return NULL;
  }
  uint16_t strLen = readInt();
  if (strLen >= sizeof(buf) || (int)strLen != packetSize - counter) {
    sendLog(F("Invalid string length."));
    return NULL;
  }
  for (uint16_t i = 0; i < strLen; i++) {
    buf[i] = (char)readByte();
  }
  buf[strLen] = 0;
  return buf;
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
    sendLog(F("Invalid argument length."));
    return false;
  }
  return true;
}

void dispatchProc() {
  uint8_t b1, b2;
  uint16_t i1, i2;
  int16_t si1;
  uint8_t ns = readByte();
  uint8_t proc = readByte();

  switch (ns) {
    case 0: // meta
      switch (proc) {
        case 1: // kojo ping
          if (!expectArgs(0)) break;
          sendLog(F("Board Ready"));
          returnInt(0, 1, 0xF0F0);
          break;
        default:
          sendLog(F("Unknown meta command."));
          break;
      }
      break;

    case 1: // inbuilt
      switch (proc) {
        case 1: { // pinMode
          if (!expectArgs(2)) break;
          b1 = readByte();
          b2 = readByte();
          uint8_t mode;
          switch (b2) {
            case 0: mode = INPUT; break;
            case 1: mode = OUTPUT; break;
            case 2: mode = INPUT_PULLUP; break;
            default:
              sendLog(F("Unsupported pinMode."));
              return;
          }
          debugLog(String("pinMode(") + b1 + ", " + b2 + ")");
          pinMode(b1, mode);
          break;
        }
        case 2: // digitalWrite
          if (!expectArgs(2)) break;
          b1 = readByte();
          b2 = readByte();
          if (b2 > 1) {
            sendLog(F("Invalid digitalWrite value."));
            break;
          }
          debugLog(String("digitalWrite(") + b1 + ", " + b2 + ")");
          digitalWrite(b1, b2 ? HIGH : LOW);
          break;
        case 3: // digitalRead
          if (!expectArgs(1)) break;
          b1 = readByte();
          debugLog(String("digitalRead(") + b1 + ")");
          returnByte(1, 3, digitalRead(b1) ? 1 : 0);
          break;
        case 4: // analogRead
          if (!expectArgs(1)) break;
          b1 = readByte();
          debugLog(String("analogRead(") + b1 + ")");
          returnInt(1, 4, (uint16_t)analogRead(b1));
          break;
        case 5: // tone(pin, freq)
          if (!expectArgs(3)) break;
          b1 = readByte();
          i1 = readInt();
          if (i1 == 0) {
            sendLog(F("tone() frequency must be > 0."));
            break;
          }
          tone(b1, i1);
          break;
        case 6: // noTone(pin)
          if (!expectArgs(1)) break;
          noTone(readByte());
          break;
        case 7: // analogWrite(pin, value)
          if (!expectArgs(2)) break;
          b1 = readByte();
          b2 = readByte();
          debugLog(String("analogWrite(") + b1 + ", " + b2 + ")");
          analogWrite(b1, b2);
          break;
        case 8: // tone(pin, freq, duration)
          if (!expectArgs(5)) break;
          b1 = readByte();
          i1 = readInt();
          i2 = readInt();
          if (i1 == 0) {
            sendLog(F("tone() frequency must be > 0."));
            break;
          }
          tone(b1, i1, i2);
          break;
        default:
          sendLog(F("Unknown inbuilt command."));
          break;
      }
      break;

    case 2: // servo lib
      switch (proc) {
        case 1: // attach
          if (!expectArgs(1)) break;
          servo.attach(readByte());
          servoAttached = true;
          break;
        case 2: // write
          if (!expectArgs(1)) break;
          if (!servoAttached) {
            sendLog(F("Servo not attached."));
            break;
          }
          servo.write(readByte());
          break;
        default:
          sendLog(F("Unknown servo command."));
          break;
      }
      break;

    case 3: // soft serial lib
      switch (proc) {
        case 1: // begin
          if (!expectArgs(2)) break;
          i1 = readInt();
          if (i1 == 0) {
            sendLog(F("SoftSerial baud must be > 0."));
            break;
          }
          if (softSerial == NULL) {
            softSerial = new SoftwareSerial(softSerial_RX, softSerial_TX);
            if (softSerial == NULL) {
              sendLog(F("SoftSerial allocation failed."));
              break;
            }
            debugLog(F("Created softSerial instance"));
          }
          debugLog(String("softSerial.begin(") + i1 + ")");
          softSerial->begin(i1);
          break;
        case 2: // available
          if (!expectArgs(0)) break;
          if (softSerial == NULL) {
            sendLog(F("SoftSerial not initialized."));
            break;
          }
          returnInt(3, 2, (uint16_t)softSerial->available());
          break;
        case 3: // read
          if (!expectArgs(0)) break;
          if (softSerial == NULL) {
            sendLog(F("SoftSerial not initialized."));
            break;
          }
          i1 = (uint16_t)softSerial->read();
          debugLog(String("softSerial.read() = ") + i1);
          returnInt(3, 3, i1);
          break;
        case 4: { // println
          char* str = readString();
          if (str == NULL) break;
          if (softSerial == NULL) {
            sendLog(F("SoftSerial not initialized."));
            break;
          }
          debugLog(String("softSerial.println(") + str + ")");
          returnInt(3, 4, (uint16_t)softSerial->println(str));
          break;
        }
        default:
          sendLog(F("Unknown SoftSerial command."));
          break;
      }
      break;

    case 4: // Ultrasonic sensor
      switch (proc) {
        case 1: // init
          if (!expectArgs(2)) break;
          triggerPin = readByte();
          echoPin = readByte();
          debugLog(String("Ultrasonic.init(") + triggerPin + ", " + echoPin + ")");
          pinMode(triggerPin, OUTPUT);
          pinMode(echoPin, INPUT);
          ultrasonicInitialized = true;
          break;
        case 2: // pingMicroSecs
          if (!expectArgs(0)) break;
          if (!ultrasonicInitialized) {
            sendLog(F("Ultrasonic not initialized."));
            break;
          }
          debugLog(F("Ultrasonic.pingMicroSecs()"));
          digitalWrite(triggerPin, LOW);
          delayMicroseconds(2);
          digitalWrite(triggerPin, HIGH);
          delayMicroseconds(10);
          digitalWrite(triggerPin, LOW);
          returnLong(4, 2, (uint32_t)pulseIn(echoPin, HIGH, ULTRASONIC_TIMEOUT_US));
          break;
        default:
          sendLog(F("Unknown ultrasonic command."));
          break;
      }
      break;

#ifdef ZUMO
    case 5: // Zumo shield
      switch (proc) {
        case 1: // init
          if (!expectArgs(0)) break;
          if (zumoMotors == NULL) {
            zumoMotors = new ZumoMotors;
            if (zumoMotors == NULL) {
              sendLog(F("ZumoMotors allocation failed."));
              break;
            }
            debugLog(F("Created ZumoMotors instance"));
          }
          break;
        case 2: // set left speed
          if (!expectArgs(2)) break;
          si1 = readSignedInt();
          if (zumoMotors == NULL) {
            sendLog(F("ZumoMotors not initialized."));
            break;
          }
          if (si1 < -400 || si1 > 400) {
            sendLog(F("Zumo speed out of range (-400..400)."));
            break;
          }
          if (si1 != 0) {
            debugLog(String("setLeftSpeed(") + si1 + ")");
          }
          zumoMotors->setLeftSpeed(si1);
          break;
        case 3: // set right speed
          if (!expectArgs(2)) break;
          si1 = readSignedInt();
          if (zumoMotors == NULL) {
            sendLog(F("ZumoMotors not initialized."));
            break;
          }
          if (si1 < -400 || si1 > 400) {
            sendLog(F("Zumo speed out of range (-400..400)."));
            break;
          }
          if (si1 != 0) {
            debugLog(String("setRightSpeed(") + si1 + ")");
          }
          zumoMotors->setRightSpeed(si1);
          break;
        default:
          sendLog(F("Unknown Zumo command."));
          break;
      }
      break;
#endif

    case 6: // OLED Display
      switch (proc) {
        case 1: // init
          if (!expectArgs(2)) break;
          i1 = readInt();
          oledInitialized = display.begin(SSD1306_SWITCHCAPVCC, i1);
          if (!oledInitialized) {
            sendLog(F("OLED init failed."));
          }
          break;
        case 2: // clearDisplay
          if (!expectArgs(0)) break;
          if (!oledInitialized) {
            sendLog(F("OLED not initialized."));
            break;
          }
          display.clearDisplay();
          display.setTextSize(1);
          display.setTextColor(WHITE);
          display.setCursor(0, 0);
          display.display();
          break;
        case 3: { // println
          char* str = readString();
          if (str == NULL) break;
          if (!oledInitialized) {
            sendLog(F("OLED not initialized."));
            break;
          }
          display.println(str);
          display.display();
          break;
        }
        case 4: // startscrollright
          if (!expectArgs(2)) break;
          b1 = readByte();
          b2 = readByte();
          if (!oledInitialized) {
            sendLog(F("OLED not initialized."));
            break;
          }
          display.startscrollright(b1, b2);
          break;
        case 5: // stopscroll
          if (!expectArgs(0)) break;
          if (!oledInitialized) {
            sendLog(F("OLED not initialized."));
            break;
          }
          display.stopscroll();
          break;
        case 6: // startscrolldiagright
          if (!expectArgs(2)) break;
          b1 = readByte();
          b2 = readByte();
          if (!oledInitialized) {
            sendLog(F("OLED not initialized."));
            break;
          }
          display.startscrolldiagright(b1, b2);
          break;
        case 7: // startscrollleft
          if (!expectArgs(2)) break;
          b1 = readByte();
          b2 = readByte();
          if (!oledInitialized) {
            sendLog(F("OLED not initialized."));
            break;
          }
          display.startscrollleft(b1, b2);
          break;
        case 8: // startscrolldiagleft
          if (!expectArgs(2)) break;
          b1 = readByte();
          b2 = readByte();
          if (!oledInitialized) {
            sendLog(F("OLED not initialized."));
            break;
          }
          display.startscrolldiagleft(b1, b2);
          break;
        case 9: // setTextSize
          if (!expectArgs(1)) break;
          b1 = readByte();
          if (!oledInitialized) {
            sendLog(F("OLED not initialized."));
            break;
          }
          display.setTextSize(b1);
          break;
        case 10: // setTextColor
          if (!expectArgs(2)) break;
          i1 = readInt();
          if (!oledInitialized) {
            sendLog(F("OLED not initialized."));
            break;
          }
          display.setTextColor(i1);
          break;
        default:
          sendLog(F("Unknown OLED command."));
          break;
      }
      break;

    default:
      sendLog(F("Unknown namespace."));
      break;
  }
}
