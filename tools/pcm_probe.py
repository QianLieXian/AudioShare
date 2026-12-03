#!/usr/bin/env python3
"""Send a PCM16 test tone directly to AudioShare, bypassing Windows capture."""
import argparse
import math
import socket
import struct
import time
import zlib


MAGIC = b"picapico-audio-share"
PROTOCOLS = {
    "legacy": (1, 0x00), "v2": (5, 0xA2),
    "lossless": (6, 0xA3), "bandwidth": (7, 0xA4),
}


def mulaw(value):
    # G.711 µ-law, 16-bit linear input, with bias and standard sign complement.
    sign = 0x80 if value < 0 else 0
    magnitude = min(abs(value), 32635) + 132
    exponent = max(0, min(7, magnitude.bit_length() - 8))
    mantissa = (magnitude >> (exponent + 3)) & 0x0F
    return ~(sign | (exponent << 4) | mantissa) & 0xFF


def encode_packet(samples, channels, protocol):
    if protocol == "bandwidth":
        payload = bytes(mulaw(sample) for sample in samples for _ in range(channels))
        return struct.pack("<i", len(payload)) + payload
    payload = b"".join(struct.pack("<h", value) * channels for value in samples)
    if protocol == "lossless":
        encoder = zlib.compressobj(level=1, wbits=-15)
        compressed = struct.pack("<i", len(payload)) + encoder.compress(payload) + encoder.flush()
        if len(compressed) < len(payload):
            return struct.pack("<i", len(compressed)) + compressed
        return struct.pack("<i", -len(payload)) + payload
    return struct.pack("<i", len(payload)) + payload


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
            connection.sendall(encode_packet(samples, channels, protocol))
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
