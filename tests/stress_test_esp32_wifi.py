#!/usr/bin/env python3
"""
Protocol torture & stress test for ka_bridge_esp32_wifi.ino.
Zero external dependencies (Python 3.8+ standard library only).

Usage:
  python3 tests/stress_test_esp32_wifi.py --host kojo-esp32.local --port 7777
"""

import argparse
import socket
import struct
import sys
import time


def connect(host: str, port: int, timeout: float = 5.0) -> socket.socket:
    sock = socket.create_connection((host, port), timeout=timeout)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    sock.settimeout(timeout)
    return sock


def recv_exact(sock: socket.socket, n: int) -> bytes:
    chunks = []
    remaining = n
    while remaining > 0:
        data = sock.recv(remaining)
        if not data:
            raise EOFError("Peer closed connection")
        chunks.append(data)
        remaining -= len(data)
    return b"".join(chunks)


def read_frame(sock: socket.socket):
    """Return (ret_type, ns, proc, body_bytes)."""
    size_byte = recv_exact(sock, 1)[0]
    if size_byte < 3 or size_byte > 64:
        raise ValueError(f"Invalid reply frame size: {size_byte}")
    payload = recv_exact(sock, size_byte)
    return payload[0], payload[1], payload[2], payload[3:]


def expect_log(sock: socket.socket, substr: str = "") -> str:
    ret_type, ns, proc, body = read_frame(sock)
    assert (ret_type, ns, proc) == (3, 0, 255), f"Expected log frame, got {(ret_type, ns, proc)}"
    msg = body.decode("ascii", errors="replace")
    if substr and substr not in msg:
        raise AssertionError(f"Expected log containing {substr!r}, got {msg!r}")
    return msg


def ping(sock: socket.socket) -> float:
    t0 = time.perf_counter()
    sock.sendall(bytes([2, 0, 1]))
    # Ping sends a Board Ready log followed by uint16 0xF0F0
    while True:
        ret_type, ns, proc, body = read_frame(sock)
        if ret_type == 3:
            continue
        assert (ret_type, ns, proc) == (2, 0, 1), f"Bad ping reply header: {(ret_type, ns, proc)}"
        val = struct.unpack("<H", body)[0]
        assert val == 0xF0F0, f"Bad ping magic: 0x{val:04X}"
        return (time.perf_counter() - t0) * 1000.0


def test_fragmented_and_coalesced(host: str, port: int):
    print("1. Fragmented (1 byte at a time) & coalesced (10 frames at once)...")
    with connect(host, port) as s:
        # Configure pin 14 as INPUT_PULLUP (split byte-by-byte across 20ms pauses)
        cmd = bytes([4, 1, 1, 14, 2])
        for b in cmd:
            s.sendall(bytes([b]))
            time.sleep(0.02)

        # Fragmented digitalRead(14)
        for b in bytes([3, 1, 3, 14]):
            s.sendall(bytes([b]))
            time.sleep(0.02)
        rt, ns, proc, body = read_frame(s)
        assert (rt, ns, proc, body) == (1, 1, 3, b"\x01"), f"Bad fragmented read: {(rt, ns, proc, body)}"

        # Coalesced: 10 digitalRead(14) commands in a single TCP write
        s.sendall(bytes([3, 1, 3, 14]) * 10)
        for _ in range(10):
            rt, ns, proc, body = read_frame(s)
            assert (rt, ns, proc, body) == (1, 1, 3, b"\x01")
    print("   PASS")


def test_rejected_commands_keep_session(host: str, port: int):
    print("2. Invalid commands rejected cleanly without dropping session...")
    with connect(host, port) as s:
        ping(s)

        # Reserved ESP32-S3 flash/PSRAM pin 33
        s.sendall(bytes([4, 1, 1, 33, 1]))
        msg = expect_log(s, "Invalid/reserved GPIO pin")
        print(f"   Reserved pin log: {msg}")

        # Invalid digitalWrite value (2)
        s.sendall(bytes([4, 1, 2, 13, 2]))
        expect_log(s, "Invalid digitalWrite")

        # Invalid tone frequency (0)
        s.sendall(bytes([5, 1, 5, 13, 0, 0]))
        expect_log(s, "frequency must be > 0")

        # Wrong argument length for ping (payload len 3 instead of 2)
        s.sendall(bytes([3, 0, 1, 99]))
        expect_log(s, "Invalid argument length")

        # Unknown namespace (99)
        s.sendall(bytes([2, 99, 1]))
        expect_log(s, "Unsupported namespace")

        # Session must still be alive and synchronized
        rtt = ping(s)
        print(f"   PASS (post-rejection ping {rtt:.2f} ms)")


