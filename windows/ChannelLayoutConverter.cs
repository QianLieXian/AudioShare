using System;
using System.Collections.Generic;

namespace AudioShare
{
    internal static class ChannelLayoutConverter
    {
        private struct MixContribution
        {
            public MixContribution(ChannelRole role, float weight)
            {
                Role = role;
                Weight = weight;
            }

            public ChannelRole Role { get; }
            public float Weight { get; }
        }

        private struct MixTerm
        {
            public MixTerm(int sourceIndex, float weight) { SourceIndex = sourceIndex; Weight = weight; }
            public int SourceIndex { get; }
            public float Weight { get; }
        }

        private sealed class MixPlan
        {
            public MixPlan(MixTerm[] terms, double totalWeight) { Terms = terms; TotalWeight = totalWeight; }
            public MixTerm[] Terms { get; }
            public double TotalWeight { get; }
        }

        private static readonly Dictionary<ChannelRole, MixContribution[]> MixMatrix =
            new Dictionary<ChannelRole, MixContribution[]>
            {
                {
                    ChannelRole.FrontLeft,
                    new[]
                    {
                        new MixContribution(ChannelRole.FrontLeft, 1f),
                        new MixContribution(ChannelRole.SideLeft, 0.8f),
                        new MixContribution(ChannelRole.BackLeft, 0.7f),
                        new MixContribution(ChannelRole.FrontCenter, 0.5f)
                    }
                },
                {
                    ChannelRole.FrontRight,
                    new[]
                    {
                        new MixContribution(ChannelRole.FrontRight, 1f),
                        new MixContribution(ChannelRole.SideRight, 0.8f),
                        new MixContribution(ChannelRole.BackRight, 0.7f),
                        new MixContribution(ChannelRole.FrontCenter, 0.5f)
                    }
                },
                {
                    ChannelRole.FrontCenter,
                    new[]
                    {
                        new MixContribution(ChannelRole.FrontCenter, 1f),
                        new MixContribution(ChannelRole.FrontLeft, 0.5f),
                        new MixContribution(ChannelRole.FrontRight, 0.5f)
                    }
                },
                {
                    ChannelRole.LowFrequency,
                    new[]
                    {
                        new MixContribution(ChannelRole.LowFrequency, 1f),
                        new MixContribution(ChannelRole.FrontLeft, 0.25f),
                        new MixContribution(ChannelRole.FrontRight, 0.25f),
                        new MixContribution(ChannelRole.BackLeft, 0.15f),
                        new MixContribution(ChannelRole.BackRight, 0.15f)
                    }
                },
                {
                    ChannelRole.BackLeft,
                    new[]
                    {
                        new MixContribution(ChannelRole.BackLeft, 1f),
                        new MixContribution(ChannelRole.SideLeft, 0.8f),
                        new MixContribution(ChannelRole.FrontLeft, 0.4f)
                    }
                },
                {
                    ChannelRole.BackRight,
                    new[]
                    {
                        new MixContribution(ChannelRole.BackRight, 1f),
                        new MixContribution(ChannelRole.SideRight, 0.8f),
                        new MixContribution(ChannelRole.FrontRight, 0.4f)
                    }
                },
                {
                    ChannelRole.SideLeft,
                    new[]
                    {
                        new MixContribution(ChannelRole.SideLeft, 1f),
                        new MixContribution(ChannelRole.BackLeft, 0.8f),
                        new MixContribution(ChannelRole.FrontLeft, 0.4f)
                    }
                },
                {
                    ChannelRole.SideRight,
                    new[]
                    {
                        new MixContribution(ChannelRole.SideRight, 1f),
                        new MixContribution(ChannelRole.BackRight, 0.8f),
                        new MixContribution(ChannelRole.FrontRight, 0.4f)
                    }
                }
            };

