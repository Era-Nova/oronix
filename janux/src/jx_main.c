/* Included by janux/janux.c (Unity Build).
 * Host segment discovery, VA limit detection, CLI argument parsing, and guest startup.
 */

static int is_valid_ro_writable(const char *s) {
    size_t len = non_root_path_len(s);
    if (!len) return 0;
    size_t i = 0;
    while (i < len) {
        while (i < len && s[i] == '/') i++;
        size_t start = i;
        while (i < len && s[i] != '/') i++;
        size_t clen = i - start;
        if (clen == 1 && s[start] == '.') return 0;
        if (clen == 2 && s[start] == '.' && s[start + 1] == '.') return 0;
    }
    return 1;
}

#if JANUX_ENABLE_BINFMT
static const char *add_binfmt_rule(const char *arg) {
    if (!arg) return "janux: missing --binfmt argument\n";
    uint16_t machine;
    const char *interp;
    if (c_strncmp(arg, "x86_64=", 7) == 0) {
        machine = EM_X86_64;
        interp = arg + 7;
    } else if (c_strncmp(arg, "i386=", 5) == 0) {
        machine = EM_386;
        interp = arg + 5;
    } else {
        return "janux: expected --binfmt x86_64=<interp> or i386=<interp>\n";
    }

    size_t len = c_strlen(interp);
    if (interp[0] == '/') {
        if (len < 2 || len >= PATH_MAX_LEN || interp[len - 1] == '/')
            return "janux: invalid --binfmt guest path\n";
    } else {
        if (!len || len > 255 || c_strcmp(interp, ".") == 0 || c_strcmp(interp, "..") == 0)
            return "janux: invalid --binfmt command name\n";
        for (size_t i = 0; i < len; i++) {
            if (interp[i] == '/') return "janux: invalid --binfmt command name\n";
        }
    }
    if (g_nbinfmt_rules >= MAX_BINFMT_RULES) return "janux: too many --binfmt rules\n";
    if (len + 1 > BINFMT_POOL_CAP - g_binfmt_used) return "janux: --binfmt string pool full\n";

    /* update_host_cmdline() overwrites the original argv after startup. */
    struct binfmt_rule *rule = &g_binfmt_rules[g_nbinfmt_rules++];
    rule->machine = machine;
    rule->interp_off = (uint16_t)g_binfmt_used;
    memcpy(g_binfmt_pool + g_binfmt_used, interp, len + 1);
    g_binfmt_used += len + 1;
    return NULL;
}
#endif

static void record_host_segs(unsigned long at_phdr, unsigned long at_phnum, unsigned long at_phent) {
    g_nhost_segs = 0;
    if (at_phdr && at_phnum > 0 && at_phnum <= 64 && at_phent == sizeof(Elf64_Phdr)) {
        const Elf64_Phdr *phdrs = (const Elf64_Phdr *)(uintptr_t)at_phdr;
        uintptr_t bias = 0;
        int has_bias = 0;
        for (unsigned long i = 0; i < at_phnum; i++) {
            if (phdrs[i].p_type == PT_PHDR) {
                bias = (uintptr_t)at_phdr - phdrs[i].p_vaddr;
                has_bias = 1;
                break;
            }
        }
        if (!has_bias) {
            for (unsigned long i = 0; i < at_phnum; i++) {
                if (phdrs[i].p_type == PT_LOAD) {
                    bias = (uintptr_t)__executable_start - phdrs[i].p_vaddr;
                    has_bias = 1;
                    break;
                }
            }
        }
        if (has_bias) {
            int overflow = 0;
            for (unsigned long i = 0; i < at_phnum; i++) {
                if (phdrs[i].p_type != PT_LOAD || phdrs[i].p_memsz == 0) continue;
                uintptr_t lo = page_down(bias + phdrs[i].p_vaddr);
                uintptr_t hi = page_up(bias + phdrs[i].p_vaddr + phdrs[i].p_memsz);
                if (hi <= lo) continue;
                if (g_nhost_segs >= MAX_HOST_SEGS) { overflow = 1; break; }
                g_host_segs[g_nhost_segs].lo = lo;
                g_host_segs[g_nhost_segs].hi = hi;
                g_nhost_segs++;
            }
            if (overflow) g_nhost_segs = 0;
        }
    }
    if (g_nhost_segs == 0) {
        g_host_segs[0].lo = page_down((uintptr_t)__executable_start);
        g_host_segs[0].hi = page_up((uintptr_t)_end);
        g_nhost_segs = 1;
    }
}

