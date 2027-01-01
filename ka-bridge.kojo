/*
 * Copyright (C) 2014-2018 Lalit Pant <pant.lalit@gmail.com>
 *
 * The contents of this file are subject to the GNU General Public License
 * Version 3 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of
 * the License at http://www.gnu.org/copyleft/gpl.html
 *
 * USB-Serial client bridge for ka_bridge.ino (AVR Arduino) and
 * ka_bridge_esp32.ino (ESP32 / ESP32-S3).
 */

import jssc.SerialPortList
import jssc.SerialPort
import jssc.SerialPortEventListener
import jssc.SerialPortEvent
import concurrent.{Await, Promise, TimeoutException}
import concurrent.duration._
import java.nio.ByteBuffer
import java.util.{Date, Timer, TimerTask}

clearOutput()

val MaxArduinoInt = 65536
val MaxArduinoByte = 256
val MaxPacketSize = 64
val MaxArduinoStringBytes = 60 // 64-byte payload minus namespace, procedure, and string length
val FrameTimeoutMs = 1000L
val RequestTimeout = 5.seconds

final class PendingRequest[T](
    val retType: Int,
    val ns: Int,
    val proc: Int,
    val expectedPayloadLen: Int,
    val promise: Promise[T] = Promise[T]()
)

@volatile var serialPort: SerialPort = _
@volatile var activeReader: SerialPortReader = _
@volatile var closing: Boolean = false
@volatile var sessionFault: Throwable = _
@volatile var pendingRequest: PendingRequest[_] = _
val sessionLock = new AnyRef
val writeLock = new AnyRef

val debug = false
def debugMsg(msg: => String) {
    if (debug) {
        println(msg)
    }
}

def ensureConnected() {
    val fault = sessionFault
    if (fault != null) {
        throw new IllegalStateException(s"Serial bridge session closed: ${fault.getMessage}", fault)
    }
    if (closing || serialPort == null || !serialPort.isOpened()) {
        throw new IllegalStateException("Serial bridge is not connected.")
    }
}

def closePortQuietly(port: SerialPort, purge: Boolean = false) {
    if (port == null) return
    try {
        if (port.isOpened()) {
            if (purge) {
                try {
                    port.purgePort(SerialPort.PURGE_RXCLEAR | SerialPort.PURGE_TXCLEAR)
                }
                catch { case _: Throwable => }
            }
            port.closePort()
        }
    }
    catch {
        case _: Throwable =>
    }
}

def faultSession(cause: Throwable, targetPort: SerialPort = serialPort) {
    val (toClose, readerToStop) = sessionLock.synchronized {
        if (targetPort != null && targetPort != serialPort) {
            (None, None) // stale callback from an already-replaced port
        }
        else {
            if (sessionFault == null) {
                sessionFault = cause
            }
            val req = pendingRequest
            pendingRequest = null
            if (req != null && !req.promise.isCompleted) {
                req.promise.tryFailure(cause)
            }
            val p = serialPort
            val r = activeReader
            activeReader = null
            (Option(p), Option(r))
        }
    }
    readerToStop.foreach(_.shutdown())
    toClose.foreach(closePortQuietly(_))
}

def writeArray(arr: Array[Byte]) {
    writeLock.synchronized {
        ensureConnected()
        val p = serialPort
        try {
            debugMsg(s"Arduino <- ${arr.toList}")
            val ok = p.writeBytes(arr)
            if (!ok) {
                throw new IllegalStateException("Failed to write command packet to serial port.")
            }
        }
        catch {
            case t: Throwable =>
                faultSession(t, p)
                throw t
        }
    }
}

def sendAndAwait[T](
    command: Array[Byte],
    retType: Int,
    ns: Int,
    proc: Int,
    expectedPayloadLen: Int
): T = {
    val req = new PendingRequest[T](retType, ns, proc, expectedPayloadLen)
    val p = sessionLock.synchronized {
        ensureConnected()
        if (pendingRequest != null) {
            throw new IllegalStateException("Concurrent bridge requests are not supported.")
        }
        pendingRequest = req
        serialPort
    }

    try {
        writeArray(command)
        Await.result(req.promise.future, RequestTimeout)
    }
    catch {
        case _: TimeoutException =>
            val err = new TimeoutException(
                s"Timed out waiting for reply (ns=$ns, proc=$proc); closing serial session."
            )
            faultSession(err, p)
            throw err
        case t: InterruptedException =>
            closing = true
            sessionLock.synchronized {
                if (pendingRequest eq req) {
                    pendingRequest = null
                }
            }
            throw t
        case t: Throwable =>
            sessionLock.synchronized {
                if (pendingRequest eq req) {
                    pendingRequest = null
                }
            }
            if (!closing) {
                faultSession(t, p)
            }
            throw t
    }
}

