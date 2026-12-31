// HyperOS 4 launcher's native shortcut list and dispatch adapters.
#include "home_targets.h"
#include <android/log.h>
#include <atomic>
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <pthread.h>
#include <mutex>
#include <set>
#include <string>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <unistd.h>
#include <vector>

namespace {
constexpr char kPortal[] = "TaplusPortal";
constexpr char kManual[] = "TaplusManual";
constexpr char kBall[] = "TaplusIntentBall";
using Hook = int (*)(void *, void *, void **);
struct NativeApi { uint32_t version; Hook hook; int (*unhook)(void *); };
Hook hookFunction;
std::atomic_bool started{false};
std::atomic_bool rustReady{false}, dartReady{false};
std::set<uintptr_t> scannedImages;
std::mutex resolveLock, lifecycleLock;
struct InstalledHook {
    void *address, *replacement;
    void **backup;
    unsigned char original[32], patch[32];
    bool foreign = false;
    bool registered = true;
};
std::vector<InstalledHook> installedHooks;
pthread_t workerThread{};
bool workerCreated = false;
std::atomic_bool stopping{false};
int (*unhookFunction)(void *);
struct RustString { size_t capacity; char *data; size_t length; };
struct ConfigItem { RustString fields[10]; uint32_t trigger; uint8_t extra; uint8_t padding[3]; };
struct ConfigVec { size_t capacity; ConfigItem *data; size_t length; };
static_assert(sizeof(ConfigItem) == 248);
using Alloc = void *(*)(size_t, size_t);
// The same RawVec<u8>::drop used after Settings::get_string.
using Dealloc = void (*)(size_t, void *);
Alloc rustAlloc;
Dealloc rustDealloc;
void (*growConfig)(ConfigVec *);
void (*getSetting)(RustString *, uint32_t, const char *, size_t);
void (*originalLoad)(ConfigVec *, RustString *, RustString *);
void (*originalResource)(RustString *, const char *, size_t, const char *, size_t);
uint32_t (*originalSide)();
bool (*originalLongPress)();

bool equal(const RustString &s, const char *text) {
    return s.capacity != SIZE_MAX && s.length == strlen(text) &&
        s.data && memcmp(s.data, text, s.length) == 0;
}
bool custom(const RustString &s) { return equal(s, kPortal) || equal(s, kManual) || equal(s, kBall); }
RustString owned(const char *s) {
    const size_t n = strlen(s);
    auto *p = static_cast<char *>(rustAlloc(n ? n : 1, 1));
    if (!p) __builtin_trap();
    memcpy(p, s, n);
    return {n, p, n};
}
}
#include "home_gestures.h"
namespace {
bool selected(uint32_t kind, const char *key) {
    RustString value{SIZE_MAX, nullptr, 0};
    readGesture(&value, kind, key, strlen(key));
    const bool result = custom(value);
    if (value.capacity != SIZE_MAX && value.capacity) rustDealloc(value.capacity, value.data);
    return result;
}
bool selectedBall(uint32_t kind, const char *key) {
    RustString value{SIZE_MAX, nullptr, 0};
    readGesture(&value, kind, key, strlen(key));
    const bool result = equal(value, kBall);
    if (value.capacity != SIZE_MAX && value.capacity) rustDealloc(value.capacity, value.data);
    return result;
}
void loadConfig(ConfigVec *out, RustString *packageName, RustString *functions) {
    const bool voice = equal(*packageName, "com.miui.voiceassist");
    originalLoad(out, packageName, functions);
    if (!voice || !rustReady || !dartReady || out->length > 128) return;
    for (size_t i = 0; i < out->length; ++i) if (custom(out->data[i].fields[0])) return;
    for (const char *action : {kPortal, kManual, kBall}) {
        ConfigItem item{};
        // Option<String>::None is represented by the capacity niche, not a null pointer.
        for (auto &field : item.fields) field = {SIZE_MAX, nullptr, 0};
        item.fields[0] = owned(action);
        item.fields[1] = owned(action == kPortal ? "传送门·布局捕获" : action == kManual ? "传送门·手动框选" : "传送门灵感球");
        item.fields[2] = owned("voice_assist_function_key");
        item.fields[3] = owned("wake_up_voice_assist");
        item.fields[4] = owned("all");
        item.fields[5] = owned("Service");
        item.fields[6] = owned("com.miui.voiceassist");
        item.fields[7] = owned("com.xiaomi.voiceassistant.VoiceService");
        item.fields[8] = owned("android.intent.action.ASSIST");
        item.trigger = action == kBall ? 64u : (2u | 4u);
        if (out->length == out->capacity) growConfig(out);
        out->data[out->length++] = item;
    }
}
void resourceString(RustString *out, const char *name, size_t length, const char *pkg, size_t pkgLength) {
    if (pkgLength == 20 && memcmp(pkg, "com.miui.voiceassist", 20) == 0) {
        if (length == strlen("taplus_portal_title") && memcmp(name, "taplus_portal_title", length) == 0) { *out = owned("传送门·布局捕获"); return; }
        if (length == strlen("taplus_ball_title") && memcmp(name, "taplus_ball_title", length) == 0) { *out = owned("传送门灵感球"); return; }
    }
    originalResource(out, name, length, pkg, pkgLength);
}
uint32_t sideAction() {
    // The launcher can exit before reading Settings during startup. An extra
    // read here would enter get_global_runtime while its OnceLock is unset.
    return runtimeReady() && selectedBall(0, "SideSlideHold") ? 1 : originalSide();
}
bool longPress() { return (runtimeReady() && selected(1, "NavLongPress")) || originalLongPress(); }

struct Range { uintptr_t begin, end; bool executable; std::string image; };
std::vector<Range> ranges() {
    std::vector<Range> result;
    FILE *f = fopen("/proc/self/maps", "re");
    if (!f) return result;
    char line[1024], perm[8]; unsigned long begin, end;
    while (fgets(line, sizeof(line), f)) {
        if (sscanf(line, "%lx-%lx %7s", &begin, &end, perm) != 3 || perm[0] != 'r') continue;
        if (!strstr(line, ".apk") && !strstr(line, "libapp.so") && !strstr(line, "libapp_launcher.so")) continue;
        const char *path = strchr(line, '/');
        result.push_back({begin, end, perm[2] == 'x', path ? std::string(path, strcspn(path, "\n")) : std::string()});
    }
    fclose(f);
    return result;
}
bool readMemory(uintptr_t address, void *out, size_t length) {
    iovec local{out, length};
    iovec remote{reinterpret_cast<void *>(address), length};
    return syscall(SYS_process_vm_readv, getpid(), &local, 1, &remote, 1, 0) == static_cast<ssize_t>(length);
}
#include "home_resolver.h"
bool install(void *address, void *replacement, void **backup) {
    InstalledHook entry{address, replacement, backup, {}, {}, false};
    if (!readMemory(reinterpret_cast<uintptr_t>(address), entry.original, sizeof(entry.original))) return false;
    const int rc = hookFunction(address, replacement, backup);
    if (rc) {
        __android_log_print(ANDROID_LOG_ERROR, "Taplus.Home", "native hook failed rc=%d", rc);
        return false;
    }
    if (!*backup || !readMemory(reinterpret_cast<uintptr_t>(address), entry.patch, sizeof(entry.patch)) ||
        !memcmp(entry.original, entry.patch, sizeof(entry.patch))) {
        unhookFunction(address);
        return false;
    }
    installedHooks.push_back(entry);
    return true;
}
bool knownHook(const InstalledHook &entry, const unsigned char *bytes) {
    return !memcmp(bytes, entry.original, sizeof(entry.original)) || !memcmp(bytes, entry.patch, sizeof(entry.patch));
}
void removeHook(void *address) {
    auto found = std::find_if(installedHooks.begin(), installedHooks.end(),
        [&](const InstalledHook &entry) { return entry.address == address; });
    if (found == installedHooks.end()) return;
    unsigned char bytes[32];
    if (found->registered && readMemory(reinterpret_cast<uintptr_t>(address), bytes, sizeof(bytes)) && knownHook(*found, bytes))
        unhookFunction(address);
    installedHooks.erase(found);
}
// HYOS can discard private executable pages while the image and backend records
// stay loaded. Only re-arm a slot that returned to its exact pre-hook bytes.
bool maintainHooks() {
    bool healthy = true;
    for (auto &entry : installedHooks) {
        unsigned char bytes[32];
        if (!readMemory(reinterpret_cast<uintptr_t>(entry.address), bytes, sizeof(bytes))) {
            healthy = false;
            continue;
        }
        if (!memcmp(bytes, entry.patch, sizeof(bytes))) continue;
        if (memcmp(bytes, entry.original, sizeof(bytes))) {
            if (!entry.foreign) __android_log_print(ANDROID_LOG_WARN, "Taplus.Home", "hook target changed by another owner; left untouched %p", entry.address);
            entry.foreign = true;
            healthy = false;
            continue;
        }
        if (entry.foreign) { healthy = false; continue; }
        if (entry.registered) {
            if (unhookFunction(entry.address)) {
                healthy = false;
                continue;
            }
            entry.registered = false;
        }
        unsigned char patch[32];
        if (hookFunction(entry.address, entry.replacement, entry.backup)) {
            healthy = false;
            __android_log_print(ANDROID_LOG_ERROR, "Taplus.Home", "hook restore failed %p", entry.address);
            continue;
        }
        entry.registered = true;
        if (!*entry.backup || !readMemory(reinterpret_cast<uintptr_t>(entry.address), patch, sizeof(patch)) ||
            !memcmp(patch, entry.original, sizeof(patch))) {
            healthy = false;
            continue;
        }
        memcpy(entry.patch, patch, sizeof(patch));
        __android_log_print(ANDROID_LOG_INFO, "Taplus.Home", "restored discarded hook %p", entry.address);
    }
    return healthy;
}
}
#include "home_delay.h"
extern "C" {
void *taplus_original_function_key = nullptr;
uint32_t taplus_voice_pool_offset = 0;
void taplus_function_key();
uintptr_t taplus_delay_targets[DELAY_TARGET_COUNT]{};
uintptr_t taplus_sidebar_resume[2]{};
void taplus_sidebar_move();
void taplus_sidebar_idle();
void taplus_nav_delay_list();
void taplus_full_delay_list();
void taplus_nav_delay_popup();
void taplus_full_delay_popup();
void taplus_nav_delay_select();
void taplus_full_delay_select();
}
namespace {
// Install the consumers before exposing either row. Keep backups alive for
// maintainHooks(), including after the local dispatch descriptor is gone.
bool installDelayRows(const DelayTargets &targets) {
    if (!targets[DELAY_NAV_SELECT]) return false;
    static void (*const entries[DELAY_SITE_COUNT])() = {
        taplus_nav_delay_select, taplus_full_delay_select,
        taplus_nav_delay_popup, taplus_full_delay_popup,
        taplus_nav_delay_list, taplus_full_delay_list,
    };
    static void *backups[DELAY_SITE_COUNT]{};
    std::copy(targets.begin(), targets.end(), taplus_delay_targets);
    const auto before = installedHooks.size();
    for (size_t i = 0; i < DELAY_SITE_COUNT; ++i) {
        if (!install(reinterpret_cast<void *>(targets[i]), reinterpret_cast<void *>(entries[i]), &backups[i])) {
            while (installedHooks.size() > before) removeHook(installedHooks.back().address);
            return false;
        }
    }
    return true;
}
uint64_t (*originalFallback)(uint32_t);
void (*originalReset)(void *);
uint64_t holdFallback(uint32_t action) {
    // SideSlideHoldAction values: sidebar = 0, either ball = 1, None = 2.
    return (action & 0xff) < 2 ? taplus_side_delay_ms.load() : originalFallback(action);
}
size_t holdDelayOffset = 48;
void resetHold(void *detector) {
    originalReset(detector);
    // The two durations are adjacent. 1036 inserted a field before them.
    auto *delay = static_cast<unsigned char *>(detector) + holdDelayOffset;
    memcpy(delay, delay + sizeof(uint64_t), sizeof(uint64_t));
}
bool installHoldTiming(const HoldTiming &t) {
    if (!t.reset || !t.fallback || !t.move || !t.idle) return false;
    static void *moveBackup, *idleBackup;
    holdDelayOffset = t.delayOffset;
    taplus_sidebar_resume[0] = t.move + 28;
    taplus_sidebar_resume[1] = t.idle + 28;
    const auto before = installedHooks.size();
    const bool ok = install(reinterpret_cast<void *>(t.fallback), reinterpret_cast<void *>(holdFallback), reinterpret_cast<void **>(&originalFallback)) &&
        install(reinterpret_cast<void *>(t.reset), reinterpret_cast<void *>(resetHold), reinterpret_cast<void **>(&originalReset)) &&
        install(reinterpret_cast<void *>(t.move), reinterpret_cast<void *>(taplus_sidebar_move), &moveBackup) &&
        install(reinterpret_cast<void *>(t.idle), reinterpret_cast<void *>(taplus_sidebar_idle), &idleBackup);
    if (!ok) while (installedHooks.size() > before) removeHook(installedHooks.back().address);
    return ok;
}
bool installGestures(const HomeImage &image, const SettingsSlots &slots, const HomeGestures &g) {
    void *global = settingTarget(image, slots.global, "settings_global_put_string");
    void *secure = settingTarget(image, slots.secure, "settings_secure_put_string");
    if (!global || !secure || global == secure) return false;
    runtimeState = reinterpret_cast<const uint32_t *>(g.runtimeState);
    getRuntime = reinterpret_cast<decltype(getRuntime)>(g.runtime);
    // Resolve the same imports as libapp_launcher, including RTLD_LOCAL libraries.
    releaseRuntime = reinterpret_cast<decltype(releaseRuntime)>(settingTarget(image, slots.release, "Runtime_dec_strong"));
    newResolver = reinterpret_cast<decltype(newResolver)>(settingTarget(image, slots.create, "content_resolver_new"));
    deleteResolver = reinterpret_cast<decltype(deleteResolver)>(settingTarget(image, slots.destroy, "content_resolver_delete"));
    providerCall = reinterpret_cast<decltype(providerCall)>(settingTarget(image, slots.call, "content_resolver_operation_call"));
    bundleString = reinterpret_cast<decltype(bundleString)>(settingTarget(image, slots.string, "Bundle_get_string"));
    bundleInt = reinterpret_cast<decltype(bundleInt)>(settingTarget(image, slots.integer, "Bundle_get_i32"));
    dropBundle = reinterpret_cast<decltype(dropBundle)>(settingTarget(image, slots.drop, "Bundle_drop"));
    dropSettingString = reinterpret_cast<decltype(dropSettingString)>(settingStringDrop(global));
    originalPutGlobal = reinterpret_cast<PutSetting>(global);
    originalPutSecure = reinterpret_cast<PutSetting>(secure);
    rustAlloc = reinterpret_cast<Alloc>(g.alloc);
    rustDealloc = reinterpret_cast<Dealloc>(g.dealloc);
    growConfig = reinterpret_cast<decltype(growConfig)>(g.grow);
    getSetting = reinterpret_cast<decltype(getSetting)>(g.settings);
    const auto before = installedHooks.size();
    const bool ok = install(global, reinterpret_cast<void *>(putGlobal), reinterpret_cast<void **>(&originalPutGlobal)) &&
        install(secure, reinterpret_cast<void *>(putSecure), reinterpret_cast<void **>(&originalPutSecure)) &&
        install(reinterpret_cast<void *>(g.settings), reinterpret_cast<void *>(readGesture), reinterpret_cast<void **>(&getSetting)) &&
        install(reinterpret_cast<void *>(g.resource), reinterpret_cast<void *>(resourceString), reinterpret_cast<void **>(&originalResource)) &&
        install(reinterpret_cast<void *>(g.side), reinterpret_cast<void *>(sideAction), reinterpret_cast<void **>(&originalSide)) &&
        install(reinterpret_cast<void *>(g.press), reinterpret_cast<void *>(longPress), reinterpret_cast<void **>(&originalLongPress)) &&
        install(reinterpret_cast<void *>(g.load), reinterpret_cast<void *>(loadConfig), reinterpret_cast<void **>(&originalLoad));
    if (!ok) while (installedHooks.size() > before) removeHook(installedHooks.back().address);
    if (ok) {
        const bool timed = installHoldTiming(g.timing);
        __android_log_print(ANDROID_LOG_INFO, "Taplus.Home", "side hold timing=%d provider=%d delay=%u",
                            timed, bool(providerCall && newResolver && deleteResolver && releaseRuntime && bundleInt && dropBundle),
                            taplus_side_delay_ms.load());
    }
    return ok;
}
void resolve() {
    std::lock_guard<std::mutex> guard(resolveLock);
    if (stopping || (rustReady && dartReady)) return;
    const auto maps = ranges();
    for (const auto &r : maps) {
        if (r.executable || scannedImages.count(r.begin)) continue;
        Elf64_Ehdr header{};
        if (!readMemory(r.begin, &header, sizeof(header)) ||
            memcmp(header.e_ident, ELFMAG, SELFMAG) != 0 || header.e_machine != EM_AARCH64) continue;
        HomeImage image{r.begin, {}};
        if (!image.open(header)) continue;
        SettingsSlots slots;
        const auto kind = identifyHome(image, slots);
        if (kind == HomeLibrary::Pending) continue;
        if (kind == HomeLibrary::Other) {
            scannedImages.insert(r.begin);
            continue;
        }
        // Install the Dart adapter before exposing actions in the Rust list.
        const bool launcherLib = kind == HomeLibrary::Launcher;
        if ((launcherLib && !dartReady) || (!launcherLib && dartReady)) continue;
        HomeGestures gestures;
        HomeDispatch dispatch;
        if (!scanHome(image, r.image, maps, launcherLib ? &gestures : nullptr, launcherLib ? nullptr : &dispatch) ||
            image.readFailed) continue;
        if (launcherLib && gestures.load) {
            rustReady = installGestures(image, slots, gestures);
            __android_log_print(ANDROID_LOG_INFO, "Taplus.Home", "launcher Rust adapters installed=%d image=%s base=%p",
                                rustReady.load(), r.image.c_str(), reinterpret_cast<void *>(r.begin));
            if (rustReady) break;
        } else if (dispatch.entry) {
            taplus_voice_pool_offset = dispatch.voice;
            dartReady = install(reinterpret_cast<void *>(dispatch.entry), reinterpret_cast<void *>(taplus_function_key), &taplus_original_function_key);
            if (dartReady) {
                const bool rows = installDelayRows(dispatch.delay);
                __android_log_print(ANDROID_LOG_INFO, "Taplus.Home", "launcher Dart dispatch installed, side slide delay rows installed=%d", rows);
            }
        } else {
            scannedImages.insert(r.begin);
        }
    }
}
bool launcher() {
    char name[128]{};
    const int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    const auto n = read(fd, name, sizeof(name) - 1); close(fd);
    return n > 0 && strcmp(name, "com.miui.home") == 0;
}
void *worker(void *) {
    int persistenceAttempts = 0;
    while (!stopping) {
        if (!(rustReady && dartReady)) resolve();
        {
            std::lock_guard<std::mutex> guard(resolveLock);
            if (stopping) break;
            maintainHooks();
        }
        // The resolver may call back into the launcher. Do not hold the hook
        // registry lock or consume retries before the global runtime exists.
        if (rustReady && !gesturesReady && runtimeReady() && persistenceAttempts < 60) {
            ++persistenceAttempts;
            restoreGestures();
        }
        usleep(500000);
    }
    return nullptr;
}
void start() {
    if (!launcher() || started.exchange(true)) return;
    if (pthread_create(&workerThread, nullptr, worker, nullptr) == 0) workerCreated = true;
    else started = false;
}
void (*originalSetprogname)(const char *);
void renamed(const char *name) { originalSetprogname(name); start(); }
// Loader callbacks may run under the linker lock or re-enter during hook installation.
// Only the worker resolves symbols and installs hooks.
void loaded(const char *, void *) { start(); }
}
extern "C" __attribute__((visibility("default"), used))
void (*native_init(const NativeApi *api))(const char *, void *) {
    if (!api || !api->hook || !api->unhook) return nullptr;
    std::lock_guard<std::mutex> lifecycle(lifecycleLock);
    stopping = true;
    if (workerCreated) { pthread_join(workerThread, nullptr); workerCreated = false; }
    {
        std::lock_guard<std::mutex> guard(resolveLock);
        // HyperOS may call native_init again on the same dlopen handle after retiring hooks.
        // Remove any surviving hooks, then reset all installation state for this generation.
        while (!installedHooks.empty()) removeHook(installedHooks.back().address);
        started = false; rustReady = false; dartReady = false; gesturesReady = false;
        scannedImages.clear();
        std::lock_guard<std::mutex> gestureGuard(gestureLock);
        savedGestures = {};
        taplus_side_delay_ms = kDelayMax;
    }
    stopping = false;
    __android_log_print(ANDROID_LOG_INFO, "Taplus.Home", "native_init: resetting and installing launcher hooks");
    hookFunction = api->hook;
    unhookFunction = api->unhook;
    void *setname = dlsym(RTLD_DEFAULT, "setprogname");
    if (setname && !launcher()) install(setname, reinterpret_cast<void *>(renamed), reinterpret_cast<void **>(&originalSetprogname));
    start();
    return loaded;
}
