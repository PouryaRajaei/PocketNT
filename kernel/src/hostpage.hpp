#pragma once

#include <cstdlib>
#include <unistd.h>
#include "nt.hpp"

namespace pn {

// The NT ABI (including PE RVAs, stacks and VirtualQuery) always uses kPage.
// Only the ranges crossing the Linux syscall boundary use the host granule.
inline u64 host_page() {
#if defined(__ANDROID__) && defined(__aarch64__)
    static const u64 bytes = []() -> u64 {
        const long actual = sysconf(_SC_PAGESIZE);
        const char* test = std::getenv("POCKETNT_TEST_16K");
        return actual == 16384 || (actual == 4096 && test && !std::strcmp(test, "1")) ? 16384 : kPage;
    }();
    return bytes;
#else
    return kPage;
#endif
}

inline u64 host_start(u64 address) { return align_down(address, host_page()); }
inline u64 host_end(u64 address) { return align_up(address, host_page()); }

} // namespace pn