def checkPin(pin: Byte, context: String) {
    require(pin >= 0, s"$context - pin must be non-negative, got: $pin")
}

def checkUnsignedByte(v: Int, context: String) {
    require(v >= 0 && v < MaxArduinoByte, s"$context - value must be in 0..${MaxArduinoByte - 1}, got: $v")
}

def checkUnsignedInt(i: Int, context: String) {
    require(i >= 0 && i < MaxArduinoInt, s"$context - unsigned 16-bit int must be in 0..${MaxArduinoInt - 1}, got: $i")
}

def checkSignedInt(i: Int, context: String) {
    require(i >= Short.MinValue && i <= Short.MaxValue, s"$context - signed 16-bit int must be in ${Short.MinValue}..${Short.MaxValue}, got: $i")
}

def encodeAscii(s: String, context: String): Array[Byte] = {
    require(s != null, s"$context - string must not be null")
    var idx = 0
    while (idx < s.length) {
        val ch = s.charAt(idx)
        require(ch <= 0x7F, s"$context - non-ASCII character at index $idx (code ${ch.toInt})")
        idx += 1
    }
    val data = s.getBytes("US-ASCII")
    require(data.length <= MaxArduinoStringBytes, s"$context - text must be at most $MaxArduinoStringBytes encoded bytes, got: ${data.length}")
    data
}

class SerialPortReader(val port: SerialPort) extends SerialPortEventListener {
    private var currData = ByteBuffer.allocate(0)
    private var state = 1 // 1 = waiting for packet length, 2 = reading packet payload
    private var packetSize = 0
    private var lastByteMs = 0L
    private var stopped = false
    private val frameTimer = new Timer("kojo-serial-frame-timer", true)
    private var timeoutTask: TimerTask = _

    def shutdown(): Unit = synchronized {
        stopped = true
        cancelTimeoutTask()
        frameTimer.cancel()
    }

    private def cancelTimeoutTask() {
        if (timeoutTask != null) {
            timeoutTask.cancel()
            timeoutTask = null
        }
    }

    private def armTimeoutTask() {
        cancelTimeoutTask()
        if (stopped) return
        val scheduledAt = lastByteMs
        val task = new TimerTask {
            def run() {
                onFrameTimeout(scheduledAt)
            }
        }
        timeoutTask = task
        try {
            frameTimer.schedule(task, FrameTimeoutMs)
        }
        catch {
            case _: IllegalStateException =>
        }
    }

    private def onFrameTimeout(expectedByteMs: Long) {
        val timedOut = synchronized {
            !stopped && state == 2 && lastByteMs == expectedByteMs &&
            (System.currentTimeMillis() - lastByteMs >= FrameTimeoutMs)
        }
        if (timedOut && !closing && sessionFault == null && port == serialPort) {
            val err = new TimeoutException(s"Incomplete reply frame timed out after ${FrameTimeoutMs}ms.")
            println(s"Serial bridge protocol error: ${err.getMessage}")
            faultSession(err, port)
        }
    }

    def serialEvent(event: SerialPortEvent) = synchronized {
        if (stopped || closing || sessionFault != null || port != serialPort) {
            // Ignore late events for a closed/replaced session
        }
        else if (event.isRXCHAR && event.getEventValue > 0) {
            try {
                val now = System.currentTimeMillis()
                if (state == 2 && (now - lastByteMs >= FrameTimeoutMs)) {
                    throw new TimeoutException(s"Incomplete reply frame timed out after ${FrameTimeoutMs}ms.")
                }
                val data = port.readBytes(event.getEventValue)
                if (data != null && data.length > 0) {
                    lastByteMs = now
                    debugMsg(s"Arduino -> ${data.toList}")
                    if (currData.hasRemaining) {
                        val combinedData = ByteBuffer.allocate(currData.remaining + data.length)
                        combinedData.put(currData)
                        combinedData.put(data)
                        currData = combinedData
                        currData.flip()
                    }
                    else {
                        currData = ByteBuffer.wrap(data)
                    }
                    parseBuffer()
                }
            }
            catch {
                case e: Throwable =>
                    if (!closing && sessionFault == null && port == serialPort) {
                        println(s"Serial bridge read/protocol error: ${e.getMessage}")
                        faultSession(e, port)
                    }
            }
        }
    }

