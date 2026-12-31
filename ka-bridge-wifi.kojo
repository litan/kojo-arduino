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
import java.net.{InetSocketAddress, Socket, SocketException, UnknownHostException}
import java.util.Date
import concurrent.{Await, Future, Promise}
import concurrent.duration._

clearOutput()

// Override in your Kojo script if needed, e.g.:
//   boardHost = "192.168.1.50"
@volatile var boardHost: String = "kojo-esp32.local"
@volatile var boardPort: Int = 7777

@volatile var tcpSocket: Socket = _
@volatile var tcpOut: OutputStream = _
@volatile var closing: Boolean = false
@volatile var bytePromise: Promise[Byte] = _
@volatile var intPromise: Promise[Int] = _
@volatile var longPromise: Promise[Long] = _
val writeLock = new AnyRef

val MaxArduinoInt = 65536
val MaxArduinoByte = 256
val MaxPacketSize = 64

val debug = false
def debugMsg(msg: => String) {
    if (debug) {
        println(msg)
    }
}

def writeArray(arr: Array[Byte]) {
    writeLock.synchronized {
        if (tcpOut == null || closing) {
            throw new IllegalStateException("Wi-Fi bridge is not connected.")
        }
        debugMsg(s"ESP32 <- ${arr.toList}")
        tcpOut.write(arr)
        tcpOut.flush()
    }
}

def checkUnsignedInt(i: Int, context: String) {
    require(i >= 0 && i < MaxArduinoInt, s"$context - unsigned 16-bit int must be in 0..${MaxArduinoInt - 1}, got: $i")
}

def awaitResult[T](f: Future[T]): T = {
    Await.result(f, 5.seconds)
}

def failPendingPromises(t: Throwable) {
    val bp = bytePromise
    if (bp != null && !bp.isCompleted) bp.tryFailure(t)
    val ip = intPromise
    if (ip != null && !ip.isCompleted) ip.tryFailure(t)
    val lp = longPromise
    if (lp != null && !lp.isCompleted) lp.tryFailure(t)
}

