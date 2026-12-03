using System;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Threading;
using System.Threading.Tasks;

namespace AudioShare
{
    public enum PcmModePreference { Auto, Legacy, Realtime, Lossless, LowBandwidth }

    internal enum WirePcmMode : byte { Legacy = 1, Realtime = 5, Lossless = 6, MuLaw = 7 }

    internal static class PcmProtocol
    {
        internal const byte RealtimeCommand = 5;
        internal const byte RealtimeReady = 0xa2;
        internal const byte LegacyReady = 0;
        internal const byte LosslessReady = 0xa3;
        internal const byte MuLawReady = 0xa4;

        internal static byte ReadyByte(WirePcmMode mode)
        {
            switch (mode)
            {
                case WirePcmMode.Legacy: return LegacyReady;
                case WirePcmMode.Realtime: return RealtimeReady;
                case WirePcmMode.Lossless: return LosslessReady;
                case WirePcmMode.MuLaw: return MuLawReady;
                default: throw new ArgumentOutOfRangeException(nameof(mode));
            }
        }

        internal static string Label(WirePcmMode mode)
        {
            switch (mode)
            {
                case WirePcmMode.Legacy: return "PCM v1";
                case WirePcmMode.Realtime: return "PCM v2";
                case WirePcmMode.Lossless: return "PCM v3 · Deflate";
                case WirePcmMode.MuLaw: return "PCM v4 · G.711 μ-law";
                default: throw new ArgumentOutOfRangeException(nameof(mode));
            }
        }

        internal static WirePcmMode[] Candidates(PcmModePreference preference, bool wirelessAdb, int sdk)
        {
            switch (preference)
            {
                case PcmModePreference.Legacy: return new[] { WirePcmMode.Legacy };
                case PcmModePreference.Realtime: return new[] { WirePcmMode.Realtime };
                case PcmModePreference.Lossless: return new[] { WirePcmMode.Lossless };
                case PcmModePreference.LowBandwidth: return new[] { WirePcmMode.MuLaw };
                default:
                    // Only automatically use transparent codecs. G.711 is explicitly lossy.
                    return wirelessAdb && (sdk == 0 || sdk >= 26)
                        ? new[] { WirePcmMode.Lossless, WirePcmMode.Realtime, WirePcmMode.Legacy }
                        : new[] { WirePcmMode.Realtime, WirePcmMode.Legacy };
            }
        }

        internal static byte MuLawEncode(short input)
        {
            int sample = input;
            int sign = sample < 0 ? 0x80 : 0;
            int value = Math.Min(32635, Math.Abs(sample)) + 0x84;
            int exponent = 7;
            for (int mask = 0x4000; exponent > 0 && (value & mask) == 0; mask >>= 1)
                exponent--;
            int mantissa = (value >> (exponent + 3)) & 0x0f;
            return (byte)~(sign | exponent << 4 | mantissa);
        }

        internal static void WriteInt(byte[] bytes, int offset, int value)
        {
            bytes[offset] = (byte)value;
            bytes[offset + 1] = (byte)(value >> 8);
            bytes[offset + 2] = (byte)(value >> 16);
            bytes[offset + 3] = (byte)(value >> 24);
        }

        internal static int PacketBytes(int sampleRate, int frameBytes)
        {
            return checked(((sampleRate + 99) / 100) * frameBytes);
        }
    }

    /// <summary>Encodes one bounded packet, with one reusable Deflate scratch stream per sender.</summary>
    internal sealed class WireFrameEncoder : IDisposable
    {
        private readonly WirePcmMode mode;
        private readonly MemoryStream scratch;

        internal WireFrameEncoder(WirePcmMode mode, int maxRawBytes)
        {
            this.mode = mode;
            if (mode == WirePcmMode.Lossless) scratch = new MemoryStream(maxRawBytes + 64);
        }

        internal int Encode(byte[] packet, byte[] pcm, int offset, int count)
        {
            if (mode == WirePcmMode.MuLaw)
            {
                int samples = count / 2;
                PcmProtocol.WriteInt(packet, 0, samples);
                for (int i = 0; i < samples; i++)
                {
                    int j = offset + i * 2;
                    packet[i + 4] = PcmProtocol.MuLawEncode((short)(pcm[j] | pcm[j + 1] << 8));
                }
                return samples + 4;
            }

            if (mode == WirePcmMode.Lossless)
            {
                scratch.Position = 0;
                scratch.SetLength(0);
                using (var deflate = new DeflateStream(scratch, CompressionLevel.Fastest, true))
                    deflate.Write(pcm, offset, count);
                int encoded = checked((int)scratch.Length);
                if (encoded + 4 < count)
                {
                    PcmProtocol.WriteInt(packet, 0, encoded + 4);
                    PcmProtocol.WriteInt(packet, 4, count);
                    Buffer.BlockCopy(scratch.GetBuffer(), 0, packet, 8, encoded);
                    return encoded + 8;
                }
            }

            PcmProtocol.WriteInt(packet, 0, mode == WirePcmMode.Lossless ? -count : count);
            Buffer.BlockCopy(pcm, offset, packet, 4, count);
            return count + 4;
        }