    private def parseBuffer() {
        var keepGoing = true
        while (keepGoing && !stopped && sessionFault == null && currData.hasRemaining) {
            state match {
                case 1 =>
                    packetSize = currData.get() & 0xFF
                    if (packetSize < 3 || packetSize > MaxPacketSize) {
                        throw new IllegalStateException(s"Invalid reply packet size: $packetSize")
                    }
                    state = 2
                    if (currData.remaining() >= packetSize) {
                        dispatchReply()
                    }
                    else {
                        armTimeoutTask()
                        keepGoing = false
                    }
                case 2 =>
                    if (currData.remaining() >= packetSize) {
                        dispatchReply()
                    }
                    else {
                        armTimeoutTask()
                        keepGoing = false
                    }
            }
        }
    }

    private def dispatchReply() {
        cancelTimeoutTask()
        val payload = new Array[Byte](packetSize)
        currData.get(payload)
        state = 1

        val retType = payload(0) & 0xFF
        val ns = payload(1) & 0xFF
        val proc = payload(2) & 0xFF

        retType match {
            case 3 => // log string (handled independently of pending requests)
                if (ns != 0 || proc != 255) {
                    throw new IllegalStateException(s"Unexpected log reply header: ns=$ns, proc=$proc")
                }
                val msg = new String(payload, 3, packetSize - 3, "US-ASCII")
                println(s"[Arduino-Log] $msg")

            case 1 | 2 | 4 =>
                val expectedSize = retType match {
                    case 1 => 4
                    case 2 => 5
                    case 4 => 7
                }
                if (packetSize != expectedSize) {
                    throw new IllegalStateException(
                        s"Malformed reply (retType=$retType): expected $expectedSize bytes, got $packetSize"
                    )
                }

                val matched: PendingRequest[_] = sessionLock.synchronized {
                    val req = pendingRequest
                    if (
                        req != null &&
                        !req.promise.isCompleted &&
                        req.retType == retType &&
                        req.ns == ns &&
                        req.proc == proc &&
                        req.expectedPayloadLen == packetSize
                    ) {
                        pendingRequest = null
                        req
                    }
                    else {
                        null
                    }
                }

                if (matched == null) {
                    throw new IllegalStateException(
                        s"Unexpected numeric reply (retType=$retType, ns=$ns, proc=$proc)."
                    )
                }

                retType match {
                    case 1 =>
                        matched.asInstanceOf[PendingRequest[Byte]].promise.trySuccess(payload(3))
                    case 2 =>
                        val lo = payload(3) & 0xFF
                        val hi = payload(4) & 0xFF
                        matched.asInstanceOf[PendingRequest[Int]].promise.trySuccess((hi << 8) | lo)
                    case 4 =>
                        val b0: Long = payload(3) & 0xFFL
                        val b1: Long = payload(4) & 0xFFL
                        val b2: Long = payload(5) & 0xFFL
                        val b3: Long = payload(6) & 0xFFL
                        matched.asInstanceOf[PendingRequest[Long]].promise.trySuccess(
                            (b3 << 24) | (b2 << 16) | (b1 << 8) | b0
                        )
                }

            case _ =>
                throw new IllegalStateException(s"Unknown reply type: $retType")
        }
    }
}

import language.implicitConversions
implicit def i2b(i: Int) = i.toByte

