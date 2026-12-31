/*
 * Copyright (C) 2014-2018 Lalit Pant <pant.lalit@gmail.com>
 *
 * The contents of this file are subject to the GNU General Public License
 * Version 3 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of
 * the License at http://www.gnu.org/copyleft/gpl.html
 *
 * Wi-Fi / TCP client bridge for ka_bridge_esp32_wifi.ino.
 */

import java.io.{BufferedInputStream, DataInputStream, EOFException, OutputStream}
import java.net.{InetSocketAddress, Socket, SocketException, SocketTimeoutException, UnknownHostException}
import java.util.Date
import concurrent.{Await, Promise, TimeoutException}
import concurrent.duration._

clearOutput()

// Override in your Kojo script if needed, e.g.:
//   boardHost = "192.168.1.50"
@volatile var boardHost: String = "kojo-esp32.local"
@volatile var boardPort: Int = 7777

val MaxArduinoInt = 65536
val MaxArduinoByte = 256
val MaxPacketSize = 64
val ConnectTimeoutMs = 5000
val FrameTimeoutMs = 1000
val RequestTimeout = 5.seconds

final class PendingRequest[T](
    val retType: Int,
    val ns: Int,
    val proc: Int,
    val expectedPayloadLen: Int,
    val promise: Promise[T] = Promise[T]()
)

@volatile var tcpSocket: Socket = _
@volatile var tcpOut: OutputStream = _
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
        throw new IllegalStateException(s"Wi-Fi bridge session closed: ${fault.getMessage}", fault)
    }
    if (closing || tcpOut == null || tcpSocket == null || tcpSocket.isClosed) {
        throw new IllegalStateException("Wi-Fi bridge is not connected.")
    }
}

def faultSession(cause: Throwable, targetSocket: Socket = tcpSocket) {
    val toClose: Option[Socket] = sessionLock.synchronized {
        if (targetSocket != null && targetSocket != tcpSocket) {
            None // stale callback from an already-replaced session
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
            val s = tcpSocket
            tcpOut = null
            Option(s)
        }
    }
    toClose.foreach { s =>
        try {
            if (!s.isClosed) s.close()
        }
        catch {
            case _: Throwable =>
        }
    }
}

