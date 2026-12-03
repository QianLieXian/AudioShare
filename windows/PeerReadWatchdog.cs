using System;
using System.IO;
using System.Threading;
using System.Threading.Tasks;

namespace AudioShare
{
    internal static class PeerReadWatchdog
    {
        internal static readonly TimeSpan ModernHeartbeatTimeout = TimeSpan.FromSeconds(22);

        internal static async Task DrainAsync(Stream stream, TimeSpan idleAfterHeartbeat, CancellationToken token)
        {
            var buffer = new byte[32];
            bool heartbeatSeen = false;
            while (true)
            {
                token.ThrowIfCancellationRequested();
                var read = stream.ReadAsync(buffer, 0, buffer.Length, token);
                if (heartbeatSeen && idleAfterHeartbeat > TimeSpan.Zero)
                {
                    using (var deadline = CancellationTokenSource.CreateLinkedTokenSource(token))
                    {
                        if (await Task.WhenAny(read, Task.Delay(idleAfterHeartbeat, deadline.Token)).ConfigureAwait(false) != read)
                        {
                            RealtimePcmSender.ObserveFault(read);
                            token.ThrowIfCancellationRequested();
                            throw new TimeoutException("Receiver heartbeats stopped");
                        }
                        deadline.Cancel();
                    }
                }
                if (await read.ConfigureAwait(false) == 0) return;
                // Older receivers also negotiate PCM v2 but never send a heartbeat.
                // Only enforce a watchdog after the receiver actually demonstrates support.
                heartbeatSeen = true;
            }
        }
    }
}