runInBackground {
    def openAndConfigure(portName: String): SerialPort = {
        val port = new SerialPort(portName)
        println(s"Opening port: $portName (and resetting Arduino board)...")
        if (!port.openPort()) {
            throw new IllegalStateException(s"openPort() returned false for $portName")
        }
        try {
            if (!port.setParams(
                SerialPort.BAUDRATE_115200,
                SerialPort.DATABITS_8,
                SerialPort.STOPBITS_1,
                SerialPort.PARITY_NONE)) {
                throw new IllegalStateException(s"setParams() returned false for $portName")
            }
            port
        }
        catch {
            case t: Throwable =>
                closePortQuietly(port)
                throw t
        }
    }

    def attachReader(port: SerialPort): SerialPortReader = {
        // Clear any stale bytes or ESP32 ROM boot banner received during reset
        port.purgePort(SerialPort.PURGE_RXCLEAR)
        if (!port.setEventsMask(SerialPort.MASK_RXCHAR)) {
            throw new IllegalStateException("setEventsMask() returned false.")
        }
        val reader = new SerialPortReader(port)
        sessionLock.synchronized {
            serialPort = port
            activeReader = reader
            closing = false
            sessionFault = null
            pendingRequest = null
        }
        port.addEventListener(reader)
        reader
    }

    def cleanupProbe(port: SerialPort, reader: SerialPortReader) {
        sessionLock.synchronized {
            if (activeReader eq reader) activeReader = null
            if (serialPort eq port) serialPort = null
            pendingRequest = null
            sessionFault = null
        }
        if (reader != null) reader.shutdown()
        closePortQuietly(port)
    }

    def ping(): Boolean = {
        try {
            val ret = sendAndAwait[Int](Array[Byte](2, 0, 1), retType = 2, ns = 0, proc = 1, expectedPayloadLen = 5)
            ret == 0xF0F0
        }
        catch {
            case e: InterruptedException =>
                throw e
            case e: Exception =>
                println(s"Ping hurdle: $e")
                false
        }
    }

    def connectAndCheck(portName: String): Boolean = {
        var port: SerialPort = null
        var reader: SerialPortReader = null
        try {
            port = openAndConfigure(portName)
            debugMsg("Connection done; waiting for board startup...")
            pause(2)
            reader = attachReader(port)
            debugMsg("Pinging...")
            val good = ping()
            if (!good) {
                cleanupProbe(port, reader)
            }
            good
        }
        catch {
            case e: InterruptedException =>
                cleanupProbe(port, reader)
                throw e
            case t: Throwable =>
                cleanupProbe(port, reader)
                println(s"Connect hurdle: $t")
                false
        }
    }

    var arduinoPort: Option[String] = None
    val prefs = builtins.kojoCtx.asInstanceOf[net.kogics.kojo.lite.KojoCtx].prefs
    val knownPort = prefs.get("arduino.port", null)
    if (knownPort != null) {
        println(s"Last successful connection to: $knownPort")
        val good = connectAndCheck(knownPort)
        if (good) {
            arduinoPort = Some(knownPort)
        }
    }
    if (!arduinoPort.isDefined) {
        val names = SerialPortList.getPortNames
        println(s"Available Ports: ${names.toList}")
        val candidates = if (knownPort != null) names.filterNot(_ == knownPort) else names
        arduinoPort = candidates.find { portName =>
            val good = connectAndCheck(portName)
            if (good) {
                prefs.put("arduino.port", portName)
            }
            else {
                println(s"Port does not have the Kojo-Arduino bridge running at the other end: $portName")
            }
            good
        }
    }
    if (!arduinoPort.isDefined) {
        throw new RuntimeException("Unable to find an Arduino port with the Kojo-Arduino bridge running at the other end.")
    }

    var closed = false
    def done() {
        if (closed) return
        closed = true
        closing = true
        println("")
        println(s"Closing port: ${arduinoPort.get}")
        println(s"Stopped at: ${new Date}")
        println("--")
        val (p, r) = sessionLock.synchronized {
            val req = pendingRequest
            pendingRequest = null
            if (req != null && !req.promise.isCompleted) {
                req.promise.tryFailure(new IllegalStateException("Serial bridge stopped."))
            }
            val port = serialPort
            val reader = activeReader
            activeReader = null
            (port, reader)
        }
        if (r != null) r.shutdown()
        closePortQuietly(p, purge = true)
    }

    println(s"Started at: ${new Date}")
    println("--")
    try {
        setup()
        repeatWhile(true) {
            // thread is interrupted when stop button is pressed
            loop()
        }
    }
    finally {
        done()
    }
}

// API

def pinMode(pin: Byte, mode: Byte) {
    // INPUT - 0; OUTPUT - 1; INPUT_PULLUP - 2
    checkPin(pin, "pinMode()")
    require(mode == INPUT || mode == OUTPUT || mode == INPUT_PULLUP, s"pinMode() - invalid mode: $mode")
    val command = Array[Byte](4, 1, 1, pin, mode)
    writeArray(command)
}

