#include "../../main/cpp/pcm_slots.h"

#include <cassert>
#include <cstring>

int main() {
    audioshare::PcmSlots slots;
    size_t written = 0;
    assert(!slots.configure(0, 2, true));
    assert(!slots.configure(48000, 9, true));
    assert(slots.configure(48000, 2, true));
    assert(slots.capacity() == 3);
    assert(slots.slotFrames() == 384);
    assert(slots.reserve(9, written) == nullptr);
    assert(written == 0 && slots.count() == 0);

    auto *first = slots.reserve(20 * 48 * 4, written);
    assert(first && written == 384 * 4);
    std::memset(first, 17, written);
    auto *second = slots.reserve(400, written);
    assert(second && second != first && written == 400);
    auto *third = slots.reserve(120, written);
    assert(third && third != first && third != second && written == 120);
    assert(slots.queuedFrames() == 384 + 100 + 30);
    assert(slots.reserve(48, written) == nullptr && written == 0);
    assert(*first == 17); // No re-use before a completion callback.

    assert(slots.finish()); // Completion advances to the oldest outstanding slot.
    assert(slots.queuedFrames() == 100 + 30);
    assert(slots.reserve(40, written) == first && written == 40);
    assert(slots.finish()); // A preceding callback can run while enqueue is pending.
    slots.cancelTail(); // Enqueue failed; remove just the reserved newest slot.
    assert(slots.queuedFrames() == 30 && slots.count() == 1);
    assert(slots.finish() && !slots.finish());
    assert(slots.queuedFrames() == 0);

    assert(slots.configure(44100, 8, false));
    assert(slots.capacity() == 4 && slots.slotFrames() == 882);
    assert(slots.reserve(1600, written) && written == 1600);
    slots.clear();
    assert(slots.count() == 0 && slots.queuedFrames() == 0);
    assert(slots.reserve(16, written) && written == 16);

    // Ensure minimum positive sizes and frame alignment at max sample rate.
    assert(slots.configure(192000, 8, true));
    assert(slots.slotFrames() == 1536);
    assert(slots.reserve(30000, written) && written == 1536 * 16);
}
