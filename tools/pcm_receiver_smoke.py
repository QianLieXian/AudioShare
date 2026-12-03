#!/usr/bin/env python3
"""Integration checks for a running AudioShare Android receiver (use a test device)."""
import argparse
import socket
import struct
import time

from pcm_probe import MAGIC, PROTOCOLS, encode_packet


def connect(host, port, protocol, rate=48000, mask=12, retry=10):
    command, ready = PROTOCOLS[protocol]
    deadline = time.monotonic() + retry
    while True:
        connection = socket.create_connection((host, port), timeout=5)
        try:
            connection.sendall(MAGIC + bytes([command]) + struct.pack("<ii", rate, mask))
            if connection.recv(1) == bytes([ready]):
                return connection
        except OSError:
            connection.close()
            raise
        connection.close()
        if time.monotonic() >= deadline:
            raise RuntimeError(f"Receiver did not acknowledge {protocol}")
        time.sleep(0.4)


def check_format(host, port, protocol, rate, mask):
    frames = rate // 100
    packet = encode_packet([750, -750] * (frames // 2), mask.bit_count(), protocol)
    with connect(host, port, protocol, rate, mask) as conn:
        start = time.monotonic()
        for i in range(80):
            conn.sendall(packet)
            time.sleep(max(0, start + (i + 1) * 0.01 - time.monotonic()))
        # Leave a small drain interval; the codec transport test is not an audible test.
        time.sleep(0.1)
    print(f"PASS {protocol} {rate} Hz {mask.bit_count()} channel(s)", flush=True)


def check_idle(host, port):
    with connect(host, port, "v2") as conn:
        # Android sends periodic heartbeat bytes in this direction. Receiving
        # them does not reset the receiver's incoming stream timeout.
        deadline = time.monotonic() + 23
        while time.monotonic() < deadline:
            conn.settimeout(max(0.1, deadline - time.monotonic()))
            if not conn.recv(1):
                break
        else:
            raise RuntimeError("Idle PCM v2 stream did not close")
    with connect(host, port, "v2"):
        pass
    print("PASS idle PCM v2 connection closed and next stream accepted", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("host")
    parser.add_argument("--port", type=int, default=8088)
    parser.add_argument("--idle", action="store_true", help="Also spend ~15 s testing idle recovery")
    args = parser.parse_args()
    for protocol in PROTOCOLS:
        check_format(args.host, args.port, protocol, 48000, 12)
    check_format(args.host, args.port, "v2", 44100, 4)
    if args.idle:
        check_idle(args.host, args.port)


if __name__ == "__main__":
    main()
