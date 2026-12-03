#pragma once

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <new>

namespace audioshare {

// A caller-synchronized FIFO. Pointers remain valid until the HAL has completed
// them or the caller clears a stopped queue. Configuration is the only allocation.
class PcmSlots {
public:
    static constexpr size_t kMaxSlots = 4;

    bool configure(int sampleRate, int channels, bool lowLatency) {
        if (sampleRate < 4000 || sampleRate > 192000 || channels < 1 || channels > 8) return false;
        clear();
        slots_ = lowLatency ? 3 : kMaxSlots;
        frameBytes_ = static_cast<size_t>(channels) * 2;
        const size_t millis = lowLatency ? 8 : 20;
        slotBytes_ = (static_cast<size_t>(sampleRate) * millis + 999) / 1000 * frameBytes_;
        for (size_t i = 0; i < kMaxSlots; i++) {
            buffers_[i].reset(i < slots_ ? new (std::nothrow) uint8_t[slotBytes_] : nullptr);
            if (i < slots_ && buffers_[i] == nullptr) {
                slots_ = 0;
                return false;
            }
        }
        return true;
    }

    uint8_t *reserve(size_t requested, size_t &accepted) {
        accepted = 0;
        if (slots_ == 0 || count_ >= slots_ || requested == 0 || requested % frameBytes_ != 0) {
            return nullptr;
        }
        const size_t index = (head_ + count_) % slots_;
        accepted = std::min(requested, slotBytes_);
        sizes_[index] = accepted;
        ++count_;
        queuedBytes_ += accepted;
        return buffers_[index].get();
    }

    bool finish() {
        if (count_ == 0) return false;
        queuedBytes_ -= sizes_[head_];
        head_ = (head_ + 1) % slots_;
        --count_;
        return true;
    }

    void cancelTail() {
        if (count_ == 0) return;
        queuedBytes_ -= sizes_[(head_ + count_ - 1) % slots_];
        --count_;
    }

    void clear() {
        head_ = 0;
        count_ = 0;
        queuedBytes_ = 0;
    }

    size_t count() const { return count_; }
    size_t capacity() const { return slots_; }
    size_t slotFrames() const { return frameBytes_ == 0 ? 0 : slotBytes_ / frameBytes_; }
    size_t queuedFrames() const { return frameBytes_ == 0 ? 0 : queuedBytes_ / frameBytes_; }

private:
    std::array<std::unique_ptr<uint8_t[]>, kMaxSlots> buffers_;
    std::array<size_t, kMaxSlots> sizes_{};
    size_t slots_ = 0;
    size_t frameBytes_ = 0;
    size_t slotBytes_ = 0;
    size_t head_ = 0;
    size_t count_ = 0;
    size_t queuedBytes_ = 0;
};
} // namespace audioshare
