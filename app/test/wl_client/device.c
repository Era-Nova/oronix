/* Real libwayland-client black-box tests: soft cursor move-only vs refresh,
 * touch/stylus, pointer gestures/constraints, and HUD critical paths. */
#define _GNU_SOURCE
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#include "linux-dmabuf-v1-client-protocol.h"
#include "pointer-constraints-unstable-v1-client-protocol.h"
#include "pointer-gestures-unstable-v1-client-protocol.h"
#include "relative-pointer-unstable-v1-client-protocol.h"
#include "tablet-v2-client-protocol.h"
#include "device_host.h"

#define DRM_FORMAT_XRGB8888 0x34325258U

struct client {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_compositor *compositor;
    struct wl_subcompositor *subcomp;
    struct wl_shm *shm;
    struct wl_seat *seat;
    struct wl_pointer *pointer;
    struct xdg_wm_base *wm;
    struct zwp_linux_dmabuf_v1 *dmabuf;
    struct zwp_pointer_gestures_v1 *gestures;
    struct zwp_pointer_constraints_v1 *constraints;
    struct zwp_relative_pointer_manager_v1 *rel_mgr;
    struct zwp_tablet_manager_v2 *tablet_mgr;
    struct wl_surface *surface;
    struct xdg_surface *xdg;
    struct xdg_toplevel *top;

    int configures, ptr_btns, touch_downs, touch_motions, touch_ups, touch_frames, touch_cancels;
    uint32_t enter_serial, button_serial, last_btn;
    double ptr_x, ptr_y, touch_x, touch_y;

    struct zwp_tablet_v2 *tablet;
    struct zwp_tablet_tool_v2 *tools[2], *pen, *eraser;
    int tools_n, pen_in, pen_out, pen_down, pen_up, pen_frames, eraser_in, eraser_out;
    uint32_t pen_pressure, pen_btn;
    double pen_tilt_x, pen_tilt_y;

    int swipe_end, swipe_cancel, pinch_end, hold_end, hold_cancel;
    double swipe_dx, pinch_scale, pinch_rot;
    int confined, locked, unlocked, rel_n, framed, ptr_frames, ptr_motions;
    uint64_t rel_us;
    double rel_dx, rel_dy, unaccel_dx, unaccel_dy;
};

static void sync_host(struct client *c) {
    assert(wl_display_roundtrip(c->display) >= 0 && wl_display_roundtrip(c->display) >= 0);
}

static struct dev_cursor expect_cur(struct client *c, struct dev_cursor *prev, int du, int dm) {
    sync_host(c);
    struct dev_cursor cur = dev_cursor_snap();
    if (cur.uploads != prev->uploads + du || cur.moves != prev->moves + dm)
        fprintf(stderr, "Expected cursor uploads/moves %d/%d, got %d/%d (target %d)\n",
                prev->uploads + du, prev->moves + dm, cur.uploads, cur.moves, cur.target);
    assert(cur.uploads == prev->uploads + du && cur.moves == prev->moves + dm);
    *prev = cur;
    return cur;
}

static void on_global(void *data, struct wl_registry *r, uint32_t name, const char *iface, uint32_t v) {
    struct client *c = data; (void)v;
    if (!strcmp(iface, "wl_compositor")) c->compositor = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    else if (!strcmp(iface, "wl_subcompositor")) c->subcomp = wl_registry_bind(r, name, &wl_subcompositor_interface, 1);
    else if (!strcmp(iface, "wl_shm")) c->shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    else if (!strcmp(iface, "wl_seat")) c->seat = wl_registry_bind(r, name, &wl_seat_interface, 5);
    else if (!strcmp(iface, "xdg_wm_base")) c->wm = wl_registry_bind(r, name, &xdg_wm_base_interface, 1);
    else if (!strcmp(iface, "zwp_linux_dmabuf_v1")) c->dmabuf = wl_registry_bind(r, name, &zwp_linux_dmabuf_v1_interface, 3);
    else if (!strcmp(iface, "zwp_pointer_gestures_v1")) c->gestures = wl_registry_bind(r, name, &zwp_pointer_gestures_v1_interface, 3);
    else if (!strcmp(iface, "zwp_pointer_constraints_v1")) c->constraints = wl_registry_bind(r, name, &zwp_pointer_constraints_v1_interface, 1);
    else if (!strcmp(iface, "zwp_relative_pointer_manager_v1")) c->rel_mgr = wl_registry_bind(r, name, &zwp_relative_pointer_manager_v1_interface, 1);
    else if (!strcmp(iface, "zwp_tablet_manager_v2")) c->tablet_mgr = wl_registry_bind(r, name, &zwp_tablet_manager_v2_interface, 1);
}

static void on_xdg_cfg(void *d, struct xdg_surface *x, uint32_t s) { ((struct client *)d)->configures++; xdg_surface_ack_configure(x, s); }
static void on_ptr_enter(void *d, struct wl_pointer *p, uint32_t s, struct wl_surface *sf, wl_fixed_t x, wl_fixed_t y) {
    (void)p; (void)sf; struct client *c = d; c->enter_serial = s; c->ptr_x = wl_fixed_to_double(x); c->ptr_y = wl_fixed_to_double(y);
}
static void on_ptr_leave(void *d, struct wl_pointer *p, uint32_t s, struct wl_surface *sf) { (void)d; (void)p; (void)s; (void)sf; }
static void on_ptr_motion(void *d, struct wl_pointer *p, uint32_t ms, wl_fixed_t x, wl_fixed_t y) {
    (void)p; (void)ms; struct client *c = d; c->ptr_x = wl_fixed_to_double(x); c->ptr_y = wl_fixed_to_double(y);
    c->ptr_motions++;
}
static void on_ptr_button(void *d, struct wl_pointer *p, uint32_t s, uint32_t ms, uint32_t btn, uint32_t st) {
    (void)p; (void)ms;
    struct client *c = d;
    if (st == WL_POINTER_BUTTON_STATE_PRESSED) c->button_serial = s;
    c->ptr_btns++;
    c->last_btn = btn;
}
static void on_ptr_frame(void *d, struct wl_pointer *p) {
    (void)p;
    struct client *c = d;
    c->ptr_frames++;
    c->framed = c->rel_n;
}

