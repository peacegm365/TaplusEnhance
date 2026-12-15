// Included in home_native.cpp after readMemory. Both libraries can be mapped
// from the same APK, so each search is bounded by one ELF's own PT_LOADs.
#pragma once

struct HomeImage {
    uintptr_t base;
    std::vector<Elf64_Phdr> headers;

    bool open(const Elf64_Ehdr &elf) {
        if (elf.e_ident[EI_CLASS] != ELFCLASS64 || elf.e_ident[EI_DATA] != ELFDATA2LSB ||
            elf.e_type != ET_DYN || elf.e_phentsize != sizeof(Elf64_Phdr) ||
            !elf.e_phnum || elf.e_phnum > 128 || elf.e_phoff > 65536) return false;
        headers.resize(elf.e_phnum);
        if (!readMemory(base + elf.e_phoff, headers.data(), headers.size() * sizeof(Elf64_Phdr))) return false;
        for (const auto &p : headers) {
            if (p.p_type != PT_LOAD) continue;
            if (p.p_filesz > p.p_memsz || p.p_vaddr > UINTPTR_MAX - base ||
                p.p_memsz > UINTPTR_MAX - base - p.p_vaddr) return false;
        }
        return true;
    }

    bool contains(uintptr_t address, size_t bytes, unsigned flags) const {
        for (const auto &p : headers) {
            if (p.p_type != PT_LOAD || (p.p_flags & flags) != flags || address < base + p.p_vaddr) continue;
            if (bytes <= p.p_filesz && address - base - p.p_vaddr <= p.p_filesz - bytes) return true;
        }
        return false;
    }

    // A failed read of a valid file-backed address must not become a cached
    // miss, even when it happens while matching a Rust string literal.
    mutable bool readFailed = false;
    bool read(uintptr_t va, void *out, size_t bytes) const {
        if (va > UINTPTR_MAX - base || !contains(base + va, bytes, PF_R)) return false;
        if (readMemory(base + va, out, bytes)) return true;
        readFailed = true;
        return false;
    }

    template<size_t N>
    bool literal(uintptr_t pc, const uint32_t *ins, unsigned reg, const char (&text)[N]) const {
        // ADRP Xn, page followed by ADD Xn, Xn, #lo12. Rust string slices have no NUL.
        if ((ins[0] & 0x9f00001f) != (0x90000000 | reg) ||
            (ins[1] & 0xffc003ff) != (0x91000000 | reg << 5 | reg)) return false;
        uint32_t pages = ((ins[0] >> 5 & 0x7ffff) << 2) | (ins[0] >> 29 & 3);
        const auto address = (pc & ~uintptr_t(4095)) + (int32_t(pages << 11) >> 11) * 4096LL + (ins[1] >> 10 & 4095);
        char data[N - 1];
        return read(address - base, data, sizeof(data)) && !memcmp(data, text, sizeof(data));
    }
};

// Resolve direct calls within a snapshot of the owning executable segment.
// Keep instruction offsets relative to their caller, including across split VMAs.
struct HomeCode {
    uintptr_t begin;
    std::vector<uint32_t> words;

    const uint32_t *at(uintptr_t address, size_t bytes) const {
        const size_t length = words.size() * 4;
        if (address < begin || (address & 3) || bytes > length || address - begin > length - bytes) return nullptr;
        return words.data() + (address - begin) / 4;
    }
    uintptr_t call(uintptr_t pc) const {
        const auto *op = at(pc, 4);
        if (!op || (*op >> 26) != 0x25) return 0; // BL imm26
        const uintptr_t target = pc + (int32_t(*op << 6) >> 4);
        return at(target, 4) ? target : 0;
    }
    // ADD Xn, PP, #hi12, LSL #12 followed by LDR Xn, [Xn, #lo].
    uint32_t pool(uintptr_t pc, unsigned reg) const {
        const auto *w = at(pc, 8);
        if (!w || (w[0] & 0xffc003ff) != (0x91400360 | reg) ||
            (w[1] & 0xffc003ff) != (0xf9400000 | reg << 5 | reg)) return 0;
        return ((w[0] >> 10 & 4095) << 12) + ((w[1] >> 10 & 4095) << 3);
    }
    bool starts(uintptr_t pc, std::initializer_list<uint32_t> pattern) const {
        const size_t size = pattern.size() * 4;
        const auto *body = at(pc, size);
        return body && !memcmp(body, pattern.begin(), size);
    }
};

