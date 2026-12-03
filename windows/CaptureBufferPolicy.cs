namespace AudioShare
{
    /// <summary>Requested WASAPI buffer sizes. Actual engine periods and end-to-end latency are not these values.</summary>
    internal static class CaptureBufferPolicy
    {
        internal const int LowMilliseconds = 20;
        internal const int BalancedMilliseconds = 45;
        internal const int CompatibleMilliseconds = 100;

        internal static int NextMilliseconds(int current)
        {
            if (current < LowMilliseconds) return LowMilliseconds;
            if (current < BalancedMilliseconds) return BalancedMilliseconds;
            if (current < CompatibleMilliseconds) return CompatibleMilliseconds;
            return 0;
        }
    }
}
