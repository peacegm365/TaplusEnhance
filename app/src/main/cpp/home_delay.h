// Verified libapp.so layouts use compressed Dart pointers and Obx widgets.
// Keep the launcher's builder and controller so RxMap still tracks SideSlideHold.
extern "C" uintptr_t taplus_delay_targets[DELAY_TARGET_COUNT];
namespace {
using DartRef = uintptr_t;

uint32_t &dartWord(DartRef ref, int offset) {
    return *reinterpret_cast<uint32_t *>(ref + offset);
}
DartRef dartField(DartRef ref, int offset) {
    return (ref & ~DartRef(UINT32_MAX)) | dartWord(ref, offset);
}
unsigned dartClass(DartRef ref) {
    return (ref & 1) ? dartWord(ref, -1) >> 12 : 0;
}
// Only the inline, no-GC allocation path is usable from a native leaf. Publish
// the batch after initialization and let the host handle all old-object stores.
struct DartBatch {
    uintptr_t *space; // Thread::top_, end_
    uintptr_t next;
    explicit DartBatch(uintptr_t *space) : space(space), next(space[0]) {}
    bool fits(size_t bytes) const {
        return (next & 15) == 8 && next < space[1] && bytes < space[1] - next;
    }
    DartRef object(uint32_t tags, size_t size) {
        const auto start = next;
        next += size;
        memset(reinterpret_cast<void *>(start), 0, size);
        *reinterpret_cast<uint64_t *>(start) = tags | (size << 4);
        return start + 1;
    }
    void publish() { space[0] = next; }
};
constexpr char16_t kDelayTitle[] = u"拉起等待时间";
constexpr int kLiteralBytes = (16 + 8 * kDelayCount + 15) & ~15;
static_assert(kLiteralBytes <= 240 && sizeof(kDelayTitle) <= 16);

bool dartStringEquals(DartRef ref, const char *text) {
    const auto length = strlen(text);
    const auto type = dartClass(ref);
    if ((type != 0x5e && type != 0x5f) || dartWord(ref, 7) != length * 2) return false;
    if (type == 0x5e) return !memcmp(reinterpret_cast<const void *>(ref + 15), text, length);
    const auto *data = reinterpret_cast<const char16_t *>(ref + 15);
    return std::equal(text, text + length, data);
}
}

// Return zero for a missing side row or on the second trip through List.add.
extern "C" DartRef taplus_delay_row(uintptr_t *space, DartRef side, DartRef nullObject) {
    const uint32_t rowClass = taplus_delay_targets[DELAY_ROW_CLASS];
    const uint32_t optionClass = taplus_delay_targets[DELAY_OPTION_CLASS];
    if (!rowClass || !optionClass || dartClass(side) != rowClass) return 0;
    const auto builder = dartField(side, 11);
    if (dartClass(builder) != 0x39) return 0;
    const auto source = dartField(builder, 23);
    if (dartClass(source) != 0x1d || dartWord(source, 7) != 5) return 0;

    DartBatch heap(space);
    if (!heap.fits(16 + 48 + 48 + 32 + kLiteralBytes + kDelayCount * 64)) return 0;
    const auto row = heap.object((rowClass << 12) | 0x1c, 16);
    const auto closure = heap.object(0x3905c, 48);
    const auto context = heap.object(0x1d01c, 48);
    const auto title = heap.object(0x5f05c, 32);
    const auto literal = heap.object(0x5a01c, kLiteralBytes);
    dartWord(row, 7) = nullObject;
    dartWord(row, 11) = closure;
    // Type arguments, Function and AOT entry point, with a new capture and hash.
    memcpy(reinterpret_cast<void *>(closure + 7), reinterpret_cast<void *>(builder + 7), 32);
    dartWord(closure, 23) = context;
    dartWord(closure, 27) = nullObject;
    dartWord(context, 7) = 7;
    memcpy(reinterpret_cast<void *>(context + 11), reinterpret_cast<void *>(source + 11), 24);
    dartWord(context, 27) = title;
    dartWord(context, 35) = literal;
    dartWord(context, 39) = 0; // selected index, tagged Smi
    dartWord(title, 7) = sizeof(kDelayTitle) - 2;
    memcpy(reinterpret_cast<void *>(title + 15), kDelayTitle, sizeof(kDelayTitle) - 2);
    // Map.fromLiteral takes alternating String and popup-option objects.
    dartWord(literal, 7) = nullObject;
    dartWord(literal, 11) = kDelayCount * 4;
    for (int i = 0; i < kDelayCount; ++i) {
        const auto label = heap.object(0x5e05c, 32);
        const int length = snprintf(reinterpret_cast<char *>(label + 15), 16, "%d ms", i * kDelayStep);
        dartWord(label, 7) = length * 2;
        const auto option = heap.object((optionClass << 12) | 0x1c, 32);
        for (int off = 11; off < 31; off += 4) dartWord(option, off) = nullObject;
        dartWord(option, 7) = label;
        dartWord(literal, 15 + 8 * i) = label;
        dartWord(literal, 19 + 8 * i) = option;
    }
    heap.publish();
    return row;
}

// Preserve the host key's refresh version, with a distinct namespace for time.
extern "C" DartRef taplus_delay_key(uintptr_t *space, DartRef context, DartRef action, DartRef key) {
    const auto type = dartClass(action);
    if ((type != 0x5e && type != 0x5f) || !dartWord(action, 7) ||
        dartStringEquals(action, "None") || dartClass(key) != 0x5e) return 0;
    if (rustReady) sideSlideDelay();
    const int ms = taplus_side_delay_ms.load();
    const size_t length = dartWord(key, 7) >> 1;
    const size_t size = (16 + sizeof(kDelayKey) + length + 15) & ~size_t(15);
    DartBatch heap(space);
    if (size > 240 || !heap.fits(size)) return 0;
    const auto result = heap.object(0x5e05c, size);
    dartWord(result, 7) = (sizeof(kDelayKey) + length) * 2;
    auto *data = reinterpret_cast<char *>(result + 15);
    memcpy(data, kDelayKey, sizeof(kDelayKey) - 1);
    data[sizeof(kDelayKey) - 1] = '.';
    memcpy(data + sizeof(kDelayKey), reinterpret_cast<void *>(key + 15), length);
    dartWord(context, 39) = (ms / kDelayStep) * 2;
    heap.publish();
    return result;
}

extern "C" bool taplus_delay_save(DartRef choice) {
    if (!rustReady) return false;
    for (int ms = 0; ms <= kDelayMax; ms += kDelayStep) {
        char label[16];
        snprintf(label, sizeof(label), "%d ms", ms);
        if (!dartStringEquals(choice, label)) continue;
        const int stored = sideSlideDelay(ms);
        if (stored != ms)
            __android_log_print(ANDROID_LOG_ERROR, "Taplus.Home", "delay save failed: requested=%d returned=%d", ms, stored);
        return stored == ms;
    }
    __android_log_print(ANDROID_LOG_WARN, "Taplus.Home", "unexpected delay option class=%u", dartClass(choice));
    return false;
}