static struct wl_buffer *make_shm(struct client *c, int w, int h, uint32_t fmt, uint32_t fill) {
    int bytes = w * h * 4, fd = memfd_create("dev-shm", MFD_CLOEXEC);
    assert(fd >= 0 && !ftruncate(fd, bytes));
    uint32_t *m = mmap(NULL, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    assert(m != MAP_FAILED);
    for (int i = 0; i < w * h; i++) m[i] = fill;
    munmap(m, bytes);
    struct wl_shm_pool *pool = wl_shm_create_pool(c->shm, fd, bytes);
    close(fd);
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 0, w, h, w * 4, fmt);
    wl_shm_pool_destroy(pool);
    return b;
}

static void commit_shm(struct client *c, struct wl_surface *s, int w, int h, uint32_t fmt, uint32_t fill) {
    struct wl_buffer *b = make_shm(c, w, h, fmt, fill);
    wl_surface_attach(s, b, 0, 0);
    wl_surface_damage(s, 0, 0, w, h);
    wl_surface_commit(s);
    sync_host(c);
    wl_buffer_destroy(b);
}

/* Touch & Tablet v2 listeners (omit unused callbacks; none carry fds). */
static void on_touch_down(void *d, struct wl_touch *t, uint32_t s, uint32_t ms, struct wl_surface *sf, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    (void)t; (void)s; (void)ms; (void)id; struct client *c = d;
    assert(sf == c->surface); c->touch_downs++; c->touch_x = wl_fixed_to_double(x); c->touch_y = wl_fixed_to_double(y);
}
static void on_touch_up(void *d, struct wl_touch *t, uint32_t s, uint32_t ms, int32_t id) { (void)t;(void)s;(void)ms;(void)id; ((struct client *)d)->touch_ups++; }
static void on_touch_motion(void *d, struct wl_touch *t, uint32_t ms, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    (void)t;(void)ms;(void)id; struct client *c = d; c->touch_motions++; c->touch_x = wl_fixed_to_double(x); c->touch_y = wl_fixed_to_double(y);
}
static void on_touch_frame(void *d, struct wl_touch *t) { (void)t; ((struct client *)d)->touch_frames++; }
static void on_touch_cancel(void *d, struct wl_touch *t) { (void)t; ((struct client *)d)->touch_cancels++; }

static void on_tool_type(void *d, struct zwp_tablet_tool_v2 *t, uint32_t ty) {
    struct client *c = d;
    if (ty == ZWP_TABLET_TOOL_V2_TYPE_PEN) c->pen = t;
    else if (ty == ZWP_TABLET_TOOL_V2_TYPE_ERASER) c->eraser = t;
}
static void on_tool_in(void *d, struct zwp_tablet_tool_v2 *t, uint32_t s, struct zwp_tablet_v2 *tb, struct wl_surface *sf) {
    (void)s;(void)tb; struct client *c = d; assert(sf == c->surface);
    if (t == c->pen) c->pen_in++; else c->eraser_in++;
}
static void on_tool_out(void *d, struct zwp_tablet_tool_v2 *t) {
    struct client *c = d; if (t == c->pen) c->pen_out++; else c->eraser_out++;
}
static void on_tool_down(void *d, struct zwp_tablet_tool_v2 *t, uint32_t s) { (void)t;(void)s; ((struct client *)d)->pen_down++; }
static void on_tool_up(void *d, struct zwp_tablet_tool_v2 *t) { (void)t; ((struct client *)d)->pen_up++; }
static void on_tool_pressure(void *d, struct zwp_tablet_tool_v2 *t, uint32_t p) { (void)t; ((struct client *)d)->pen_pressure = p; }
static void on_tool_tilt(void *d, struct zwp_tablet_tool_v2 *t, wl_fixed_t tx, wl_fixed_t ty) {
    (void)t; struct client *c = d; c->pen_tilt_x = wl_fixed_to_double(tx); c->pen_tilt_y = wl_fixed_to_double(ty);
}
static void on_tool_btn(void *d, struct zwp_tablet_tool_v2 *t, uint32_t s, uint32_t b, uint32_t st) {
    (void)t;(void)s; if (st) ((struct client *)d)->pen_btn = b;
}
static void on_tool_frame(void *d, struct zwp_tablet_tool_v2 *t, uint32_t ms) { (void)t;(void)ms; ((struct client *)d)->pen_frames++; }

static void on_tool_u32(void *d, struct zwp_tablet_tool_v2 *t, uint32_t a) { (void)d; (void)t; (void)a; }
static void on_tool_u32x2(void *d, struct zwp_tablet_tool_v2 *t, uint32_t a, uint32_t b) { (void)d; (void)t; (void)a; (void)b; }
static void on_tool_xy(void *d, struct zwp_tablet_tool_v2 *t, wl_fixed_t a, wl_fixed_t b) { (void)d; (void)t; (void)a; (void)b; }
static void on_tool_none(void *d, struct zwp_tablet_tool_v2 *t) { (void)d; (void)t; }

static void on_tablet_added(void *d, struct zwp_tablet_seat_v2 *ts, struct zwp_tablet_v2 *tb) { (void)ts; ((struct client *)d)->tablet = tb; }
static void on_tool_added(void *d, struct zwp_tablet_seat_v2 *ts, struct zwp_tablet_tool_v2 *t) {
    static const struct zwp_tablet_tool_v2_listener tl = {
        .type = on_tool_type, .hardware_serial = on_tool_u32x2, .capability = on_tool_u32,
        .done = on_tool_none, .proximity_in = on_tool_in, .proximity_out = on_tool_out,
        .down = on_tool_down, .up = on_tool_up, .motion = on_tool_xy, .pressure = on_tool_pressure,
        .distance = on_tool_u32, .tilt = on_tool_tilt, .button = on_tool_btn, .frame = on_tool_frame,
    };
    (void)ts; struct client *c = d;
    assert(c->tools_n < 2);
    c->tools[c->tools_n++] = t;
    zwp_tablet_tool_v2_add_listener(t, &tl, c);
}

