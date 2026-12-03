package com.picapico.audioshare;

import com.picapico.audioshare.audio.PcmStream;
import com.picapico.audioshare.audio.WirePcmDecoder;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.zip.Deflater;

import static org.junit.Assert.*;

public class WirePcmDecoderTest {
    private static final int RAW_MAX = 3840;
    private static byte[] le(int x) {
        return new byte[]{(byte)x, (byte)(x >> 8), (byte)(x >> 16), (byte)(x >> 24)};
    }

    private static byte[] packet(byte[]... fields) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (byte[] field : fields) output.write(field);
        return output.toByteArray();
    }

    private static byte[] deflate(byte[] pcm) {
        Deflater deflater = new Deflater(Deflater.BEST_SPEED, true);
        try {
            byte[] compressed = new byte[pcm.length + 64];
            deflater.setInput(pcm);
            deflater.finish();
            int n = deflater.deflate(compressed);
            assertTrue(deflater.finished());
            return Arrays.copyOf(compressed, n);
        } finally {
            deflater.end();
        }
    }

    private static DataInputStream input(byte[] data) {
        // Force short (1-byte) reads, as on a fragmented ADB or network stream.
        return new DataInputStream(new ByteArrayInputStream(data) {
            @Override public synchronized int read(byte[] out, int off, int len) {
                return super.read(out, off, Math.min(1, len));
            }
        });
    }

    private static int sample(byte[] pcm, int index) {
        return (short) ((pcm[index * 2] & 0xff) | (pcm[index * 2 + 1] << 8));
    }

    @Test public void versionMappingIsStable() {
        assertEquals(PcmStream.Mode.LEGACY, PcmStream.Mode.forCommand(1));
        assertEquals(PcmStream.Mode.REALTIME, PcmStream.Mode.forCommand(5));
        assertEquals(0xa3, PcmStream.Mode.forCommand(6).ready);
        assertEquals(0xa4, PcmStream.Mode.forCommand(7).ready);
        assertNull(PcmStream.Mode.forCommand(8));
    }

    @Test public void deflateAndRawFallbackAreBitExact() throws Exception {
        byte[] pcm = new byte[1920];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (byte)(i % 31);
        byte[] compressed = deflate(pcm);
        byte[] raw = {43, 22, -3, 42};
        DataInputStream in = input(packet(le(compressed.length + 4), le(pcm.length), compressed,
                le(0), le(-4), raw, le(compressed.length + 4), le(pcm.length), compressed));
        try (WirePcmDecoder decoder = new WirePcmDecoder(PcmStream.Mode.LOSSLESS, 4, RAW_MAX)) {
            byte[] out = new byte[RAW_MAX];
            assertEquals(pcm.length, decoder.read(in, out));
            assertArrayEquals(pcm, Arrays.copyOf(out, pcm.length));
            assertEquals(0, decoder.read(in, out));
            assertEquals(raw.length, decoder.read(in, out));
            assertArrayEquals(raw, Arrays.copyOf(out, raw.length));
            assertEquals(pcm.length, decoder.read(in, out));
            assertArrayEquals(pcm, Arrays.copyOf(out, pcm.length));
        }
    }

    @Test public void malformedLosslessLengthsAndTrailingDeflateAreRejected() throws Exception {
        byte[] compressed = deflate(new byte[1920]);
        byte[][] cases = {
                le(Integer.MIN_VALUE), le(-3), le(4), le(RAW_MAX + 1),
                packet(le(compressed.length + 4), le(RAW_MAX + 4), compressed),
                packet(le(compressed.length + 4), le(1916), compressed),
                packet(le(compressed.length + 4), le(1924), compressed),
                packet(le(compressed.length + 5), le(1920), compressed, new byte[]{5}),
                packet(le(compressed.length + 4), le(1920), Arrays.copyOf(compressed, compressed.length - 1)),
                packet(le(compressed.length + 3), le(1920), Arrays.copyOf(compressed, compressed.length - 1))
        };
        try (WirePcmDecoder decoder = new WirePcmDecoder(PcmStream.Mode.LOSSLESS, 4, RAW_MAX)) {
            for (byte[] invalid : cases) {
                try {
                    decoder.read(input(invalid), new byte[RAW_MAX]);
                    fail("accepted invalid Deflate or raw frame");
                } catch (IOException expected) { }
            }
        }
    }

    @Test public void g711FixedVectorsAndStereoAlignment() throws Exception {
        byte[] codes = {(byte)0xff, (byte)0xce, 0x4e, (byte)0x80, 0, (byte)0xff};
        try (WirePcmDecoder decoder = new WirePcmDecoder(PcmStream.Mode.MULAW, 4, RAW_MAX)) {
            byte[] output = new byte[RAW_MAX];
            assertEquals(12, decoder.read(input(packet(le(codes.length), codes)), output));
            int[] samples = {0, 988, -988, 32124, -32124, 0};
            for (int i = 0; i < samples.length; i++) assertEquals(samples[i], sample(output, i));
            for (int invalid : new int[]{-1, 3, RAW_MAX / 2 + 1, Integer.MAX_VALUE}) {
                try {
                    decoder.read(input(le(invalid)), output);
                    fail("accepted invalid G.711 length");
                } catch (IOException expected) { }
            }
        }
    }

    @Test public void optionalActualWindowsFramesDecodeInJava() throws Exception {
        String root = System.getProperty("audioshare.wireFixtures");
        org.junit.Assume.assumeTrue(root != null);
        byte[] expected = new byte[1920];
        Arrays.fill(expected, (byte)0x2a);
        byte[] out = new byte[RAW_MAX];
        try (WirePcmDecoder decoder = new WirePcmDecoder(PcmStream.Mode.LOSSLESS, 4, RAW_MAX)) {
            assertEquals(1920, decoder.read(input(Files.readAllBytes(Paths.get(root, "deflate.pcm-wire"))), out));
            assertArrayEquals(expected, Arrays.copyOf(out, 1920));
        }
        try (WirePcmDecoder decoder = new WirePcmDecoder(PcmStream.Mode.MULAW, 4, RAW_MAX)) {
            assertEquals(12, decoder.read(input(Files.readAllBytes(Paths.get(root, "mulaw.pcm-wire"))), out));
            assertEquals(988, sample(out, 1));
            assertEquals(-988, sample(out, 2));
            assertEquals(-32124, sample(out, 4));
        }
    }
}
