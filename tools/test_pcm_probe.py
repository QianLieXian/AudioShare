import socket
import struct
import threading
import unittest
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
                        self.assertEqual(size, (rate // 100) * mask.bit_count() * 2)
                        self.assertTrue(any(recv_exact(conn, size)))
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


if __name__ == "__main__":
    unittest.main()