/* Gesture, constraint & relative pointer listeners. */
static void on_swipe_beg(void *d, struct zwp_pointer_gesture_swipe_v1 *s, uint32_t sr, uint32_t ms, struct wl_surface *sf, uint32_t f) {
    (void)d; (void)s; (void)sr; (void)ms; (void)sf; (void)f;
}
static void on_swipe_upd(void *d, struct zwp_pointer_gesture_swipe_v1 *s, uint32_t ms, wl_fixed_t dx, wl_fixed_t dy) {
    (void)s;(void)ms;(void)dy; ((struct client *)d)->swipe_dx = wl_fixed_to_double(dx);
}
static void on_swipe_end(void *d, struct zwp_pointer_gesture_swipe_v1 *s, uint32_t sr, uint32_t ms, int32_t can) {
    (void)s;(void)sr;(void)ms; struct client *c = d; c->swipe_end++; c->swipe_cancel = can;
}
static void on_pinch_beg(void *d, struct zwp_pointer_gesture_pinch_v1 *p, uint32_t sr, uint32_t ms, struct wl_surface *sf, uint32_t f) {
    (void)d; (void)p; (void)sr; (void)ms; (void)sf; (void)f;
}
static void on_pinch_upd(void *d, struct zwp_pointer_gesture_pinch_v1 *p, uint32_t ms, wl_fixed_t dx, wl_fixed_t dy, wl_fixed_t sc, wl_fixed_t rot) {
    (void)p;(void)ms;(void)dx;(void)dy; struct client *c = d; c->pinch_scale = wl_fixed_to_double(sc); c->pinch_rot = wl_fixed_to_double(rot);
}
static void on_pinch_end(void *d, struct zwp_pointer_gesture_pinch_v1 *p, uint32_t sr, uint32_t ms, int32_t can) {
    (void)p;(void)sr;(void)ms; assert(!can); ((struct client *)d)->pinch_end++;
}
static void on_hold_beg(void *d, struct zwp_pointer_gesture_hold_v1 *h, uint32_t sr, uint32_t ms, struct wl_surface *sf, uint32_t f) {
    (void)d; (void)h; (void)sr; (void)ms; (void)sf; (void)f;
}
static void on_hold_end(void *d, struct zwp_pointer_gesture_hold_v1 *h, uint32_t sr, uint32_t ms, int32_t can) {
    (void)h;(void)sr;(void)ms; struct client *c = d; c->hold_end++; c->hold_cancel = can;
}
static void on_confined(void *d, struct zwp_confined_pointer_v1 *cp) { (void)cp; ((struct client *)d)->confined++; }
static void on_unconfined(void *d, struct zwp_confined_pointer_v1 *cp) { (void)d; (void)cp; }
static void on_locked(void *d, struct zwp_locked_pointer_v1 *lp) { (void)lp; ((struct client *)d)->locked++; }
static void on_unlocked(void *d, struct zwp_locked_pointer_v1 *lp) { (void)lp; ((struct client *)d)->unlocked++; }
static void on_rel(void *d, struct zwp_relative_pointer_v1 *rp, uint32_t hi, uint32_t lo, wl_fixed_t dx, wl_fixed_t dy, wl_fixed_t udx, wl_fixed_t udy) {
    (void)rp;
    struct client *c = d;
    /* Xwayland keeps one pending delta until wl_pointer.frame. */
    assert(c->framed == c->rel_n);
    c->rel_us = ((uint64_t)hi << 32) | lo;
    c->unaccel_dx = wl_fixed_to_double(udx);
    c->unaccel_dy = wl_fixed_to_double(udy);
    c->rel_n++; c->rel_dx = wl_fixed_to_double(dx); c->rel_dy = wl_fixed_to_double(dy);
}

static void expect_motion(struct client *c, int count, uint64_t us, double dx, double dy) {
    sync_host(c);
    assert(c->rel_n == count && c->framed == count && c->rel_us == us);
    assert(c->rel_dx == dx && c->rel_dy == dy);
    assert(c->unaccel_dx == dx && c->unaccel_dy == dy);
}

static void test_cursor(struct client *c) {
    struct dev_cursor st = dev_cursor_snap(), cur;

    /* Default arrow: upload once, subsequent moves only call wlgpu_cursor_move. */
    dev_host_focus(1);
    dev_host_soft_cursor(1);
    cur = expect_cur(c, &st, 1, 0);
    assert(cur.target == 1 && cur.dw == 24);
    dev_host_pointer_delta(10, 12.f, -8.f);
    dev_host_pointer_delta(20, -4.f, 15.f);
    cur = expect_cur(c, &st, 0, 2);
    assert(cur.vis == 1);

    /* Custom cursor: upload, move-only, hotspot-only move, same-size texture replacement. */
    struct wl_surface *cs = wl_compositor_create_surface(c->compositor);
    wl_pointer_set_cursor(c->pointer, c->enter_serial, cs, 3, 4);
    commit_shm(c, cs, 16, 16, WL_SHM_FORMAT_ARGB8888, 0xff112233U);
    cur = expect_cur(c, &st, 1, 0);
    assert(cur.dw == 16 && cur.px == 0xff332211U);

    dev_host_pointer(0, 40, 90.f, 70.f, 0);
    cur = expect_cur(c, &st, 0, 1);
    assert(cur.dx == 87 && cur.dy == 66);

    wl_pointer_set_cursor(c->pointer, c->enter_serial, cs, 6, 8);
    cur = expect_cur(c, &st, 0, 1);
    assert(cur.dx == 84 && cur.dy == 62);

    commit_shm(c, cs, 16, 16, WL_SHM_FORMAT_ARGB8888, 0xff445566U); /* same size, new pixels */
    cur = expect_cur(c, &st, 1, 0);
    assert(cur.px == 0xff665544U);

    /* Hide via NULL cursor (single hide, no repeat while hidden), restore default arrow. */
    wl_pointer_set_cursor(c->pointer, c->enter_serial, NULL, 0, 0);
    cur = expect_cur(c, &st, 0, 1);
    assert(cur.vis == 0);
    dev_host_pointer(0, 65, 115.f, 85.f, 0);
    expect_cur(c, &st, 0, 0);

    wl_pointer_set_cursor(c->pointer, c->enter_serial, cs, 0, 0);
    wl_surface_destroy(cs);
    cur = expect_cur(c, &st, 1, 0);
    assert(cur.dw == 24);

    /* Scale change on same target (24 -> 48 -> 24) & target switch (1 -> 2 -> 1). */
    dev_host_bind(1, 320, 200, 240);
    dev_host_pointer(0, 80, 130.f, 90.f, 0);
    cur = expect_cur(c, &st, 1, 0);
    assert(cur.dw == 48);
    dev_host_pointer(0, 85, 135.f, 95.f, 0);
    expect_cur(c, &st, 0, 1);

    dev_host_bind(2, 320, 200, 120);
    dev_host_pointer(0, 90, 100.f, 100.f, 0);
    cur = expect_cur(c, &st, 1, 0);
    assert(cur.target == 2 && cur.dw == 24);
    dev_host_pointer(0, 95, 105.f, 105.f, 0);
    expect_cur(c, &st, 0, 1);

    /* Failure & retry: failed upload never caches; next move retries and then moves cleanly. */
    dev_host_bind(1, 320, 200, 120);
    dev_host_set_rgba_rc(0);
    dev_host_pointer(0, 100, 100.f, 100.f, 0);
    expect_cur(c, &st, 1, 0);
    dev_host_set_rgba_rc(1);
    dev_host_pointer(0, 105, 110.f, 100.f, 0);
    expect_cur(c, &st, 1, 0);
    dev_host_pointer(0, 110, 115.f, 105.f, 0);
    expect_cur(c, &st, 0, 1);

    /* Desktop hw cursor (move-only, hide/re-show, target switch + failure retry) & soft fallback. */
    dev_host_desktop(3);
    dev_host_desktop_cursor(40.f, 50.f, 1, 1);
    cur = expect_cur(c, &st, 1, 0);
    assert(cur.target == 3 && !cur.soft_vis);
    dev_host_desktop_cursor(60.f, 70.f, 1, 1);
    expect_cur(c, &st, 0, 1);
    dev_host_desktop_cursor(60.f, 70.f, 1, 0);
    cur = expect_cur(c, &st, 0, 1);
    assert(cur.vis == 0);
    dev_host_desktop_cursor(65.f, 75.f, 1, 1);
    cur = expect_cur(c, &st, 0, 1);
    assert(cur.vis == 1);

    dev_host_desktop(4);
    dev_host_set_rgba_rc(0);
    dev_host_desktop_cursor(20.f, 30.f, 1, 1);
    expect_cur(c, &st, 1, 0);
    dev_host_set_rgba_rc(1);
    dev_host_desktop_cursor(25.f, 35.f, 1, 1);
    cur = expect_cur(c, &st, 1, 0);
    assert(cur.target == 4);
    dev_host_desktop_cursor(30.f, 40.f, 1, 1);
    expect_cur(c, &st, 0, 1);

    int destroys_before = st.destroys;
    dev_host_desktop(0); /* NULL cursor target -> destroys hw cursor, uses soft fallback */
    dev_host_desktop_cursor(77.f, 88.f, 1, 1);
    cur = expect_cur(c, &st, 0, 0);
    assert(cur.destroys > destroys_before && cur.soft_vis == 1);
    wl_pointer_set_cursor(c->pointer, c->enter_serial, NULL, 0, 0);
    cur = expect_cur(c, &st, 0, 1); /* Hide the still-attached rootless layer. */
    assert(!cur.vis && !cur.shown);
    dev_host_desktop_cursor(80.f, 90.f, 0, 1); /* client-hidden stays hidden in soft fallback */
    cur = expect_cur(c, &st, 0, 0);
    assert(!cur.soft_vis);
    cs = wl_compositor_create_surface(c->compositor);
    wl_pointer_set_cursor(c->pointer, c->enter_serial, cs, 0, 0);
    wl_surface_destroy(cs);
    dev_host_desktop(-1);
    sync_host(c);
    puts("PASS test_cursor");
}

