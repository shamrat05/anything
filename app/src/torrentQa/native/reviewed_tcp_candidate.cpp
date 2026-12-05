#include "reviewed_tcp_candidate.h"

#include <fcntl.h>
#include <ifaddrs.h>
#include <netinet/in.h>
#include <unistd.h>

#include <cerrno>
#include <cstring>

namespace anything { namespace torrentqa {
namespace {

constexpr int kBacklog = 2;
constexpr unsigned int kMaxInterfaceRecords = 8192;
constexpr socklen_t kIpv4AddressSize = static_cast<socklen_t>(sizeof(sockaddr_in));
constexpr socklen_t kIpv6AddressSize = static_cast<socklen_t>(sizeof(sockaddr_in6));

// AOSP common kernel backport: first bind on an eligible fresh socket may be allowed without
// CAP_NET_RAW. Other target kernels or SELinux can still deny either operation; no fallback.
// https://android.googlesource.com/kernel/common/+/43a5ead9254d686c58a74762bc6e25438b2f8dd0
// Interface-binding semantics/readback: https://man7.org/linux/man-pages/man7/socket.7.html

int last_error() noexcept { return errno == 0 ? EIO : errno; }

void close_once(int fd) noexcept {
    // On Linux the descriptor is released even on EINTR. Retrying can close an unrelated fd.
    if (fd >= 0) (void)::close(fd);
}

bool name_valid(const char* input, std::size_t size) noexcept {
    if (!input || size == 0 || size >= IFNAMSIZ || input[0] == '.' || input[0] == '-') return false;
    for (std::size_t i = 0; i < size; ++i) {
        const char c = input[i];
        if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || c == '.' || c == '_' || c == '-')) return false;
    }
    return true;
}

const sockaddr* address_of(const sockaddr_storage& storage) noexcept {
    return reinterpret_cast<const sockaddr*>(&storage);
}

bool same_ip(const sockaddr* a, const sockaddr* b) noexcept {
    if (!a || !b || a->sa_family != b->sa_family) return false;
    if (a->sa_family == AF_INET) {
        const auto* aa = reinterpret_cast<const sockaddr_in*>(a);
        const auto* bb = reinterpret_cast<const sockaddr_in*>(b);
        return aa->sin_addr.s_addr == bb->sin_addr.s_addr;
    }
    if (a->sa_family == AF_INET6) {
        const auto* aa = reinterpret_cast<const sockaddr_in6*>(a);
        const auto* bb = reinterpret_cast<const sockaddr_in6*>(b);
        return std::memcmp(&aa->sin6_addr, &bb->sin6_addr, sizeof(in6_addr)) == 0;
    }
    return false;
}

int normalize_reviewed_address(const sockaddr* input, socklen_t size,
                               sockaddr_storage* output) noexcept {
    if (!input || (size != kIpv4AddressSize && size != kIpv6AddressSize)) return EINVAL;
    sockaddr_storage input_copy{};
    std::memcpy(&input_copy, input, static_cast<std::size_t>(size));
    if (input_copy.ss_family == AF_INET && size == kIpv4AddressSize) {
        const auto* address = reinterpret_cast<const sockaddr_in*>(&input_copy);
        const std::uint32_t ip = ntohl(address->sin_addr.s_addr);
        const std::uint32_t first = ip >> 24;
        if (address->sin_port != 0 || first == 0 || first == 127 || first >= 224
                || (ip >> 16) == 0xa9fe) return EADDRNOTAVAIL;
        sockaddr_in exact{};
        exact.sin_family = AF_INET;
        exact.sin_addr = address->sin_addr;
        std::memcpy(output, &exact, sizeof(exact));
        return 0;
    }
    if (input_copy.ss_family == AF_INET6 && size == kIpv6AddressSize) {
        const auto* address = reinterpret_cast<const sockaddr_in6*>(&input_copy);
        if (address->sin6_port != 0 || address->sin6_flowinfo != 0 || address->sin6_scope_id != 0
                || IN6_IS_ADDR_UNSPECIFIED(&address->sin6_addr)
                || IN6_IS_ADDR_LOOPBACK(&address->sin6_addr)
                || IN6_IS_ADDR_MULTICAST(&address->sin6_addr)
                || IN6_IS_ADDR_LINKLOCAL(&address->sin6_addr)
                || IN6_IS_ADDR_V4MAPPED(&address->sin6_addr)
                || (address->sin6_addr.s6_addr[0] & 0xe0) != 0x20) return EADDRNOTAVAIL;
        sockaddr_in6 exact{};
        exact.sin6_family = AF_INET6;
        exact.sin6_addr = address->sin6_addr;
        std::memcpy(output, &exact, sizeof(exact));
        return 0;
    }
    return EAFNOSUPPORT;
}

int check_link(const char* name, unsigned int index,
               const sockaddr_storage& local) noexcept {
    if (index == 0 || ::if_nametoindex(name) != index) return ENODEV;
    ifaddrs* links = nullptr;
    if (::getifaddrs(&links) != 0) return last_error();
    int result = EADDRNOTAVAIL;
    unsigned int records = 0;
    for (const ifaddrs* row = links; row; row = row->ifa_next) {
        if (++records > kMaxInterfaceRecords) { result = EOVERFLOW; break; }
        if (!row->ifa_name || std::strcmp(row->ifa_name, name) != 0
                || !same_ip(row->ifa_addr, address_of(local))) continue;
        if ((row->ifa_flags & IFF_UP) == 0 || (row->ifa_flags & IFF_LOOPBACK) != 0) {
            result = ENETDOWN;
            break;
        }
        if (local.ss_family == AF_INET && (row->ifa_flags & IFF_BROADCAST) != 0
                && same_ip(row->ifa_broadaddr, address_of(local))) {
            result = EADDRNOTAVAIL;
            break;
        }
        if (result == 0) { result = EADDRINUSE; break; } // Ambiguous inventory fails closed.
        result = 0;
    }
    ::freeifaddrs(links);
    if (result == 0 && ::if_nametoindex(name) != index) return ENODEV;
    return result;
}

int check_device(int fd, const char* expected) noexcept {
#if defined(SO_BINDTODEVICE)
    char observed[IFNAMSIZ]{};
    socklen_t length = static_cast<socklen_t>(sizeof(observed));
    if (::getsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, observed, &length) != 0) return last_error();
    const std::size_t expected_bytes = std::strlen(expected) + 1;
    if (expected_bytes > sizeof(observed) || length != static_cast<socklen_t>(expected_bytes)
            || std::memcmp(observed, expected, expected_bytes) != 0) return ENODEV;
    return 0;
#else
    (void)fd; (void)expected;
    return ENOTSUP;
#endif
}

