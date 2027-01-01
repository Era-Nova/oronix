/* Included by janux/janux.c (Unity Build).
 * Fake-root virtual credentials (uid/gid/groups), stat/statx uid/gid patching,
 * copy-link (SELinux linkat fallback) st_nlink accounting, and
 * SCM_CREDENTIALS / SO_PEERCRED translation.
 */

/* --- Copy-link (virtual hardlink) nlink accounting ---
 * Android SELinux denies hard links (linkat -> EACCES/EPERM); host_linkat_or_copy()
 * falls back to a byte copy, which breaks tools that verify the link via st_nlink
 * (e.g. shadow-utils' lib/commonio.c lock: link(tmp, lock) then stat(tmp).st_nlink == 2).
 * We remember the inode pair of each copied link and report st_nlink as the number of
 * live group members, dropping members on unlink/rename-overwrite.
 * Process-local table (survives in-process execve like other janux state); zero cost
 * on the stat fast path while no copy-link exists (g_hlx_count == 0). */
#define HLX_MAX_GROUPS   64
#define HLX_MAX_MEMBERS  8

struct hlx_member { uint64_t dev; uint64_t ino; };
struct hlx_group { uint32_t n; struct hlx_member m[HLX_MAX_MEMBERS]; };
static struct hlx_group g_hlx_groups[HLX_MAX_GROUPS];
static uint32_t g_hlx_count;

static int hlx_find_group(uint64_t dev, uint64_t ino) {
    for (uint32_t g = 0; g < HLX_MAX_GROUPS; g++) {
        if (g_hlx_groups[g].n == 0) continue;
        for (uint32_t i = 0; i < g_hlx_groups[g].n; i++) {
            if (g_hlx_groups[g].m[i].dev == dev && g_hlx_groups[g].m[i].ino == ino) return (int)g;
        }
    }
    return -1;
}

static void hlx_record_link(uint64_t sdev, uint64_t sino, uint64_t ddev, uint64_t dino) {
    if (sdev == ddev && sino == dino) return;
    int g = hlx_find_group(sdev, sino);
    if (g < 0) {
        for (uint32_t i = 0; i < HLX_MAX_GROUPS; i++) {
            if (g_hlx_groups[i].n == 0) {
                g = (int)i;
                g_hlx_groups[i].n = 1;
                g_hlx_groups[i].m[0].dev = sdev;
                g_hlx_groups[i].m[0].ino = sino;
                g_hlx_count++;
                break;
            }
        }
        if (g < 0) return;
    }
    struct hlx_group *gp = &g_hlx_groups[g];
    if (gp->n >= HLX_MAX_MEMBERS) return;
    for (uint32_t i = 0; i < gp->n; i++) {
        if (gp->m[i].dev == ddev && gp->m[i].ino == dino) return;
    }
    gp->m[gp->n].dev = ddev;
    gp->m[gp->n].ino = dino;
    gp->n++;
}

static void hlx_forget(uint64_t dev, uint64_t ino) {
    if (g_hlx_count == 0) return;
    int g = hlx_find_group(dev, ino);
    if (g < 0) return;
    struct hlx_group *gp = &g_hlx_groups[g];
    for (uint32_t i = 0; i < gp->n; i++) {
        if (gp->m[i].dev == dev && gp->m[i].ino == ino) {
            gp->m[i] = gp->m[gp->n - 1];
            gp->n--;
            break;
        }
    }
    if (gp->n <= 1) { gp->n = 0; g_hlx_count--; }
}

/* statx reports major/minor separately; struct stat stores new_encode_dev(). */
static inline uint64_t hlx_statx_dev(const struct statx *stx) {
    uint32_t maj = stx->stx_dev_major;
    uint32_t min = stx->stx_dev_minor;
    return (uint64_t)(min & 0xffU) | ((uint64_t)maj << 8) | ((uint64_t)(min & ~0xffU) << 12);
}

static inline void hlx_patch_stat(void *buf) {
    if (__builtin_expect(g_hlx_count == 0, 1) || !buf) return;
    struct stat *st = (struct stat *)buf;
    if (!S_ISREG(st->st_mode)) return;
    int g = hlx_find_group((uint64_t)st->st_dev, (uint64_t)st->st_ino);
    if (g >= 0) st->st_nlink = (unsigned long)g_hlx_groups[g].n;
}

static inline void hlx_patch_statx(void *buf) {
    if (__builtin_expect(g_hlx_count == 0, 1) || !buf) return;
    struct statx *stx = (struct statx *)buf;
    if (!S_ISREG(stx->stx_mode)) return;
    int g = hlx_find_group(hlx_statx_dev(stx), (uint64_t)stx->stx_ino);
    if (g >= 0) stx->stx_nlink = (uint32_t)g_hlx_groups[g].n;
}

static inline void patch_fake_stat(void *buf) {
    hlx_patch_stat(buf);
    if (!g_fake_root || !buf) return;
    struct stat *st = (struct stat *)buf;
    if (st->st_uid == g_real_uid) st->st_uid = 0;
    if (st->st_gid == g_real_gid) st->st_gid = 0;
}