def digitalWrite(pin: Byte, value: Byte) {
    // LOW - 0; HIGH - 1
    checkPin(pin, "digitalWrite()")
    require(value == LOW || value == HIGH, s"digitalWrite() - value must be LOW(0) or HIGH(1), got: $value")
    val command = Array[Byte](4, 1, 2, pin, value)
    writeArray(command)
}

def digitalRead(pin: Byte): Byte = {
    checkPin(pin, "digitalRead()")
    val command = Array[Byte](3, 1, 3, pin)
    sendAndAwait[Byte](command, retType = 1, ns = 1, proc = 3, expectedPayloadLen = 4)
}

def analogWrite(pin: Byte, value: Int) {
    checkPin(pin, "analogWrite()")
    checkUnsignedByte(value, "analogWrite()")
    val command = Array[Byte](4, 1, 7, pin, value.toByte)
    writeArray(command)
}

def analogRead(pin: Byte): Int = {
    checkPin(pin, "analogRead()")
    val command = Array[Byte](3, 1, 4, pin)
    sendAndAwait[Int](command, retType = 2, ns = 1, proc = 4, expectedPayloadLen = 5)
}

def tone(pin: Byte, freq: Int) {
    checkPin(pin, "tone()")
    require(freq >= 1 && freq < MaxArduinoInt, s"tone() - freq must be in 1..${MaxArduinoInt - 1}, got: $freq")
    val command = Array[Byte](
        5, 1, 5, pin,
        (freq & 0x00FF).toByte,
        ((freq >> 8) & 0x00FF).toByte
    )
    writeArray(command)
}

def tone(pin: Byte, freq: Int, duration: Int) {
    checkPin(pin, "tone()")
    require(freq >= 1 && freq < MaxArduinoInt, s"tone() - freq must be in 1..${MaxArduinoInt - 1}, got: $freq")
    checkUnsignedInt(duration, "tone() duration")
    val command = Array[Byte](
        7, 1, 8, pin,
        (freq & 0x00FF).toByte,
        ((freq >> 8) & 0x00FF).toByte,
        (duration & 0x00FF).toByte,
        ((duration >> 8) & 0x00FF).toByte
    )
    writeArray(command)
}

def noTone(pin: Byte) {
    checkPin(pin, "noTone()")
    writeArray(Array[Byte](3, 1, 6, pin))
}

object Servo {
    // proxy for servo library
    // namespace (ns) = 2
    def attach(pin: Byte) {
        checkPin(pin, "Servo.attach()")
        val command = Array[Byte](3, 2, 1, pin)
        writeArray(command)
    }

    def write(angle: Int) {
        checkUnsignedByte(angle, "Servo.write()")
        val command = Array[Byte](3, 2, 2, angle.toByte)
        writeArray(command)
    }
}

object SoftSerial {
    // proxy for Softserial library
    // namespace (ns) = 3

    def begin(baud: Int) {
        require(baud >= 1 && baud < MaxArduinoInt, s"SoftSerial.begin() - baud must be in 1..${MaxArduinoInt - 1}, got: $baud")
        val command = Array[Byte](
            4, 3, 1,
            (baud & 0x00FF).toByte,
            ((baud >> 8) & 0x00FF).toByte
        )
        writeArray(command)
    }

    def available(): Int = {
        val command = Array[Byte](2, 3, 2)
        sendAndAwait[Int](command, retType = 2, ns = 3, proc = 2, expectedPayloadLen = 5)
    }

    def read(): Int = {
        val command = Array[Byte](2, 3, 3)
        sendAndAwait[Int](command, retType = 2, ns = 3, proc = 3, expectedPayloadLen = 5)
    }

    def println(s: String): Int = {
        val data = encodeAscii(s, "SoftSerial.println()")
        val len = data.length
        val command = new Array[Byte](1 + 2 + 2 + len)
        command(0) = (2 + 2 + len).toByte
        command(1) = 3
        command(2) = 4
        command(3) = (len & 0x00FF).toByte
        command(4) = ((len >> 8) & 0x00FF).toByte
        System.arraycopy(data, 0, command, 5, len)
        sendAndAwait[Int](command, retType = 2, ns = 3, proc = 4, expectedPayloadLen = 5)
    }
}

object UltraSonic {
    // proxy for ultrasonic sensor
    // namespace (ns) = 4