int check_int_option(int fd, int level, int option, int expected) noexcept {
    int value = -1;
    constexpr socklen_t option_size = static_cast<socklen_t>(sizeof(value));
    socklen_t length = option_size;
    if (::getsockopt(fd, level, option, &value, &length) != 0) return last_error();
    return length == option_size && value == expected ? 0 : EPROTO;
}

int check_bound_local(int fd, const sockaddr_storage& expected,
                      std::uint16_t* actual_port) noexcept {
    sockaddr_storage actual{};
    socklen_t size = static_cast<socklen_t>(sizeof(actual));
    if (::getsockname(fd, reinterpret_cast<sockaddr*>(&actual), &size) != 0) return last_error();
    if ((actual.ss_family == AF_INET && size != kIpv4AddressSize)
            || (actual.ss_family == AF_INET6 && size != kIpv6AddressSize)) return EPROTO;
    if (!same_ip(address_of(actual), address_of(expected))) return EADDRNOTAVAIL;
    if (actual.ss_family == AF_INET && size == kIpv4AddressSize) {
        *actual_port = ntohs(reinterpret_cast<const sockaddr_in*>(&actual)->sin_port);
    } else if (actual.ss_family == AF_INET6 && size == kIpv6AddressSize) {
        const auto* addr = reinterpret_cast<const sockaddr_in6*>(&actual);
        if (addr->sin6_scope_id != 0 || addr->sin6_flowinfo != 0) return EADDRNOTAVAIL;
        *actual_port = ntohs(addr->sin6_port);
    } else {
        return EAFNOSUPPORT;
    }
    return *actual_port >= 1024 ? 0 : EADDRNOTAVAIL;
}

int check_descriptor(int fd, const char* iface, const sockaddr_storage& local,
                     bool listening, std::uint16_t* port) noexcept {
    int result = check_device(fd, iface);
    if (result != 0) return result;
    result = check_bound_local(fd, local, port);
    if (result != 0) return result;
    const int status = ::fcntl(fd, F_GETFL);
    if (status < 0) return last_error();
    const int descriptor = ::fcntl(fd, F_GETFD);
    if (descriptor < 0) return last_error();
    if ((status & O_NONBLOCK) == 0 || (descriptor & FD_CLOEXEC) == 0) return EPROTO;
    result = check_int_option(fd, SOL_SOCKET, SO_ACCEPTCONN, listening ? 1 : 0);
    if (result != 0) return result;
    result = check_int_option(fd, SOL_SOCKET, SO_REUSEADDR, 0);
    if (result != 0) return result;
#if defined(SO_REUSEPORT)
    result = check_int_option(fd, SOL_SOCKET, SO_REUSEPORT, 0);
    if (result != 0) return result;
#endif
    if (local.ss_family == AF_INET6)
        return check_int_option(fd, IPPROTO_IPV6, IPV6_V6ONLY, 1);
    return 0;
}

