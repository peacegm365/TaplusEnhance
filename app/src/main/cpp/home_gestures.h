// HyperOS launcher has no ART VM. Use its public native ContentResolver ABI.
#include <array>
// Read by the native sidebar checks while swiping. Never call Binder there.
extern "C" {
std::atomic<uint32_t> taplus_side_delay_ms{1000};
}

namespace {
constexpr const char *gestureKeys[] = {"SideSlideHold", "NavLongPress", "NavDoubleClick"};
std::array<std::string, 3> savedGestures;
std::mutex gestureLock;
std::atomic_bool gesturesReady{false};
int gestureIndex(uint32_t kind, const char *key, size_t length) {
    for (int i = 0; i < 3; ++i)
        if (kind == (i == 0 ? 0u : 1u) && length == strlen(gestureKeys[i]) && !memcmp(key, gestureKeys[i], length)) return i;
    return -1;
}
// hyper_os_system C ABI: owned string with its originating allocator's drop function.
struct SettingValue { const char *data; size_t length; size_t capacity; const void *drop; };
struct OptionalString { uint8_t none; uint8_t padding[7]; SettingValue value; };
// Result<Option<Bundle>, Error> reserves the larger error payload even when
// the success path only reads the first 24 bytes.
struct ProviderResult {
    uint8_t error;
    uint8_t padding[7];
    union {
        struct { uint8_t none; uint8_t padding[7]; void *bundle; } value;
        struct { int32_t code; SettingValue message; } failure;
    };
};
static_assert(sizeof(ProviderResult) == 48);
using PutSetting = bool (*)(void *, const char *, size_t, const SettingValue *);
PutSetting originalPutGlobal, originalPutSecure;
const uint32_t *runtimeState;
void *(*getRuntime)();
void (*releaseRuntime)(void *);
void *(*newResolver)(void **);
void (*deleteResolver)(void *);
ProviderResult (*providerCall)(void *, const char *, size_t, const char *, size_t, const OptionalString *, void *);
OptionalString (*bundleString)(void *, const char *, size_t);
// Bundle_get_i32 returns Option<i32> with the value in the upper word.
uint64_t (*bundleInt)(void *, const char *, size_t);
void (*dropBundle)(void *);
void (*dropSettingString)(const SettingValue *);
void dropString(const SettingValue &value) {
    // Use the exact RVec<u8> destructor called by settings_*_put_string.
    // Its vtable contains metadata before the destructor; the first slot is not callable.
    dropSettingString(&value);
}
bool runtimeReady() {
    return runtimeState && __atomic_load_n(runtimeState, __ATOMIC_ACQUIRE) == 0;
}
struct NativeResolver {
    void *value = nullptr;
    NativeResolver() {
        if (!getRuntime || !newResolver || !deleteResolver || !releaseRuntime) return;
        if (!runtimeReady()) return;
        void *runtime = getRuntime();
        if (!runtime) return;
        value = newResolver(&runtime);
        releaseRuntime(runtime);
    }
    ~NativeResolver() { if (value) deleteResolver(value); }
};
void *gestureCall(void *resolver, const char *method, const char *argument = nullptr) {
    // HyperOS ContentResolver.call takes the provider authority directly.
    constexpr char authority[] = "io.github.peacegm365.TaplusEnhance.home-gestures";
    // Borrowed input: the bridge copies this option before invoking the provider.
    OptionalString arg{};
    arg.none = argument ? 0 : 1;
    arg.value = {argument, argument ? strlen(argument) : 0, 0, nullptr};
    const auto result = providerCall(resolver, authority, sizeof(authority) - 1, method, strlen(method), &arg, nullptr);
    if (!result.error) return result.value.none ? nullptr : result.value.bundle;
    if (result.failure.message.data && dropSettingString) dropString(result.failure.message);
    return nullptr;
}
// The delay is a provider integer. It must never enter gestureKeys or Settings.Global.
constexpr char kDelayKey[] = "SideSlideHoldDelay";
constexpr int kDelayStep = 100, kDelayMax = 1000, kDelayCount = kDelayMax / kDelayStep + 1;
int readDelay(void *bundle) {
    if (!bundleInt) return -1;
    const uint64_t value = bundleInt(bundle, kDelayKey, sizeof(kDelayKey) - 1);
    const auto ms = static_cast<int32_t>(value >> 32);
    if (static_cast<uint32_t>(value) || ms < 0 || ms > kDelayMax || ms % kDelayStep) return -1;
    taplus_side_delay_ms = ms;
    return ms;
}
int sideSlideDelay(int save = -1) {
    if (save != -1 && (save < 0 || save > kDelayMax || save % kDelayStep)) return -1;
    if (!providerCall || !bundleInt || !dropBundle || !deleteResolver) return -1;
    NativeResolver resolver;
    if (!resolver.value) return -1;
    char argument[sizeof(kDelayKey) + 5];
    if (save >= 0) snprintf(argument, sizeof(argument), "%s=%d", kDelayKey, save);
    const auto result = save < 0 ? gestureCall(resolver.value, "load") : gestureCall(resolver.value, "set", argument);
    if (!result) return -1;
    const int ms = readDelay(result);
    dropBundle(result);
    return ms;
}
bool restoreGestures() {
    if (!providerCall || !dropBundle) return false;
    NativeResolver resolver;
    if (!resolver.value) return false;
    const auto result = gestureCall(resolver.value, "load");
    if (!result) return false;
    const int delay = readDelay(result);
    if (!bundleString || !dropSettingString) {
        // These imports are fixed at install time. Once the delay is loaded,
        // don't keep reloading the file over a selection made during startup.
        dropBundle(result);
        if (delay < 0) return false;
        gesturesReady = true;
        return true;
    }
    std::array<std::string, 3> loaded;
    for (int i = 0; i < 3; ++i) {
        const auto text = bundleString(result, gestureKeys[i], strlen(gestureKeys[i]));
        if (text.none) continue;
        if (text.value.data && text.value.length < 256) loaded[i].assign(text.value.data, text.value.length);
        if (loaded[i] != kPortal && loaded[i] != kManual && loaded[i] != kBall) {
            loaded[i].clear();
            dropString(text.value);
        } else {
            const auto put = i == 0 ? originalPutGlobal : originalPutSecure;
            // put_string consumes the owned string, including its original drop vtable.
            if (!put || !put(resolver.value, gestureKeys[i], strlen(gestureKeys[i]), &text.value)) {
                dropBundle(result);
                return false;
            }
        }
    }
    dropBundle(result);
    {
        std::lock_guard<std::mutex> guard(gestureLock);
        savedGestures = std::move(loaded);
    }
    gesturesReady = true;
    __android_log_print(ANDROID_LOG_INFO, "Taplus.Home", "module gesture file loaded (native resolver)");
    return true;
}
void persistGesture(int index, const std::string &value) {
    NativeResolver resolver;
    if (!resolver.value || !providerCall || !dropBundle) return;
    const std::string argument = std::string(gestureKeys[index]) + "=" + value;
    const auto result = gestureCall(resolver.value, "set", argument.c_str());
    if (result) dropBundle(result);
    else __android_log_print(ANDROID_LOG_ERROR, "Taplus.Home", "gesture file save failed: %s", gestureKeys[index]);
}
bool putGesture(uint32_t kind, PutSetting original, void *resolver, const char *key, size_t length, const SettingValue *value) {
    const int index = gestureIndex(kind, key, length);
    // The bridge consumes the option during the original call, so copy it first.
    const std::string action = index >= 0 && value && value->capacity != SIZE_MAX && value->data && value->length < 256
        ? std::string(value->data, value->length) : std::string();
    if (index < 0) return original(resolver, key, length, value);
    const bool ok = original(resolver, key, length, value);
    if (ok) {
        const std::string saved = action == kPortal || action == kManual || action == kBall ? action : "";
        {
            std::lock_guard<std::mutex> guard(gestureLock);
            savedGestures[index] = saved;
        }
        persistGesture(index, saved);
    }
    return ok;
}
bool putGlobal(void *r, const char *k, size_t n, const SettingValue *v) { return putGesture(0, originalPutGlobal, r, k, n, v); }
bool putSecure(void *r, const char *k, size_t n, const SettingValue *v) { return putGesture(1, originalPutSecure, r, k, n, v); }
void readGesture(RustString *out, uint32_t kind, const char *key, size_t length) {
    const int index = gestureIndex(kind, key, length);
    if (index >= 0) {
        std::lock_guard<std::mutex> guard(gestureLock);
        if (!savedGestures[index].empty()) { *out = owned(savedGestures[index].c_str()); return; }
    }
    getSetting(out, kind, key, length);
}
}