static void test_touch_and_tablet(struct client *c) {
    assert(!(dev_host_caps() & (DEV_CAP_TOUCH | DEV_CAP_TABLET)));

    /* Unbound wl_touch: logical touch falls back to wl_pointer. */
    int btns = c->ptr_btns;
    dev_host_touch(0, 100, 1, 50.f, 40.f, 1);
    dev_host_touch(2, 110, 1, 50.f, 40.f, 1);
    sync_host(c);
    assert(c->ptr_btns >= btns + 2 && c->last_btn == 0x110);

    /* Real wl_touch: multi-touch down/motion/up/frame/cancel. */
    static const struct wl_touch_listener tl = {
        .down = on_touch_down, .up = on_touch_up, .motion = on_touch_motion,
        .frame = on_touch_frame, .cancel = on_touch_cancel,
    };
    struct wl_touch *touch = wl_seat_get_touch(c->seat);
    wl_touch_add_listener(touch, &tl, c);
    sync_host(c);
    assert(dev_host_caps() & DEV_CAP_TOUCH);

    dev_host_touch(0, 120, 1, 30.f, 40.f, 0);
    dev_host_touch(0, 120, 2, 60.f, 70.f, 0);
    dev_host_touch(3, 120, 0, 0.f, 0.f, 0);
    dev_host_touch(1, 130, 1, 45.f, 55.f, 0);
    dev_host_touch(3, 130, 0, 0.f, 0.f, 0);
    dev_host_touch(2, 140, 1, 45.f, 55.f, 0);
    dev_host_touch(3, 140, 0, 0.f, 0.f, 0);
    dev_host_touch(4, 150, 2, 0.f, 0.f, 0);
    sync_host(c);
    assert(c->touch_downs == 2 && c->touch_motions == 1 && c->touch_ups == 1 && c->touch_frames >= 3 && c->touch_cancels == 1);
    assert(fabs(c->touch_x - 45.0) < 0.5 && fabs(c->touch_y - 55.0) < 0.5);
    wl_touch_release(touch);

    /* Tablet v2: pen + eraser, pressure/tilt/buttons & reticle cache/move-only/hide/re-show. */
    static const struct zwp_tablet_seat_v2_listener tsl = { .tablet_added = on_tablet_added, .tool_added = on_tool_added };
    struct zwp_tablet_seat_v2 *tseat = zwp_tablet_manager_v2_get_tablet_seat(c->tablet_mgr, c->seat);
    zwp_tablet_seat_v2_add_listener(tseat, &tsl, c);
    sync_host(c);
    assert(c->tablet && c->pen && c->eraser && (dev_host_caps() & DEV_CAP_TABLET));

    dev_host_tablet_mode(1); /* reticle */
    sync_host(c);
    struct dev_cursor st = dev_cursor_snap(), cur;
    dev_host_tablet(1, 0, 200, 120.f, 80.f, 0.5f, 15.f, -10.f, 1);
    cur = expect_cur(c, &st, 1, 0);
    assert(cur.dw == 24 && c->pen_in == 1 && c->pen_down == 1 && c->pen_frames >= 1);
    assert(c->pen_pressure > 30000 && fabs(c->pen_tilt_x - 15.0) < 0.5 && fabs(c->pen_tilt_y + 10.0) < 0.5 && c->pen_btn == 0x14b);

    dev_host_tablet(2, 0, 210, 140.f, 90.f, 0.75f, 5.f, 5.f, 3);
    expect_cur(c, &st, 0, 1); /* drag: move-only */
    assert(c->pen_btn == 0x14c);

    dev_host_tablet(3, 0, 220, 140.f, 90.f, 0.f, 0.f, 0.f, 0);
    dev_host_tablet(0, 1, 230, 150.f, 95.f, 0.f, 0.f, 0.f, 0); /* switch to eraser */
    expect_cur(c, &st, 0, 2);
    assert(c->pen_up == 1 && c->pen_out == 1 && c->eraser_in == 1);

    dev_host_tablet(4, 1, 240, 0.f, 0.f, 0.f, 0.f, 0.f, 0); /* proximity-out hides */
    cur = expect_cur(c, &st, 0, 1);
    assert(c->eraser_out == 1 && cur.vis == 0);
    dev_host_tablet(0, 0, 250, 100.f, 60.f, 0.f, 0.f, 0.f, 0); /* re-entry re-shows move-only */
    cur = expect_cur(c, &st, 0, 1);
    assert(cur.vis == 1);
    dev_host_tablet(4, 0, 255, 0.f, 0.f, 0.f, 0.f, 0.f, 0);
    dev_host_pointer(0, 260, 110.f, 65.f, 0); /* pointer switches back to cached arrow */
    expect_cur(c, &st, 1, 1);

    for (int i = 0; i < 2; i++) zwp_tablet_tool_v2_destroy(c->tools[i]);
    zwp_tablet_v2_destroy(c->tablet);
    zwp_tablet_seat_v2_destroy(tseat);
    sync_host(c);
    puts("PASS test_touch_and_tablet");
}