struct HoldTiming {
    uintptr_t reset = 0, fallback = 0, move = 0, idle = 0;
    size_t delayOffset = 0;
};
struct HomeGestures {
    uintptr_t load = 0, resource = 0, side = 0, press = 0;
    uintptr_t settings = 0, runtime = 0, alloc = 0, dealloc = 0, grow = 0;
    uintptr_t runtimeState = 0;
    HoldTiming timing{};
};

// _getFunctionKey compares five actions with the same String.== routine. The
// second and third share a result. Read the first action from the host's PP.
uint32_t voicePoolOffset(const HomeCode &code, uintptr_t pc) {
    const auto *w = code.at(pc, 0xfc);
    if (!w || !code.starts(pc, {0xa9bf79fd, 0xaa0f03fd, 0xd10081ef, 0xf81f83a1, 0xd2800021}) ||
        !code.call(pc + 0x14) || w[6] != 0xaa0003e1 || w[7] != 0xf85f83a0 || w[12] != 0xa90041e0) return 0;
    const auto equals = code.call(pc + 0x34);
    if (!equals) return 0;
    auto pool = [&](size_t i, unsigned reg) { return code.pool(pc + i * 4, reg); };
    for (size_t i = 13; i <= 57; i += 11) {
        if (code.call(pc + i * 4) != equals || (w[i+1] & 0xfff8001f) != 0x37200000 ||
            (i != 13 && (!pool(i-4, 16) || w[i-1] != 0xa90041fe))) return 0;
        if (i < 57 && (!pool(i+2, 0) || w[i+6] != 0xd65f03c0)) return 0;
    }
    return pool(26, 0) == pool(37, 0) ? pool(10, 16) : 0;
}