        public void Dispose() => scratch?.Dispose();
    }

    /// <summary>One writer per socket. Under pressure retain the newest capture block, not a backlog.</summary>
    internal sealed class RealtimePcmSender
    {
        private readonly object gate = new object();
        private readonly SemaphoreSlim wake = new SemaphoreSlim(0, 1);
        private readonly int frameBytes, packetBytes, maxCaptureBytes;
        private readonly Stream stream;
        private readonly CancellationToken cancellation;
        private readonly Action abort;
        private readonly byte[] packet;
        private readonly WireFrameEncoder encoder;
        private byte[] pending;
        private long capturedAt;
        private bool stopped;
        private const int DropStaleAfterMs = 65;

        internal RealtimePcmSender(Stream stream, int sampleRate, int frameBytes,
            CancellationToken cancellation, Action abort, WirePcmMode mode = WirePcmMode.Realtime)
        {
            this.stream = stream;
            this.frameBytes = frameBytes;
            this.cancellation = cancellation;
            this.abort = abort;
            packetBytes = PcmProtocol.PacketBytes(sampleRate, frameBytes);
            maxCaptureBytes = checked(((sampleRate * 55 + 999) / 1000) * frameBytes);
            packet = new byte[packetBytes + 4];
            encoder = new WireFrameEncoder(mode, packetBytes);
        }

        internal void Offer(byte[] frames)
        {
            if (frames == null || frames.Length == 0 || frames.Length % frameBytes != 0) return;
            lock (gate)
            {
                if (stopped) return;
                pending = frames;
                capturedAt = Stopwatch.GetTimestamp();
                if (wake.CurrentCount == 0) wake.Release();
            }
        }

        internal void Stop()
        {
            lock (gate)
            {
                stopped = true;
                pending = null;
            }
        }

        internal async Task Run()
        {
            var heartbeat = new byte[4];
            try
            {
                while (!cancellation.IsCancellationRequested)
                {
                    bool hasAudio = await wake.WaitAsync(5000, cancellation).ConfigureAwait(false);
                    if (!hasAudio)
                    {
                        await Write(heartbeat, heartbeat.Length).ConfigureAwait(false);
                        continue;
                    }

                    byte[] samples;
                    long captured;
                    lock (gate)
                    {
                        samples = pending;
                        captured = capturedAt;
                        pending = null;
                        if (stopped) return;
                    }
                    if (samples == null) continue;

                    // Bound even one anomalously large WASAPI callback to the most recent
                    // 55ms. This fits a normally scheduled 100ms WASAPI fallback
                    // capture (polling at half its allocated buffer duration).
                    int offset = Math.Max(0, samples.Length - maxCaptureBytes);
                    while (offset < samples.Length && !cancellation.IsCancellationRequested)
                    {
                        long age = Stopwatch.GetTimestamp() - captured;
                        if (age > Stopwatch.Frequency * DropStaleAfterMs / 1000) break;
                        int count = Math.Min(packetBytes, samples.Length - offset);
                        int wireCount = encoder.Encode(packet, samples, offset, count);
                        await Write(packet, wireCount).ConfigureAwait(false);
                        offset += count;
                        lock (gate)
                        {
                            // Stop dribbling out an old block once a newer one is ready.
                            if (pending != null || stopped) break;
                        }
                    }
                }
            }
            catch (OperationCanceledException) when (cancellation.IsCancellationRequested) { }
            finally
            {
                Stop();
                encoder.Dispose();
            }
        }

        private async Task Write(byte[] data, int count)
        {
            var write = stream.WriteAsync(data, 0, count, cancellation);
            if (write.IsCompleted)
            {
                await write.ConfigureAwait(false);
                return;
            }
            // The older .NET NetworkStream implementation may not cancel a pending write;
            // close the socket on a deadline so a congested link cannot grow unnoticed.
            using (var deadline = CancellationTokenSource.CreateLinkedTokenSource(cancellation))
            {
                if (await Task.WhenAny(write, Task.Delay(750, deadline.Token)).ConfigureAwait(false) != write)
                {
                    abort();
                    ObserveFault(write);
                    cancellation.ThrowIfCancellationRequested();
                    throw new IOException("PCM socket write timed out");
                }
                deadline.Cancel();
                await write.ConfigureAwait(false);
            }
        }

        internal static void ObserveFault(Task task)
        {
            _ = task.ContinueWith(t => { _ = t.Exception; }, CancellationToken.None,
                TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously,
                TaskScheduler.Default);
        }
    }
}
