// #include ~/work/kojo-arduino/ka-bridge-wifi.kojo

switchToScriptEditingPerspective()
// Default is "kojo-esp32.local" (mDNS). Set to the IP printed in Serial Monitor if needed:
// boardHost = "192.168.1.50"

val ledPin = 13
val pullupPin = 14 // leave unconnected; INPUT_PULLUP reads HIGH (1)
val adcPin = 1     // safe ADC1 pin on ESP32-S3

val batchSize = 100
var totalOps = 0L
var batchNum = 0

def expectReject(label: String)(block: => Unit) {
    try {
        block
        throw new RuntimeException(s"FAILED: $label should have been rejected!")
    }
    catch {
        case e: IllegalArgumentException =>
            println(s"PASS [client validation] $label -> ${e.getMessage}")
    }
}

def setup() {
    pinMode(ledPin, OUTPUT)
    pinMode(pullupPin, INPUT_PULLUP)

    println("=== 1. Client-side pre-send validation checks ===")
    expectReject("analogWrite > 255") { analogWrite(ledPin, 256) }
    expectReject("analogWrite < 0") { analogWrite(ledPin, -1) }
    expectReject("tone freq == 0") { tone(ledPin, 0) }
    expectReject("negative pin") { pinMode(-1, OUTPUT) }

    println("=== 2. Firmware-side reserved GPIO guard (expect [ESP32-Log]) ===")
    pinMode(33, OUTPUT) // ESP32-S3 flash/PSRAM pin -- must be rejected safely

    val v = digitalRead(pullupPin)
    require(v == HIGH, s"Expected HIGH on pullupPin($pullupPin), got $v")
    println(s"PASS [session healthy after rejections] digitalRead($pullupPin) = $v")
    println("=== 3. Starting sustained throughput & latency stress loop (press Stop to end) ===")
}

def loop() {
    batchNum += 1
    var minMs = Double.MaxValue
    var maxMs = 0.0
    var sumMs = 0.0
    val batchStartNs = System.nanoTime()

    var i = 0
    while (i < batchSize) {
        // Smooth PWM triangle wave on the LED so you can visually see the loop running
        val duty = if (i < batchSize / 2) (i * 5) % 256 else ((batchSize - i) * 5) % 256
        analogWrite(ledPin, duty)

        // Timed round-trip read + value verification
        val t0 = System.nanoTime()
        val pinVal = digitalRead(pullupPin)
        val dtMs = (System.nanoTime() - t0) / 1e6
        require(pinVal == HIGH, s"Unexpected digitalRead($pullupPin) = $pinVal at op $totalOps")

        if (dtMs < minMs) minMs = dtMs
        if (dtMs > maxMs) maxMs = dtMs
        sumMs += dtMs

        // Periodic ADC read
        if (i % 10 == 0) {
            val adc = analogRead(adcPin)
            require(adc >= 0 && adc <= 4095, s"Out-of-range analogRead($adcPin) = $adc")
        }

        totalOps += 2 // analogWrite + digitalRead (+ occasional analogRead)
        i += 1
    }

    val batchSec = (System.nanoTime() - batchStartNs) / 1e9
    val rttAvg = sumMs / batchSize
    val opsPerSec = (batchSize * 2.1) / batchSec
    println(
        f"Batch #$batchNum%3d | totalOps=$totalOps%6d | ~${opsPerSec}%.0f ops/s | " +
        f"digitalRead RTT min=${minMs}%.2fms avg=${rttAvg}%.2fms max=${maxMs}%.2fms"
    )
}