// Recognize the four entry points by their argument setup and actual inputs.
// Follow calls for helpers whose prologues also occur in unrelated Rust crates.
bool matchGesture(const HomeImage &image, const HomeCode &code, uintptr_t pc, HomeGestures &g) {
    const auto *w = code.at(pc, 4);
    switch (*w) {
    case 0xd10243ff: { // read_nav_long_press_voice_assistant
        if (!code.at(pc, 0x178) || !code.starts(pc + 4, {0xa9077bfd, 0xf90043f3, 0x9101c3fd}) ||
            !code.starts(pc + 0x18, {0x910003e0, 0x52800021, 0x52800183}) ||
            !image.literal(pc + 0x10, w + 4, 2, "NavLongPress")) break;
        const auto settings = code.call(pc + 0x24);
        if (!code.starts(settings, {0xd10143ff, 0xa9017bfd, 0xa9025ff8, 0xa90357f6, 0xa9044ff4,
                                   0x910043fd, 0xaa0303f3, 0xaa0203f5})) break;
        const auto runtime = code.call(settings + 0x28);
        if (!code.starts(runtime, {0xa9be7bfd, 0xf9000bf3, 0x910003fd}) ||
            !code.starts(runtime + 0x14, {0x88dffd08})) break;
        const auto drop = code.call(pc + 0x164);
        if (!code.starts(drop, {0xd10043ff, 0xb40000a0, 0x52800028, 0xf90007e8, 0x910003e8,
                               0x14000002, 0x910023e8, 0xf9000100})) break;
        if (g.press) return false;
        g.press = pc; g.settings = settings; g.runtime = runtime; g.dealloc = drop;
        // get_global_runtime panics before its OnceLock is initialized.
        const auto *op = code.at(runtime + 12, 8);
        if ((op[0] & 0x9f00001f) == 0x90000008 && (op[1] & 0xffc003ff) == 0x91000108) {
            const auto pages = ((op[0] >> 5 & 0x7ffff) << 2) | (op[0] >> 29 & 3);
            const auto state = ((runtime + 12) & ~uintptr_t(4095)) + (int32_t(pages << 11) >> 11) * 4096LL + (op[1] >> 10 & 4095);
            for (const auto &p : image.headers) {
                if (p.p_type == PT_LOAD && (p.p_flags & PF_W) && !(state & 3) && p.p_memsz >= 4 &&
                    state >= image.base + p.p_vaddr && state - image.base - p.p_vaddr <= p.p_memsz - 4)
                    g.runtimeState = state;
            }
        }
        break;
    }
    case 0xd10283ff: // SideSlideHoldAction::read_from_settings
        if (!code.at(pc, 0x25c) || !code.starts(pc + 4, {0xa9077bfd, 0xf90043f5, 0xa9094ff4, 0x9101c3fd}) ||
            !code.starts(pc + 0x44, {0x910003e0, 0xaa1303e1, 0x528001a3}) ||
            !image.literal(pc + 0x3c, w + 15, 2, "SideSlideHold")) break;
        if (g.side) return false;
        g.side = pc;
        break;
    case 0xd104c3ff: { // resource_util::get_string
        if (!code.at(pc, 0x15c) || !code.starts(pc + 4, {0xa90e7bfd, 0xf9007bfc, 0xa9105ff8, 0xa91157f6,
                                                       0xa9124ff4, 0x910383fd, 0xaa0103f6}) ||
            !image.literal(pc + 0x28, w + 10, 8, "string")) break;
        const auto alloc = code.call(pc + 0x120);
        if (!code.starts(alloc, {0xf100403f, 0xaa0003e2, 0x540000a8, 0xeb02003f, 0x54000068, 0xaa0203e0}) ||
            code.call(pc + 0x158) != alloc) break;
        if (g.resource) return false;
        g.resource = pc; g.alloc = alloc;
        break;
    }
    case 0xa9ba7bfd: { // load_app_config
        if (!code.at(pc, 0xae8) || !code.starts(pc + 4, {0xa9016ffc, 0xa90267fa, 0xa9035ff8, 0xa90457f6,
                                                       0xa9054ff4, 0x910003fd, 0xd10a83ff}) ||
            !image.literal(pc + 0xe4, w + 57, 2, "entity_config")) break;
        // The copy on either side of grow_one and its allocation stride must agree.
        constexpr uint32_t itemSize = 0x52800000 | (sizeof(ConfigItem) << 5);
        const auto grow = code.call(pc + 0xac4);
        if (w[0xaac/4] != (itemSize | 2) || w[0xad0/4] != (itemSize | 9) || w[0xae0/4] != (itemSize | 2) ||
            !code.starts(grow, {0xa9bf7bfd, 0x910003fd, 0xf9400001, 0x52800022, 0x52800103, itemSize | 4})) break;
        if (g.load) return false;
        g.load = pc; g.grow = grow;
        break;
    }
    }
    return true;
}

