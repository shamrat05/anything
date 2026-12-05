#include "reviewed_tcp_candidate.h"

#include <jni.h>
#include <netinet/in.h>
#include <pthread.h>
#include <time.h>
#include <unistd.h>

#include <cerrno>
#include <cstdint>
#include <cstring>

namespace {

using anything::torrentqa::ReviewedTcpCandidate;
using anything::torrentqa::arm_owned_candidate;
using anything::torrentqa::validate_reviewed_link;

constexpr char kQaPackage[] = "com.callcraftstudio.anything.torrentqa.fresh";
constexpr jint kMaxLeaseMs = 12000;
constexpr long kWatchNanos = 20 * 1000 * 1000;

struct Snapshot {
    char iface[IFNAMSIZ]{};
    unsigned int index = 0;
    sockaddr_storage local{};
    socklen_t local_size = 0;
};

struct Slot {
    pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
    std::uint32_t counter = 0, token = 0;
    std::uint64_t deadline = 0;
    int fd = -1;
    std::uint16_t port = 0;
    bool arm_started = false, armed = false;
    Snapshot reviewed{};
};

Slot owner;

class Lock final {
public:
    Lock() noexcept { (void)::pthread_mutex_lock(&owner.lock); }
    ~Lock() noexcept { (void)::pthread_mutex_unlock(&owner.lock); }
    Lock(const Lock&) = delete;
    Lock& operator=(const Lock&) = delete;
};

const sockaddr* address(const Snapshot& record) noexcept {
    return reinterpret_cast<const sockaddr*>(&record.local);
}

std::uint64_t boot_ms() noexcept {
    timespec ts{};
    if (::clock_gettime(CLOCK_BOOTTIME, &ts) != 0 || ts.tv_sec < 0 || ts.tv_nsec < 0) return 0;
    return static_cast<std::uint64_t>(ts.tv_sec) * 1000
            + static_cast<std::uint64_t>(ts.tv_nsec) / 1000000;
}

bool close_once(int fd) noexcept {
    if (fd < 0) return false;
    const int result = ::close(fd);
    // Linux releases the fd even on EINTR; retrying can close a different descriptor.
    return result == 0 || errno == EINTR;
}

bool live_locked(std::uint32_t token) noexcept {
    const std::uint64_t now = boot_ms();
    return token != 0 && owner.token == token && now != 0 && now < owner.deadline;
}

bool revoke_locked(std::uint32_t token) noexcept {
    if (token == 0 || owner.token != token) return false;
    const int exact = owner.fd;
    owner.fd = -1;
    owner.port = 0;
    owner.token = 0;
    owner.deadline = 0;
    owner.arm_started = false;
    owner.armed = false;
    owner.reviewed = Snapshot{};
    // No linger, no accepted descriptors. Holding the short mutex prevents fd reuse races.
    return close_once(exact);
}

bool revoke(std::uint32_t token) noexcept {
    const Lock lock;
    return revoke_locked(token);
}

void* watch(void* argument) noexcept {
    const auto token = static_cast<std::uint32_t>(reinterpret_cast<std::uintptr_t>(argument));
    for (;;) {
        {
            const Lock lock;
            if (owner.token != token) return nullptr;
            if (!live_locked(token)) {
                revoke_locked(token);
                return nullptr;
            }
        }
        const timespec wait{0, kWatchNanos};
        (void)::nanosleep(&wait, nullptr);
    }
}

int start_watch(std::uint32_t token) noexcept {
    pthread_attr_t attr;
    int error = ::pthread_attr_init(&attr);
    if (error != 0) return error;
    error = ::pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    if (error == 0) {
        pthread_t thread{};
        error = ::pthread_create(&thread, &attr, watch,
                reinterpret_cast<void*>(static_cast<std::uintptr_t>(token)));
    }
    (void)::pthread_attr_destroy(&attr);
    return error;
}

bool clear_failed_lookup(JNIEnv* env) noexcept {
    if (!env->ExceptionCheck()) return false;
    env->ExceptionClear();
    return true;
}

bool exact_package(JNIEnv* env, jstring value) noexcept {
    if (value == nullptr) return false;
    const char* text = env->GetStringUTFChars(value, nullptr);
    if (!text) { (void)clear_failed_lookup(env); return false; }
    const bool matches = std::strcmp(text, kQaPackage) == 0;
    env->ReleaseStringUTFChars(value, text);
    return matches;
}

bool scope(JNIEnv* env, jobject context) noexcept {
    if (!env || !context) return false;
    const jclass cfg = env->FindClass("dev/fastsearch/android/BuildConfig");
    if (clear_failed_lookup(env) || !cfg) return false;
    const jfieldID debug = env->GetStaticFieldID(cfg, "DEBUG", "Z");
    if (clear_failed_lookup(env) || !debug) return false;
    const jfieldID lab = env->GetStaticFieldID(cfg, "TORRENT_FIXTURE_LAB", "Z");
    if (clear_failed_lookup(env) || !lab) return false;
    const jfieldID ingress = env->GetStaticFieldID(cfg, "TORRENT_INGRESS_LAB", "Z");
    if (clear_failed_lookup(env) || !ingress) return false;
    const jfieldID app_id = env->GetStaticFieldID(cfg, "APPLICATION_ID", "Ljava/lang/String;");
    if (clear_failed_lookup(env) || !app_id) return false;
    const jboolean debug_on = env->GetStaticBooleanField(cfg, debug);
    if (clear_failed_lookup(env) || debug_on == JNI_FALSE) return false;
    const jboolean lab_on = env->GetStaticBooleanField(cfg, lab);
    if (clear_failed_lookup(env) || lab_on == JNI_FALSE) return false;
    const jboolean ingress_on = env->GetStaticBooleanField(cfg, ingress);
    if (clear_failed_lookup(env) || ingress_on == JNI_FALSE) return false;
    const auto build_package = static_cast<jstring>(env->GetStaticObjectField(cfg, app_id));
    if (clear_failed_lookup(env) || !exact_package(env, build_package)) return false;
    const jclass context_class = env->FindClass("android/content/Context");
    if (clear_failed_lookup(env) || !context_class || !env->IsInstanceOf(context, context_class))
        return false;
    const jmethodID package = env->GetMethodID(context_class, "getPackageName", "()Ljava/lang/String;");
    if (clear_failed_lookup(env) || !package) return false;
    const auto actual = static_cast<jstring>(env->CallObjectMethod(context, package));
    if (clear_failed_lookup(env) || !exact_package(env, actual)) return false;

    // Do not permit preparation or listen on Android's main thread.
    const jclass looper = env->FindClass("android/os/Looper");
    if (clear_failed_lookup(env) || !looper) return false;
    const jmethodID main = env->GetStaticMethodID(looper, "getMainLooper", "()Landroid/os/Looper;");
    if (clear_failed_lookup(env) || !main) return false;
    const jmethodID current = env->GetStaticMethodID(looper, "myLooper", "()Landroid/os/Looper;");
    if (clear_failed_lookup(env) || !current) return false;
    const jobject main_loop = env->CallStaticObjectMethod(looper, main);
    if (clear_failed_lookup(env) || !main_loop) return false;
    const jobject thread_loop = env->CallStaticObjectMethod(looper, current);
    if (clear_failed_lookup(env)) return false;
    return !env->IsSameObject(main_loop, thread_loop);
}

std::uint32_t handle(jlong value) noexcept {
    return value <= 0 || static_cast<std::uint64_t>(value) > UINT32_MAX
            ? 0 : static_cast<std::uint32_t>(value);
}


int checked_armed_port_locked(std::uint32_t token) noexcept {
    if (!live_locked(token) || owner.fd < 0 || !owner.armed) {
        if (owner.token == token && !live_locked(token)) revoke_locked(token);
        return -ECANCELED;
    }
    int listening = 0;
    socklen_t length = sizeof(listening);
    if (::getsockopt(owner.fd, SOL_SOCKET, SO_ACCEPTCONN, &listening, &length) != 0
            || length != sizeof(listening) || listening != 1) {
        revoke_locked(token);
        return -ENOTCONN;
    }
    sockaddr_storage actual{};
    length = sizeof(actual);
    if (::getsockname(owner.fd, reinterpret_cast<sockaddr*>(&actual), &length) != 0
            || actual.ss_family != owner.reviewed.local.ss_family) {
        revoke_locked(token);
        return -EADDRNOTAVAIL;
    }
    std::uint16_t port = 0;
    bool local_matches = false;
    if (actual.ss_family == AF_INET && length == sizeof(sockaddr_in)) {
        const auto* bound = reinterpret_cast<const sockaddr_in*>(&actual);
        const auto* expected = reinterpret_cast<const sockaddr_in*>(&owner.reviewed.local);
        port = ntohs(bound->sin_port);
        local_matches = bound->sin_addr.s_addr == expected->sin_addr.s_addr;
    } else if (actual.ss_family == AF_INET6 && length == sizeof(sockaddr_in6)) {
        const auto* bound = reinterpret_cast<const sockaddr_in6*>(&actual);
        const auto* expected = reinterpret_cast<const sockaddr_in6*>(&owner.reviewed.local);
        port = ntohs(bound->sin6_port);
        local_matches = bound->sin6_scope_id == 0
                && std::memcmp(&bound->sin6_addr, &expected->sin6_addr, sizeof(in6_addr)) == 0;
    }
    if (!local_matches || port != owner.port || port < 1024) {
        revoke_locked(token);
        return -EADDRNOTAVAIL;
    }
    return port;
}
int get_snapshot(JNIEnv* env, jstring name, jint index, jbyteArray binary, Snapshot* out) noexcept {
    if (!name || !binary || index < 1) return EINVAL;
    const jsize name_size = env->GetStringUTFLength(name);
    if (clear_failed_lookup(env) || name_size < 1 || name_size >= IFNAMSIZ) return EINVAL;
    env->GetStringUTFRegion(name, 0, env->GetStringLength(name), out->iface);
    if (clear_failed_lookup(env)) return EINVAL;
    out->iface[name_size] = '\0';
    if (std::strlen(out->iface) != static_cast<std::size_t>(name_size)) return EINVAL;
    out->index = static_cast<unsigned int>(index);
    const jsize size = env->GetArrayLength(binary);
    if (clear_failed_lookup(env) || (size != 4 && size != 16)) return EINVAL;
    jbyte bytes[16]{};
    env->GetByteArrayRegion(binary, 0, size, bytes);
    if (clear_failed_lookup(env)) return EINVAL;
    if (size == 4) {
        sockaddr_in local{};
        local.sin_family = AF_INET;
        std::memcpy(&local.sin_addr, bytes, 4);
        std::memcpy(&out->local, &local, sizeof(local));
        out->local_size = sizeof(local);
    } else {
        sockaddr_in6 local{};
        local.sin6_family = AF_INET6;
        std::memcpy(&local.sin6_addr, bytes, 16);
        std::memcpy(&out->local, &local, sizeof(local));
        out->local_size = sizeof(local);
    }
    return 0;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_dev_fastsearch_android_BrowserTorrentReviewedListenerQa_nativePrepareCandidate(
        JNIEnv* env, jclass, jobject context, jstring iface, jint index, jbyteArray binary,
        jint max_millis) {
    if (!scope(env, context)) return -EPERM;
    if (max_millis < 1 || max_millis > kMaxLeaseMs) return -EINVAL;
    Snapshot reviewed{};
    const int read = get_snapshot(env, iface, index, binary, &reviewed);
    if (read != 0) return -read;

    std::uint32_t token = 0;
    {
        const Lock lock;
        if (owner.token != 0 || owner.counter == UINT32_MAX) return -EBUSY;
        const std::uint64_t now = boot_ms();
        if (now == 0) return -EIO;
        token = ++owner.counter;
        owner.token = token;
        owner.deadline = now + static_cast<std::uint64_t>(max_millis);
        owner.reviewed = reviewed;
    }
    const int watchdog = start_watch(token);
    if (watchdog != 0) { revoke(token); return -watchdog; }

    // This worker still owns an inert candidate; no registry lock while reading kernel link state.
    ReviewedTcpCandidate candidate;
    int result = candidate.prepare(reviewed.iface, std::strlen(reviewed.iface), reviewed.index,
            address(reviewed), reviewed.local_size);
    int fd = -1;
    std::uint16_t port = 0;
    if (result == 0) result = candidate.transfer_bound_to_finite_lease(&fd, &port);
    if (result != 0) {
        revoke(token);
        return -result;
    }

    {
        const Lock lock;
        if (!live_locked(token) || owner.fd >= 0) {
            revoke_locked(token);
        } else {
            owner.fd = fd; // Registry takes the only descriptor while still non-listening.
            owner.port = port;
            fd = -1;
        }
    }
    if (fd >= 0) { close_once(fd); return -ECANCELED; }
    return static_cast<jlong>(token);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_fastsearch_android_BrowserTorrentReviewedListenerQa_nativeArmCandidate(
        JNIEnv* env, jclass, jobject context, jlong opaque) {
    if (!scope(env, context)) return -EPERM;
    if (opaque < 0) {
        if (opaque < -static_cast<jlong>(UINT32_MAX)) return -EINVAL;
        const Lock lock;
        return checked_armed_port_locked(handle(-opaque));
    }
    const std::uint32_t token = handle(opaque);
    Snapshot reviewed{};
    {
        const Lock lock;
        if (!live_locked(token) || owner.fd < 0) {
            revoke_locked(token);
            return -ECANCELED;
        }
        if (owner.arm_started) return -EALREADY;
        owner.arm_started = true;
        reviewed = owner.reviewed;
    }

    // Exact slow link/ifindex recheck OUTSIDE the ownership lock, before any listen() call.
    const int link = validate_reviewed_link(reviewed.iface, reviewed.index, address(reviewed),
            reviewed.local_size);
    if (link != 0) { revoke(token); return -link; }

    const Lock lock;
    if (!live_locked(token) || owner.fd < 0) {
        revoke_locked(token);
        return -ECANCELED;
    }

    // Only descriptor operations here. The watchdog/cancel can acquire this same short mutex.
    // There is no slow Android policy lookup or link inventory after listen().
    const int result = arm_owned_candidate(owner.fd, reviewed.iface, address(reviewed),
            reviewed.local_size, owner.port);
    if (result != 0 || !live_locked(token)) {
        revoke_locked(token);
        return result == 0 ? -ECANCELED : -result;
    }
    owner.armed = true;
    return checked_armed_port_locked(token); // Verified temporary port only; no descriptor crosses JNI.
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_fastsearch_android_BrowserTorrentReviewedListenerQa_nativeCloseCandidate(
        JNIEnv*, jclass, jlong opaque) {
    // Revocation is always allowed for the exact token, even after policy or package checks fail.
    return revoke(handle(opaque)) ? JNI_TRUE : JNI_FALSE;
}