static inline void patch_fake_statx(void *buf) {
    hlx_patch_statx(buf);
    if (!g_fake_root || !buf) return;
    struct statx *stx = (struct statx *)buf;
    if (stx->stx_uid == g_real_uid) stx->stx_uid = 0;
    if (stx->stx_gid == g_real_gid) stx->stx_gid = 0;
}

static inline void patch_peercred(long level, long optname, void *optval, const void *optlen) {
    if (!g_fake_root || level != K_SOL_SOCKET || optname != K_SO_PEERCRED || !optval || !optlen) return;
    if (*(const uint32_t *)optlen < sizeof(struct k_ucred)) return;
    struct k_ucred *cr = (struct k_ucred *)optval;
    if (cr->uid == g_real_uid) cr->uid = 0;
    if (cr->gid == g_real_gid) cr->gid = 0;
}

static long vcred_setres(int priv, uint32_t *r, uint32_t *e, uint32_t *s, uint32_t *fs,
                         uint32_t nr, uint32_t ne, uint32_t ns) {
    const uint32_t NO = (uint32_t)-1;
    if (!priv) {
        if (nr != NO && nr != *r && nr != *e && nr != *s) return -EPERM;
        if (ne != NO && ne != *r && ne != *e && ne != *s) return -EPERM;
        if (ns != NO && ns != *r && ns != *e && ns != *s) return -EPERM;
    }
    if (nr != NO) *r = nr;
    if (ne != NO) *e = ne;
    if (ns != NO) *s = ns;
    *fs = *e;
    return 0;
}

static long vcred_set_id(int is_uid, uint32_t v) {
    if (v == (uint32_t)-1) return -EINVAL;
    int priv = g_fake_root && (g_euid == 0);
    uint32_t *r  = is_uid ? &g_ruid  : &g_rgid;
    uint32_t *e  = is_uid ? &g_euid  : &g_egid;
    uint32_t *s  = is_uid ? &g_suid  : &g_sgid;
    uint32_t *fs = is_uid ? &g_fsuid : &g_fsgid;
    if (priv) { *r = *e = *s = *fs = v; return 0; }
    if (v == *r || v == *s) { *e = *fs = v; return 0; }
    return -EPERM;
}

static long vcred_setre_id(int is_uid, uint32_t rv, uint32_t ev) {
    const uint32_t NO = (uint32_t)-1;
    uint32_t *r  = is_uid ? &g_ruid  : &g_rgid;
    uint32_t *e  = is_uid ? &g_euid  : &g_egid;
    uint32_t *s  = is_uid ? &g_suid  : &g_sgid;
    uint32_t *fs = is_uid ? &g_fsuid : &g_fsgid;
    int priv = g_fake_root && (g_euid == 0);
    if (!priv && ((rv != NO && rv != *r && rv != *e) ||
                  (ev != NO && ev != *r && ev != *e && ev != *s))) {
        return -EPERM;
    }
    uint32_t old_r = *r;
    if (rv != NO) *r = rv;
    if (ev != NO) *e = ev;
    if (rv != NO || (ev != NO && ev != old_r)) *s = *e;
    *fs = *e;
    return 0;
}

static long vcred_getgroups(long size, long list_ptr) {
    if (!g_fake_root) return sc2(__NR_getgroups, size, list_ptr);
    if ((int)size == 0) return g_nvgroups;
    if ((int)size < 0 || (int)size < g_nvgroups) return -EINVAL;
    if (g_nvgroups > 0) memcpy((void *)list_ptr, g_vgroups, (size_t)g_nvgroups * sizeof(uint32_t));
    return g_nvgroups;
}

static long vcred_setgroups(long size, long list_ptr) {
    if (!g_fake_root || g_euid != 0) return -EPERM;
    if ((size_t)size > MAX_VGROUPS) return -EINVAL;
    if (size > 0) memcpy(g_vgroups, (const void *)list_ptr, (size_t)size * sizeof(uint32_t));
    g_nvgroups = (int)size;
    return 0;
}

#if defined(__NR_setfsuid) || defined(__NR_setfsgid)
static long vcred_setfs_id(int is_uid, uint32_t v) {
    uint32_t *fs = is_uid ? &g_fsuid : &g_fsgid;
    uint32_t *r  = is_uid ? &g_ruid  : &g_rgid;
    uint32_t *e  = is_uid ? &g_euid  : &g_egid;
    uint32_t *s  = is_uid ? &g_suid  : &g_sgid;
    int priv = g_fake_root && (g_euid == 0);
    long prev = (long)*fs;
    if (v != (uint32_t)-1 && (priv || v == *r || v == *e || v == *s || v == *fs)) *fs = v;
    return prev;
}
#endif