// Rust uses separate low-speed and stationary checks. Link both sidebar
// comparisons to the fallback used by IntentBallPauseDetector::reset.
HoldTiming holdTiming(const HomeCode &code, uintptr_t side) {
    HoldTiming t;
    uintptr_t moveFallback = 0, idleFallback = 0;
    for (size_t i = 0; i < code.words.size(); ++i) {
        const uintptr_t pc = code.begin + 4 * i;
        if (code.words[i] == 0xa9be7bfd && code.call(pc + 0x48) == side &&
            code.starts(pc + 0x60, {0xa9414ff4, 0xa8c27bfd, 0xd65f03c0})) {
            size_t offset = 0;
            if (code.starts(pc + 0x28, {0x52800648, 0x3901301f, 0x3901381f, 0xf9001808}) &&
                code.starts(pc + 0x5c, {0xf9001e60})) offset = 48;
            if (code.starts(pc + 0x28, {0x52800648, 0x3901501f, 0x3901581f, 0xf9001c08}) &&
                code.starts(pc + 0x5c, {0xf9002260})) offset = 56;
            if (!offset) continue;
            if (t.reset) return {};
            t.reset = pc;
            t.delayOffset = offset;
            t.fallback = code.call(pc + 0x58);
        }
        if (code.words[i] != 0x52807d08 || !code.starts(pc, {0x52807d08, 0x529bd069, 0x9b087c08,
                0x72a86369, 0x9ba97c29, 0x8b49c908, 0xf100c51f})) continue;
        // The spill and the B.LS condition are part of the hook ABI. Follow the
        // branch instead of encoding a particular compiler's block distances.
        const auto *spill = code.at(pc + 28, 8);
        if (!spill || (spill[1] & 0xff00001f) != 0x54000009) continue;
        const auto branch = pc + 32 + (int32_t(spill[1] << 8) >> 13) * 4;
        const bool wide = spill[0] == 0xf81d03a8;
        if ((wide || spill[0] == 0xf9000fa8) &&
            code.starts(pc + 36, {wide ? 0xf94072e8u : 0xf94026e8u, 0x9100b508, 0x08dffd08}) &&
            code.starts(branch, {wide ? 0x1e2b2140u : 0x1e2a2120u, 0x540000ab,
                                 wide ? 0xf94072e8u : 0xf94026e8u, 0x9100b508, 0x08dffd08})) {
            if (t.move) return {};
            t.move = pc;
        }
        const bool idle = spill[0] == 0xf90083e8 && code.starts(branch, {0x1e220320, 0x52a86fe8, 0x1e270101}) &&
            code.starts(pc - 0x48, {0xeb13001f, 0xf94063f3, 0x1a9f87e8});
        if (idle || (spill[0] == 0xf9007be8 && code.starts(branch, {0x1e220380, 0x52a86fe8, 0x1e270101}) &&
                     code.starts(pc - 0x4c, {0xeb13001f, 0xf9405bf3, 0xb940a3e9, 0x1a9f87e8}))) {
            if (t.idle) return {};
            t.idle = pc;
            idleFallback = code.call(pc - (idle ? 0x4c : 0x50));
        }
    }
    // The moving path reads the side action, caches its enum and calls the
    // same duration fallback as reset and the stationary path.
    if (t.move && t.fallback) {
        for (auto call = t.move + 0x30; call < t.move + 0x900; call += 4) {
            if (code.call(call) != t.fallback || code.call(call - 16) != side ||
                !code.starts(call - 12, {0x12001c00, 0x11000408}) || !code.starts(call + 4, {0xeb1a001f})) continue;
            if (moveFallback) return {};
            moveFallback = t.fallback;
        }
    }
    if (!t.reset || !t.move || !t.idle || !t.fallback ||
        !code.starts(t.fallback, {0x72001c08, 0x540003c0, 0x7100051f, 0x54000061, 0x52803840, 0xd65f03c0}) ||
        moveFallback != t.fallback || idleFallback != t.fallback ||
        !code.call(t.move - 4) || code.call(t.move - 4) != code.call(t.idle - 4)) return {};
    return t;
}

// Decode the class and allocation size from the builder's Dart allocation stub.
// A popup option occupies 32 bytes, an Obx row 16. Both are pointer objects.
uint32_t delayClass(const HomeCode &code, uintptr_t stub, uint32_t bytes) {
    const auto *w = code.at(stub, 12);
    if (!w || (w[0] & 0xffe0001f) != 0xd2800002 || (w[1] & 0xffe0001f) != 0xf2a00002 ||
        (w[2] >> 26) != 5) return 0;
    const auto tags = (w[0] >> 5 & 0xffff) | ((w[1] >> 5 & 0xffff) << 16);
    return (tags & 0xfff) == ((bytes << 4) | 0x1c) ? tags >> 12 : 0;
}