        public static byte[] Convert(AudioFrameEventArgs frame, ChannelPreset preset)
        {
            if (frame == null || frame.Buffer == null || frame.BytesRecorded <= 0 || preset == null)
            {
                return Array.Empty<byte>();
            }

            var format = frame.Format;
            if (format == null) return Array.Empty<byte>();
            int bytesPerSample = format.BitsPerSample / 8;
            if (bytesPerSample != 2)
            {
                return Array.Empty<byte>();
            }

            int sourceChannels = format.Channels;
            if (sourceChannels < 1 || sourceChannels > 8) return Array.Empty<byte>();
            var sourceRoles = ChannelRoleHelper.EnsureLength(frame.ChannelRoles, sourceChannels);
            int targetChannels = preset.Roles.Length;
            if (targetChannels == 0) return Array.Empty<byte>();
            int frameStride = sourceChannels * bytesPerSample;
            int totalFrames = Math.Min(frame.BytesRecorded, frame.Buffer.Length) / frameStride;
            if (totalFrames <= 0) return Array.Empty<byte>();

            byte[] output = new byte[totalFrames * targetChannels * bytesPerSample];
            // The overwhelmingly common stereo -> stereo pass-through needs no mix
            // matrix or per-sample work, but still copies the reused WASAPI buffer.
            if (sourceChannels == 2 && targetChannels == 2
                    && sourceRoles[0] == ChannelRole.FrontLeft && sourceRoles[1] == ChannelRole.FrontRight
                    && preset.Roles[0] == ChannelRole.FrontLeft && preset.Roles[1] == ChannelRole.FrontRight)
            {
                Buffer.BlockCopy(frame.Buffer, 0, output, 0, output.Length);
                return output;
            }
            short[] sampleValues = new short[sourceChannels];
            var plans = new MixPlan[targetChannels];
            for (int i = 0; i < targetChannels; i++)
                plans[i] = BuildPlan(preset.Roles[i], sourceRoles);

            int writeOffset = 0;
            for (int frameIndex = 0; frameIndex < totalFrames; frameIndex++)
            {
                int readOffset = frameIndex * frameStride;
                for (int ch = 0; ch < sourceChannels; ch++)
                {
                    int sampleOffset = readOffset + ch * bytesPerSample;
                    short value = (short)(frame.Buffer[sampleOffset] | (frame.Buffer[sampleOffset + 1] << 8));
                    sampleValues[ch] = value;
                }

                for (int targetIndex = 0; targetIndex < targetChannels; targetIndex++)
                {
                    short mixed = MixSample(plans[targetIndex], sampleValues);
                    output[writeOffset++] = (byte)(mixed & 0xFF);
                    output[writeOffset++] = (byte)((mixed >> 8) & 0xFF);
                }
            }
            return output;
        }

        private static MixPlan BuildPlan(ChannelRole target, ChannelRole[] sourceRoles)
        {
            var terms = new List<MixTerm>(sourceRoles.Length);
            double totalWeight = 0;
            if (MixMatrix.TryGetValue(target, out MixContribution[] contributions))
            {
                foreach (var contribution in contributions)
                {
                    for (int channelIndex = 0; channelIndex < sourceRoles.Length; channelIndex++)
                    {
                        if (sourceRoles[channelIndex] == contribution.Role)
                        {
                            terms.Add(new MixTerm(channelIndex, contribution.Weight));
                            totalWeight += contribution.Weight;
                        }
                    }
                }
            }
            if (terms.Count == 0)
            {
                for (int i = 0; i < sourceRoles.Length; i++) terms.Add(new MixTerm(i, 1f));
                totalWeight = sourceRoles.Length;
            }
            return new MixPlan(terms.ToArray(), totalWeight);
        }

        private static short MixSample(MixPlan plan, short[] sourceSamples)
        {
            double weightedSum = 0;
            foreach (var term in plan.Terms)
                weightedSum += sourceSamples[term.SourceIndex] * term.Weight;
            int sample = (int)(weightedSum / plan.TotalWeight);
            if (sample > short.MaxValue) sample = short.MaxValue;
            if (sample < short.MinValue) sample = short.MinValue;
            return (short)sample;
        }
    }
}
