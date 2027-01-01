// Link this instead of main.cpp, using the same AddressSpace as the Android app.
#include "../../kernel/src/hostpage.hpp"
#include "../../kernel/src/vm.hpp"
#include <cstdio>
#include <sys/mman.h>
#include <sys/uio.h>

using namespace pn;

#define CHECK(expr) do { if (!(expr)) { std::fprintf(stderr, "line %d: %s\n", __LINE__, #expr); return 1; } } while (0)

static bool readable_by_linux(u64 addr) {
    char ch;
    iovec local{&ch, 1}, remote{gp<void>(addr), 1};
    return process_vm_readv(getpid(), &local, 1, &remote, 1, 0) == 1;
}

static bool writable_by_linux(u64 addr) {
    char ch = 0x55;
    iovec local{&ch, 1}, remote{gp<void>(addr), 1};
    return process_vm_writev(getpid(), &local, 1, &remote, 1, 0) == 1;
}

int main() {
    auto& vm = AddressSpace::get();
    vm.init();
    const u64 group = 4 * kPage;
    u64 base = 0, bytes = 4 * group;
    CHECK(nt_success(vm.allocate(base, bytes, MEM_RESERVE | MEM_COMMIT, PAGE_READWRITE)));
    CHECK(!(base % group));
    std::memset(gp<void>(base), 0x55, bytes);
    // Both partial edges and the interior must be zero after recommit.
    for (u64 skip = 0; skip < group; skip += kPage) {
        for (u64 length = kPage; length <= 2 * group; length += kPage) {
            u64 at = base + skip, n = length;
            CHECK(nt_success(vm.free(at, n, MEM_DECOMMIT)));
            CHECK(!vm.readable(at, 1));
            if (skip) CHECK(*gp<u8>(at - 1) == 0x55);
            CHECK(*gp<u8>(at + n) == 0x55);
            CHECK(nt_success(vm.allocate(at, n, MEM_COMMIT, PAGE_READWRITE)));
            for (u64 i = 0; i < n; ++i) CHECK(*gp<u8>(at + i) == 0);
            std::memset(gp<void>(at), 0x55, n);
        }
    }
    u32 old;
    u64 at = base + kPage, n = kPage;
    CHECK(nt_success(vm.protect(at, n, PAGE_READONLY, old)) && old == PAGE_READWRITE);
    CHECK(!vm.writable(at, n) && vm.writable(at - 1, 1) && vm.writable(at + n, 1));
    CHECK(nt_success(vm.protect(at, n, PAGE_READWRITE, old)) && old == PAGE_READONLY);
    // A loader import table and a code thunk may share the same host page.
    at = base + 2 * group;
    n = group;
    CHECK(nt_success(vm.protect(at, n, PAGE_READONLY, old)));
    n = kPage;
    CHECK(nt_success(vm.protect(at, n, PAGE_EXECUTE_READ, old)));
    CHECK(!writable_by_linux(at));
    at += kPage;
    CHECK(nt_success(vm.protect(at, n, PAGE_READWRITE, old)));
    CHECK(writable_by_linux(at));
    CHECK(nt_success(vm.protect(at, n, PAGE_READONLY, old)));
    CHECK(!writable_by_linux(at));
    CHECK(vm.allowed_since(at - kPage, PROT_EXEC));
    CHECK(!vm.allowed_since(at, PROT_WRITE));
    // No false success for a partial PAGE_NOACCESS that Linux cannot represent.
    if (host_page() != kPage) {
        CHECK(vm.protect(at, n, PAGE_NOACCESS, old) == st::INVALID_PAGE_PROTECTION);
        CHECK(vm.readable(at, n) && readable_by_linux(at));
    }
    at = base;
    n = kPage;
    // The final stack group contains one reserved page and three guard pages.
    CHECK(nt_success(vm.free(at, n, MEM_DECOMMIT)));
    at += kPage;
    n = 3 * kPage;
    CHECK(nt_success(vm.protect(at, n, PAGE_GUARD | PAGE_READWRITE, old)));
    CHECK(!readable_by_linux(at) && readable_by_linux(base + group));
    n = 5 * kPage;
    CHECK(nt_success(vm.allocate(at, n, MEM_COMMIT, PAGE_GUARD | PAGE_READWRITE)));
    CHECK(!readable_by_linux(at + n - 1));
    CHECK(vm.clear_guard(at + n - 1));
    CHECK(readable_by_linux(at + n - 1) && !readable_by_linux(at));
    CHECK(!vm.clear_guard(at + n - 1));
    n = 0;
    CHECK(nt_success(vm.free(base, n, MEM_RELEASE)));
    CHECK(!readable_by_linux(base));
    std::printf("PASS: NT %llu / host policy %llu / kernel %ld\n",
                (unsigned long long)kPage, (unsigned long long)host_page(), sysconf(_SC_PAGESIZE));
}