struct va_maps_ctx {
    uintptr_t max_hi;
};

static int detect_va_maps_cb(const struct jx_map_entry *e, void *ctx_ptr) {
    struct va_maps_ctx *ctx = (struct va_maps_ctx *)ctx_ptr;
    /* Ignore kernel-half special VMAs such as x86_64 [vsyscall] */
    if (e->hi < (1ULL << 57) && e->hi > ctx->max_hi) ctx->max_hi = e->hi;
    if (e->pathname[0] == '[' && e->pathname[1] == 'v' && g_nvdso_segs < MAX_VDSO_SEGS) {
        g_vdso_segs[g_nvdso_segs].lo = e->lo;
        g_vdso_segs[g_nvdso_segs].hi = e->hi;
        g_nvdso_segs++;
    }
    return 1;
}

static uintptr_t detect_va_limit(uintptr_t init_sp) {
    struct va_maps_ctx vctx = { .max_hi = init_sp };
    g_nvdso_segs = 0;
    char buf[512];
    char line[256];
    (void)jx_maps_iter(buf, sizeof(buf), line, sizeof(line), detect_va_maps_cb, &vctx);

    if (g_nvdso_segs == 0 && g_vdso_ehdr) {
        uintptr_t vlo = page_down((uintptr_t)g_vdso_ehdr);
        g_vdso_segs[0].lo = vlo;
        g_vdso_segs[0].hi = vlo + 2UL * g_page_size;
        g_nvdso_segs = 1;
    }

    uintptr_t lim = 1ULL << 39;
    while (lim < vctx.max_hi && lim < (1ULL << 56)) lim <<= 1;
    while (lim < (1ULL << 56)) {
        long p = sc6(__NR_mmap, (long)lim, (long)g_page_size, PROT_NONE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p < 0 && p > -4096) break;
        uintptr_t got = (uintptr_t)p;
        (void)sc2(__NR_munmap, p, (long)g_page_size);
        if (got < lim) break;
        lim <<= 1;
    }
#if defined(__x86_64__)
    if (lim > g_page_size) lim -= g_page_size;
#endif
    return lim;
}

static void probe_memfd_caps(void) {
    int fd = (int)sc2(__NR_memfd_create, (long)"jx-probe", K_MFD_CLOEXEC | K_MFD_ALLOW_SEALING);
    if (fd < 0) return;
    char p[40];
    fmt_proc_fd(p, fd);
    long ro = sc4(__NR_openat, AT_FDCWD, (long)p, O_RDONLY | O_CLOEXEC, 0);
    if (ro >= 0) (void)sc1(__NR_close, ro);
    long fw = sc3(__NR_fcntl, fd, K_F_ADD_SEALS, K_F_SEAL_FUTURE_WRITE);
    if (fw == 0) g_memfd_fw_support = 1;
    if (ro == -EACCES && fw < 0) g_memfd_need_nosys = 1;
    (void)sc1(__NR_close, fd);
}

