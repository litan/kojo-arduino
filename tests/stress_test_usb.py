#!/usr/bin/env python3
"""
Protocol torture & stress test for ka_bridge.ino (AVR Arduino) and
ka_bridge_esp32.ino (ESP32 / ESP32-S3) over USB serial.
Uses pyserial (system /usr/bin/python3 on Ubuntu).

Usage:
  /usr/bin/python3 tests/stress_test_usb.py --board esp32 --port /dev/ttyACM1 --iters 500
  /usr/bin/python3 tests/stress_test_usb.py --board arduino --port /dev/ttyACM0 --iters 500
  /usr/bin/python3 tests/stress_test_usb.py --board arduino --iters 500   # auto-detects port
"""

import argparse
import glob
import struct
import sys
import time
import serial


def open_serial(port: str, board: str, baud: int = 115200, timeout: float = 3.0) -> serial.Serial:
    ser = serial.Serial()
    ser.port = port
    ser.baudrate = baud
    ser.timeout = timeout
    ser.write_timeout = timeout
    ser.dtr = False
    ser.rts = False
    ser.open()
    reset_board(ser, board)
    return ser


def reset_board(ser: serial.Serial, board: str):
    """Hardware-reset the target board and wait for bootloader + setup()."""
    if board == "esp32":
        # Pulse RTS (EN) while keeping DTR (IO0) deasserted for normal boot
        ser.dtr = False
        ser.rts = True
        time.sleep(0.1)
        ser.rts = False
        time.sleep(1.5)
    elif board == "arduino":
        # Pulse DTR (wired to RESET via capacitor on Uno/Nano) and wait for Optiboot
        ser.dtr = False
        time.sleep(0.1)
        ser.dtr = True
        time.sleep(2.0)
    else:
        raise ValueError(f"Unsupported board: {board}")

    ser.reset_input_buffer()
    ser.reset_output_buffer()