int confirm(int fd, const char* iface, unsigned int index, const sockaddr_storage& local,
            bool listening, std::uint16_t* port) noexcept {
    const int link = check_link(iface, index, local);
    if (link != 0) return link;
    return check_descriptor(fd, iface, local, listening, port);
}

}  // namespace

ReviewedTcpCandidate::~ReviewedTcpCandidate() noexcept { cancel(); }

int ReviewedTcpCandidate::prepare(const char* ifname, std::size_t ifname_length,
                                 unsigned int reviewed_ifindex, const sockaddr* exact_address,
                                 socklen_t address_length) noexcept {
    if (fd_ >= 0) return EALREADY;
#if defined(SO_BINDTODEVICE)
    if (!name_valid(ifname, ifname_length)) return EINVAL;
    char name[IFNAMSIZ]{};
    std::memcpy(name, ifname, ifname_length);
    sockaddr_storage local{};
    int result = normalize_reviewed_address(exact_address, address_length, &local);
    if (result != 0) return result;
    const unsigned int index = reviewed_ifindex;
    result = check_link(name, index, local);
    if (result != 0) return result;
    const int fd = ::socket(local.ss_family, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, IPPROTO_TCP);
    if (fd < 0) return last_error();

    std::uint16_t port = 0;
    if (::setsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, name,
                     static_cast<socklen_t>(ifname_length + 1)) != 0) {
        result = last_error();
    } else {
        result = check_device(fd, name);
    }
    if (result == 0 && local.ss_family == AF_INET6) {
        const int one = 1;
        if (::setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &one, sizeof(one)) != 0)
            result = last_error();
        else result = check_int_option(fd, IPPROTO_IPV6, IPV6_V6ONLY, 1);
    }
    if (result == 0) {
        result = check_link(name, index, local);
        if (result == 0 && ::bind(fd, address_of(local), address_length) != 0) result = last_error();
    }
    if (result == 0) result = confirm(fd, name, index, local, false, &port);
    if (result != 0) {
        close_once(fd);
        return result;
    }
    fd_ = fd;
    ifindex_ = index;
    std::memcpy(ifname_, name, sizeof(name));
    local_ = local;
    port_ = port;
    return 0;
#else
    (void)ifname; (void)ifname_length; (void)reviewed_ifindex;
    (void)exact_address; (void)address_length;
    return ENOTSUP;
#endif
}


int validate_reviewed_link(const char* ifname, unsigned int index,
                           const sockaddr* address, socklen_t length) noexcept {
    if (!ifname || !name_valid(ifname, std::strlen(ifname))) return EINVAL;
    sockaddr_storage local{};
    const int result = normalize_reviewed_address(address, length, &local);
    return result == 0 ? check_link(ifname, index, local) : result;
}

int arm_owned_candidate(int fd, const char* ifname, const sockaddr* address,
                        socklen_t length, std::uint16_t port) noexcept {
    if (fd < 0 || port < 1024 || !ifname || !name_valid(ifname, std::strlen(ifname))) return EINVAL;
    sockaddr_storage local{};
    int result = normalize_reviewed_address(address, length, &local);
    if (result != 0) return result;
    std::uint16_t observed = 0;
    result = check_descriptor(fd, ifname, local, false, &observed);
    if (result == 0 && observed != port) result = EADDRNOTAVAIL;
    if (result == 0 && ::listen(fd, kBacklog) != 0) result = last_error();
    if (result == 0) {
        result = check_descriptor(fd, ifname, local, true, &observed);
        if (result == 0 && observed != port) result = EADDRNOTAVAIL;
    }
    return result;
}

int ReviewedTcpCandidate::transfer_bound_to_finite_lease(int* owned_fd,
                                                       std::uint16_t* actual_port) noexcept {
    if (!owned_fd || !actual_port || *owned_fd != -1 || *actual_port != 0) return EINVAL;
    if (fd_ < 0) return EBADF;
    std::uint16_t observed = 0;
    int result = confirm(fd_, ifname_, ifindex_, local_, false, &observed);
    if (result == 0 && observed != port_) result = EADDRNOTAVAIL;
    if (result != 0) {
        cancel();
        return result;
    }
    *owned_fd = fd_;
    *actual_port = port_;
    fd_ = -1;
    cancel();
    return 0;
}
void ReviewedTcpCandidate::cancel() noexcept {
    const int owned = fd_;
    fd_ = -1;
    ifindex_ = 0;
    port_ = 0;
    std::memset(ifname_, 0, sizeof(ifname_));
    std::memset(&local_, 0, sizeof(local_));
    close_once(owned);
}

} }  // namespace anything::torrentqa