static void test_gestures(struct client *c) {
    assert(!(dev_host_caps() & (DEV_CAP_GESTURES | DEV_CAP_PINCH | DEV_CAP_CONSTRAINT)));

    static const struct zwp_pointer_gesture_swipe_v1_listener swl = { .begin = on_swipe_beg, .update = on_swipe_upd, .end = on_swipe_end };
    static const struct zwp_pointer_gesture_pinch_v1_listener pnl = { .begin = on_pinch_beg, .update = on_pinch_upd, .end = on_pinch_end };
    static const struct zwp_pointer_gesture_hold_v1_listener hdl = { .begin = on_hold_beg, .end = on_hold_end };
    struct zwp_pointer_gesture_swipe_v1 *sw = zwp_pointer_gestures_v1_get_swipe_gesture(c->gestures, c->pointer);
    struct zwp_pointer_gesture_pinch_v1 *pn = zwp_pointer_gestures_v1_get_pinch_gesture(c->gestures, c->pointer);
    struct zwp_pointer_gesture_hold_v1 *hd = zwp_pointer_gestures_v1_get_hold_gesture(c->gestures, c->pointer);
    zwp_pointer_gesture_swipe_v1_add_listener(sw, &swl, c);
    zwp_pointer_gesture_pinch_v1_add_listener(pn, &pnl, c);
    zwp_pointer_gesture_hold_v1_add_listener(hd, &hdl, c);
    sync_host(c);
    assert((dev_host_caps() & (DEV_CAP_GESTURES | DEV_CAP_PINCH)) == (DEV_CAP_GESTURES | DEV_CAP_PINCH));

    dev_host_gesture(1, 0, 300, 3, 100.f, 80.f, 0.f, 0.f, 1.f, 0.f, 0);
    dev_host_gesture(1, 1, 310, 3, 100.f, 80.f, 12.f, -6.f, 1.f, 0.f, 0);
    dev_host_gesture(1, 2, 320, 3, 100.f, 80.f, 0.f, 0.f, 1.f, 0.f, 0);
    dev_host_gesture(2, 0, 330, 2, 0.f, 0.f, 0.f, 0.f, 1.f, 0.f, 1); /* pinch at cursor */
    dev_host_gesture(2, 1, 340, 2, 0.f, 0.f, 2.f, 3.f, 1.5f, 22.5f, 1);
    dev_host_gesture(2, 2, 350, 2, 0.f, 0.f, 0.f, 0.f, 1.5f, 22.5f, 1);
    dev_host_gesture(3, 0, 360, 4, 100.f, 80.f, 0.f, 0.f, 1.f, 0.f, 0);
    dev_host_gesture(3, 3, 370, 4, 100.f, 80.f, 0.f, 0.f, 1.f, 0.f, 0);
    dev_host_gesture(1, 0, 380, 3, 100.f, 80.f, 0.f, 0.f, 1.f, 0.f, 0); /* cancelled on blur */
    sync_host(c);
    dev_host_focus(0);
    sync_host(c);
    assert(c->swipe_end == 2 && c->swipe_cancel == 1 && fabs(c->swipe_dx - 12.0) < 0.5);
    assert(c->pinch_end == 1 && fabs(c->pinch_scale - 1.5) < 0.05 && fabs(c->pinch_rot - 22.5) < 0.5);
    assert(c->hold_end == 1 && c->hold_cancel == 1);

    zwp_pointer_gesture_hold_v1_destroy(hd);
    zwp_pointer_gesture_pinch_v1_destroy(pn);
    zwp_pointer_gesture_swipe_v1_destroy(sw);
    sync_host(c);
    puts("PASS test_gestures");
}

static void test_captured_buttons(struct client *c) {
    dev_host_focus(1);
    dev_host_pointer(0, 380, 64, 42, 0);
    dev_host_pointer(4, 381, 0, 0, 0);
    sync_host(c);
    int btns = c->ptr_btns;
    uint32_t serial = c->enter_serial;
    /* Captured clicks carry no position. Recover the last cursor, never (0, 0). */
    dev_host_pointer(5, 382, 0, 0, 0x110);
    dev_host_pointer(6, 383, 0, 0, 0x110);
    sync_host(c);
    assert(c->enter_serial != serial && c->ptr_btns == btns + 2);
    assert(c->ptr_x == 64 && c->ptr_y == 42);
    dev_host_focus(0);
    dev_host_pointer(5, 384, 0, 0, 0x110);
    dev_host_pointer(6, 385, 0, 0, 0x110);
    sync_host(c);
    assert(c->ptr_btns == btns + 2);
    puts("PASS test_captured_buttons");
}

