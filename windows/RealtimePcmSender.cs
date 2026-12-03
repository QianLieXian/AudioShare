using System;
using System.Diagnostics;
using System.IO;
using System.Threading;
using System.Threading.Tasks;

namespace AudioShare
{
    internal static class PcmProtocol
    {
        internal const byte RealtimeCommand = 5;
        internal const byte RealtimeReady = 0xa2;
        internal const byte LegacyReady = 0;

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
        private byte[] pending;
        private long capturedAt;
        private bool stopped;
        private const int DropStaleAfterMs = 65;

        internal RealtimePcmSender(Stream stream, int sampleRate, int frameBytes,
            CancellationToken cancellation, Action abort)
        {
            this.stream = stream;
            this.frameBytes = frameBytes;
            this.cancellation = cancellation;
            this.abort = abort;
            packetBytes = PcmProtocol.PacketBytes(sampleRate, frameBytes);
            maxCaptureBytes = checked(((sampleRate * 55 + 999) / 1000) * frameBytes);
            packet = new byte[packetBytes + 4];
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
                        PcmProtocol.WriteInt(packet, 0, count);
                        Buffer.BlockCopy(samples, offset, packet, 4, count);
                        await Write(packet, count + 4).ConfigureAwait(false);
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
            finally { Stop(); }
        }

        private async Task Write(byte[] data, int count)
        {
            var write = stream.WriteAsync(data, 0, count, cancellation);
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