// The two builders have different frames. Match the list append and the five
// captured variables, then follow their map and widget allocations. The closure
// pool entries must also link the popup and its async selection handler.
DelayTargets delayTargets(const HomeCode &code) {
    DelayTargets result{};
    std::vector<uintptr_t> selections;
    for (size_t i = 0; i < code.words.size(); ++i) {
        const uintptr_t pc = code.begin + i * 4;
        if (code.words[i] == 0xf85e03a3 && code.starts(pc + 4, {0xf85ff060, 0xd34c7c00}) &&
            code.pool(pc + 12, 16) && code.starts(pc + 20, {0xa9000df0, 0xaa0003fe, 0xf87e7abe})) {
            selections.push_back(pc);
        }
        if (code.words[i] != 0xaa0203e0 || !code.starts(pc + 4, {0xaa1d03ef, 0xa8c179fd, 0xd65f03c0}) ||
            !code.pool(pc + 16, 9) || !code.call(pc + 24) || !code.starts(pc + 28, {0xa9bf79fd, 0xaa0f03fd}) ||
            code.call(pc - DELAY_LIST_BACK - 4) != pc + 28 ||
            !code.starts(pc - DELAY_LIST_BACK, {0xaa0003e3, 0xf81f83a3, 0x6b16007f})) continue;
        const bool full = code.starts(pc + 36, {0xd101a1ef, 0xf81f83a1, 0xf81f03a2, 0xd28000a1});
        if (!full && !code.starts(pc + 36, {0xd101e1ef, 0xaa0103e0, 0xf81f83a1, 0xaa0203e1, 0xf81f03a2, 0xd28000a1})) continue;
        const auto map = pc + (full ? 0x15c : 0x124);
        const auto option = code.call(pc + (full ? 0x39c : 0x298));
        const auto row = pc + (full ? 0x640 : 0x504);
        if (!code.starts(map + 8, {0xf940535e, 0xa90041fe}) || !code.pool(map, 16) || !code.call(map + 16) ||
            !option || option != code.call(pc + (full ? 0x52c : 0x3fc)) ||
            !code.starts(row + 4, {0xf85e83a2}) || !code.pool(row + 8, 1) || !code.call(row + 20) ||
            !code.starts(row + 24, {0xaa0003e1, 0xf85f83a0, 0xb800b001, 0xaa1d03ef, 0xa8c179fd, 0xd65f03c0})) continue;
        if (result[DELAY_NAV_LIST + full]) return {};
        result[DELAY_NAV_LIST + full] = pc;
    }
    uintptr_t rowStub = 0, optionStub = 0, lookup = 0;
    uint32_t key = 0, completion = 0;
    for (int mode = 0; mode < 2; ++mode) {
        const auto list = result[DELAY_NAV_LIST + mode];
        if (!list) return {};
        const auto row = list + (mode ? 0x640 : 0x504);
        const auto option = code.call(list + (mode ? 0x39c : 0x298));
        const auto map = list + (mode ? 0x15c : 0x124);
        const auto empty = list - (mode ? 0x340 : 0x2e0);
        const auto *load = code.at(empty, 4);
        if (!load || (*load & 0xffc003ff) != 0xf9400360 || !code.starts(empty - 4, {0x372000a0}) ||
            !code.starts(empty + 4, {0xaa1d03ef, 0xa8c179fd, 0xd65f03c0})) return {};
        const auto emptyPool = (*load >> 10 & 4095) * 8;
        const auto sideKey = code.pool(list + (mode ? 0x564 : 0x42c), 2);
        const auto closure = code.pool(row + 8, 1);
        if (!sideKey || !emptyPool || !code.call(row)) return {};
        if (mode && (rowStub != code.call(row) || optionStub != option || key != sideKey ||
                     result[DELAY_EMPTY_POOL] != emptyPool || result[DELAY_MAP_FACTORY] != code.call(map + 16) ||
                     result[DELAY_MAP_POOL] != code.pool(map, 16))) return {};
        rowStub = code.call(row);
        optionStub = option;
        key = sideKey;
        result[DELAY_EMPTY_POOL] = emptyPool;
        result[DELAY_MAP_FACTORY] = code.call(map + 16);
        result[DELAY_MAP_POOL] = code.pool(map, 16);

        // RxMap lookup and the two proven register/spill layouts in home_dart.S.
        auto &popup = result[DELAY_NAV_POPUP + mode];
        for (auto pc = row + 32; pc < list + 0x1200; pc += 4) {
            if (code.pool(pc - 0x80, 16) != closure + 8 || code.pool(pc - 0x74, 16) != sideKey ||
                !code.starts(pc - 12, {0xf85e03b0, 0xf90001f0}) || !code.call(pc - 4)) continue;
            if (!code.starts(pc, {0xaa0003e3, 0xf85f83a0, 0xf81d03a3, 0xb8417004, 0x8b1c8084, 0xf81d83a4, 0xb841b006, 0x8b1c80c6}) &&
                !code.starts(pc, {0xaa0003e1, 0xf85f83a0, 0xf81d03a1, 0xb8417002, 0x8b1c8042, 0xf81d83a2, 0xb841b003, 0x8b1c8063})) continue;
            if (popup || (mode && lookup != code.call(pc - 4))) return {};
            popup = pc;
            lookup = code.call(pc - 4);
        }
        if (!popup) return {};
        auto &select = result[DELAY_NAV_SELECT + mode];
        for (auto pc : selections) {
            if (code.pool(pc + 0x7c, 3) != closure + 24 ||
                !code.starts(pc + 0x1c4, {0xf85c83a0, 0xb840f001, 0x8b1c8021, mode ? 0xb841b020u : 0xb8417020u,
                                         0x8b1c8000, 0xf9402370, 0x6b10001f, 0x54000a20, 0xb8423001, 0x8b1c8021})) continue;
            const auto *done = code.at(pc + DELAY_REJECTED, 4);
            const auto refresh = code.call(pc + DELAY_REJECTED - 4);
            if (!done || (*done & 0xffc003ff) != 0xf9400361 || !code.starts(pc + DELAY_ACCEPTED, {*done}) ||
                !code.call(pc + DELAY_ACCEPTED + 4) || !code.call(pc + DELAY_REJECTED + 4) || !refresh) continue;
            if (select || (mode && (completion != *done || result[DELAY_REFRESH] != refresh ||
                                    result[DELAY_ACTION_POOL] != code.pool(pc + 12, 16)))) return {};
            select = pc;
            completion = *done;
            result[DELAY_REFRESH] = refresh;
            result[DELAY_ACTION_POOL] = code.pool(pc + 12, 16);
        }
        if (!select) return {};
    }
    result[DELAY_ROW_CLASS] = delayClass(code, rowStub, 16);
    result[DELAY_OPTION_CLASS] = delayClass(code, optionStub, 32);
    if (!result[DELAY_ROW_CLASS] || !result[DELAY_OPTION_CLASS]) return {};
    return result;
}