static void test_pointer_motion(struct client *c) {
    static const struct zwp_relative_pointer_v1_listener rpl = { .relative_motion = on_rel };
    struct zwp_relative_pointer_v1 *rp = zwp_relative_pointer_manager_v1_get_relative_pointer(c->rel_mgr, c->pointer);
    zwp_relative_pointer_v1_add_listener(rp, &rpl, c);
    int n = 0;

    /* Confined pointer constraint. */
    dev_host_focus(1);
    dev_host_pointer(0, 400, 60.f, 50.f, 0);
    sync_host(c);
    static const struct zwp_confined_pointer_v1_listener cpl = { .confined = on_confined, .unconfined = on_unconfined };
    struct wl_region *reg = wl_compositor_create_region(c->compositor);
    wl_region_add(reg, 20, 20, 100, 80);
    struct zwp_confined_pointer_v1 *cp = zwp_pointer_constraints_v1_confine_pointer(
        c->constraints, c->surface, c->pointer, reg, ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_PERSISTENT);
    wl_region_destroy(reg);
    zwp_confined_pointer_v1_add_listener(cp, &cpl, c);
    sync_host(c);
    assert(c->confined == 1 && (dev_host_caps() & (DEV_CAP_CONSTRAINT | DEV_CAP_LOCKED)) == DEV_CAP_CONSTRAINT);
    int frames = c->ptr_frames;
    dev_host_pointer(0, 407, 260.f, 50.f, 0);
    expect_motion(c, ++n, 407000, 200, 0); /* Unclipped, in the same frame as absolute motion. */
    assert(c->ptr_frames == frames + 1);
    assert(c->ptr_x == 119 && c->ptr_y == 50);
    dev_host_pointer(0, 408, 260.f, 67.f, 0);
    expect_motion(c, ++n, 408000, 0, 17);
    assert(c->ptr_x == 119 && c->ptr_y == 67);
    dev_host_pointer(0, 409, 240.f, 67.f, 0);
    expect_motion(c, ++n, 409000, -20, 0);
    assert(c->ptr_x == 99 && c->ptr_y == 67);
    dev_host_pointer(0, 410, 260.f, 180.f, 0);
    expect_motion(c, ++n, 410000, 20, 113);
    assert(c->ptr_x == 119 && c->ptr_y == 99);
    zwp_confined_pointer_v1_destroy(cp);
    sync_host(c);

    /* Locked pointer + relative motion + unlock. */
    static const struct zwp_locked_pointer_v1_listener lpl = { .locked = on_locked, .unlocked = on_unlocked };
    struct zwp_locked_pointer_v1 *lp = zwp_pointer_constraints_v1_lock_pointer(
        c->constraints, c->surface, c->pointer, NULL, ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_PERSISTENT);
    zwp_locked_pointer_v1_add_listener(lp, &lpl, c);
    sync_host(c);
    dev_host_wait_ptr_lock(1);
    assert(c->locked == 1 && (dev_host_caps() & (DEV_CAP_CONSTRAINT | DEV_CAP_LOCKED)) == (DEV_CAP_CONSTRAINT | DEV_CAP_LOCKED));

    /* Cursor requests and buffer commits take effect without a motion event. */
    struct dev_cursor cur = dev_cursor_snap();
    assert(cur.shown && cur.vis);
    wl_pointer_set_cursor(c->pointer, c->enter_serial, NULL, 0, 0);
    cur = expect_cur(c, &cur, 0, 1);
    assert(!cur.shown && !cur.vis);
    struct wl_surface *cs = wl_compositor_create_surface(c->compositor);
    wl_pointer_set_cursor(c->pointer, c->enter_serial, cs, 2, 3);
    commit_shm(c, cs, 16, 16, WL_SHM_FORMAT_ARGB8888, 0xff112233U);
    cur = dev_cursor_snap();
    assert(cur.shown && cur.dw == 16 && cur.px == 0xff332211U);
    wl_surface_destroy(cs);
    sync_host(c);

    /* An absolute input arriving before capture still moves the camera.
     * Measure successive samples, even though the cursor stays locked. */
    double fx = c->ptr_x, fy = c->ptr_y;
    frames = c->ptr_frames;
    int motions = c->ptr_motions;
    dev_host_pointer(0, 411, 267.f, 177.f, 0);
    expect_motion(c, ++n, 411000, 7, -3);
    dev_host_pointer(0, 412, 263.f, 179.f, 0);
    expect_motion(c, ++n, 412000, -4, 2);

    /* The Android view now has two pixels per surface unit. Captured
     * counts and logical trackpad deltas are already independent of it. */
    dev_host_bind(1, 640, 400, 240);
    dev_host_pointer(0, 413, 514.f, 320.f, 0); /* Rebase after layout change. */
    dev_host_pointer_relative(14.f, -7.f, 0x100000001LL);
    expect_motion(c, ++n, 0x100000001LL, 14, -7);
    dev_host_pointer_relative(-4.f, 3.f, 0x100000002LL);
    expect_motion(c, ++n, 0x100000002LL, -4, 3);
    dev_host_pointer_delta(420, 9.f, 4.f);
    expect_motion(c, ++n, 420000, 9, 4);
    dev_host_pointer_relative(0.f, 0.f, 421000);
    dev_host_pointer(0, 422, 300.f, 200.f, 0);
    dev_host_pointer(0, 423, 309.f, 194.f, 0);
    expect_motion(c, ++n, 423000, 4.5, -3);
    assert(c->ptr_frames == frames + 6 && c->ptr_motions == motions);
    assert(c->ptr_x == fx && c->ptr_y == fy);

    int btns = c->ptr_btns;
    dev_host_pointer(5, 424, 0, 0, 0x110);
    dev_host_pointer(6, 425, 0, 0, 0x110);
    sync_host(c);
    assert(c->ptr_btns == btns + 2 && c->rel_n == n && c->ptr_motions == motions);

    dev_host_focus(0);
    sync_host(c);
    dev_host_wait_ptr_lock(0);
    dev_host_pointer_relative(40.f, 50.f, 426000);
    dev_host_focus(1);
    dev_host_pointer(0, 427, 80.f, 60.f, 0);
    sync_host(c);
    dev_host_wait_ptr_lock(1);
    assert(c->locked == 2 && c->unlocked == 1 && c->rel_n == n);
    dev_host_pointer_relative(7.f, 4.f, 428000);
    expect_motion(c, ++n, 428000, 7, 4);

    zwp_locked_pointer_v1_set_cursor_position_hint(lp, wl_fixed_from_int(160), wl_fixed_from_int(100));
    wl_surface_commit(c->surface);
    zwp_locked_pointer_v1_set_cursor_position_hint(lp, wl_fixed_from_int(15), wl_fixed_from_int(17));
    sync_host(c); /* Only the first hint has been committed. */
    assert(c->ptr_x == 40 && c->ptr_y == 30);
    btns = c->ptr_btns;
    dev_host_pointer(5, 429, 0, 0, 0x110);
    dev_host_pointer_unlock();
    sync_host(c);
    dev_host_wait_ptr_lock(0);
    assert(c->unlocked == 2 && !(dev_host_caps() & (DEV_CAP_CONSTRAINT | DEV_CAP_LOCKED)));
    assert(c->ptr_btns == btns + 2); /* Escape releases the held button without leaving. */
    cur = dev_cursor_snap();
    assert(cur.x == 320 && cur.y == 200 && c->ptr_x == 160 && c->ptr_y == 100 && c->rel_n == n);

    /* A persistent lock survives host escape. Hover and re-entry cannot rearm it. */
    dev_host_pointer_relative(20.f, -5.f, 430000);
    dev_host_pointer(6, 430, 0, 0, 0x110);
    dev_host_pointer(0, 431, 322, 204, 0);
    sync_host(c);
    assert(c->locked == 2 && c->ptr_btns == btns + 2 && c->rel_n == n && c->ptr_x == 161 && c->ptr_y == 102);
    dev_host_pointer(4, 432, 0, 0, 0);
    dev_host_pointer(0, 433, 324, 206, 0);
    sync_host(c);
    assert(c->locked == 2 && !(dev_host_caps() & DEV_CAP_CONSTRAINT));
    dev_host_pointer(1, 434, 324, 206, 0x110);
    dev_host_pointer(2, 435, 324, 206, 0x110);
    sync_host(c);
    assert(c->locked == 3);
    dev_host_wait_ptr_lock(1);
    zwp_locked_pointer_v1_set_cursor_position_hint(lp, wl_fixed_from_int(90), wl_fixed_from_int(80));
    wl_surface_commit(c->surface);
    zwp_locked_pointer_v1_destroy(lp);
    sync_host(c);
    dev_host_wait_ptr_lock(0);
    cur = dev_cursor_snap();
    assert(cur.x == 180 && cur.y == 160 && c->ptr_x == 90 && c->ptr_y == 80 && c->rel_n == n);
    dev_host_bind(1, 320, 200, 120);
    dev_host_pointer(0, 440, 30.f, 20.f, 0);
    sync_host(c);
    assert(c->rel_n == n);
    frames = c->ptr_frames;
    dev_host_pointer_delta(450, 4.f, -1.f);
    expect_motion(c, ++n, 450000, 4, -1);
    assert(c->ptr_frames == frames + 1 && c->ptr_x == 34 && c->ptr_y == 19);
    dev_host_pointer(0, 460, 319.f, 19.f, 0); /* First absolute sample after relative input. */
    sync_host(c);
    assert(c->rel_n == n);
    motions = c->ptr_motions;
    dev_host_pointer_delta(470, 20.f, 0.f);
    expect_motion(c, ++n, 470000, 20, 0);
    assert(c->ptr_x == 319 && c->ptr_motions == motions);
    zwp_relative_pointer_v1_destroy(rp);
    sync_host(c);
    puts("PASS test_pointer_motion");
}

