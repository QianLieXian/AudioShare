#!/usr/bin/env python3
"""Send a PCM16 test tone directly to AudioShare, bypassing Windows capture."""
import argparse
import math
import socket
import struct
import time


MAGIC = b"picapico-audio-share"
PROTOCOLS = {"legacy": (1, 0x00), "v2": (5, 0xA2)}


def play(host, port, rate=48000, mask=12, seconds=3, protocol="legacy"):
    if mask not in (4, 8, 16, 12):
        raise ValueError("Probe supports mono/left/right/stereo masks: 4, 8, 16, 12")
    command, ready = PROTOCOLS[protocol]
    channels = mask.bit_count()
    frames = rate // 100  # 10 ms per packet
    with socket.create_connection((host, port), timeout=10) as connection:
        connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        connection.sendall(MAGIC + bytes([command]) + struct.pack("<ii", rate, mask))
        response = connection.recv(1)
        if response != bytes([ready]):
            got = response.hex() if response else "EOF"
            raise ConnectionError(f"{protocol} receiver not ready: expected 0x{ready:02x}, received {got}")
        print(f"{protocol} receiver ready; playing a 440 Hz tone at 10% PCM amplitude.")
        start = time.monotonic()
        for packet in range(math.ceil(seconds * 100)):
            samples = (int(3276 * math.sin(2 * math.pi * 440 * (packet * frames + i) / rate))
                       for i in range(frames))
            payload = b"".join(struct.pack("<h", value) * channels for value in samples)
            connection.sendall(struct.pack("<i", len(payload)) + payload)
            delay = start + (packet + 1) / 100 - time.monotonic()
            if delay > 0:
                time.sleep(delay)
        time.sleep(0.2)
    print("Finished. Check the phone and PCM progress log; sending bytes alone does not prove audible output.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("host", help="Phone IP, or 127.0.0.1 with adb forward")
    parser.add_argument("--port", type=int, default=8088)
    parser.add_argument("--rate", type=int, choices=(44100, 48000), default=48000)
    parser.add_argument("--mask", type=int, choices=(4, 8, 16, 12), default=12)
    parser.add_argument("--seconds", type=float, default=3)
    parser.add_argument("--protocol", choices=PROTOCOLS, default="legacy")
    args = parser.parse_args()
    if not 0 < args.seconds <= 30:
        parser.error("seconds must be in (0, 30]")
    play(args.host, args.port, args.rate, args.mask, args.seconds, args.protocol)


if __name__ == "__main__":
    main()