struct HomeDispatch {
    uintptr_t entry = 0;
    uint32_t voice = 0;
    DelayTargets delay{};
};

// Require the same Global getter, resolver constructor, string destructor and
// resource provider on the independent paths that use each of them.
bool linkedGestures(const HomeCode &code, const HomeGestures &g) {
    if (!g.side || !g.press || !g.resource || !g.load) return false;
    auto sameCall = [&](uintptr_t a, uintptr_t b) {
        const auto target = code.call(a);
        return target && target == code.call(b);
    };
    return sameCall(g.side + 0x50, g.settings + 0x70) &&
        sameCall(g.side + 0x34, g.settings + 0x38) &&
        sameCall(g.load + 0x48, g.resource + 0x48) &&
        code.call(g.side + 0x258) == g.dealloc && code.call(g.load + 0x254) == g.dealloc;
}

// The loader can split a single executable PT_LOAD into many adjacent maps.
// An incomplete mapping is retryable. Only cache misses after a full read.
bool scanHome(const HomeImage &image, const std::string &path, const std::vector<Range> &maps,
              HomeGestures *rust, HomeDispatch *dart) {
    bool linked = false, uniqueRust = true, uniqueDart = true;
    for (const auto &p : image.headers) {
        if (p.p_type != PT_LOAD || !(p.p_flags & PF_X) || !p.p_filesz) continue;
        if ((p.p_flags & PF_W) || (p.p_vaddr & 3) || p.p_filesz > 64 * 1024 * 1024) return false;
        const uintptr_t begin = image.base + p.p_vaddr, end = begin + p.p_filesz;
        uintptr_t cursor = begin;
        for (const auto &r : maps) {
            if (r.end <= cursor) continue;
            if (r.begin > cursor || !r.executable || r.image != path) break;
            cursor = r.end;
            if (cursor >= end) break;
        }
        if (cursor < end) return false;
        HomeCode code{begin, std::vector<uint32_t>(p.p_filesz / 4)};
        if (!readMemory(begin, code.words.data(), code.words.size() * 4)) return false;
        for (size_t i = 0; i < code.words.size(); ++i) {
            const auto pc = begin + i * 4;
            if (dart && uniqueDart && code.words[i] == 0xa9bf79fd) {
                if (auto voice = voicePoolOffset(code, pc)) {
                    if (dart->entry) uniqueDart = false;
                    else *dart = {pc, voice, delayTargets(code)};
                }
            }
            if (rust && uniqueRust && !matchGesture(image, code, pc, *rust)) uniqueRust = false;
        }
        if (rust && linkedGestures(code, *rust)) {
            linked = true;
            rust->timing = holdTiming(code, rust->side);
        }
    }
    if (rust && (!linked || !uniqueRust)) *rust = {};
    if (dart && !uniqueDart) *dart = {};
    return true;
}

