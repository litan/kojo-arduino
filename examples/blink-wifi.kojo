// #include ~/work/kojo-arduino/ka-bridge-wifi.kojo

switchToScriptEditingPerspective()
// Default is "kojo-esp32.local" (mDNS). Set to the IP printed in Serial Monitor if needed:
// boardHost = "192.168.1.50"

val ledPin = 13
val pauseTime = 1000

def setup() {
    pinMode(ledPin, OUTPUT)
}

def loop() {
    digitalWrite(ledPin, HIGH)
    delay(pauseTime)
    digitalWrite(ledPin, LOW)
    delay(pauseTime)
}