static void test_constraint_lifetime(struct client *c) {
    static const struct zwp_locked_pointer_v1_listener lpl = { .locked = on_locked, .unlocked = on_unlocked };
    int locks = c->locked, unlocks = c->unlocked;
    dev_host_pointer(0, 480, 40, 40, 0);
    sync_host(c);
    struct wl_region *reg = wl_compositor_create_region(c->compositor);
    wl_region_add(reg, 50, 50, 25, 25);
    struct zwp_locked_pointer_v1 *lp = zwp_pointer_constraints_v1_lock_pointer(
        c->constraints, c->surface, c->pointer, reg, ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_ONESHOT);
    zwp_locked_pointer_v1_add_listener(lp, &lpl, c);
    sync_host(c);
    assert(c->locked == locks);
    dev_host_pointer(0, 481, 60, 60, 0);
    sync_host(c);
    assert(c->locked == ++locks);
    dev_host_wait_ptr_lock(1);

    /* Replacing the region only takes effect on commit. One-shot deactivation
     * destroys the server object during this commit. */
    wl_region_subtract(reg, 50, 50, 25, 25);
    wl_region_add(reg, 30, 30, 15, 15);
    zwp_locked_pointer_v1_set_region(lp, reg);
    wl_region_destroy(reg);
    sync_host(c);
    assert(c->unlocked == unlocks);
    wl_surface_commit(c->surface);
    sync_host(c);
    assert(c->unlocked == ++unlocks);
    dev_host_wait_ptr_lock(0);
    dev_host_pointer(0, 482, 40, 40, 0);
    sync_host(c);
    assert(c->locked == locks);
    zwp_locked_pointer_v1_destroy(lp);

    /* A failed Android capture can be followed by an immediate new request. */
    lp = zwp_pointer_constraints_v1_lock_pointer(
        c->constraints, c->surface, c->pointer, NULL, ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_ONESHOT);
    zwp_locked_pointer_v1_add_listener(lp, &lpl, c);
    sync_host(c);
    assert(c->locked == ++locks);
    dev_host_wait_ptr_lock(1);
    dev_host_pointer_unlock();
    sync_host(c);
    assert(c->unlocked == ++unlocks);
    dev_host_wait_ptr_lock(0);
    zwp_locked_pointer_v1_destroy(lp);
    lp = zwp_pointer_constraints_v1_lock_pointer(
        c->constraints, c->surface, c->pointer, NULL, ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_PERSISTENT);
    zwp_locked_pointer_v1_add_listener(lp, &lpl, c);
    sync_host(c);
    dev_host_pointer(0, 483, 41, 40, 0);
    sync_host(c);
    assert(c->locked == locks && !(dev_host_caps() & DEV_CAP_CONSTRAINT));
    dev_host_focus(0);
    dev_host_focus(1);
    dev_host_pointer(0, 484, 42, 40, 0);
    sync_host(c);
    assert(c->locked == locks + 1);
    dev_host_wait_ptr_lock(1);
    zwp_locked_pointer_v1_destroy(lp);
    sync_host(c);
    dev_host_wait_ptr_lock(0);
    puts("PASS test_constraint_lifetime");
}