// A missing or partially mapped dynamic table says nothing about the library.
// Only admit a Dart snapshot or an image importing both Settings writers.
struct SettingsSlots {
    uintptr_t global = 0, secure = 0;
    uintptr_t release = 0, create = 0, destroy = 0, call = 0;
    uintptr_t string = 0, integer = 0, drop = 0, dropString = 0;
};
constexpr char kDropString[] = "_RNvXsf_NtNtCs9Neji4M1weT_10abi_stable9std_types3vecINtNtB5_7private4RVechENtNtNtCskpDkvhUlXjy_4core3ops4drop4Drop4dropCsjcpX3O1wUWV_27hyper_os_foundation_private";
enum class HomeLibrary { Pending, Other, Dart, Launcher };
HomeLibrary identifyHome(const HomeImage &image, SettingsSlots &slots) {
    uintptr_t names = 0, symbols = 0, relocations = 0;
    size_t nameBytes = 0, bytes = 0;
    bool rela = false;
    for (const auto &p : image.headers) {
        if (p.p_type != PT_DYNAMIC) continue;
        if (!p.p_filesz || p.p_filesz > 65536 || p.p_filesz % sizeof(Elf64_Dyn)) return HomeLibrary::Other;
        std::vector<Elf64_Dyn> table(p.p_filesz / sizeof(Elf64_Dyn));
        if (!image.read(p.p_vaddr, table.data(), p.p_filesz)) return HomeLibrary::Pending;
        for (const auto &d : table) {
            if (d.d_tag == DT_NULL) break;
            switch (d.d_tag) {
            case DT_STRTAB: names = d.d_un.d_ptr; break;
            case DT_STRSZ: nameBytes = d.d_un.d_val; break;
            case DT_SYMTAB: symbols = d.d_un.d_ptr; break;
            case DT_JMPREL: relocations = d.d_un.d_ptr; break;
            case DT_PLTRELSZ: bytes = d.d_un.d_val; break;
            case DT_PLTREL: rela = d.d_un.d_val == DT_RELA; break;
            }
        }
    }
    if (!names || !symbols || !nameBytes) return HomeLibrary::Pending;
    if (nameBytes > 4 * 1024 * 1024) return HomeLibrary::Other;
    std::vector<char> strings(nameBytes);
    if (!image.read(names, strings.data(), nameBytes)) return HomeLibrary::Pending;
    constexpr char snapshot[] = "\0_kDartIsolateSnapshotInstructions";
    if (std::search(strings.begin(), strings.end(), snapshot, snapshot + sizeof(snapshot)) != strings.end())
        return HomeLibrary::Dart;
    if (!rela || !relocations || !bytes || bytes % sizeof(Elf64_Rela) || bytes > 1024 * 1024)
        return HomeLibrary::Other;
    std::vector<Elf64_Rela> entries(bytes / sizeof(Elf64_Rela));
    if (!image.read(relocations, entries.data(), bytes)) return HomeLibrary::Pending;
    for (const auto &rel : entries) {
        if (ELF64_R_TYPE(rel.r_info) != R_AARCH64_JUMP_SLOT) continue;
        Elf64_Sym sym{};
        const auto index = ELF64_R_SYM(rel.r_info);
        if (index > (UINTPTR_MAX - symbols) / sizeof(sym)) return HomeLibrary::Other;
        if (!image.read(symbols + index * sizeof(sym), &sym, sizeof(sym))) return HomeLibrary::Pending;
        if (sym.st_name >= nameBytes) return HomeLibrary::Other;
        const char *name = strings.data() + sym.st_name;
        if (!memchr(name, 0, nameBytes - sym.st_name)) return HomeLibrary::Other;
        uintptr_t *slot = nullptr;
        if (!strcmp(name, "settings_global_put_string")) slot = &slots.global;
        else if (!strcmp(name, "settings_secure_put_string")) slot = &slots.secure;
        else if (!strcmp(name, "Runtime_dec_strong")) slot = &slots.release;
        else if (!strcmp(name, "content_resolver_new")) slot = &slots.create;
        else if (!strcmp(name, "content_resolver_delete")) slot = &slots.destroy;
        else if (!strcmp(name, "content_resolver_operation_call")) slot = &slots.call;
        else if (!strcmp(name, "Bundle_get_string")) slot = &slots.string;
        else if (!strcmp(name, "Bundle_get_i32")) slot = &slots.integer;
        else if (!strcmp(name, "Bundle_drop")) slot = &slots.drop;
        else if (!strcmp(name, kDropString)) slot = &slots.dropString;
        if (!slot) continue;
        if (*slot || !rel.r_offset || rel.r_offset > UINTPTR_MAX - image.base ||
            !image.contains(image.base + rel.r_offset, sizeof(void *), PF_W)) return HomeLibrary::Other;
        *slot = rel.r_offset;
    }
    return slots.global && slots.secure && slots.global != slots.secure ? HomeLibrary::Launcher : HomeLibrary::Other;
}

void *settingTarget(const HomeImage &image, uintptr_t slot, const char *name) {
    void *address = nullptr;
    if (slot && !image.read(slot, &address, sizeof(address))) return nullptr;
    auto named = [name](void *p) {
        Dl_info info{};
        return p && dladdr(p, &info) && info.dli_sname && !strcmp(info.dli_sname, name);
    };
    if (named(address)) return address;
    address = dlsym(RTLD_DEFAULT, name);
    return named(address) ? address : nullptr;
}

// The Settings library owns the RVec destructor import. Its dependencies may
// be local to the launcher's linker namespace, just like the Bundle APIs.
void *settingStringDrop(void *writer) {
    Dl_info info{};
    Elf64_Ehdr header{};
    if (dladdr(writer, &info) && info.dli_fbase) {
        HomeImage system{reinterpret_cast<uintptr_t>(info.dli_fbase), {}};
        if (readMemory(system.base, &header, sizeof(header)) && system.open(header)) {
            SettingsSlots imports;
            identifyHome(system, imports);
            if (imports.dropString) return settingTarget(system, imports.dropString, kDropString);
        }
    }
    return dlsym(RTLD_DEFAULT, kDropString);
}
