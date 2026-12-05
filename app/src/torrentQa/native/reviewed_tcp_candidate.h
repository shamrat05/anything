#ifndef ANYTHING_TORRENT_REVIEWED_TCP_CANDIDATE_H
#define ANYTHING_TORRENT_REVIEWED_TCP_CANDIDATE_H

#include <net/if.h>
#include <sys/socket.h>

#include <cstddef>
#include <cstdint>

namespace anything { namespace torrentqa {

// Inert candidate. Positive errno-style results, zero succeeds. One prep worker owns this object;
// the future synchronized lease owner takes sole ownership before any listen operation.
class ReviewedTcpCandidate final {
public:
    ReviewedTcpCandidate() noexcept = default;
    ~ReviewedTcpCandidate() noexcept;
    ReviewedTcpCandidate(const ReviewedTcpCandidate&) = delete;
    ReviewedTcpCandidate& operator=(const ReviewedTcpCandidate&) = delete;
    ReviewedTcpCandidate(ReviewedTcpCandidate&&) = delete;
    ReviewedTcpCandidate& operator=(ReviewedTcpCandidate&&) = delete;

    // Caller has reviewed the validated Android Network, exact interface and nonwildcard address.
    int prepare(const char* ifname, std::size_t ifname_length, unsigned int reviewed_ifindex,
                const sockaddr* exact_address, socklen_t address_length) noexcept;

    // Still not listening. Outputs must be initialized to -1 and zero. On success the caller
    // owns the sole descriptor and must install it in the revocable finite lease before arming.
    int transfer_bound_to_finite_lease(int* owned_fd, std::uint16_t* actual_port) noexcept;
    void cancel() noexcept;

private:
    int fd_ = -1;
    char ifname_[IFNAMSIZ] = {};
    unsigned int ifindex_ = 0;
    sockaddr_storage local_ = {};
    std::uint16_t port_ = 0;
};

// Performs slow link inventory with no descriptor use: call outside the ownership lock.
int validate_reviewed_link(const char* ifname, unsigned int reviewed_ifindex,
                           const sockaddr* exact_address, socklen_t address_length) noexcept;

// Descriptor-only transition, serialized by the revocable owner. Fixed backlog 2; no Android
// calls, DNS, link inventory, fd creation/duplication/close, accept or payload. Caller must close
// the exact FD on any nonzero result, including a post-listen identity failure.
int arm_owned_candidate(int fd, const char* ifname, const sockaddr* exact_address,
                        socklen_t address_length, std::uint16_t actual_port) noexcept;

} }  // namespace anything::torrentqa
#endif