/* Translate SCM_CREDENTIALS uid/gid under fake-root so GDBus EXTERNAL auth avoids EPERM. */
static long __attribute__((noinline)) handle_sendmsg(long fd, const struct k_msghdr *msg, long flags) {
    if (!g_fake_root || !msg || !msg->msg_control ||
        msg->msg_controllen < sizeof(struct k_cmsghdr) + sizeof(struct k_ucred) ||
        msg->msg_controllen > 1024) {
        return sc3(__NR_sendmsg, fd, (long)msg, flags);
    }
    size_t clen = (size_t)msg->msg_controllen;
    const uint8_t *src = (const uint8_t *)msg->msg_control;
    int need = 0;
    size_t off = 0;
    while (off + sizeof(struct k_cmsghdr) <= clen) {
        struct k_cmsghdr ch;
        memcpy(&ch, src + off, sizeof(ch));
        if (ch.cmsg_len < sizeof(struct k_cmsghdr) || ch.cmsg_len > clen - off) break;
        if (ch.cmsg_level == K_SOL_SOCKET && ch.cmsg_type == K_SCM_CREDENTIALS &&
            ch.cmsg_len >= sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
            need = 1;
            break;
        }
        size_t step = (size_t)((ch.cmsg_len + 7UL) & ~7UL);
        if (step == 0 || step > clen - off) break;
        off += step;
    }
    if (!need) return sc3(__NR_sendmsg, fd, (long)msg, flags);

    uint8_t cbuf[1024] __attribute__((aligned(8)));
    memcpy(cbuf, src, clen);
    off = 0;
    while (off + sizeof(struct k_cmsghdr) <= clen) {
        struct k_cmsghdr ch;
        memcpy(&ch, cbuf + off, sizeof(ch));
        if (ch.cmsg_len < sizeof(struct k_cmsghdr) || ch.cmsg_len > clen - off) break;
        if (ch.cmsg_level == K_SOL_SOCKET && ch.cmsg_type == K_SCM_CREDENTIALS &&
            ch.cmsg_len >= sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
            struct k_ucred cr;
            memcpy(&cr, cbuf + off + sizeof(struct k_cmsghdr), sizeof(cr));
            if (cr.uid == g_euid || cr.uid == g_ruid) cr.uid = g_real_uid;
            if (cr.gid == g_egid || cr.gid == g_rgid) cr.gid = g_real_gid;
            memcpy(cbuf + off + sizeof(struct k_cmsghdr), &cr, sizeof(cr));
        }
        size_t step = (size_t)((ch.cmsg_len + 7UL) & ~7UL);
        if (step == 0 || step > clen - off) break;
        off += step;
    }
    struct k_msghdr nm = *msg;
    nm.msg_control = cbuf;
    return sc3(__NR_sendmsg, fd, (long)&nm, flags);
}

static long __attribute__((noinline)) handle_recvmsg(long fd, struct k_msghdr *msg, long flags,
                                                     char *pbuf, int *slot_idx) {
    int nl_handled = 0;
    long nl_ret = try_recvmsg_nl(fd, msg, flags, pbuf, slot_idx, &nl_handled);
    if (nl_handled) return nl_ret;
    uint32_t orig_namelen = (msg && msg->msg_name) ? msg->msg_namelen : 0U;
    release_slot_now(slot_idx);
    long ret = sc3(__NR_recvmsg, fd, (long)msg, flags);
    if (vdev_uevent_enabled() && ret >= 0 && msg &&
        (ret == 0 || msg->msg_name != NULL ||
         (msg->msg_control != NULL &&
          msg->msg_controllen >= sizeof(struct k_cmsghdr) + sizeof(struct k_ucred))) &&
        vdev_is_uevent_fd((int)fd)) {
        if (ret == 0) {
            return vdev_handle_uevent_eof((int)fd, msg, flags);
        }
        vdev_patch_uevent_recvmsg(msg, orig_namelen);
        return ret;
    }
    if (ret < 0 || !g_fake_root || !msg || !msg->msg_control ||
        msg->msg_controllen < sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
        return ret;
    }
    size_t clen = (size_t)msg->msg_controllen;
    uint8_t *buf = (uint8_t *)msg->msg_control;
    size_t off = 0;
    while (off + sizeof(struct k_cmsghdr) <= clen) {
        struct k_cmsghdr ch;
        memcpy(&ch, buf + off, sizeof(ch));
        if (ch.cmsg_len < sizeof(struct k_cmsghdr) || ch.cmsg_len > clen - off) break;
        if (ch.cmsg_level == K_SOL_SOCKET && ch.cmsg_type == K_SCM_CREDENTIALS &&
            ch.cmsg_len >= sizeof(struct k_cmsghdr) + sizeof(struct k_ucred)) {
            struct k_ucred cr;
            memcpy(&cr, buf + off + sizeof(struct k_cmsghdr), sizeof(cr));
            if (cr.uid == g_real_uid) cr.uid = 0;
            if (cr.gid == g_real_gid) cr.gid = 0;
            memcpy(buf + off + sizeof(struct k_cmsghdr), &cr, sizeof(cr));
        }
        size_t step = (size_t)((ch.cmsg_len + 7UL) & ~7UL);
        if (step == 0 || step > clen - off) break;
        off += step;
    }
    return ret;
}