def read_exact(ser: serial.Serial, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = ser.read(n - len(buf))
        if not chunk:
            raise TimeoutError(f"Timed out waiting for {n} bytes (got {len(buf)})")
        buf.extend(chunk)
    return bytes(buf)


def read_frame(ser: serial.Serial):
    """Return (ret_type, ns, proc, body_bytes)."""
    size_byte = read_exact(ser, 1)[0]
    if size_byte < 3 or size_byte > 64:
        raise ValueError(f"Invalid reply frame size: {size_byte}")
    payload = read_exact(ser, size_byte)
    return payload[0], payload[1], payload[2], payload[3:]


def expect_log(ser: serial.Serial, substr: str = "") -> str:
    ret_type, ns, proc, body = read_frame(ser)
    assert (ret_type, ns, proc) == (3, 0, 255), f"Expected log frame, got {(ret_type, ns, proc)}"
    msg = body.decode("ascii", errors="replace")
    if substr and substr.lower() not in msg.lower():
        raise AssertionError(f"Expected log containing {substr!r}, got {msg!r}")
    return msg


def ping(ser: serial.Serial) -> float:
    t0 = time.perf_counter()
    ser.write(bytes([2, 0, 1]))
    ser.flush()
    while True:
        ret_type, ns, proc, body = read_frame(ser)
        if ret_type == 3:
            continue
        assert (ret_type, ns, proc) == (2, 0, 1), f"Bad ping reply header: {(ret_type, ns, proc)}"
        val = struct.unpack("<H", body)[0]
        assert val == 0xF0F0, f"Bad ping magic: 0x{val:04X}"
        return (time.perf_counter() - t0) * 1000.0


def expect_no_reply(ser: serial.Serial, wait_sec: float = 0.4):
    old_timeout = ser.timeout
    try:
        ser.timeout = wait_sec
        data = ser.read(1)
        assert data == b"", f"Expected silence after framing fault, got {data!r}"
    finally:
        ser.timeout = old_timeout


def auto_detect_port(board: str, baud: int) -> str:
    candidates = sorted(glob.glob("/dev/ttyACM*") + glob.glob("/dev/ttyUSB*"))
    if not candidates:
        raise RuntimeError("No /dev/ttyACM* or /dev/ttyUSB* serial ports found.")
    for port in candidates:
        print(f"Probing {port} ({board}) ...")
        try:
            with open_serial(port, board=board, baud=baud, timeout=1.5) as ser:
                rtt = ping(ser)
                print(f"Found bridge on {port} (ping {rtt:.2f} ms)")
                return port
        except Exception:
            continue
    raise RuntimeError(f"No Kojo bridge responded on {candidates}")


def test_fragmented_and_coalesced(ser: serial.Serial):
    print("1. Fragmented (1 byte at a time) & coalesced (10 frames at once)...")
    # Fragmented pinMode(14, INPUT_PULLUP) -- GPIO 14 on ESP32-S3, A0 on Uno
    for b in bytes([4, 1, 1, 14, 2]):
        ser.write(bytes([b]))
        ser.flush()
        time.sleep(0.02)

    # Fragmented digitalRead(14)
    for b in bytes([3, 1, 3, 14]):
        ser.write(bytes([b]))
        ser.flush()
        time.sleep(0.02)
    rt, ns, proc, body = read_frame(ser)
    assert (rt, ns, proc, body) == (1, 1, 3, b"\x01"), f"Bad fragmented read: {(rt, ns, proc, body)}"

    # Coalesced: 10 digitalRead(14) commands in a single write
    ser.write(bytes([3, 1, 3, 14]) * 10)
    ser.flush()
    for _ in range(10):
        rt, ns, proc, body = read_frame(ser)
        assert (rt, ns, proc, body) == (1, 1, 3, b"\x01")
    print("   PASS")


def test_rejected_commands_keep_session(ser: serial.Serial, board: str):
    print("2. Invalid commands rejected cleanly without dropping session...")
    ping(ser)

    # Invalid digitalWrite value (2)
    ser.write(bytes([4, 1, 2, 13, 2]))
    ser.flush()
    expect_log(ser, "Invalid digitalWrite")

    # Invalid tone frequency (0)
    ser.write(bytes([5, 1, 5, 13, 0, 0]))
    ser.flush()
    expect_log(ser, "frequency must be > 0")

    # Wrong argument length for ping (payload len 3 instead of 2)
    ser.write(bytes([3, 0, 1, 99]))
    ser.flush()
    expect_log(ser, "Invalid argument length")

    # Unknown namespace (99)
    ser.write(bytes([2, 99, 1]))
    ser.flush()
    expect_log(ser, "namespace")

    # Uninitialized ultrasonic read
    ser.write(bytes([2, 4, 2]))
    ser.flush()
    expect_log(ser, "Ultrasonic not initialized")

    if board == "esp32":
        # Reserved ESP32-S3 flash/PSRAM pin 33
        ser.write(bytes([4, 1, 1, 33, 1]))
        ser.flush()
        msg = expect_log(ser, "Invalid/reserved GPIO pin")
        print(f"   Reserved pin log: {msg}")
    elif board == "arduino":
        # Uninitialized Servo write
        ser.write(bytes([3, 2, 2, 90]))
        ser.flush()
        expect_log(ser, "Servo not attached")

        # Invalid SoftSerial baud (0) & uninitialized SoftSerial read
        ser.write(bytes([4, 3, 1, 0, 0]))
        ser.flush()
        expect_log(ser, "baud must be > 0")

        ser.write(bytes([2, 3, 2]))
        ser.flush()
        expect_log(ser, "SoftSerial not initialized")

        # Uninitialized OLED commands + string length validation (including 60-byte max)
        ser.write(bytes([2, 6, 2]))
        ser.flush()
        expect_log(ser, "OLED not initialized")

        # Mismatched embedded string length (claims 10, sends 2)
        ser.write(bytes([6, 6, 3, 10, 0, ord("a"), ord("b")]))
        ser.flush()
        expect_log(ser, "Invalid string length")

        # Max valid 60-byte string (passes readString, hits OLED init guard without overflow)
        msg60 = b"A" * 60
        ser.write(bytes([64, 6, 3, 60, 0]) + msg60)
        ser.flush()
        expect_log(ser, "OLED not initialized")
        print("   Arduino peripheral & 60-byte string guards OK")

    rtt = ping(ser)
    print(f"   PASS (post-rejection ping {rtt:.2f} ms)")


def test_framing_faults_and_reset(ser: serial.Serial, board: str):
    print("3. Framing faults (bad lengths 0, 1, 65, 255) lock out until reset...")
    for bad_len in (0, 1, 65, 255):
        ser.write(bytes([bad_len]))
        ser.flush()
        msg = expect_log(ser, "Invalid packet size")

        # Subsequent valid ping must be ignored while in state=3
        ser.write(bytes([2, 0, 1]))
        ser.flush()
        expect_no_reply(ser)

        # Hardware reset restores framing cleanly
        reset_board(ser, board)
        rtt = ping(ser)
        print(f"   bad_len={bad_len:3d} -> {msg} -> locked out -> reset OK ({rtt:.2f} ms)")
    print("   PASS")


def test_incomplete_frame_timeout(ser: serial.Serial, board: str):
    print("4. Incomplete-frame timeout (~1000 ms) locks out until reset...")
    ser.write(bytes([4, 1]))  # claims 4 payload bytes, sends only 1
    ser.flush()
    t0 = time.perf_counter()
    msg = expect_log(ser, "Incomplete frame timeout")
    elapsed = time.perf_counter() - t0
    assert 0.8 <= elapsed <= 2.5, f"Unexpected timeout duration: {elapsed:.2f}s"

    # Subsequent valid ping must be ignored while in state=3
    ser.write(bytes([2, 0, 1]))
    ser.flush()
    expect_no_reply(ser)

    reset_board(ser, board)
    ping(ser)
    print(f"   PASS ({msg} after {elapsed:.2f}s, locked out, reset OK)")


def test_throughput_burst(ser: serial.Serial, board: str, iters: int):
    print(f"5. Sustained USB burst ({iters} round-trips: analogWrite + digitalRead + periodic analogRead)...")
    rtts = []
    max_adc = 1023 if board == "arduino" else 4095
    t_start = time.perf_counter()

    ping(ser)
    ser.write(bytes([4, 1, 1, 13, 1]))  # pinMode(13, OUTPUT)
    ser.write(bytes([4, 1, 1, 14, 2]))  # pinMode(14, INPUT_PULLUP)
    ser.flush()

    for i in range(iters):
        duty = (i * 5) % 256
        ser.write(bytes([4, 1, 7, 13, duty]))  # analogWrite(13, duty)

        t0 = time.perf_counter()
        ser.write(bytes([3, 1, 3, 14]))  # digitalRead(14)
        ser.flush()
        rt, ns, proc, body = read_frame(ser)
        rtts.append((time.perf_counter() - t0) * 1000.0)
        assert (rt, ns, proc, body) == (1, 1, 3, b"\x01")

        if i % 10 == 0:
            ser.write(bytes([3, 1, 4, 1]))  # analogRead(1)
            ser.flush()
            rt, ns, proc, body = read_frame(ser)
            assert (rt, ns, proc) == (2, 1, 4)
            val = struct.unpack("<H", body)[0]
            assert 0 <= val <= max_adc, f"ADC value {val} out of 0..{max_adc}"

    ser.write(bytes([4, 1, 2, 13, 0]))  # turn LED off cleanly
    ser.flush()

    elapsed = time.perf_counter() - t_start
    rtts.sort()
    p50 = rtts[len(rtts) // 2]
    p95 = rtts[int(len(rtts) * 0.95)]
    ops = iters * 2 + (iters // 10)
    print(
        f"   PASS ({ops} ops in {elapsed:.2f}s = {ops / elapsed:.0f} ops/s | "
        f"RTT p50={p50:.2f}ms p95={p95:.2f}ms max={rtts[-1]:.2f}ms)"
    )


def main():
    parser = argparse.ArgumentParser(
        description="Stress test ka_bridge.ino (arduino) or ka_bridge_esp32.ino (esp32) over USB serial"
    )
    parser.add_argument(
        "--board",
        required=True,
        choices=["esp32", "arduino"],
        help="Target board type (required): esp32 or arduino",
    )
    parser.add_argument("--port", default=None, help="Serial port (e.g. /dev/ttyACM0); omit to auto-detect")
    parser.add_argument("--baud", type=int, default=115200, help="Baud rate (default: 115200)")
    parser.add_argument("--iters", type=int, default=500, help="Burst iterations")
    args = parser.parse_args()

    port = args.port or auto_detect_port(args.board, args.baud)
    print(f"Target: {args.board} on {port} @ {args.baud} baud")

    with open_serial(port, board=args.board, baud=args.baud, timeout=3.0) as ser:
        test_fragmented_and_coalesced(ser)
        test_rejected_commands_keep_session(ser, args.board)
        test_framing_faults_and_reset(ser, args.board)
        test_incomplete_frame_timeout(ser, args.board)
        test_throughput_burst(ser, args.board, args.iters)

    print(f"\nALL USB STRESS TESTS PASSED ({args.board})!")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"\nTEST FAILED: {exc}", file=sys.stderr)
        sys.exit(1)