def startReaderThread(socket: Socket): Thread = {
    val t = new Thread(new Runnable {
        def run() {
            val in = new DataInputStream(new BufferedInputStream(socket.getInputStream))
            try {
                while (!closing && !socket.isClosed) {
                    val rawSize = in.read()
                    if (rawSize < 0) {
                        throw new EOFException("ESP32 closed the TCP connection.")
                    }
                    val packetSize = rawSize & 0xFF
                    if (packetSize < 3 || packetSize > MaxPacketSize) {
                        throw new IllegalStateException(s"Invalid reply packet size: $packetSize")
                    }
                    val payload = new Array[Byte](packetSize)
                    in.readFully(payload)
                    debugMsg(s"ESP32 -> $packetSize :: ${payload.toList}")

                    val retType = payload(0) & 0xFF
                    retType match {
                        case 1 => // byte
                            if (packetSize == 4 && bytePromise != null && !bytePromise.isCompleted) {
                                bytePromise.trySuccess(payload(3))
                            }
                            else {
                                println("Unexpected Byte received and ignored.")
                            }
                        case 2 => // unsigned 16-bit int (little-endian)
                            if (packetSize == 5 && intPromise != null && !intPromise.isCompleted) {
                                val lo = payload(3) & 0xFF
                                val hi = payload(4) & 0xFF
                                intPromise.trySuccess((hi << 8) | lo)
                            }
                            else {
                                println("Unexpected Int received and ignored.")
                            }
                        case 3 => // log string
                            val msg = new String(payload, 3, packetSize - 3, "US-ASCII")
                            println(s"[ESP32-Log] $msg")
                        case 4 => // unsigned 32-bit long (little-endian)
                            if (packetSize == 7 && longPromise != null && !longPromise.isCompleted) {
                                val b0: Long = payload(3) & 0xFFL
                                val b1: Long = payload(4) & 0xFFL
                                val b2: Long = payload(5) & 0xFFL
                                val b3: Long = payload(6) & 0xFFL
                                longPromise.trySuccess((b3 << 24) | (b2 << 16) | (b1 << 8) | b0)
                            }
                            else {
                                println("Unexpected Long received and ignored.")
                            }
                        case _ =>
                            println(s"Unknown reply type ($retType) received and ignored.")
                    }
                }
            }
            catch {
                case e: SocketException if closing =>
                    // Expected on normal shutdown
                case e: Throwable =>
                    if (!closing) {
                        println(s"Wi-Fi bridge read error: ${e.getMessage}")
                        failPendingPromises(e)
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
        println(s"Connecting to ESP32 at $host:$port ...")
        val s = new Socket()
        s.setTcpNoDelay(true)
        try {
            s.connect(new InetSocketAddress(host, port), 5000)
        }
        catch {
            case e: UnknownHostException =>
                s.close()
                throw new RuntimeException(
                    s"Could not resolve '$host'. Check the IP printed in Arduino Serial Monitor and set: boardHost = \"192.168.x.x\"",
                    e
                )
            case t: Throwable =>
                try { s.close() } catch { case _: Throwable => }
                throw t
        }
        tcpSocket = s
        tcpOut = s.getOutputStream
        closing = false
        startReaderThread(s)
    }

    def ping(): Boolean = {
        val command = Array[Byte](2, 0, 1)
        intPromise = Promise()
        try {
            writeArray(command)
            val ret = awaitResult(intPromise.future)
            ret == 0xF0F0
        }
        catch {
            case e: Exception =>
                println(s"Ping hurdle: $e")
                false
        }
    }

    def done() {
        closing = true
        println("")
        println(s"Closing Wi-Fi connection: $boardHost:$boardPort")
        println(s"Stopped at: ${new Date}")
        println("--")
        try {
            if (tcpSocket != null && !tcpSocket.isClosed) {
                tcpSocket.close()
            }
        }
        catch {
            case _: Throwable =>
        }
    }

    try {
        connect(boardHost, boardPort)
        if (!ping()) {
            throw new RuntimeException(s"Connected to $boardHost:$boardPort, but Kojo-ESP32 bridge did not respond to ping.")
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
    val command = Array[Byte](4, 1, 1, pin, mode)
    writeArray(command)
}

def digitalWrite(pin: Byte, value: Byte) {
    // LOW - 0; HIGH - 1
    val command = Array[Byte](4, 1, 2, pin, value)
    writeArray(command)
}

def digitalRead(pin: Byte): Byte = {
    val command = Array[Byte](3, 1, 3, pin)
    bytePromise = Promise()
    writeArray(command)
    awaitResult(bytePromise.future)
}

def analogWrite(pin: Byte, value: Int) {
    require(value >= 0 && value < MaxArduinoByte, s"analogWrite() - value must be in 0..${MaxArduinoByte - 1}")
    val command = Array[Byte](4, 1, 7, pin, value.toByte)
    writeArray(command)
}

def analogRead(pin: Byte): Int = {
    val command = Array[Byte](3, 1, 4, pin)
    intPromise = Promise()
    writeArray(command)
    awaitResult(intPromise.future)
}

def tone(pin: Byte, freq: Int) {
    checkUnsignedInt(freq, "tone()")
    val command = Array[Byte](
        5, 1, 5, pin,
        (freq & 0x00FF).toByte,
        ((freq >> 8) & 0x00FF).toByte
    )
    writeArray(command)
}

def tone(pin: Byte, freq: Int, duration: Int) {
    checkUnsignedInt(freq, "tone() freq")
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
    writeArray(Array[Byte](3, 1, 6, pin))
}

object UltraSonic {
    // proxy for ultrasonic sensor
    // namespace (ns) = 4

    def init(triggerPin: Byte, echoPin: Byte) {
        val command = Array[Byte](4, 4, 1, triggerPin, echoPin)
        writeArray(command)
    }

    def pingMicroSecs(): Long = {
        val command = Array[Byte](2, 4, 2)
        longPromise = Promise()
        writeArray(command)
        awaitResult(longPromise.future)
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