    def init(triggerPin: Byte, echoPin: Byte) {
        checkPin(triggerPin, "UltraSonic.init() triggerPin")
        checkPin(echoPin, "UltraSonic.init() echoPin")
        val command = Array[Byte](4, 4, 1, triggerPin, echoPin)
        writeArray(command)
    }

    def pingMicroSecs(): Long = {
        val command = Array[Byte](2, 4, 2)
        sendAndAwait[Long](command, retType = 4, ns = 4, proc = 2, expectedPayloadLen = 7)
    }
}

object ZumoMotors {
    // proxy for Zumo motors
    // namespace (ns) = 5

    private def buildSpeedCommand(proc: Byte, speed: Int, context: String): Array[Byte] = {
        require(speed >= -400 && speed <= 400, s"$context - speed must be in -400..400, got: $speed")
        checkSignedInt(speed, context)
        val s = speed.toShort
        Array[Byte](
            4, 5, proc,
            (s & 0x00FF).toByte,
            ((s >> 8) & 0x00FF).toByte
        )
    }

    def init() {
        writeArray(Array[Byte](2, 5, 1))
    }

    def setLeftSpeed(speed: Int) {
        writeArray(buildSpeedCommand(2, speed, "ZumoMotors.setLeftSpeed()"))
    }

    def setRightSpeed(speed: Int) {
        writeArray(buildSpeedCommand(3, speed, "ZumoMotors.setRightSpeed()"))
    }
}

object Oled {
    // proxy for oled display
    // namespace (ns) = 6

    def init(i2CAddr: Int) {
        checkUnsignedInt(i2CAddr, "Oled.init()")
        val command = Array[Byte](
            4, 6, 1,
            (i2CAddr & 0x00FF).toByte,
            ((i2CAddr >> 8) & 0x00FF).toByte
        )
        writeArray(command)
    }

    def clearDisplay() {
        writeArray(Array[Byte](2, 6, 2))
    }

    def println(msg: String) {
        val data = encodeAscii(msg, "Oled.println()")
        val len = data.length
        val command = new Array[Byte](1 + 2 + 2 + len)
        command(0) = (2 + 2 + len).toByte
        command(1) = 6
        command(2) = 3
        command(3) = (len & 0x00FF).toByte
        command(4) = ((len >> 8) & 0x00FF).toByte
        System.arraycopy(data, 0, command, 5, len)
        writeArray(command)
    }

    def startScrollRight(start: Byte, end: Byte) {
        require(start >= 0 && end >= 0, s"Oled.startScrollRight() - page bounds must be non-negative: ($start, $end)")
        writeArray(Array[Byte](4, 6, 4, start, end))
    }

    def stopScroll() {
        writeArray(Array[Byte](2, 6, 5))
    }

    def startScrollDiagRight(start: Byte, end: Byte) {
        require(start >= 0 && end >= 0, s"Oled.startScrollDiagRight() - page bounds must be non-negative: ($start, $end)")
        writeArray(Array[Byte](4, 6, 6, start, end))
    }

    def startScrollLeft(start: Byte, end: Byte) {
        require(start >= 0 && end >= 0, s"Oled.startScrollLeft() - page bounds must be non-negative: ($start, $end)")
        writeArray(Array[Byte](4, 6, 7, start, end))
    }

    def startScrollDiagLeft(start: Byte, end: Byte) {
        require(start >= 0 && end >= 0, s"Oled.startScrollDiagLeft() - page bounds must be non-negative: ($start, $end)")
        writeArray(Array[Byte](4, 6, 8, start, end))
    }

    def setTextSize(size: Byte) {
        require(size >= 1, s"Oled.setTextSize() - size must be >= 1, got: $size")
        writeArray(Array[Byte](3, 6, 9, size))
    }

    def setTextColor(color: Int) {
        checkUnsignedInt(color, "Oled.setTextColor()")
        val command = Array[Byte](
            4, 6, 10,
            (color & 0x00FF).toByte,
            ((color >> 8) & 0x00FF).toByte
        )
        writeArray(command)
    }
}

val INPUT, LOW = 0.toByte
val OUTPUT, HIGH = 1.toByte
val INPUT_PULLUP = 2.toByte

def delay(n: Long) = Thread.sleep(n)
def millis = epochTimeMillis

// uncomment setup and loop methods below to compile/run this file standalone
//def setup() {
//}
//
//def loop() {
//}