def writeArray(arr: Array[Byte]) {
    writeLock.synchronized {
        ensureConnected()
        val s = tcpSocket
        try {
            debugMsg(s"ESP32 <- ${arr.toList}")
            tcpOut.write(arr)
            tcpOut.flush()
        }
        catch {
            case t: Throwable =>
                faultSession(t, s)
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
    val s = sessionLock.synchronized {
        ensureConnected()
        if (pendingRequest != null) {
            throw new IllegalStateException("Concurrent bridge requests are not supported.")
        }
        pendingRequest = req
        tcpSocket
    }

    try {
        writeArray(command)
        Await.result(req.promise.future, RequestTimeout)
    }
    catch {
        case t: TimeoutException =>
            val err = new TimeoutException(
                s"Timed out waiting for reply (ns=$ns, proc=$proc); closing Wi-Fi session."
            )
            faultSession(err, s)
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
                faultSession(t, s)
            }
            throw t
    }
}

def checkPin(pin: Byte, context: String) {
    require(pin >= 0, s"$context - pin must be non-negative, got: $pin")
}

def checkUnsignedInt(i: Int, context: String) {
    require(i >= 0 && i < MaxArduinoInt, s"$context - unsigned 16-bit int must be in 0..${MaxArduinoInt - 1}, got: $i")
}

def startReaderThread(socket: Socket): Thread = {
    val t = new Thread(new Runnable {
        def run() {
            val in = new DataInputStream(new BufferedInputStream(socket.getInputStream))
            try {
                while (!closing && !socket.isClosed) {
                    socket.setSoTimeout(0) // idle wait between frames
                    val rawSize = in.read()
                    if (rawSize < 0) {
                        throw new EOFException("ESP32 closed the TCP connection.")
                    }
                    val packetSize = rawSize & 0xFF
                    if (packetSize < 3 || packetSize > MaxPacketSize) {
                        throw new IllegalStateException(s"Invalid reply packet size: $packetSize")
                    }

                    val payload = new Array[Byte](packetSize)
                    socket.setSoTimeout(FrameTimeoutMs) // bound incomplete frames
                    try {
                        in.readFully(payload)
                    }
                    catch {
                        case e: SocketTimeoutException =>
                            throw new SocketTimeoutException(
                                s"Incomplete reply frame timed out after ${FrameTimeoutMs}ms."
                            )
                    }
                    socket.setSoTimeout(0)
                    debugMsg(s"ESP32 -> $packetSize :: ${payload.toList}")

                    val retType = payload(0) & 0xFF
                    val ns = payload(1) & 0xFF
                    val proc = payload(2) & 0xFF

                    retType match {
                        case 3 => // log string (handled independently of pending requests)
                            if (ns != 0 || proc != 255) {
                                throw new IllegalStateException(s"Unexpected log reply header: ns=$ns, proc=$proc")
                            }
                            val msg = new String(payload, 3, packetSize - 3, "US-ASCII")
                            println(s"[ESP32-Log] $msg")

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
            catch {
                case _: SocketException if closing || sessionFault != null =>
                    // Expected on orderly shutdown or session fault
                case e: Throwable =>
                    if (!closing && sessionFault == null) {
                        println(s"Wi-Fi bridge protocol/read error: ${e.getMessage}")
                        faultSession(e, socket)
                    }
            }
        }
    }, "kojo-esp32-tcp-reader")
    t.setDaemon(true)
    t.start()
    t
}

import language.implicitConversions
implicit def i2b(i: Int) = i.toByte

runInBackground {
    // Allow top-level script assignments (like boardHost = "192.168.x.x") to run first
    Thread.sleep(50)

    def connect(host: String, port: Int) {
        require(host != null && host.trim.nonEmpty, "boardHost must be non-empty.")
        require(port >= 1 && port <= 65535, s"boardPort must be in 1..65535, got: $port")

        println(s"Connecting to ESP32 at $host:$port ...")
        val s = new Socket()
        s.setTcpNoDelay(true)
        try {
            s.connect(new InetSocketAddress(host, port), ConnectTimeoutMs)
            val out = s.getOutputStream
            sessionLock.synchronized {
                tcpSocket = s
                tcpOut = out
                closing = false
                sessionFault = null
                pendingRequest = null
            }
            startReaderThread(s)
        }
        catch {
            case e: UnknownHostException =>
                try { s.close() } catch { case _: Throwable => }
                throw new RuntimeException(
                    s"Could not resolve '$host'. Check the IP printed in Arduino Serial Monitor and set: boardHost = \"192.168.x.x\"",
                    e
                )
            case t: Throwable =>
                try { s.close() } catch { case _: Throwable => }
                throw t
        }
    }

    def ping(): Boolean = {
        val ret = sendAndAwait[Int](Array[Byte](2, 0, 1), retType = 2, ns = 0, proc = 1, expectedPayloadLen = 5)
        ret == 0xF0F0
    }

    var closed = false
    def done() {
        if (closed) return
        closed = true
        closing = true
        println("")
        println(s"Closing Wi-Fi connection: $boardHost:$boardPort")
        println(s"Stopped at: ${new Date}")
        println("--")
        val s = sessionLock.synchronized {
            val req = pendingRequest
            pendingRequest = null
            if (req != null && !req.promise.isCompleted) {
                req.promise.tryFailure(new IllegalStateException("Wi-Fi bridge stopped."))
            }
            val sock = tcpSocket
            tcpOut = null
            sock
        }
        if (s != null) {
            try {
                if (!s.isClosed) s.close()
            }
            catch {
                case _: Throwable =>
            }
        }
    }

    try {
        connect(boardHost, boardPort)
        if (!ping()) {
            throw new RuntimeException(s"Connected to $boardHost:$boardPort, but Kojo-ESP32 bridge failed ping handshake.")
        }
        println(s"Started at: ${new Date}")
        println("--")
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
    require(value >= 0 && value < MaxArduinoByte, s"analogWrite() - value must be in 0..${MaxArduinoByte - 1}, got: $value")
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
