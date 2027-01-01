#include "vm.hpp"

#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/uio.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstring>

#include "file.hpp"
#include "hostpage.hpp"
#include "image.hpp"
#include "log.hpp"
#include "oldcpu.hpp"
#include "oldlinux.hpp"

namespace pn {

AddressSpace& AddressSpace::get() {
    static AddressSpace as;
    return as;
}

bool valid_protection(u32 prot) {
    u32 base = prot & 0xFF;
    // Exactly one base protection bit.
    return base && !(base & (base - 1)) && !(prot & ~0x7FFu);
}

// PAGE_TARGETS_INVALID and PAGE_TARGETS_NO_UPDATE, one bit: which addresses of code indirect calls may go to. Programs
// that write code pass it (V8 does); no process here has that guard. 0x20000000 comes with it in 32-bit programs (#610).
static u32 without_targets(u32 prot) { return prot & 0xF0 ? prot & ~0x60000000u : prot; }

int host_prot(u32 p) {
    if (p & PAGE_GUARD) return PROT_NONE;
    switch (p & 0xFF) {
        case PAGE_NOACCESS: return PROT_NONE;
        case PAGE_READONLY: return PROT_READ;
        case PAGE_READWRITE:
        case PAGE_WRITECOPY: return PROT_READ | PROT_WRITE;
        case PAGE_EXECUTE: return PROT_EXEC | PROT_READ;
        case PAGE_EXECUTE_READ: return PROT_EXEC | PROT_READ;
        case PAGE_EXECUTE_READWRITE:
        case PAGE_EXECUTE_WRITECOPY: return PROT_EXEC | PROT_READ | PROT_WRITE;
    }
    return PROT_NONE;
}

void AddressSpace::init() {
    // Phones often give user space 39 bits (512 GB); desktops and boards give 47 or 48.
    // The stack is in the upper half of it, whether or not the last page is free.
    const u64 stack = reinterpret_cast<u64>(__builtin_frame_address(0));
    for (int bits = 47; bits >= 36; --bits) {
        limit_ = 1ull << bits;
        if (stack >> (bits - 1)) break;
        void* p = map_at(limit_ - 2 * host_page(), host_page(), PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS);
        if (p != MAP_FAILED) {
            munmap(p, host_page());
            break;
        }
    }
    reload_host_ranges();
    PN_INFO("[vm] user address space limit 0x%llx, host page %llu", static_cast<unsigned long long>(limit_),
            static_cast<unsigned long long>(host_page()));
}

void AddressSpace::reload_host_ranges() {
    host_.clear();
    FILE* f = std::fopen("/proc/self/maps", "re");
    if (!f) return;
    char line[512];
    while (std::fgets(line, sizeof(line), f)) {
        unsigned long long a, b;
        if (std::sscanf(line, "%llx-%llx", &a, &b) == 2) host_.emplace_back(a, b);
    }
    std::fclose(f);
}

bool AddressSpace::host_overlaps(u64 base, u64 size) const {
    for (auto& [a, b] : host_) {
        if (a < base + size && base < b) return true;
    }
    return false;
}

// The host said no to a place that looked free: something came there since, or it is next to a stack.
void AddressSpace::avoid(u64 base, u64 size) {
    reload_host_ranges();
    if (!host_overlaps(base, size)) host_.emplace_back(base, base + size);
}

bool AddressSpace::range_free(u64 base, u64 size) const {
    auto it = regions_.upper_bound(base);
    if (it != regions_.begin()) {
        auto prev = std::prev(it);
        if (prev->second.end > base) return false;
    }
    return it == regions_.end() || it->first >= base + size;
}

u64 AddressSpace::find_free(u64 size, u64 lowest, u64 limit, u64 align, bool top_down) {
    if (align < kAllocationGranularity) align = kAllocationGranularity;
    lowest = std::max(align_up(lowest, align), kAllocationGranularity);
    // Returns the end of whatever occupies [cand, cand+size), or 0 if it is free.
    auto conflict = [&](u64 cand, u64& lo) -> bool {
        auto it = regions_.upper_bound(cand);
        if (it != regions_.begin()) {
            auto prev = std::prev(it);
            if (prev->second.end > cand) {
                lo = prev->second.alloc_base;
                return true;
            }
        }
        if (it != regions_.end() && it->first < cand + size) {
            lo = it->first;
            return true;
        }
        for (auto& [a, b] : host_) {
            if (a < cand + size && cand < b) {
                lo = a;
                return true;
            }
        }
        return false;
    };
    if (!top_down) {
        // What is there for less than this has no room for this either.
        const u64 whole = align_up(size, kAllocationGranularity);
        u64 from = kAllocationGranularity;
        for (auto& k : known_)
            if (k.size && k.size <= whole) from = std::max(from, k.from);
        const bool all = lowest <= from;  // whether the search says something about everything below
        u64 cand = std::max(lowest, from);
        for (int attempts = 0; attempts < 100000; ++attempts) {
            cand = align_up(cand, align);
            if (cand + size > limit || cand + size < cand) return 0;
            u64 lo;
            if (!conflict(cand, lo)) {
                if (all && align == kAllocationGranularity) {
                    auto k = std::find_if(known_.begin(), known_.end(), [&](const Known& e) { return e.size == whole; });
                    if (k == known_.end()) k = known_.begin() + static_cast<ptrdiff_t>(next_known_++ % known_.size());
                    *k = {whole, cand};
                }
                return cand;
            }
            // Skip past the occupant.
            u64 next = cand;
            auto it = regions_.upper_bound(cand + size - 1);
            if (it != regions_.begin() && std::prev(it)->second.end > cand) next = std::prev(it)->second.end;
            for (auto& [a, b] : host_)
                if (a < cand + size && cand < b) next = std::max(next, b);
            cand = next > cand ? next : cand + align;
        }
        return 0;
    }
    if (limit < size) return 0;
    u64 cand = align_down(limit - size, align);
    for (int attempts = 0; attempts < 100000; ++attempts) {
        if (cand < lowest) return 0;
        u64 lo;
        if (!conflict(cand, lo)) return cand;
        if (lo < size) return 0;
        u64 next = align_down(lo - size, align);
        cand = next < cand ? next : cand - align;
    }
    return 0;
}

void AddressSpace::freed(u64 start) {
    auto it = regions_.upper_bound(start);
    const u64 hole = it == regions_.begin() ? 0 : std::prev(it)->second.end;
    for (auto& k : known_) k.from = std::min(k.from, hole);
}

void AddressSpace::split_at(u64 addr) {
    auto it = regions_.upper_bound(addr);
    if (it == regions_.begin()) return;
    --it;
    if (it->first == addr || it->second.end <= addr) return;
    Region tail = it->second;
    it->second.end = addr;
    regions_.emplace(addr, tail);
}

void AddressSpace::apply(u64 start, u64 end, u32 state, u32 prot) {
    split_at(start);
    split_at(end);
    for (auto it = regions_.lower_bound(start); it != regions_.end() && it->first < end; ++it) {
        it->second.extendible = false;
        it->second.state = state;
        it->second.prot = prot;
        it->second.reset_hint = false;
        it->second.marked = false;
    }
    if (cleans_) {
        clean_.erase(clean_.lower_bound(start), clean_.lower_bound(end));
        cleans_ = clean_.size();
    }
}

// A process can have 65,530 mappings (vm.max_map_count), and a piece of memory that is open takes two of them, with the closed gap
// behind it. Browsers have tens of thousands of such pieces at a time, 40 KB in every 48 KB. Linux 6.13, and Android's 6.12, can
// close single pages without a mapping of their own; what comes to them is stopped as before. So where a program has many regions,
// small gaps stay in the mapping around them. On other phones the limit is as it was.
static constexpr int kMark = 102, kUnmark = 103;  // MADV_GUARD_INSTALL, MADV_GUARD_REMOVE
static constexpr u64 kSmallGap = 64 << 10;
static constexpr size_t kManyRegions = 4096;

static bool has_marks() {
    static const bool has = [] {
        if (host_page() != kPage || pretend_old_linux()) return false;
        void* p = mmap(nullptr, kPage, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p == MAP_FAILED) return false;
        const bool done = madvise(p, kPage, kMark) == 0;
        munmap(p, kPage);
        return done;
    }();
    return has;
}

static bool plain(u32 state, u32 prot) { return state == MEM_COMMIT && host_prot(prot) == (PROT_READ | PROT_WRITE); }

AddressSpace::Region* AddressSpace::region_at(u64 addr, u64 alloc_base) {
    auto it = regions_.upper_bound(addr);
    if (it == regions_.begin()) return nullptr;
    --it;
    return it->second.end > addr && it->second.alloc_base == alloc_base ? &it->second : nullptr;
}

// What was in the pages is gone, and they are closed.
static bool mark_pages(u64 start, u64 end) { return madvise(reinterpret_cast<void*>(start), end - start, kMark) == 0; }

void AddressSpace::set_marked(u64 start, u64 end) {
    split_at(start);
    split_at(end);
    for (auto it = regions_.lower_bound(start); it != regions_.end() && it->first < end; ++it) it->second.marked = true;
}

static bool detach_from_file(u64 start, u64 end, int prot);

// Only the two edges of an NT range can share a host page with other regions.
// The interior, even for a multi-gigabyte reservation, takes one syscall.
// A negative override denotes an uncommitted part of a reservation.
int AddressSpace::page_access(u64 group, u64 start, u64 end, int prot) const {
    bool blocked = false, wx = false, watch = false;
    int total = 0;
    auto it = regions_.upper_bound(group);
    if (it != regions_.begin()) --it;
    for (u64 page = group; page < group + host_page(); page += kPage) {
        int access = prot;
        if (page < start || page >= end) {
            while (it != regions_.end() && it->second.end <= page) ++it;
            if (it == regions_.end() || it->first > page) continue;
            const Region& r = it->second;
            if (r.state != MEM_COMMIT) continue;
            access = host_prot(r.prot);
            if (r.image_cow && !r.image_cow_written && (r.prot & (PAGE_WRITECOPY | PAGE_READWRITE)))
                access &= ~PROT_WRITE;
            watch |= !clean_.empty() && clean_.count(page);
        }
        if (access < 0) continue;
        blocked |= access == PROT_NONE;
        wx |= (access & PROT_WRITE) && (access & PROT_EXEC);
        total |= access;
    }
    if (blocked && total) return -1;
    if (watch) total &= ~PROT_WRITE;
    // The PE loader temporarily opens an import table next to executable
    // thunks. Select the requested side; restoring the table restores RX.
    // A concurrent fetch or store goes through allowed_since() and is
    // checked against the precise NT region before we change sides.
    if (!wx && (total & PROT_WRITE) && (total & PROT_EXEC))
        total &= ~(prot >= 0 && (prot & PROT_WRITE) ? PROT_EXEC : PROT_WRITE);
    return total;
}

bool AddressSpace::set_access(u64 start, u64 end, int prot) {
    if (end <= start) return false;
    auto change = [&](u64 a, u64 b, int mode) {
        if (!mprotect(gp<void>(a), b - a, mode)) return true;
        if (errno != EACCES || !(mode & PROT_EXEC)) return false;
        auto it = regions_.upper_bound(a);
        return it != regions_.begin() && std::prev(it)->second.type == MEM_IMAGE && detach_from_file(a, b, mode);
    };
    const u64 lo = host_start(start), hi = host_end(end);
    const int middle = std::max(prot, 0);
    if (lo == start && hi == end) return change(start, end, middle);
    const u64 last = hi - host_page();
    const int first_mode = start == lo && lo != last ? middle : page_access(lo, start, end, prot);
    const int last_mode = last == lo ? first_mode : end == hi ? middle : page_access(last, start, end, prot);
    if (first_mode < 0 || last_mode < 0) {
        PN_INFO("[vm] incompatible subpages %llx-%llx access %d", (unsigned long long)start, (unsigned long long)end, prot);
        errno = EACCES;
        return false;
    }
    if (lo == last) return change(lo, hi, first_mode);
    const bool left = first_mode != middle, right = last_mode != middle;
    if (left && !change(lo, lo + host_page(), first_mode)) return false;
    const bool done = !right || change(last, hi, last_mode);
    const u64 a = left ? lo + host_page() : lo, b = right ? last : hi;
    if (done && (a == b || change(a, b, middle))) return true;
    if (left) change(lo, lo + host_page(), page_access(lo, 0, 0, 0));
    if (right && done) change(last, hi, page_access(last, 0, 0, 0));
    return false;
}

// A partial MADV_DONTNEED or MAP_FIXED would also erase live neighbours.
// Discard anonymous bytes explicitly and leave a shared file's contents alone.
bool AddressSpace::discard_partial(u64 start, u64 end, bool anonymous) {
    const u64 group = host_start(start);
    int next = page_access(group, start, end, -1);
    if (next < 0) return false;
    if (anonymous) {
        if ((next & PROT_EXEC) || mprotect(gp<void>(group), host_page(), PROT_READ | PROT_WRITE)) return false;
        std::memset(gp<void>(start), 0, end - start);
    }
    return !mprotect(gp<void>(group), host_page(), next);
}

// Linux' part of a commit in a reservation. The caller has seen that all of it is in one.
bool AddressSpace::open_pages(u64 start, u64 end, u32 prot) {
    auto it = std::prev(regions_.upper_bound(start));
    const u64 ab = it->second.alloc_base;
    bool marked = false;
    for (; it != regions_.end() && it->first < end; ++it) marked |= it->second.marked;
    u64 from = start, to = end;
    if (plain(MEM_COMMIT, prot) && regions_.size() > kManyRegions && allocs_.at(ab).type == MEM_PRIVATE && has_marks()) {
        for (u64 at = start; start - at <= kSmallGap;) {
            const Region* r = region_at(at - 1, ab);
            if (r && plain(r->state, r->prot)) from = at;
            if (!r || r->state != MEM_RESERVE) break;
            at = std::prev(regions_.upper_bound(at - 1))->first;
        }
        for (u64 at = end; at - end <= kSmallGap;) {
            const Region* r = region_at(at, ab);
            if (r && plain(r->state, r->prot)) to = at;
            if (!r || r->state != MEM_RESERVE) break;
            at = r->end;
        }
        if (from < start && mark_pages(from, start)) set_marked(from, start);
        else from = start;
        if (to > end && mark_pages(end, to)) set_marked(end, to);
        else to = end;
    }
    if (set_access(from, to, host_prot(prot)) &&
        (!marked || madvise(reinterpret_cast<void*>(start), end - start, kUnmark) == 0))
        return true;
    static bool said = false;
    if (!said) logf("[vm] %llx bytes cannot be committed, with %zu regions: %s", (unsigned long long)(end - start), regions_.size(), strerror(errno));
    said = true;
    return false;
}

// Gives back a small piece between others, and leaves the mapping whole.
bool AddressSpace::close_in_place(u64 start, u64 end) {
    if (end - start > kSmallGap || regions_.size() <= kManyRegions || !has_marks()) return false;
    const Region* here = region_at(start, std::prev(regions_.upper_bound(start))->second.alloc_base);
    const auto joined = [](const Region* r) { return r && (r->marked || plain(r->state, r->prot)); };
    return here && joined(here) && joined(region_at(start - 1, here->alloc_base)) && joined(region_at(end, here->alloc_base)) && mark_pages(start, end);
}

// Hints to Linux/Android that committed private anonymous pages may be reclaimed under memory pressure.
// Uses MADV_FREE (lazy reclaim with no extra page fault unless RAM is actually needed) and falls back
// to MADV_DONTNEED on older kernels that return EINVAL.
static bool reclaim_pages(void* p, u64 len) {
    if (!p || !len) return false;
#ifdef MADV_FREE
    if (madvise(p, static_cast<size_t>(len), MADV_FREE) == 0) return true;
    if (errno != EINVAL) return false;
#endif
    return madvise(p, static_cast<size_t>(len), MADV_DONTNEED) == 0;
}

u64 AddressSpace::discard_range(u64 start, u64 end) {
    if (start >= end) return 0;
    split_at(start);
    split_at(end);
    u64 advised = 0;
    for (auto it = regions_.lower_bound(start); it != regions_.end() && it->first < end; ++it) {
        Region& r = it->second;
        if (r.type != MEM_PRIVATE || r.state != MEM_COMMIT) continue;
        if ((r.prot & PAGE_GUARD) || (r.prot & 0xFF) == PAGE_NOACCESS) continue;
        const u64 seg_start = host_end(std::max(it->first, start));
        const u64 seg_end = host_start(std::min(r.end, end));
        if (seg_end <= seg_start) continue;
        if (reclaim_pages(reinterpret_cast<void*>(seg_start), seg_end - seg_start)) {
            r.reset_hint = true;
            advised += seg_end - seg_start;
        }
    }
    return advised;
}

bool AddressSpace::undo_reset_range(u64 start, u64 end) {
    if (start >= end) return true;
    auto it = regions_.upper_bound(start);
    if (it != regions_.begin() && std::prev(it)->second.end > start) --it;
    bool preserved = true;
    for (; it != regions_.end() && it->first < end; ++it) {
        if (it->second.reset_hint) {
            it->second.reset_hint = false;
            preserved = false;
        }
    }
    return preserved;
}

static u64 zero_bits_limit(u64 zero_bits, u64 limit) {
    if (!zero_bits) return limit;
    if (zero_bits < 32) return std::min<u64>(limit, (~0ull >> (zero_bits + 32)) + 1);
    // A mask of the bits that may be set.
    u64 l = 1;
    while (l <= zero_bits && l) l <<= 1;
    return std::min<u64>(limit, l);
}

static void* host_reserve(u64 base, u64 size) {
    return map_at(base, host_end(size), PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE);
}

// The placeholder that is exactly there.
AddressSpace::Alloc* AddressSpace::placeholder_at(u64 base, u64 size) {
    auto a = allocs_.find(base);
    return a != allocs_.end() && a->second.placeholder && a->second.size == size ? &a->second : nullptr;
}

// Whatever is there becomes one, without the address space ever being free.
void AddressSpace::to_placeholder(u64 start, u64 size) {
    mmap(reinterpret_cast<void*>(start), host_end(size), PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED, -1, 0);
    regions_.erase(regions_.lower_bound(start), regions_.lower_bound(start + size));
    freed(start);
    regions_[start] = Region{start + size, start, PAGE_NOACCESS, MEM_RESERVE, 0, MEM_PRIVATE};
    allocs_[start] = Alloc{size, MEM_PRIVATE, nullptr, 0, true};
}

// [start, start + size) of an allocation becomes a placeholder; what is before and after it stays what it was.
NTSTATUS AddressSpace::cut_placeholder(u64 start, u64 size) {
    auto it = allocs_.upper_bound(start);
    if (it == allocs_.begin()) return st::MEMORY_NOT_ALLOCATED;
    --it;
    u64 ab = it->first, end = ab + it->second.size;
    if (start >= end) return st::MEMORY_NOT_ALLOCATED;
    if (!size && start == ab) size = end - ab;
    if (host_start(start) != start || (start + size != end && host_end(start + size) != start + size))
        return st::UNABLE_TO_FREE_VM;
    if (it->second.type != MEM_PRIVATE || !size || ((start | size) & (kPage - 1)) || start + size > end)
        return st::UNABLE_TO_FREE_VM;
    if (it->second.placeholder && start == ab && size == end - ab) return st::CONFLICTING_ADDRESSES;  // nothing to do
    split_at(start);
    split_at(start + size);
    if (start + size < end) {
        Alloc rest = it->second;
        rest.size = end - start - size;
        allocs_[start + size] = rest;
        for (auto r = regions_.lower_bound(start + size); r != regions_.end() && r->first < end; ++r)
            r->second.alloc_base = start + size;
    }
    if (start > ab) it->second.size = start - ab;
    to_placeholder(start, size);
    return st::SUCCESS;
}

NTSTATUS AddressSpace::join_placeholders(u64 start, u64 size) {
    u64 end = start + size;
    int n = 0;
    for (u64 at = start; at < end; ++n) {
        auto a = allocs_.find(at);
        if (a == allocs_.end() || !a->second.placeholder || at + a->second.size > end) return st::CONFLICTING_ADDRESSES;
        at += a->second.size;
    }
    if (n < 2) return st::CONFLICTING_ADDRESSES;
    allocs_.erase(allocs_.lower_bound(start), allocs_.lower_bound(end));
    to_placeholder(start, size);
    return st::SUCCESS;
}

NTSTATUS AddressSpace::allocate(u64& base, u64& size, u32 type, u32 prot, const VmPlacement& where) {
    if (!size) return invalid_param(4);
    if (!(type & (MEM_COMMIT | MEM_RESERVE | MEM_RESET | MEM_RESET_UNDO))) return invalid_param(5);
    prot = without_targets(prot);
    if (!valid_protection(prot)) return st::INVALID_PAGE_PROTECTION;
    if (type & (MEM_RESET | MEM_RESET_UNDO)) {
        if (!base) return invalid_param(2);
        const u64 end = base + size;
        if (end < base) return st::INVALID_PARAMETER;
        // On Windows, MEM_RESET / MEM_RESET_UNDO only affect fully covered interior pages;
        // partial leading or trailing pages are left untouched so neighboring data stays safe.
        const u64 inner_start = align_up(base, kPage);
        const u64 inner_end = align_down(end, kPage);
        std::lock_guard lk(mu_);
        if (inner_start < inner_end) {
            if (type & MEM_RESET) {
                discard_range(inner_start, inner_end);
            } else if (!undo_reset_range(inner_start, inner_end)) {
                return st::NOT_COMMITTED;
            }
        }
        return st::SUCCESS;
    }
    std::lock_guard lk(mu_);
    // Committing with no address picks one, as if MEM_RESERVE were given too.
    if ((type & MEM_COMMIT) && !base) type |= MEM_RESERVE;

    if (type & MEM_REPLACE_PLACEHOLDER) {
        Alloc* there = placeholder_at(base, align_up(size, kPage));
        if (!(type & MEM_RESERVE) || !there) return st::CONFLICTING_ADDRESSES;
        size = there->size;
        if (type & MEM_COMMIT && !set_access(base, base + size, host_prot(prot))) return st::NO_MEMORY;
        there->placeholder = false;
        bool commit = type & MEM_COMMIT;
        regions_[base] = Region{base + size, base, prot, commit ? MEM_COMMIT : MEM_RESERVE, commit ? prot : 0, MEM_PRIVATE};
        return st::SUCCESS;
    }
    if (type & MEM_RESERVE_PLACEHOLDER && (type & MEM_COMMIT || !(type & MEM_RESERVE) || prot != PAGE_NOACCESS))
        return invalid_param(5);

    if (type & MEM_RESERVE) {
        u64 start, len;
        if (base) {
            start = align_down(base, kAllocationGranularity);
            len = align_up(base + size, kPage) - start;
            if (start + len > limit_) return st::INVALID_PARAMETER;
            if (!range_free(start, len)) return st::CONFLICTING_ADDRESSES;
            if (host_reserve(start, len) == MAP_FAILED) return st::CONFLICTING_ADDRESSES;
        } else {
            len = align_up(size, kPage);
            // Browsers keep room for a sandbox, half as much each time that there is not enough. With 39 bits the first that
            // fits is a quarter of everything, and what comes later, such as Edge's PDF viewer with 64 GB, finds none.
            // A garbage collector's memory is another matter: .NET's for servers, with which its compiler runs, wants 256 GB and
            // ends the program without it. That is not reserved as memory without access.
            if (limit_ <= 1ull << 39 && len >= limit_ / 4 && prot == PAGE_NOACCESS) return st::NO_MEMORY;
            u64 lim = zero_bits_limit(where.zero_bits, limit_ - kAllocationGranularity);
            // The translator takes addresses of 32 bits for granted, also where it does not ask for them. What is not for the
            // program goes above the 2 GB that most 32-bit programs can use.
            u64 lowest = where.lowest;
            if (g_wow_up && !where.zero_bits && !where.highest && !lowest) lowest = 1ull << 31, lim = std::min<u64>(lim, 1ull << 32);
            if (where.highest) lim = std::min(lim, where.highest + 1);
            for (int tries = 0;; ++tries) {
                start = find_free(len, lowest, lim, where.alignment, type & MEM_TOP_DOWN);
                if (!start && lowest == 1ull << 31) start = find_free(len, lowest = 1ull << 32, lim = limit_ - kAllocationGranularity, where.alignment, false);
                if (!start) return st::NO_MEMORY;
                if (host_reserve(start, len) != MAP_FAILED) break;
                if (tries > 8) return st::NO_MEMORY;
                avoid(start, len);
            }
        }
        regions_[start] = Region{start + len, start, prot, MEM_RESERVE, 0, MEM_PRIVATE};
        allocs_[start] = Alloc{len, MEM_PRIVATE, nullptr, 0, (type & MEM_RESERVE_PLACEHOLDER) != 0};
        if (type & MEM_COMMIT) {
            if (!set_access(start, start + len, host_prot(prot))) {
                munmap(gp<void>(start), host_end(len));
                regions_.erase(start);
                allocs_.erase(start);
                return st::NO_MEMORY;
            }
            regions_[start].state = MEM_COMMIT;
            regions_[start].prot = prot;
        }
        base = start;
        size = len;
        return st::SUCCESS;
    }

    // Commit inside an existing reservation.
    if (!base) return invalid_param(2);
    u64 start = align_down(base, kPage);
    u64 end = align_up(base + size, kPage);
    auto it = regions_.upper_bound(start);
    if (it == regions_.begin()) return st::CONFLICTING_ADDRESSES;
    --it;
    if (it->second.end <= start) return st::CONFLICTING_ADDRESSES;
    u64 ab = it->second.alloc_base;
    for (auto j = it; j != regions_.end() && j->first < end; ++j) {
        if (j->second.alloc_base != ab) return st::CONFLICTING_ADDRESSES;
        if (std::next(j) == regions_.end() || std::next(j)->first < end) {
            if (j->second.end < end && (std::next(j) == regions_.end() || std::next(j)->first != j->second.end))
                return st::CONFLICTING_ADDRESSES;
        }
    }
    if (allocs_.at(ab).placeholder) return st::CONFLICTING_ADDRESSES;
    if (auto& view = allocs_.at(ab); view.section && !view.section->host_path.empty() && !view.section->image) {
        struct stat sb;
        u64 file_end = view.offset + (end - ab);
        if (fstat(view.section->fd, &sb) == 0 && file_end > static_cast<u64>(sb.st_size)) {
            if (ftruncate(view.section->fd, file_end) != 0) return st::SECTION_NOT_EXTENDED;
            view.section->size = std::max(view.section->size, file_end);
        }
    }
    // The CLR increases the guard band at the bottom of its stack in 4 KiB
    // steps. Protect the rest of the last physical page too, but never
    // include another allocation or turn reserved memory into a stack.
    u64 guard_end = end;
    if (prot == (PAGE_READWRITE | PAGE_GUARD) && allocs_.at(ab).type == MEM_PRIVATE) {
        while (guard_end < host_end(end)) {
            const Region* r = region_at(guard_end, ab);
            if (!r || r->state != MEM_COMMIT || r->prot != PAGE_READWRITE) break;
            guard_end += kPage;
        }
    }
    if (!open_pages(start, guard_end, prot)) return st::NO_MEMORY;
    apply(start, guard_end, MEM_COMMIT, prot);
    base = start;
    size = end - start;
    return st::SUCCESS;
}

NTSTATUS AddressSpace::free(u64& base, u64& size, u32 type) {
    std::lock_guard lk(mu_);
    if (type == (MEM_RELEASE | MEM_PRESERVE_PLACEHOLDER)) return cut_placeholder(base, size);
    if (type == (MEM_RELEASE | MEM_COALESCE_PLACEHOLDERS)) return join_placeholders(base, size);
    auto it = regions_.upper_bound(base);
    if (it == regions_.begin()) return st::MEMORY_NOT_ALLOCATED;
    --it;
    if (it->second.end <= base) return st::MEMORY_NOT_ALLOCATED;
    u64 ab = it->second.alloc_base;
    auto& alloc = allocs_.at(ab);

    if (type & MEM_RELEASE) {
        if (alloc.type != MEM_PRIVATE) return st::UNABLE_TO_FREE_VM;
        if (base != ab && !size) return st::FREE_VM_NOT_AT_BASE;
        if (const u64 start = align_down(base, kPage), end = align_up(base + size, kPage); size && end - start != alloc.size) {
            // A part of it, as 32-bit heaps do to have an aligned one: what is before and after stays.
            if (end > ab + alloc.size) return st::UNABLE_TO_FREE_VM;
            if (NTSTATUS s = cut_placeholder(start, end - start); !nt_success(s)) return s;
            base = start;
            size = 0;
            return free(base, size, MEM_RELEASE);
        }
        munmap(reinterpret_cast<void*>(ab), host_end(alloc.size));
        size = alloc.size;
        regions_.erase(regions_.lower_bound(ab), regions_.lower_bound(ab + alloc.size));
        freed(ab);
        ec_mark(ab, alloc.size, false);
        allocs_.erase(ab);
        return st::SUCCESS;
    }
    if (type & MEM_DECOMMIT) {
        u64 start = align_down(base, kPage);
        u64 end = size ? align_up(base + size, kPage) : ab + alloc.size;
        if (end <= start || end > ab + alloc.size) return st::UNABLE_TO_FREE_VM;
        const u64 first = host_end(start), last = host_start(end);
        const bool anon = alloc.type == MEM_PRIVATE;
        if (start < first && !discard_partial(start, std::min(end, first), anon)) return st::NO_MEMORY;
        if (end > last && last >= first && !discard_partial(last, end, anon)) return st::NO_MEMORY;
        void* p = reinterpret_cast<void*>(first);
        // As it was before the commit, and not only without access: Linux never joins pages that were written to with the
        // reserved ones around them again. Each piece would leave mappings behind, and a process can have 65,530 of them.
        const bool marked = anon && close_in_place(start, end);
        if (first < last && !marked && (!anon || mmap(p, last - first, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED, -1, 0) == MAP_FAILED)) {
            madvise(p, last - first, MADV_DONTNEED);
            if (mprotect(p, last - first, PROT_NONE)) return st::NO_MEMORY;
            if (has_marks()) madvise(p, last - first, kUnmark);  // apply() forgets them
        }
        apply(start, end, MEM_RESERVE, 0);
        if (marked) set_marked(start, end);
        base = start;
        size = end - start;
        return st::SUCCESS;
    }
    return invalid_param(4);
}

// Android does not let an app run pages of a file that were changed. They become memory of no file then, in one
// step: other threads may be running there.
static bool detach_from_file(u64 start, u64 end, int prot) {
    const u64 size = end - start;
    // With a page before and after, or it may become one with a thread's stack, which must not be run either.
    void* room = mmap(nullptr, size + 2 * host_page(), PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (room == MAP_FAILED) return false;
    void* p = static_cast<u8*>(room) + host_page();
    iovec to{p, size}, from{reinterpret_cast<void*>(start), size};
    const bool done = mprotect(p, size, PROT_READ | PROT_WRITE) == 0 &&
                      process_vm_readv(getpid(), &to, 1, &from, 1, 0) == static_cast<ssize_t>(size) &&
                      mprotect(p, size, prot) == 0 &&
                      mremap(p, size, size, MREMAP_MAYMOVE | MREMAP_FIXED, reinterpret_cast<void*>(start)) != MAP_FAILED;
    if (done) {
        munmap(room, host_page());
        munmap(static_cast<u8*>(p) + size, host_page());
    } else {
        logf("[vm] changed code at %llx (%llx bytes) cannot run: %s", (unsigned long long)start, (unsigned long long)size,
             strerror(errno));
        munmap(room, size + 2 * host_page());
    }
    return done;
}

// Pages of a view are to be copied when they are written to. Windows' database engine changes its files in memory like this, and
// only after its log does it write to them.
bool AddressSpace::make_private(u64 start, u64 end) {
    auto it = std::prev(regions_.upper_bound(start));
    if (it->second.type != MEM_MAPPED) return true;
    const auto a = allocs_.find(it->second.alloc_base);
    if (a == allocs_.end() || !a->second.section || a->second.section->fd < 0) return true;
    split_at(start);
    split_at(end);
    for (it = regions_.lower_bound(start); it != regions_.end() && it->first < end; ++it) {
        if (!it->second.shared) continue;
        if (host_start(it->first) != it->first || (host_end(it->second.end) != it->second.end &&
            it->second.end != a->first + a->second.size)) return false;
        if (mmap(reinterpret_cast<void*>(it->first), it->second.end - it->first, host_prot(it->second.prot), MAP_PRIVATE | MAP_FIXED,
                 a->second.section->fd, static_cast<off_t>(a->second.offset + it->first - a->first)) == MAP_FAILED)
            return false;
        it->second.shared = false;
    }
    return true;
}

NTSTATUS AddressSpace::protect(u64& base, u64& size, u32 prot, u32& old_prot, bool image_cow) {
    prot = without_targets(prot);
    if (!valid_protection(prot)) return st::INVALID_PAGE_PROTECTION;
    std::lock_guard lk(mu_);
    u64 start = align_down(base, kPage);
    u64 end = align_up(base + size, kPage);
    auto it = regions_.upper_bound(start);
    if (it == regions_.begin()) return st::CONFLICTING_ADDRESSES;
    --it;
    if (it->second.end <= start) return st::CONFLICTING_ADDRESSES;
    u64 ab = it->second.alloc_base;
    old_prot = it->second.prot;
    for (auto j = it; j != regions_.end() && j->first < end; ++j) {
        if (j->second.alloc_base != ab || j->second.state != MEM_COMMIT) return st::NOT_COMMITTED;
    }
    if (prot & (PAGE_WRITECOPY | PAGE_EXECUTE_WRITECOPY) && !make_private(start, end)) return st::NO_MEMORY;
    const int host = host_prot(prot);
    const u32 mode = prot & 0xFF;
    // Track the *first* actual write to private PE32 image data. Explicitly
    // restoring WRITECOPY on an already copied page reports READWRITE on Windows.
    bool tracked = image_cow;
    if (!tracked && has_image_cow_ && (mode == PAGE_WRITECOPY || mode == PAGE_READWRITE)) {
        auto j = regions_.upper_bound(start);
        if (j != regions_.begin()) --j;
        for (; j != regions_.end() && j->first < end; ++j)
            tracked |= j->second.image_cow;
    }
    if (tracked && (mode == PAGE_WRITECOPY || mode == PAGE_READWRITE)) {
        split_at(start);
        split_at(end);
        auto first = regions_.lower_bound(start), last = regions_.lower_bound(end);
        for (auto j = first; j != last; ++j) {
            const bool cow = image_cow || j->second.image_cow;
            const int hp = cow && !j->second.image_cow_written ? host & ~PROT_WRITE : host;
            if (!set_access(j->first, j->second.end, hp)) {
                // Restore all successfully changed ranges before leaving.
                for (auto undo = first; undo != j; ++undo) {
                    int previous = host_prot(undo->second.prot);
                    if (undo->second.image_cow && !undo->second.image_cow_written &&
                        ((undo->second.prot & 0xFF) == PAGE_WRITECOPY || (undo->second.prot & 0xFF) == PAGE_READWRITE))
                        previous &= ~PROT_WRITE;
                    set_access(undo->first, undo->second.end, previous);
                    for (auto c = clean_.lower_bound(undo->first); c != clean_.end() && *c < undo->second.end; ++c)
                        set_access(*c, *c + kPage, previous & ~PROT_WRITE);
                }
                return st::INVALID_PAGE_PROTECTION;
            }
        }
        apply(start, end, MEM_COMMIT, prot);
        for (auto j = first; j != last; ++j) {
            if (image_cow) { j->second.image_cow = true; has_image_cow_ = true; }
            // Windows reports WRITECOPY even after an explicit READWRITE
            // request on a still-shared image page. A copied page stays READWRITE.
            if (j->second.image_cow)
                j->second.prot = (prot & ~0xFFu) | (j->second.image_cow_written ? PAGE_READWRITE : PAGE_WRITECOPY);
        }
    } else {
        if (!set_access(start, end, host)) return st::INVALID_PAGE_PROTECTION;
        apply(start, end, MEM_COMMIT, prot);
    }
    if (prot & (PAGE_READWRITE | PAGE_WRITECOPY | PAGE_EXECUTE_READWRITE | PAGE_EXECUTE_WRITECOPY))
        for (auto j = regions_.lower_bound(start); j != regions_.end() && j->first < end; ++j) j->second.changed = true;
    base = start;
    size = end - start;
    return st::SUCCESS;
}

bool AddressSpace::query(u64 addr, MemInfo& out, bool* changed) {
    std::lock_guard lk(mu_);
    std::memset(&out, 0, sizeof(out));
    u64 page = align_down(addr, kPage);
    out.BaseAddress = page;
    auto it = regions_.upper_bound(page);
    if (it != regions_.begin() && std::prev(it)->second.end > page) {
        --it;
        const Region& r = it->second;
        out.AllocationBase = r.alloc_base;
        // Always the same for a program or library. Windows' translator goes by it: only where there may be code does it forget
        // what it translated when that is unmapped.
        out.AllocationProtect = r.type == MEM_IMAGE ? PAGE_EXECUTE_WRITECOPY : r.alloc_prot;
        out.State = r.state;
        out.Protect = r.state == MEM_COMMIT ? r.prot : 0;
        out.Type = r.type;
        if (changed) *changed = r.changed;
        u64 end = r.end;
        for (auto j = std::next(it); j != regions_.end() && j->first == end; ++j) {
            if (j->second.alloc_base != r.alloc_base || j->second.state != r.state ||
                (r.state == MEM_COMMIT && j->second.prot != r.prot))
                break;
            end = j->second.end;
        }
        out.RegionSize = end - page;
        return true;
    }
    if (page > kHighestUserAddress) return false;
    u64 last = limit_ - kAllocationGranularity;
    if (page >= last) {  // not free, or programs would try to have it
        out.AllocationBase = last;
        out.AllocationProtect = PAGE_NOACCESS;
        out.State = MEM_RESERVE;
        out.Type = MEM_PRIVATE;
        out.RegionSize = kHighestUserAddress + 1 - page;
        return true;
    }
    u64 next = it == regions_.end() ? last : it->first;
    out.State = MEM_FREE;
    out.Protect = PAGE_NOACCESS;
    out.RegionSize = next > page ? next - page : kPage;
    return true;
}

NTSTATUS AddressSpace::map_view(u64& base, u64 size, u32 type, u32 prot, int fd, u64 offset, bool shared,
                                std::shared_ptr<Section> section, u64 zero_bits, u64 committed, u64 behind) {
    std::lock_guard lk(mu_);
    u64 len = align_up(size, kPage) + behind;
    int flags = (shared ? MAP_SHARED : MAP_PRIVATE) | (fd < 0 ? MAP_ANONYMOUS : 0);
    u64 start = base;
    const bool from_top = type & MEM_TOP_DOWN || (section && section->last);
    type &= ~MEM_TOP_DOWN;
    if (host_start(offset) != offset || host_start(start) != start) return st::MAPPED_ALIGNMENT;
    if (type & MEM_REPLACE_PLACEHOLDER) {
        type &= ~MEM_REPLACE_PLACEHOLDER;
        if (!placeholder_at(start, len)) return st::CONFLICTING_ADDRESSES;
        if (mmap(reinterpret_cast<void*>(start), host_end(len), host_prot(prot), flags | MAP_FIXED, fd, offset) == MAP_FAILED)
            return to_placeholder(start, len), st::NO_MEMORY;
    } else if (start) {
        if (start & (kAllocationGranularity - 1)) return st::MAPPED_ALIGNMENT;
        if (!range_free(start, len)) return st::CONFLICTING_ADDRESSES;
        if (map_at(start, host_end(len), host_prot(prot), flags, fd, offset) == MAP_FAILED)
            return st::CONFLICTING_ADDRESSES;
    } else {
        u64 lim = zero_bits_limit(zero_bits, limit_ - kAllocationGranularity);
        // An x64 program has its DLLs far from what it allocates, as on Windows. x64 compilers first try addresses of 32 bits
        // relative to the code. .NET's gives that up for good when it fails once, which is to be early: that it fails first
        // in a dynamic method, late, makes .NET crash when the method is freed.
        u64 low = ec_view() && type == MEM_IMAGE && !zero_bits ? 0x3000000000 : 0;
        if (g_wow_up && !zero_bits) {  // as in allocate(); the DLLs of ARM64 code are above
            low = type == MEM_IMAGE ? 1ull << 32 : 1ull << 31;
            if (type != MEM_IMAGE) lim = 1ull << 32;
        }
        for (int tries = 0;; ++tries) {
            start = find_free(len, low, lim, 0, from_top);
            if (!start && low) start = find_free(len, low = 0, lim = std::max(lim, zero_bits_limit(zero_bits, limit_ - kAllocationGranularity)), 0, false);
            if (!start) return st::NO_MEMORY;
            if (map_at(start, host_end(len), host_prot(prot), flags, fd, offset) != MAP_FAILED) break;
            if (tries > 8) return st::NO_MEMORY;
            avoid(start, len);
        }
    }
    len -= behind;
    regions_[start] = Region{start + len, start, prot, MEM_COMMIT, prot, type, shared && fd >= 0};
    allocs_[start] = Alloc{len, type, std::move(section), offset, false, behind};
    if (behind) regions_[start + len] = Region{start + len + behind, start + len, PAGE_NOACCESS, MEM_RESERVE, 0, MEM_PRIVATE};
    if (committed && committed < len) {
        if (!set_access(start + committed, start + len, -1)) {
            unmap_view(start);
            return st::NO_MEMORY;
        }
        apply(start + committed, start + len, MEM_RESERVE, 0);
        regions_.at(start + committed).extendible = true;
    }
    base = start;
    return st::SUCCESS;
}

NTSTATUS AddressSpace::extend_section(Section& section, u64& size) {
    std::lock_guard lk(mu_);
    struct stat sb;
    if (fstat(section.fd, &sb) != 0) return errno_status(errno);
    if (size > static_cast<u64>(sb.st_size) && ftruncate(section.fd, size) != 0) return st::SECTION_NOT_EXTENDED;
    const u64 backed = std::max(static_cast<u64>(sb.st_size), size);
    section.size = std::max(section.size, size);
    size = section.size;

    // Growing the file alone leaves the reserved part of each view inaccessible on the host.
    // Only expose pages backed by the section, keeping the protection and sharing of each view.
    const u64 available = std::min(size, backed);
    for (const auto& [base, view] : allocs_) {
        if (view.section.get() != &section || view.offset >= available) continue;
        const u64 end = base + std::min(view.size, align_up(available - view.offset, kPage));
        for (auto it = regions_.lower_bound(base); it != regions_.end() && it->first < end; ++it) {
            const Region& r = it->second;
            if (!r.extendible) continue;
            const u64 first = it->first, last = std::min(r.end, end);
            if (!set_access(first, last, host_prot(r.alloc_prot))) return st::SECTION_NOT_EXTENDED;
            apply(first, last, MEM_COMMIT, r.alloc_prot);
        }
    }
    return st::SUCCESS;
}

void AddressSpace::drop_behind(u64 end, u64 size) {
    pieces_unmapped(host_end(end));
    if (host_end(end) < host_end(end + size)) munmap(gp<void>(host_end(end)), host_end(end + size) - host_end(end));
    regions_.erase(regions_.lower_bound(end), regions_.lower_bound(end + size));
    freed(end);
}

NTSTATUS AddressSpace::unmap_view(u64 base, bool leave_placeholder) {
    std::lock_guard lk(mu_);
    auto it = regions_.upper_bound(base);
    if (it == regions_.begin()) return st::NOT_MAPPED_VIEW;
    --it;
    if (it->second.end <= base) return st::NOT_MAPPED_VIEW;
    u64 ab = it->second.alloc_base;
    auto a = allocs_.find(ab);
    if (a == allocs_.end() || a->second.type == MEM_PRIVATE) return st::NOT_MAPPED_VIEW;
    if (a->second.behind) drop_behind(ab + a->second.size, a->second.behind);
    if (leave_placeholder) return to_placeholder(ab, a->second.size), st::SUCCESS;
    munmap(reinterpret_cast<void*>(ab), host_end(a->second.size));
    regions_.erase(regions_.lower_bound(ab), regions_.lower_bound(ab + a->second.size));
    freed(ab);
    ec_mark(ab, a->second.size, false);
    allocs_.erase(a);
    return st::SUCCESS;
}

std::shared_ptr<Section> AddressSpace::section_at(u64 addr) {
    std::lock_guard lk(mu_);
    auto it = regions_.upper_bound(addr);
    if (it == regions_.begin()) return nullptr;
    --it;
    if (it->second.end <= addr) return nullptr;
    auto a = allocs_.find(it->second.alloc_base);
    return a == allocs_.end() ? nullptr : a->second.section;
}

std::vector<std::shared_ptr<Section>> AddressSpace::sections() {
    std::lock_guard lk(mu_);
    std::vector<std::shared_ptr<Section>> out;
    for (auto& [base, a] : allocs_)
        if (a.section) out.push_back(a.section);
    return out;
}

static bool access_ok(u32 prot, bool write) {
    switch (prot & 0xFF) {
        case PAGE_READONLY:
        case PAGE_EXECUTE:
        case PAGE_EXECUTE_READ: return !write;
        case PAGE_READWRITE:
        case PAGE_WRITECOPY:
        case PAGE_EXECUTE_READWRITE:
        case PAGE_EXECUTE_WRITECOPY: return true;
    }
    return false;
}


bool AddressSpace::accessible(u64 addr, u64 len, bool write) {
    const u64 end = addr + (len ? len : 1);
    if (end < addr) return false;
    u64 guard = 0;
    {
        std::lock_guard lk(mu_);
        auto it = regions_.upper_bound(addr);
        if (it == regions_.begin()) return false;
        --it;
        for (u64 cur = addr; cur < end && !guard;) {
            if (it == regions_.end() || it->first > cur || it->second.end <= cur) return false;
            if (it->second.state != MEM_COMMIT) return false;
            if (it->second.prot & PAGE_GUARD) guard = cur;
            else if (!access_ok(it->second.prot, write)) return false;
            cur = it->second.end;
            ++it;
        }
    }
    // What a program gives to the kernel can be on a part of its stack that it has not been to yet.
    return !guard || (grow_stack(guard) != StackGrowth::None && accessible(addr, len, write));
}

// A clean page is not writable, so that a write to it is stopped.
bool AddressSpace::protect_page(u64 page, int host, bool clean) {
    if (clean && host_page() != kPage) {
        const u64 group = host_start(page);
        const int effective = page_access(group, 0, 0, 0);
        return effective >= 0 && !mprotect(gp<void>(group), host_page(), effective & ~PROT_WRITE);
    }
    return set_access(page, page + kPage, clean ? host & ~PROT_WRITE : host);
}

void AddressSpace::mark(u64 start, u64 size, bool clean) {
    std::lock_guard lk(mu_);
    const u64 end = align_up(start + size, kPage);
    for (u64 page = align_down(start, kPage); page < end; page += kPage) {
        auto it = regions_.upper_bound(page);
        if (it == regions_.begin() || (--it)->second.end <= page || it->second.state != MEM_COMMIT) continue;
        const int host = host_prot(it->second.prot);
        if (!(host & PROT_WRITE) || !(host & PROT_EXEC)) continue;
        if (clean ? !clean_.insert(page).second : !clean_.erase(page)) continue;
        if (!protect_page(page, host, clean)) {
            if (clean) clean_.erase(page);
            else clean_.insert(page);
        }
    }
    cleans_ = clean_.size();
}

bool AddressSpace::clean(u64 addr) {
    if (!cleans_) return false;
    std::lock_guard lk(mu_);
    return clean_.count(align_down(addr, kPage)) != 0;
}

std::vector<u64> AddressSpace::open_clean(u64 addr, u64 len) {
    std::vector<u64> pages;
    if (!cleans_ || !len) return pages;
    std::lock_guard lk(mu_);
    for (auto it = clean_.lower_bound(host_start(addr)); it != clean_.end() && *it < host_end(addr + len); ++it) pages.push_back(*it);
    for (u64 p : pages) mark(p, kPage, false);
    return pages;
}

bool AddressSpace::allowed_since(u64 addr, int access) {
    std::lock_guard lk(mu_);
    const u64 page = align_down(addr, kPage);
    auto it = regions_.upper_bound(page);
    if (it == regions_.begin() || (--it)->second.end <= page || it->second.state != MEM_COMMIT) return false;
    int host = host_prot(it->second.prot);
    if (it->second.image_cow && !it->second.image_cow_written && ((it->second.prot & 0xFF) == PAGE_WRITECOPY || (it->second.prot & 0xFF) == PAGE_READWRITE) && !(it->second.prot & PAGE_GUARD)) {
        if (access == PROT_WRITE) {
            const u32 prot = (it->second.prot & ~0xFFu) | PAGE_READWRITE;
            if (!protect_page(page, host, false)) return false;
            apply(page, page + kPage, MEM_COMMIT, prot);
            regions_.at(page).image_cow_written = true;
            return true;
        }
        host &= ~PROT_WRITE;
    }
    // Set once more, so that it cannot be stopped here for ever.
    return host & access && protect_page(page, host, clean_.count(page));
}

bool AddressSpace::open_image_cow(u64 addr, u64 len) {
    if (!has_image_cow_ || !len || addr > ~0ull - len || addr + len > ~0ull - (kPage - 1)) return false;
    bool opened = false;
    const u64 start = align_down(addr, kPage), end = align_up(addr + len, kPage);
    std::lock_guard lk(mu_);
    for (u64 page = start; page < end;) {
        auto it = regions_.upper_bound(page);
        if (it == regions_.begin() || std::prev(it)->second.end <= page) {
            if (it == regions_.end()) break;
            page = it->first;
            continue;
        }
        --it;
        const u64 next = std::min(end, it->second.end);
        if (it->second.state == MEM_COMMIT && it->second.image_cow && !it->second.image_cow_written &&
            ((it->second.prot & 0xFF) == PAGE_WRITECOPY || (it->second.prot & 0xFF) == PAGE_READWRITE) &&
            !(it->second.prot & PAGE_GUARD)) {
            const u32 prot = (it->second.prot & ~0xFFu) | PAGE_READWRITE;
            if (set_access(page, next, host_prot(prot))) {
                apply(page, next, MEM_COMMIT, prot);
                regions_.at(page).image_cow_written = true;
                opened = true;
            }
        }
        page = next;
    }
    return opened;
}

bool AddressSpace::clear_guard(u64 addr) {
    std::lock_guard lk(mu_);
    u64 page = align_down(addr, kPage);
    auto it = regions_.upper_bound(page);
    if (it == regions_.begin()) return false;
    --it;
    if (it->second.end <= page || it->second.state != MEM_COMMIT || !(it->second.prot & PAGE_GUARD)) return false;
    u32 prot = it->second.prot & ~PAGE_GUARD;
    int host = host_prot(prot);
    if (it->second.image_cow && !it->second.image_cow_written && ((prot & 0xFF) == PAGE_WRITECOPY || (prot & 0xFF) == PAGE_READWRITE)) host &= ~PROT_WRITE;
    u64 from = page, to = page + kPage;
    auto same = [&](u64 at) {
        const Region* r = region_at(at, it->second.alloc_base);
        return r && r->state == MEM_COMMIT && r->prot == it->second.prot;
    };
    while (from > host_start(page) && same(from - kPage)) from -= kPage;
    while (to < host_end(page + kPage) && same(to)) to += kPage;
    if (!set_access(from, to, host)) return false;
    apply(from, to, MEM_COMMIT, prot);
    return true;
}

}  // namespace pn