void c_main(unsigned long *init_sp) {
    int argc = (int)init_sp[0];
    char **argv = (char **)(init_sp + 1);
    char **envp = argv + argc + 1;
    char **ep = envp;
    while (*ep) {
        const char *var = *ep++;
#if JANUX_ENABLE_TEST_HOOKS
        if (c_strcmp(var, "ORONIX_TEST_FORCE_EXECMOD_FALLBACK=1") == 0) g_test_force_execmod = 1;
#endif
        if (c_strncmp(var, "ORONIX_ALLOW_PTRACE_ATTACH=", 27) == 0) {
            int allow = (var[27] == '1' && var[28] == '\0');
            __atomic_store_n(&g_allow_ptrace_attach, allow, __ATOMIC_RELEASE);
        }
    }
    unsigned long *auxv = (unsigned long *)(ep + 1);
    unsigned long at_phdr = 0, at_phnum = 0, at_phent = 0;
    for (size_t i = 0; auxv[i] != AT_NULL; i += 2) {
        if (auxv[i] == AT_SYSINFO_EHDR) g_vdso_ehdr = auxv[i + 1];
        if (auxv[i] == AT_PAGESZ && auxv[i + 1] >= 4096) g_page_size = auxv[i + 1];
        if (auxv[i] == AT_HWCAP) { g_hwcap = auxv[i + 1]; g_has_hwcap = 1; }
        if (auxv[i] == AT_HWCAP2) { g_hwcap2 = auxv[i + 1]; g_has_hwcap2 = 1; }
        if (auxv[i] == AT_CLKTCK) { g_clktck = auxv[i + 1]; g_has_clktck = 1; }
        if (auxv[i] == AT_MINSIGSTKSZ) { g_minsigstksz = auxv[i + 1]; g_has_minsigstksz = 1; }
        if (auxv[i] == AT_PHDR) at_phdr = auxv[i + 1];
        if (auxv[i] == AT_PHNUM) at_phnum = auxv[i + 1];
        if (auxv[i] == AT_PHENT) at_phent = auxv[i + 1];
    }

    const char *try_cwd = NULL;
    const char *state_dir = NULL;
    int ro_root = 0;
    const char *ro_writables[MAX_RO_WRITABLES];
    int n_ro_writables = 0;
    int argi = 1;
    while (argi < argc && argv[argi][0] == '-') {
        if (c_strcmp(argv[argi], "--fake-root") == 0) {
            g_fake_root = 1;
            argi++;
        } else if (c_strcmp(argv[argi], "--try-cwd") == 0) {
            if (argi + 1 >= argc || argv[argi + 1][0] != '/' || c_strlen(argv[argi + 1]) >= PATH_MAX_LEN) {
                write_str(2, "janux: invalid --try-cwd guest directory\n");
                sc1(__NR_exit_group, 2);
            }
            try_cwd = argv[argi + 1];
            argi += 2;
        } else if (c_strcmp(argv[argi], "--state-dir") == 0) {
            if (argi + 1 >= argc || !non_root_path_len(argv[argi + 1])) {
                write_str(2, "janux: invalid --state-dir host directory\n");
                sc1(__NR_exit_group, 2);
            }
            state_dir = argv[argi + 1];
            argi += 2;
        } else if (c_strcmp(argv[argi], "--ro-root") == 0) {
            ro_root = 1;
            argi++;
        } else if (c_strcmp(argv[argi], "-w") == 0) {
            if (argi + 1 >= argc || !is_valid_ro_writable(argv[argi + 1])) {
                write_str(2, "janux: invalid -w guest path\n");
                sc1(__NR_exit_group, 2);
            }
            if (n_ro_writables >= MAX_RO_WRITABLES) {
                die("too many -w writable paths (max 128)", 0);
            }
            ro_writables[n_ro_writables++] = argv[argi + 1];
            argi += 2;
        } else if (c_strcmp(argv[argi], "-b") == 0) {
            if (argi + 1 >= argc) {
                write_str(2, "janux: missing -b bind argument\n");
                sc1(__NR_exit_group, 2);
            }
            add_bind_mount(argv[argi + 1]);
            argi += 2;
        } else if (c_strcmp(argv[argi], "--binfmt") == 0) {
#if JANUX_ENABLE_BINFMT
            const char *err = add_binfmt_rule(argv[argi + 1]);
#else
            const char *err = "janux: --binfmt requires JANUX_ENABLE_BINFMT=1\n";
#endif
            if (err) {
                write_str(2, err);
                sc1(__NR_exit_group, 2);
            }
            argi += 2;
        } else if (c_strcmp(argv[argi], "--") == 0) {
            argi++;
            break;
        } else {
            write_str(2, "janux: unknown option\n");
            sc1(__NR_exit_group, 2);
        }
    }
#if !JANUX_ENABLE_DYN_MOUNT
    if (ro_root || n_ro_writables > 0) {
        write_str(2, "janux: --ro-root/-w requires JANUX_ENABLE_DYN_MOUNT=1\n");
        sc1(__NR_exit_group, 2);
    }
#endif
    if (argc - argi < 2) {
        write_str(2, "usage: janux [--fake-root] [--try-cwd <guest_dir>] [--state-dir <host_dir>] [--ro-root] [-w <guest_path>]... [-b host[:guest[:ro|:rw]]]... [--binfmt <arch>=<interp>]... [--] <rootfs_dir> <guest_cmd> [args...]\n");
        sc1(__NR_exit_group, 2);
    }

    g_real_uid = (uint32_t)sc0(__NR_getuid);
    g_real_gid = (uint32_t)sc0(__NR_getgid);
    if (!g_fake_root) {
        g_ruid = g_euid = g_suid = g_fsuid = g_real_uid;
        g_rgid = g_egid = g_sgid = g_fsgid = g_real_gid;
    }
    record_host_segs(at_phdr, at_phnum, at_phent);
    g_host_text_lo = page_down((uintptr_t)__executable_start);
    g_host_text_hi = page_up((uintptr_t)_etext);
    g_orig_brk = (uintptr_t)sc1(__NR_brk, 0);
    g_va_limit = detect_va_limit((uintptr_t)init_sp);
    if (argc > 0 && argv[0]) {
        uintptr_t lo = (uintptr_t)argv[0];
        uintptr_t cur = lo;
        int ok = 1;
        for (int i = 0; i < argc; i++) {
            if (!argv[i] || (uintptr_t)argv[i] != cur) {
                ok = 0;
                break;
            }
            size_t l = c_strlen(argv[i]) + 1;
            if (cur > ~(uintptr_t)0 - l) {
                ok = 0;
                break;
            }
            cur += l;
        }
        if (ok && cur > lo) {
            uintptr_t plo = page_down(lo);
            uintptr_t phi = page_up(cur);
            if (phi > plo) {
                g_host_argv_lo = lo;
                g_host_argv_hi = cur;
                g_argv_page_lo = plo;
                g_argv_page_hi = phi;
            }
        }
    }

    long arena = sc6(__NR_mmap, 0, (long)HOST_ARENA_SIZE, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (arena < 0 && arena > -4096) die("mmap host arena failed", arena);
    g_host_arena = (uint8_t *)arena;

    long spool = sc6(__NR_mmap, 0, (long)SCRATCH_POOL_SIZE, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (spool < 0 && spool > -4096) die("mmap scratch pool failed", spool);
    g_scratch_pool = (struct scratch_slot *)spool;
    g_scratch_pid = (uint32_t)sc0(__NR_getpid);

    long rr = canonicalize_path(argv[argi], O_RDONLY | O_DIRECTORY, g_rootfs, sizeof(g_rootfs));
    if (rr <= 0) die("cannot open rootfs directory", rr);
    g_rootfs_len = (size_t)rr;
    g_rootfs_canon = 1;
    long cr = sc1(__NR_chdir, (long)g_rootfs);
    if (cr < 0) die("chdir(rootfs) failed", cr);
    init_ipc_dir(state_dir);
    dir_cache_init();
    vinput_init();
    vusb_init();
    vtty_init();
    if (ro_root) dmnt_init_ro_root(ro_writables, n_ro_writables);

    if (try_cwd != NULL && c_strcmp(try_cwd, "/") != 0) {
        char host_cwd[PATH_MAX_LEN];
        if (resolve_guest_path(AT_FDCWD, try_cwd, RP_FOLLOW, host_cwd, sizeof(host_cwd), NULL, 0) == 0) {
            (void)sc1(__NR_chdir, (long)host_cwd);
        }
    }

    uintptr_t entry = 0, sp = 0;
    int rc = exec_guest_image(AT_FDCWD, argv[argi + 1], &argv[argi + 1], envp, 0, 0, NULL, &entry, &sp);
    if (rc < 0) die("failed to load initial guest ELF", rc);

    probe_memfd_caps();
    install_seccomp_and_sigsys();
    enter_guest(entry, sp);
}