def test_framing_faults_and_reconnect(host: str, port: int):
    print("3. Framing faults (bad lengths 0, 1, 65, 255) close & recover...")
    for bad_len in (0, 1, 65, 255):
        with connect(host, port, timeout=3.0) as s:
            s.sendall(bytes([bad_len]))
            try:
                msg = expect_log(s, "Invalid packet size")
            except EOFError:
                msg = "(closed immediately)"
            # Verify peer closes the connection
            try:
                extra = s.recv(16)
                assert extra == b"", f"Expected EOF after bad_len={bad_len}, got {extra!r}"
            except (EOFError, ConnectionResetError):
                pass

        # Immediate reconnect must succeed
        with connect(host, port) as s2:
            ping(s2)
        print(f"   bad_len={bad_len:3d} -> {msg} -> reconnected OK")
    print("   PASS")


def test_incomplete_frame_timeout(host: str, port: int):
    print("4. Incomplete-frame timeout (~1000 ms)...")
    with connect(host, port, timeout=3.5) as s:
        # Claim 4-byte payload, send only 1 byte, then go silent
        s.sendall(bytes([4, 1]))
        t0 = time.perf_counter()
        msg = expect_log(s, "Incomplete frame timeout")
        elapsed = time.perf_counter() - t0
        try:
            extra = s.recv(16)
            assert extra == b""
        except (EOFError, ConnectionResetError):
            pass
    assert 0.8 <= elapsed <= 2.5, f"Unexpected timeout duration: {elapsed:.2f}s"

    with connect(host, port) as s2:
        ping(s2)
    print(f"   PASS ({msg} after {elapsed:.2f}s, reconnected OK)")


def test_reconnect_churn_and_takeover(host: str, port: int):
    print("5. Rapid reconnect churn (15x) & active-client takeover...")
    for _ in range(15):
        with connect(host, port) as s:
            ping(s)

    # Open idle client #1, then connect client #2 without closing #1
    s1 = connect(host, port)
    try:
        ping(s1)
        with connect(host, port) as s2:
            rtt = ping(s2)
        # Client #1 should now be closed by the server
        s1.settimeout(1.0)
        try:
            data = s1.recv(16)
            assert data == b"", f"Expected old client to be closed, got {data!r}"
        except (EOFError, ConnectionResetError, BrokenPipeError):
            pass
    finally:
        s1.close()
    print(f"   PASS (takeover ping {rtt:.2f} ms)")


def test_throughput_burst(host: str, port: int, iters: int):
    print(f"6. Sustained burst ({iters} round-trips: analogWrite + digitalRead + periodic analogRead)...")
    rtts = []
    t_start = time.perf_counter()
    with connect(host, port) as s:
        ping(s)
        s.sendall(bytes([4, 1, 1, 13, 1]))  # pinMode(13, OUTPUT)
        s.sendall(bytes([4, 1, 1, 14, 2]))  # pinMode(14, INPUT_PULLUP)

        for i in range(iters):
            duty = (i * 5) % 256
            s.sendall(bytes([4, 1, 7, 13, duty]))  # analogWrite(13, duty)

            t0 = time.perf_counter()
            s.sendall(bytes([3, 1, 3, 14]))  # digitalRead(14)
            rt, ns, proc, body = read_frame(s)
            rtts.append((time.perf_counter() - t0) * 1000.0)
            assert (rt, ns, proc, body) == (1, 1, 3, b"\x01")

            if i % 10 == 0:
                s.sendall(bytes([3, 1, 4, 1]))  # analogRead(1)
                rt, ns, proc, body = read_frame(s)
                assert (rt, ns, proc) == (2, 1, 4)
                val = struct.unpack("<H", body)[0]
                assert 0 <= val <= 4095

        s.sendall(bytes([4, 1, 2, 13, 0]))  # turn LED off cleanly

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
    parser = argparse.ArgumentParser(description="Stress test ka_bridge_esp32_wifi.ino")
    parser.add_argument("--host", default="kojo-esp32.local", help="ESP32 host or IP")
    parser.add_argument("--port", type=int, default=7777, help="TCP port")
    parser.add_argument("--iters", type=int, default=300, help="Burst iterations")
    args = parser.parse_args()

    resolved_ip = socket.gethostbyname(args.host)
    print(f"Target: {args.host} ({resolved_ip}):{args.port}")
    test_fragmented_and_coalesced(resolved_ip, args.port)
    test_rejected_commands_keep_session(resolved_ip, args.port)
    test_framing_faults_and_reconnect(resolved_ip, args.port)
    test_incomplete_frame_timeout(resolved_ip, args.port)
    test_reconnect_churn_and_takeover(resolved_ip, args.port)
    test_throughput_burst(resolved_ip, args.port, args.iters)
    print("\nALL STRESS TESTS PASSED!")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"\nTEST FAILED: {exc}", file=sys.stderr)
        sys.exit(1)
