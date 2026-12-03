import socket
import struct
import unittest
import zlib
from concurrent.futures import ThreadPoolExecutor

import pcm_probe


def recv_exact(conn, size):
    result = bytearray()
    while len(result) < size:
        chunk = conn.recv(size - len(result))
        if not chunk:
            raise EOFError
        result.extend(chunk)
    return bytes(result)


class PcmProbeTest(unittest.TestCase):
    def exchange(self, protocol, command, ready, rate, mask):
        with socket.socket() as server:
            server.bind(("127.0.0.1", 0))
            server.listen(1)
            server.settimeout(3)

            def receive():
                conn, _ = server.accept()
                with conn:
                    conn.settimeout(3)
                    self.assertEqual(recv_exact(conn, 20), b"picapico-audio-share")
                    self.assertEqual(recv_exact(conn, 9), struct.pack("<Bii", command, rate, mask))
                    conn.sendall(bytes([ready]))
                    while True:
                        size, = struct.unpack("<i", recv_exact(conn, 4))
                        expected = (rate // 100) * mask.bit_count() * 2
                        frame = recv_exact(conn, abs(size))
                        if protocol == "lossless" and size > 0:
                            original, = struct.unpack("<i", frame[:4])
                            self.assertEqual(original, expected)
                            frame = zlib.decompress(frame[4:], wbits=-15)
                        if protocol == "bandwidth":
                            expected //= 2
                        self.assertEqual(len(frame), expected)
                        self.assertTrue(any(frame))
                        if not conn.recv(1, socket.MSG_PEEK):
                            break

            with ThreadPoolExecutor(max_workers=1) as pool:
                result = pool.submit(receive)
                pcm_probe.play("127.0.0.1", server.getsockname()[1], rate, mask, 0.02, protocol)
                result.result(4)

    def test_legacy_stereo(self):
        self.exchange("legacy", 1, 0x00, 48000, 12)

    def test_v2_mono(self):
        self.exchange("v2", 5, 0xA2, 44100, 4)

    def test_lossless_stereo(self):
        self.exchange("lossless", 6, 0xA3, 48000, 12)

    def test_bandwidth_mono(self):
        self.exchange("bandwidth", 7, 0xA4, 44100, 4)

    def test_mulaw_known_samples(self):
        self.assertEqual([pcm_probe.mulaw(v) for v in (0, 1000, -1000, 32767, -32768)],
                         [0xFF, 0xCE, 0x4E, 0x80, 0x00])


if __name__ == "__main__":
    unittest.main()