static void test_hud(struct client *c) {
    assert(dev_host_hud_stats(1) == 0);
    commit_shm(c, c->surface, 320, 200, WL_SHM_FORMAT_XRGB8888, 0xff102030U);
    uint64_t st = dev_host_hud_stats(0);
    assert(((st >> 62) & 1U) == 1 && (st & 0xffffffU) == 0 && ((st >> 48) & 3U) == 0);

    dev_host_hud_enable(1);
    commit_shm(c, c->surface, 320, 200, WL_SHM_FORMAT_XRGB8888, 0xff203040U);
    struct wl_surface *sub_s = wl_compositor_create_surface(c->compositor);
    struct wl_subsurface *sub = wl_subcompositor_get_subsurface(c->subcomp, sub_s, c->surface);
    wl_subsurface_set_desync(sub);
    struct wl_buffer *sb = make_shm(c, 40, 30, WL_SHM_FORMAT_ARGB8888, 0xffabcdefU);
    wl_surface_attach(sub_s, sb, 0, 0);
    wl_surface_damage(sub_s, 0, 0, 40, 30);
    wl_surface_commit(sub_s);
    wl_surface_commit(c->surface);
    sync_host(c);
    wl_buffer_destroy(sb);
    st = dev_host_hud_stats(0);
    assert((st & 0xffffffU) == 1 && ((st >> 48) & 3U) == 2);
    assert(((st >> 24) & 0xffffffU) >= 1 && ((st >> 50) & 3U) == 2 && ((st >> 58) & 1U) == 1);

    /* DMABUF toplevel + GPU capability bits. */
    dev_host_set_gpu_caps(1, 1, 3);
    int dfd = memfd_create("dev-dma", MFD_CLOEXEC);
    assert(dfd >= 0 && !ftruncate(dfd, 320 * 200 * 4));
    struct zwp_linux_buffer_params_v1 *params = zwp_linux_dmabuf_v1_create_params(c->dmabuf);
    zwp_linux_buffer_params_v1_add(params, dfd, 0, 0, 320 * 4, 0, 0);
    struct wl_buffer *db = zwp_linux_buffer_params_v1_create_immed(params, 320, 200, DRM_FORMAT_XRGB8888, 0);
    zwp_linux_buffer_params_v1_destroy(params);
    close(dfd);
    wl_surface_attach(c->surface, db, 0, 0);
    wl_surface_damage(c->surface, 0, 0, 320, 200);
    wl_surface_commit(c->surface);
    sync_host(c);
    wl_buffer_destroy(db);

    st = dev_host_hud_stats(0);
    uint32_t top = (uint32_t)(st & 0xffffffU), child = (uint32_t)((st >> 24) & 0xffffffU);
    assert(top == 2 && ((st >> 48) & 3U) == 1 && ((st >> 52) & 0xfU) == 0xf && ((st >> 59) & 7U) == 1);

    /* Disable ignores frames; re-enable clears mode bits while preserving counters. */
    dev_host_hud_enable(0);
    commit_shm(c, c->surface, 320, 200, WL_SHM_FORMAT_XRGB8888, 0xff405060U);
    assert((dev_host_hud_stats(0) & 0xffffffU) == top);
    dev_host_hud_enable(1);
    st = dev_host_hud_stats(0);
    assert((st & 0xffffffU) == top && ((st >> 24) & 0xffffffU) == child && ((st >> 48) & 0xfU) == 0 && ((st >> 58) & 1U) == 0);
    commit_shm(c, c->surface, 320, 200, WL_SHM_FORMAT_XRGB8888, 0xff506070U);
    st = dev_host_hud_stats(0);
    assert((st & 0xffffffU) == top + 1 && ((st >> 48) & 3U) == 2);

    dev_host_hud_enable(0);
    wl_subsurface_destroy(sub);
    wl_surface_destroy(sub_s);
    sync_host(c);
    puts("PASS test_hud");
}

int main(void) {
    static const struct wl_registry_listener reg_l = { .global = on_global };
    static const struct xdg_surface_listener xdg_l = { .configure = on_xdg_cfg };
    static const struct wl_pointer_listener ptr_l = {
        .enter = on_ptr_enter, .leave = on_ptr_leave, .motion = on_ptr_motion,
        .button = on_ptr_button, .frame = on_ptr_frame,
    };

    alarm(15);
    setvbuf(stdout, NULL, _IOLBF, 0);
    struct client c = {0};
    c.display = wl_display_connect(dev_host_start());
    assert(c.display);
    c.registry = wl_display_get_registry(c.display);
    wl_registry_add_listener(c.registry, &reg_l, &c);
    sync_host(&c);
    assert(c.compositor && c.subcomp && c.shm && c.seat && c.wm && c.dmabuf &&
           c.gestures && c.constraints && c.rel_mgr && c.tablet_mgr);

    c.pointer = wl_seat_get_pointer(c.seat);
    wl_pointer_add_listener(c.pointer, &ptr_l, &c);
    c.surface = wl_compositor_create_surface(c.compositor);
    c.xdg = xdg_wm_base_get_xdg_surface(c.wm, c.surface);
    c.top = xdg_surface_get_toplevel(c.xdg);
    xdg_surface_add_listener(c.xdg, &xdg_l, &c);
    wl_surface_commit(c.surface);
    assert(wl_display_flush(c.display) >= 0);

    dev_host_open();
    while (!c.configures) assert(wl_display_dispatch(c.display) >= 0);
    commit_shm(&c, c.surface, 320, 200, WL_SHM_FORMAT_XRGB8888, 0xff010203U);

    test_cursor(&c);
    dev_host_pointer(1, 96, 50, 40, 0x110);
    sync_host(&c);
    xdg_toplevel_move(c.top, c.seat, c.enter_serial); // unrelated event
    xdg_toplevel_move(c.top, c.seat, c.button_serial);
    sync_host(&c);
    dev_host_pointer(2, 97, 50, 40, 0x110);
    sync_host(&c);
    xdg_toplevel_resize(c.top, c.seat, c.button_serial, XDG_TOPLEVEL_RESIZE_EDGE_LEFT);
    sync_host(&c);
    assert(dev_host_moves() == 1);
    test_touch_and_tablet(&c);
    test_gestures(&c);
    test_captured_buttons(&c);
    test_pointer_motion(&c);
    test_constraint_lifetime(&c);
    test_hud(&c);

    xdg_toplevel_destroy(c.top);
    xdg_surface_destroy(c.xdg);
    wl_surface_destroy(c.surface);
    wl_pointer_release(c.pointer);
    zwp_tablet_manager_v2_destroy(c.tablet_mgr);
    zwp_relative_pointer_manager_v1_destroy(c.rel_mgr);
    zwp_pointer_constraints_v1_destroy(c.constraints);
    zwp_pointer_gestures_v1_destroy(c.gestures);
    zwp_linux_dmabuf_v1_destroy(c.dmabuf);
    xdg_wm_base_destroy(c.wm);
    wl_seat_release(c.seat);
    wl_shm_destroy(c.shm);
    wl_subcompositor_destroy(c.subcomp);
    wl_compositor_destroy(c.compositor);
    wl_registry_destroy(c.registry);
    assert(wl_display_roundtrip(c.display) >= 0);
    wl_display_disconnect(c.display);
    dev_host_stop();
    puts("ALL device tests PASSED");
    return 0;
}
