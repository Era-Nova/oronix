/*
 * Canonical WLCS (Wayland Conformance Test Suite) server integration plugin
 * for Oronix's wlroots-backed Wayland compositor (libwlbridge.so).
 *
 * Ownership boundary:
 *   - All libwayland-server and wlroots objects belong exclusively to the
 *     compositor service thread (wl_test_server_start -> nativePrepare/Loop/Finish).
 *   - WLCS test threads NEVER touch wlroots objects or g_lock directly; they
 *     interact only via real Unix socket connections, public JNI commands, and
 *     leaf-locked host snapshots (wl_test_window + JNI callbacks).
 */
#include "wl_test_harness.h"
#include <wlcs/display_server.h>
#include <wlcs/pointer.h>
#include <wlcs/touch.h>
#include <wlr/types/wlr_xdg_shell.h>
#include <wlr/util/edges.h>
#include <math.h>

#define WLCS_STAGE_W 1920
#define WLCS_STAGE_H 1080
#define WLCS_STAGE_MM_W 240
#define WLCS_STAGE_MM_H 150
#define WLCS_STAGE_SCALE120 120
#define WLCS_STAGE_REFRESH_MHZ 60000
#define WLCS_MAX_PENDING_POS 64
#define WLCS_MAX_PTR_BTNS 8

static const jclass k_fake_cls = (jclass)(uintptr_t)1;

/* Full production protocol set advertised by the wlroots compositor in default
 * headless/wl_shm mode (never under-report or filter to hide gaps). */
static const WlcsExtensionDescriptor k_supported_extensions[] = {
    { "wl_compositor", 6 },
    { "wl_shm", 1 },
    { "xdg_wm_base", 3 },
    { "wl_seat", 9 },
    { "wl_output", 4 },
    { "zxdg_output_manager_v1", 3 },
    { "zxdg_decoration_manager_v1", 1 },
    { "wl_subcompositor", 1 },
    { "wl_data_device_manager", 3 },
    { "zwp_primary_selection_device_manager_v1", 1 },
    { "wp_fractional_scale_manager_v1", 1 },
    { "wp_viewporter", 1 },
    { "zwp_text_input_manager_v3", 1 },
    { "xdg_activation_v1", 1 },
    { "zwp_tablet_manager_v2", 1 },
    { "zwp_relative_pointer_manager_v1", 1 },
    { "zwp_pointer_constraints_v1", 1 },
    { "xdg_wm_dialog_v1", 1 },
    { "zwp_pointer_gestures_v1", 3 },
    { "wp_presentation", 1 },
};

static const WlcsIntegrationDescriptor k_integration_descriptor = {
    .version = WLCS_INTEGRATION_DESCRIPTOR_VERSION,
    .num_extensions = sizeof(k_supported_extensions) / sizeof(k_supported_extensions[0]),
    .supported_extensions = k_supported_extensions,
};

// The test WM owns the interaction. Only a committed buffer updates the
// input region and target size. Zero edges denotes a move.
struct stage_grab {
    int id;
    uint32_t edges;
    double start_x, start_y;
    struct wlr_box original;
};

struct wlcs_stage_win {
    int in_use;
    int win_id;
    int32_t x, y;
    int32_t w, h;
    int offset_x, offset_y;
    struct sockaddr_un peer_addr;
    socklen_t addr_len;
    uint32_t surface_id;
    pixman_region32_t input;
    uint64_t z_order;
    ANativeWindow fake_nw;
};

struct wlcs_pending_pos {
    int in_use;
    socklen_t addr_len;
    struct sockaddr_un peer_addr;
    uint32_t surf_id;
    int32_t x, y;
};

struct wlcs_oronix_server {
    WlcsDisplayServer base;
    char sock_path[108];
    int started;
    uint64_t z_seq;
    int focused_win_id;
    int locked_win_id;
    int cur_ptr_win_id;
    uint32_t ptr_btns[WLCS_MAX_PTR_BTNS];
    int ptr_nbtns;
    double ptr_x, ptr_y;
    int ptr_pos_init;
    struct stage_grab grab;
    int32_t next_touch_id;
    struct wlcs_stage_win stage[MAX_WINS];
    struct wlcs_pending_pos pending_pos[WLCS_MAX_PENDING_POS];
};

struct wlcs_oronix_pointer {
    WlcsPointer base;
    struct wlcs_oronix_server *srv;
};

struct wlcs_oronix_touch {
    WlcsTouch base;
    struct wlcs_oronix_server *srv;
    int32_t touch_id;
    int down;
    int active_win_id;
    double origin_x, origin_y;
};

struct wlcs_hit {
    int win_id;
    double base_x;
    double base_y;
    double local_x;
    double local_y;
};

/* Pure leaf lock protecting WLCS stage state.
 * NEVER acquire g_lock, touch wlroots, or call JNI while holding g_stage_lock. */
static pthread_mutex_t g_stage_lock = PTHREAD_MUTEX_INITIALIZER;
static struct wlcs_oronix_server *g_active_srv = NULL;
static uint32_t g_sock_seq = 0;

/* ============================================================================
 * 1. Stage helpers (caller holds g_stage_lock)
 * ============================================================================ */

static struct wlcs_stage_win *stage_find_win_locked(struct wlcs_oronix_server *srv, int win_id) {
    if (!srv || win_id <= 0) return NULL;
    for (int i = 0; i < MAX_WINS; i++) {
        if (srv->stage[i].in_use && srv->stage[i].win_id == win_id) {
            return &srv->stage[i];
        }
    }
    return NULL;
}

static struct wlcs_stage_win *stage_create_win_locked(struct wlcs_oronix_server *srv, int win_id) {
    for (int i = 0; i < MAX_WINS; i++) {
        if (!srv->stage[i].in_use) {
            struct wlcs_stage_win *sw = &srv->stage[i];
            memset(sw, 0, sizeof(*sw));
            sw->in_use = 1;
            sw->win_id = win_id;
            sw->z_order = ++srv->z_seq;
            sw->fake_nw.dummy = win_id;
            pixman_region32_init(&sw->input);
            return sw;
        }
    }
    return NULL;
}

static bool same_address(const struct sockaddr_un *a, socklen_t alen,
                         const struct sockaddr_un *b, socklen_t blen) {
    return alen > sizeof(sa_family_t) && alen == blen && !memcmp(a, b, alen);
}

static void stage_take_pending_pos_locked(struct wlcs_oronix_server *srv,
                                         const struct sockaddr_un *addr, socklen_t alen,
                                         uint32_t surf_id, int32_t *out_x, int32_t *out_y) {
    for (int i = 0; i < WLCS_MAX_PENDING_POS; i++) {
        struct wlcs_pending_pos *pp = &srv->pending_pos[i];
        if (pp->in_use && pp->surf_id == surf_id &&
            same_address(&pp->peer_addr, pp->addr_len, addr, alen)) {
            *out_x = pp->x;
            *out_y = pp->y;
            pp->in_use = 0;
            return;
        }
    }
}

static void stage_store_pending_pos_locked(struct wlcs_oronix_server *srv,
                                           const struct sockaddr_un *addr, socklen_t alen,
                                           uint32_t surf_id, int32_t x, int32_t y) {
    int free_slot = -1;
    for (int i = 0; i < WLCS_MAX_PENDING_POS; i++) {
        struct wlcs_pending_pos *pp = &srv->pending_pos[i];
        if (pp->in_use && pp->surf_id == surf_id &&
            same_address(&pp->peer_addr, pp->addr_len, addr, alen)) {
            pp->x = x;
            pp->y = y;
            return;
        }
        if (free_slot < 0 && !pp->in_use) free_slot = i;
    }
    if (free_slot < 0) free_slot = 0;
    srv->pending_pos[free_slot] = (struct wlcs_pending_pos){
        .in_use = 1,
        .addr_len = alen,
        .peer_addr = *addr,
        .surf_id = surf_id,
        .x = x,
        .y = y,
    };
}

static void stage_ptr_btn_add_locked(struct wlcs_oronix_server *srv, uint32_t btn) {
    for (int i = 0; i < srv->ptr_nbtns; i++) {
        if (srv->ptr_btns[i] == btn) return;
    }
    if (srv->ptr_nbtns < WLCS_MAX_PTR_BTNS) {
        srv->ptr_btns[srv->ptr_nbtns++] = btn;
    }
}

static void stage_ptr_btn_remove_locked(struct wlcs_oronix_server *srv, uint32_t btn) {
    for (int i = 0; i < srv->ptr_nbtns; i++) {
        if (srv->ptr_btns[i] == btn) {
            srv->ptr_btns[i] = srv->ptr_btns[--srv->ptr_nbtns];
            return;
        }
    }
}

/* ============================================================================
 * 2. Production SHM copy hook (real SIGBUS exercise) & JNI callback hooks
 * ============================================================================ */

static int wlcs_on_present_shm(struct wlgpu_win *gw, uint32_t expected_gen,
                               const uint8_t *src_base, uint32_t src_stride,
                               uint32_t bw, uint32_t bh, int opaque) {
    (void)gw; (void)expected_gen;
    if (!src_base || bw == 0 || bh == 0) return 1;

    uint32_t stack_row[2048];
    uint32_t *row = stack_row;
    if (bw > (uint32_t)(sizeof(stack_row) / sizeof(stack_row[0]))) {
        row = malloc((size_t)bw * sizeof(uint32_t));
        if (!row) return 0;
    }

    int ok = 1;
    for (uint32_t y = 0; y < bh; y++) {
        if (!wl_shm_copy_bgra(row, bw, src_base + (size_t)y * src_stride,
                              src_stride, bw, 1U, opaque)) {
            ok = 0;
            break;
        }
    }
    if (row != stack_row) free(row);
    if (!ok) return -1; /* signals SIGBUS / unreadable SHM back to compositor */
    return 1;
}

static void pointer_move_to(struct wlcs_oronix_server *srv, double gx, double gy);
static void pointer_sync_hover(struct wlcs_oronix_server *srv, double gx, double gy, int force_motion);

static void stage_begin_grab(int id, int request, uint32_t edges) {
    if (request == WL_TOPLEVEL_REQ_MOVE) edges = 0;
    else if (request != WL_TOPLEVEL_REQ_RESIZE || !edges) return;

    pthread_mutex_lock(&g_stage_lock);
    struct wlcs_oronix_server *srv = g_active_srv;
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, id);
    bool start = sw && !srv->grab.id && !srv->locked_win_id &&
        srv->cur_ptr_win_id == id && srv->ptr_nbtns == 1 && sw->w && sw->h;
    if (start) {
        srv->grab = (struct stage_grab){
            .id = id, .edges = edges, .start_x = srv->ptr_x, .start_y = srv->ptr_y,
            .original = { sw->x - sw->offset_x, sw->y - sw->offset_y, sw->w, sw->h },
        };
        srv->cur_ptr_win_id = 0;
    }
    pthread_mutex_unlock(&g_stage_lock);
    if (start) Java_today_honkai_oronix_WaylandServer_nativePointer(
        &g_wl_jni_env, k_fake_cls, id, 0, 4 /* leave */, wl_test_now_ms(), 0, 0, 0);
}

static int stage_extent(int value, int min, int max) {
    if (max > 0 && value > max) return max;
    if (value < min) return min;
    return value > 0 ? value : 1;
}

static struct wlr_box stage_drag(const struct stage_grab *grab, double x, double y,
                                 const struct wlr_xdg_toplevel_state *limits) {
    struct wlr_box box = grab->original;
    int dx = lround(x - grab->start_x), dy = lround(y - grab->start_y);
    uint32_t edges = grab->edges;
    if (!edges) {
        box.x += dx;
        box.y += dy;
    } else {
        if (edges & WLR_EDGE_LEFT) box.width -= dx;
        if (edges & WLR_EDGE_RIGHT) box.width += dx;
        if (edges & WLR_EDGE_TOP) box.height -= dy;
        if (edges & WLR_EDGE_BOTTOM) box.height += dy;
        box.width = stage_extent(box.width, limits->min_width, limits->max_width);
        box.height = stage_extent(box.height, limits->min_height, limits->max_height);
        if (edges & WLR_EDGE_LEFT) box.x += grab->original.width - box.width;
        if (edges & WLR_EDGE_TOP) box.y += grab->original.height - box.height;
    }
    return box;
}

// The stage chooses the Android target. wlroots still resolves the exact
// surface, implicit grabs and local coordinates in the real JNI input path.
static void collect_input(struct wlr_surface *surface, int x, int y, void *data) {
    pixman_region32_t *input = data;
    int count;
    const pixman_box32_t *rects = pixman_region32_rectangles(&surface->input_region, &count);
    for (int i = 0; i < count; i++) {
        const pixman_box32_t *r = &rects[i];
        pixman_region32_union_rect(input, input, x + r->x1, y + r->y1,
                                   r->x2 - r->x1, r->y2 - r->y1);
    }
}

static void stage_close(int id) {
    int restore = 0;
    double px = 0, py = 0;
    bool hover = false;
    pthread_mutex_lock(&g_stage_lock);
    struct wlcs_oronix_server *srv = g_active_srv;
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, id);
    if (sw) {
        pixman_region32_fini(&sw->input);
        sw->in_use = 0;
        if (srv->grab.id == id || srv->cur_ptr_win_id == id) {
            srv->grab = (struct stage_grab){0};
            hover = srv->ptr_pos_init;
            px = srv->ptr_x;
            py = srv->ptr_y;
            srv->cur_ptr_win_id = 0;
            srv->ptr_nbtns = 0;
        }
        if (srv->locked_win_id == id) srv->locked_win_id = 0;
        if (srv->focused_win_id == id) {
            uint64_t best = 0;
            for (int i = 0; i < MAX_WINS; i++) {
                struct wlcs_stage_win *other = &srv->stage[i];
                if (other->in_use && other->z_order > best) {
                    best = other->z_order;
                    restore = other->win_id;
                }
            }
            srv->focused_win_id = restore;
            hover = srv->ptr_pos_init;
            px = srv->ptr_x;
            py = srv->ptr_y;
        }
    }
    pthread_mutex_unlock(&g_stage_lock);
    if (restore) {
        Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
            &g_wl_jni_env, k_fake_cls, restore, JNI_TRUE);
    }
    if (hover) pointer_sync_hover(srv, px, py, 1);
}

static void stage_window(int id, struct wlr_xdg_surface *base) {
    if (!base) {
        stage_close(id);
        return;
    }
    // Complete the test WM's synchronous response before flushing a client's
    // sync reply. Calling JNI from here only queues work for the service loop.
    drain_cbs(&g_wl_jni_env);
    // Copy the committed tree before flush. A null attachment keeps the host,
    // but contributes no input. Include CSD margins and extending subsurfaces.
    pixman_region32_t input;
    pixman_region32_init(&input);
    struct wlr_box box = base->geometry;
    bool mapped = base->surface->mapped && !wlr_box_empty(&box);
    if (mapped) {
        wlr_xdg_surface_for_each_surface(base, collect_input, &input);
        pixman_region32_translate(&input, -box.x, -box.y);
    }
    struct wlr_xdg_toplevel_state limits = base->toplevel->current;
    bool automatic = wlr_box_empty(&base->current.geometry);
    pthread_mutex_lock(&g_stage_lock);
    struct wlcs_oronix_server *srv = g_active_srv;
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, id);
    bool opened = !sw;
    if (opened) {
        pthread_mutex_unlock(&g_stage_lock);
        struct sockaddr_un peer = {0};
        socklen_t len = sizeof(peer);
        int fd = wl_client_get_fd(wl_resource_get_client(base->surface->resource));
        if (getpeername(fd, (struct sockaddr *)&peer, &len) || len > sizeof(peer)) abort();
        uint32_t sid = wl_resource_get_id(base->surface->resource);
        pthread_mutex_lock(&g_stage_lock);
        sw = stage_create_win_locked(srv, id);
        if (!sw) abort();
        sw->peer_addr = peer;
        sw->addr_len = len;
        sw->surface_id = sid;
        stage_take_pending_pos_locked(srv, &peer, len, sid, &sw->x, &sw->y);
        srv->focused_win_id = id;
    }
    // An implicit geometry grows with its children. Keep the root wl_surface
    // at its assigned position as the bounding box changes around it.
    int ox = automatic && mapped ? box.x : 0, oy = automatic && mapped ? box.y : 0;
    bool moved = ox != sw->offset_x || oy != sw->offset_y;
    sw->x += ox - sw->offset_x;
    sw->y += oy - sw->offset_y;
    sw->offset_x = ox;
    sw->offset_y = oy;
    bool resize = mapped && (sw->w != box.width || sw->h != box.height);
    bool rehit = srv->ptr_pos_init && (moved || !pixman_region32_equal(&sw->input, &input));
    struct wlr_box proposal = {0};
    bool resizing = false;
    if (srv->grab.id == id) {
        if (mapped) {
            struct wlr_box next = stage_drag(&srv->grab, srv->ptr_x, srv->ptr_y, &limits);
            moved |= sw->x != next.x + ox || sw->y != next.y + oy;
            sw->x = next.x + ox;
            sw->y = next.y + oy;
            if (srv->grab.edges) {
                proposal = next;
                resizing = srv->ptr_nbtns > 0;
            }
        }
        if (!mapped || !srv->ptr_nbtns) {
            srv->grab = (struct stage_grab){0};
            srv->ptr_nbtns = 0;
            rehit = true;
        }
    }
    pixman_region32_fini(&sw->input);
    sw->input = input;
    if (resize) {
        sw->w = box.width;
        sw->h = box.height;
    }
    int x = sw->x, y = sw->y;
    double px = srv->ptr_x, py = srv->ptr_y;
    pthread_mutex_unlock(&g_stage_lock);

    if (proposal.width) {
        struct wlr_xdg_toplevel *top = base->toplevel;
        if (top->scheduled.width != proposal.width || top->scheduled.height != proposal.height)
            wlr_xdg_toplevel_set_size(top, proposal.width, proposal.height);
        if (top->scheduled.resizing != resizing) wlr_xdg_toplevel_set_resizing(top, resizing);
    }
    if (opened || moved) wl_test_set_window_stage(id, x, y, WLCS_STAGE_W, WLCS_STAGE_H);
    if (opened) Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
        &g_wl_jni_env, k_fake_cls, id, JNI_TRUE);
    if (opened || resize) {
        int w = mapped ? box.width : WLCS_STAGE_W;
        int h = mapped ? box.height : WLCS_STAGE_H;
        Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
            &g_wl_jni_env, k_fake_cls, id, (jobject)&sw->fake_nw,
            w, h, WLCS_STAGE_W, WLCS_STAGE_H, WLCS_STAGE_SCALE120, WIN_FLAG_UNMAXIMIZED);
    }
    if (rehit) pointer_sync_hover(srv, px, py, 1);
}

static void wlcs_jni_call_static_void(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)cls;
    if (mid == g_mid_toplevel_req) {
        int id = va_arg(ap, jint);
        int request = va_arg(ap, jint);
        stage_begin_grab(id, request, va_arg(ap, jint));
    } else if (mid == g_mid_ptr_lock) {
        int win_id = (int)va_arg(ap, jint);
        int locked = (int)va_arg(ap, jint);
        pthread_mutex_lock(&g_stage_lock);
        if (g_active_srv) {
            if (locked) g_active_srv->locked_win_id = win_id;
            else if (g_active_srv->locked_win_id == win_id) g_active_srv->locked_win_id = 0;
        }
        pthread_mutex_unlock(&g_stage_lock);
    } else if (mid == g_mid_vsync) {
        int win_id = (int)va_arg(ap, jint);
        Java_today_honkai_oronix_WaylandServer_nativeVsync(
            env, k_fake_cls, (jint)win_id, (jlong)wl_test_now_ns());
    }
}

static const struct wl_test_jni_hooks k_wlcs_jni_hooks = {
    .call_static_void = wlcs_jni_call_static_void,
    .window = stage_window,
};

/* ============================================================================
 * 3. 2D Virtual Stage Hit-Testing & Focus (zero wlroots access on test thread)
 * ============================================================================ */

static int stage_hit_test(struct wlcs_oronix_server *srv, double gx, double gy,
                          struct wlcs_hit *out) {
    memset(out, 0, sizeof(*out));
    pthread_mutex_lock(&g_stage_lock);
    uint64_t best = 0;
    for (int i = 0; i < MAX_WINS; i++) {
        struct wlcs_stage_win *sw = &srv->stage[i];
        if (!sw->in_use || sw->z_order <= best) continue;
        double x = gx - sw->x, y = gy - sw->y;
        if (!pixman_region32_contains_point(&sw->input, floor(x), floor(y), NULL)) continue;
        best = sw->z_order;
        *out = (struct wlcs_hit){ sw->win_id, sw->x, sw->y, x, y };
    }
    pthread_mutex_unlock(&g_stage_lock);
    return best != 0;
}

static void stage_focus_win(struct wlcs_oronix_server *srv, int win_id) {
    if (!srv || win_id <= 0) return;
    int changed = 0;
    pthread_mutex_lock(&g_stage_lock);
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, win_id);
    if (sw) sw->z_order = ++srv->z_seq;
    if (srv->focused_win_id != win_id) {
        srv->focused_win_id = win_id;
        changed = 1;
    }
    pthread_mutex_unlock(&g_stage_lock);

    if (changed) {
        Java_today_honkai_oronix_WaylandServer_nativeSetFocus(
            &g_wl_jni_env, k_fake_cls, (jint)win_id, JNI_TRUE);
    }
}

/* Grabs and constraints select a window. The compositor alone decides
 * how that window's pointer moves and which relative events to send. */
static bool stage_query_ptr_hold(struct wlcs_oronix_server *srv, double gx, double gy,
                                 struct wlcs_hit *out) {
    pthread_mutex_lock(&g_stage_lock);
    int wid = srv->cur_ptr_win_id > 0 ? srv->cur_ptr_win_id : srv->locked_win_id;
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, wid);
    if (sw && out) *out = (struct wlcs_hit){ wid, sw->x, sw->y, gx - sw->x, gy - sw->y };
    bool held = srv->ptr_nbtns > 0 || srv->locked_win_id == wid;
    pthread_mutex_unlock(&g_stage_lock);
    return sw && (held || Java_today_honkai_oronix_WaylandServer_nativeHasActivePointerConstraint(
        &g_wl_jni_env, k_fake_cls, (jint)wid));
}

/* ============================================================================
 * 4. WlcsPointer implementation
 * ============================================================================ */

static void pointer_move_to(struct wlcs_oronix_server *srv, double gx, double gy) {
    pthread_mutex_lock(&g_stage_lock);
    if (srv->grab.id) {
        srv->ptr_x = gx;
        srv->ptr_y = gy;
        pthread_mutex_unlock(&g_stage_lock);
        wake_server();
        return;
    }
    pthread_mutex_unlock(&g_stage_lock);
    uint32_t tms = wl_test_now_ms();
    struct wlcs_hit hit;
    int got = stage_query_ptr_hold(srv, gx, gy, &hit) || stage_hit_test(srv, gx, gy, &hit);

    int prev_wid = 0;
    pthread_mutex_lock(&g_stage_lock);
    prev_wid = srv->cur_ptr_win_id;
    srv->ptr_x = gx;
    srv->ptr_y = gy;
    srv->ptr_pos_init = 1;
    srv->cur_ptr_win_id = got ? hit.win_id : 0;
    pthread_mutex_unlock(&g_stage_lock);

    if (prev_wid > 0 && prev_wid != (got ? hit.win_id : 0)) {
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, k_fake_cls, (jint)prev_wid, 0, 4 /* leave */,
            (jint)tms, 0.0f, 0.0f, 0);
    }
    if (got) {
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, k_fake_cls, (jint)hit.win_id, 0, 0 /* motion */,
            (jint)tms, (jfloat)hit.local_x, (jfloat)hit.local_y, 0);
    }
}

static void pointer_sync_hover(struct wlcs_oronix_server *srv, double gx, double gy, int force_motion) {
    pthread_mutex_lock(&g_stage_lock);
    bool grabbing = srv->grab.id != 0;
    pthread_mutex_unlock(&g_stage_lock);
    if (grabbing) return;
    if (stage_query_ptr_hold(srv, gx, gy, NULL)) return;

    struct wlcs_hit hit;
    int got = stage_hit_test(srv, gx, gy, &hit);
    pthread_mutex_lock(&g_stage_lock);
    int cur_wid = srv->cur_ptr_win_id;
    pthread_mutex_unlock(&g_stage_lock);

    int new_wid = got ? hit.win_id : 0;
    if (new_wid != cur_wid || (force_motion && got)) {
        pointer_move_to(srv, gx, gy);
    }
}

static void wlcs_pointer_move_absolute(WlcsPointer *ptr, wl_fixed_t x, wl_fixed_t y) {
    struct wlcs_oronix_pointer *p = (struct wlcs_oronix_pointer *)ptr;
    if (!p || !p->srv) return;
    pointer_move_to(p->srv, wl_fixed_to_double(x), wl_fixed_to_double(y));
}

static void wlcs_pointer_move_relative(WlcsPointer *ptr, wl_fixed_t dx, wl_fixed_t dy) {
    struct wlcs_oronix_pointer *p = (struct wlcs_oronix_pointer *)ptr;
    if (!p || !p->srv) return;
    struct wlcs_oronix_server *srv = p->srv;
    double ddx = wl_fixed_to_double(dx);
    double ddy = wl_fixed_to_double(dy);

    double nx = ddx, ny = ddy;
    pthread_mutex_lock(&g_stage_lock);
    if (srv->ptr_pos_init) {
        nx = srv->ptr_x + ddx;
        ny = srv->ptr_y + ddy;
    }
    pthread_mutex_unlock(&g_stage_lock);
    /* The compositor derives relative motion from the same host sample. */
    pointer_move_to(srv, nx, ny);
}

static void wlcs_pointer_button_down(WlcsPointer *ptr, int button) {
    struct wlcs_oronix_pointer *p = (struct wlcs_oronix_pointer *)ptr;
    if (!p || !p->srv) return;
    struct wlcs_oronix_server *srv = p->srv;
    uint32_t tms = wl_test_now_ms();

    pthread_mutex_lock(&g_stage_lock);
    if (srv->grab.id) {
        stage_ptr_btn_add_locked(srv, (uint32_t)button);
        pthread_mutex_unlock(&g_stage_lock);
        return;
    }
    double gx = srv->ptr_x;
    double gy = srv->ptr_y;
    pthread_mutex_unlock(&g_stage_lock);

    struct wlcs_hit hit;
    bool held = stage_query_ptr_hold(srv, gx, gy, &hit);
    if (!held && !stage_hit_test(srv, gx, gy, &hit)) return;

    int prev_wid = 0;
    pthread_mutex_lock(&g_stage_lock);
    prev_wid = srv->cur_ptr_win_id;
    srv->cur_ptr_win_id = hit.win_id;
    stage_ptr_btn_add_locked(srv, (uint32_t)button);
    pthread_mutex_unlock(&g_stage_lock);

    if (prev_wid > 0 && prev_wid != hit.win_id) {
        Java_today_honkai_oronix_WaylandServer_nativePointer(
            &g_wl_jni_env, k_fake_cls, (jint)prev_wid, 0, 4 /* leave */,
            (jint)tms, 0.0f, 0.0f, 0);
    }
    if (!held) stage_focus_win(srv, hit.win_id);
    Java_today_honkai_oronix_WaylandServer_nativePointer(
        &g_wl_jni_env, k_fake_cls, (jint)hit.win_id, 0, 1 /* down */,
        (jint)tms, (jfloat)hit.local_x, (jfloat)hit.local_y, (jint)button);
}

static void wlcs_pointer_button_up(WlcsPointer *ptr, int button) {
    struct wlcs_oronix_pointer *p = (struct wlcs_oronix_pointer *)ptr;
    if (!p || !p->srv) return;
    struct wlcs_oronix_server *srv = p->srv;
    uint32_t tms = wl_test_now_ms();

    int cur_wid = 0;
    double gx = 0.0, gy = 0.0;
    double bx = 0.0, by = 0.0;
    int remaining = 0;

    pthread_mutex_lock(&g_stage_lock);
    stage_ptr_btn_remove_locked(srv, (uint32_t)button);
    remaining = srv->ptr_nbtns;
    if (srv->grab.id) {
        pthread_mutex_unlock(&g_stage_lock);
        if (!remaining) wake_server();
        return;
    }
    gx = srv->ptr_x;
    gy = srv->ptr_y;
    cur_wid = srv->cur_ptr_win_id > 0 ? srv->cur_ptr_win_id : srv->locked_win_id;
    struct wlcs_stage_win *sw = stage_find_win_locked(srv, cur_wid);
    if (sw) {
        bx = (double)sw->x;
        by = (double)sw->y;
    } else {
        cur_wid = 0;
    }
    pthread_mutex_unlock(&g_stage_lock);

    if (cur_wid <= 0) return;

    Java_today_honkai_oronix_WaylandServer_nativePointer(
        &g_wl_jni_env, k_fake_cls, (jint)cur_wid, 0, 2 /* up */,
        (jint)tms, (jfloat)(gx - bx), (jfloat)(gy - by), (jint)button);

    if (!remaining && !stage_query_ptr_hold(srv, gx, gy, NULL)) {
        struct wlcs_hit hit;
        if (!stage_hit_test(srv, gx, gy, &hit) || hit.win_id != cur_wid)
            pointer_move_to(srv, gx, gy);
    }
}

static void wlcs_pointer_destroy(WlcsPointer *ptr) {
    free(ptr);
}

/* ============================================================================
 * 5. WlcsTouch implementation
 * ============================================================================ */

/* Note: despite touch.h typing x/y as wl_fixed_t, upstream WLCS passes raw
 * integer compositor pixel coordinates to touch_down and touch_move. */
static void wlcs_touch_down(WlcsTouch *touch, wl_fixed_t x, wl_fixed_t y) {
    struct wlcs_oronix_touch *t = (struct wlcs_oronix_touch *)touch;
    if (!t || !t->srv) return;
    double gx = (double)x;
    double gy = (double)y;

    struct wlcs_hit hit;
    if (!stage_hit_test(t->srv, gx, gy, &hit)) {
        t->down = 0;
        t->active_win_id = 0;
        return;
    }

    stage_focus_win(t->srv, hit.win_id);
    t->down = 1;
    t->active_win_id = hit.win_id;
    t->origin_x = hit.base_x;
    t->origin_y = hit.base_y;

    uint32_t tms = wl_test_now_ms();
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)hit.win_id, 0,
        0 /* down */, (jint)tms, (jint)t->touch_id,
        (jfloat)hit.local_x, (jfloat)hit.local_y);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)hit.win_id, 0,
        3 /* frame */, (jint)tms, 0, 0.0f, 0.0f);
}

static void wlcs_touch_move(WlcsTouch *touch, wl_fixed_t x, wl_fixed_t y) {
    struct wlcs_oronix_touch *t = (struct wlcs_oronix_touch *)touch;
    if (!t || !t->srv || !t->down || t->active_win_id <= 0) return;
    double lx = (double)x - t->origin_x;
    double ly = (double)y - t->origin_y;
    uint32_t tms = wl_test_now_ms();
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)t->active_win_id, 0,
        1 /* motion */, (jint)tms, (jint)t->touch_id, (jfloat)lx, (jfloat)ly);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)t->active_win_id, 0,
        3 /* frame */, (jint)tms, 0, 0.0f, 0.0f);
}

static void wlcs_touch_up(WlcsTouch *touch) {
    struct wlcs_oronix_touch *t = (struct wlcs_oronix_touch *)touch;
    if (!t || !t->srv || !t->down || t->active_win_id <= 0) return;
    uint32_t tms = wl_test_now_ms();
    int wid = t->active_win_id;
    t->down = 0;
    t->active_win_id = 0;
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)wid, 0,
        2 /* up */, (jint)tms, (jint)t->touch_id, 0.0f, 0.0f);
    Java_today_honkai_oronix_WaylandServer_nativeTouch(
        &g_wl_jni_env, k_fake_cls, (jint)wid, 0,
        3 /* frame */, (jint)tms, 0, 0.0f, 0.0f);
}

static void wlcs_touch_destroy(WlcsTouch *touch) {
    struct wlcs_oronix_touch *t = (struct wlcs_oronix_touch *)touch;
    if (t && t->down) wlcs_touch_up(touch);
    free(t);
}

/* ============================================================================
 * 6. WlcsDisplayServer & WlcsServerIntegration entrypoints
 * ============================================================================ */

static void wlcs_server_start(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv || srv->started) return;

    signal(SIGPIPE, SIG_IGN);
    wl_test_gpu_reset();
    g_wl_gpu.present_shm_rc = 1;
    g_wl_gpu.present_rgba_rc = 1;
    g_wl_gpu.ops.on_present_shm = wlcs_on_present_shm;
    wl_test_jni_set_hooks(&k_wlcs_jni_hooks);

    pthread_mutex_lock(&g_stage_lock);
    memset(srv->stage, 0, sizeof(srv->stage));
    memset(srv->pending_pos, 0, sizeof(srv->pending_pos));
    srv->z_seq = 0;
    srv->focused_win_id = 0;
    srv->locked_win_id = 0;
    srv->cur_ptr_win_id = 0;
    srv->ptr_nbtns = 0;
    srv->ptr_x = 0.0;
    srv->ptr_y = 0.0;
    srv->ptr_pos_init = 0;
    srv->grab = (struct stage_grab){0};
    srv->next_touch_id = 0;
    g_active_srv = srv;
    pthread_mutex_unlock(&g_stage_lock);

    uint32_t seq = __atomic_add_fetch(&g_sock_seq, 1U, __ATOMIC_RELAXED);
    snprintf(srv->sock_path, sizeof(srv->sock_path),
             "/tmp/ow-%ld-%u.sock", (long)getpid(), seq);

    jboolean ok = wl_test_server_start(
        &g_wl_jni_env, k_fake_cls, (jstring)srv->sock_path,
        WLCS_STAGE_W, WLCS_STAGE_H, WLCS_STAGE_MM_W, WLCS_STAGE_MM_H,
        WLCS_STAGE_SCALE120, WLCS_STAGE_REFRESH_MHZ);
    srv->started = (ok == JNI_TRUE) ? 1 : 0;
}

static void wlcs_server_stop(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv) return;
    if (srv->started) {
        if (wl_test_server_stop() != 0) abort();
        srv->started = 0;
    }

    pthread_mutex_lock(&g_stage_lock);
    if (g_active_srv == srv) g_active_srv = NULL;
    memset(srv->stage, 0, sizeof(srv->stage));
    memset(srv->pending_pos, 0, sizeof(srv->pending_pos));
    srv->focused_win_id = 0;
    srv->locked_win_id = 0;
    srv->cur_ptr_win_id = 0;
    srv->ptr_nbtns = 0;
    pthread_mutex_unlock(&g_stage_lock);

    wl_test_jni_reset();
    wl_test_gpu_reset();
}

static int wlcs_server_create_client_socket(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv || !srv->started) return -1;

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    /* Linux autobind assigns a unique abstract Unix address to this client
     * socket so getpeername(wl_client_get_fd()) in stage_window()
     * correlates cleanly with getsockname(wl_display_get_fd(client)). */
    struct sockaddr_un local;
    memset(&local, 0, sizeof(local));
    local.sun_family = AF_UNIX;
    if (bind(fd, (struct sockaddr *)&local, sizeof(sa_family_t)) != 0) {
        close(fd);
        return -1;
    }

    struct sockaddr_un peer;
    memset(&peer, 0, sizeof(peer));
    peer.sun_family = AF_UNIX;
    snprintf(peer.sun_path, sizeof(peer.sun_path), "%s", srv->sock_path);
    socklen_t peer_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) +
                                     strlen(peer.sun_path) + 1);
    int rc = -1;
    for (int attempt = 0; attempt < 50; attempt++) {
        rc = connect(fd, (struct sockaddr *)&peer, peer_len);
        if (rc == 0) break;
        if (errno == EINTR) continue;
        if (errno == EAGAIN) {
            usleep(2000);
            continue;
        }
        break;
    }
    if (rc != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void wlcs_server_position_window_absolute(WlcsDisplayServer *server,
                                                 wl_display *client,
                                                 wl_surface *surface,
                                                 int x, int y) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv || !client || !surface) return;

    int cfd = wl_display_get_fd(client);
    uint32_t sid = wl_proxy_get_id((struct wl_proxy *)surface);
    if (cfd < 0 || sid == 0) return;

    struct sockaddr_un local;
    socklen_t llen = sizeof(local);
    if (getsockname(cfd, (struct sockaddr *)&local, &llen) || llen > sizeof(local)) return;
    int moved_wid = 0;
    pthread_mutex_lock(&g_stage_lock);
    for (int i = 0; i < MAX_WINS; i++) {
        struct wlcs_stage_win *sw = &srv->stage[i];
        if (sw->in_use && sw->surface_id == sid &&
            same_address(&sw->peer_addr, sw->addr_len, &local, llen)) {
            moved_wid = sw->win_id;
            x += sw->offset_x;
            y += sw->offset_y;
            sw->x = x;
            sw->y = y;
            if (srv->grab.id == moved_wid) srv->grab = (struct stage_grab){0};
            break;
        }
    }
    if (!moved_wid) stage_store_pending_pos_locked(srv, &local, llen, sid, x, y);
    bool ptr_sync = moved_wid && srv->ptr_pos_init;
    double px = srv->ptr_x, py = srv->ptr_y;
    pthread_mutex_unlock(&g_stage_lock);

    if (moved_wid > 0) {
        wl_test_set_window_stage(moved_wid, (int32_t)x, (int32_t)y, WLCS_STAGE_W, WLCS_STAGE_H);
    }
    if (ptr_sync) {
        pointer_sync_hover(srv, px, py, 1);
    }
}

static WlcsPointer *wlcs_server_create_pointer(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    struct wlcs_oronix_pointer *p = calloc(1, sizeof(*p));
    if (!p) return NULL;
    p->base.version = WLCS_POINTER_VERSION;
    p->base.move_absolute = wlcs_pointer_move_absolute;
    p->base.move_relative = wlcs_pointer_move_relative;
    p->base.button_up = wlcs_pointer_button_up;
    p->base.button_down = wlcs_pointer_button_down;
    p->base.destroy = wlcs_pointer_destroy;
    p->srv = srv;
    return &p->base;
}

static WlcsTouch *wlcs_server_create_touch(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    struct wlcs_oronix_touch *t = calloc(1, sizeof(*t));
    if (!t) return NULL;
    t->base.version = WLCS_TOUCH_VERSION;
    t->base.touch_down = wlcs_touch_down;
    t->base.touch_move = wlcs_touch_move;
    t->base.touch_up = wlcs_touch_up;
    t->base.destroy = wlcs_touch_destroy;
    t->srv = srv;
    pthread_mutex_lock(&g_stage_lock);
    t->touch_id = srv ? srv->next_touch_id++ : 0;
    pthread_mutex_unlock(&g_stage_lock);
    return &t->base;
}

static WlcsIntegrationDescriptor const *wlcs_server_get_descriptor(WlcsDisplayServer const *server) {
    (void)server;
    return &k_integration_descriptor;
}

static WlcsDisplayServer *wlcs_create_server(int argc, char const **argv) {
    (void)argc; (void)argv;
    signal(SIGPIPE, SIG_IGN);
    struct wlcs_oronix_server *srv = calloc(1, sizeof(*srv));
    if (!srv) return NULL;
    srv->base.version = 2;
    srv->base.start = wlcs_server_start;
    srv->base.stop = wlcs_server_stop;
    srv->base.create_client_socket = wlcs_server_create_client_socket;
    srv->base.position_window_absolute = wlcs_server_position_window_absolute;
    srv->base.create_pointer = wlcs_server_create_pointer;
    srv->base.create_touch = wlcs_server_create_touch;
    srv->base.get_descriptor = wlcs_server_get_descriptor;
    return &srv->base;
}

static void wlcs_destroy_server(WlcsDisplayServer *server) {
    struct wlcs_oronix_server *srv = (struct wlcs_oronix_server *)server;
    if (!srv) return;
    if (srv->started) wlcs_server_stop(server);
    free(srv);
}

__attribute__((visibility("default")))
WlcsServerIntegration const wlcs_server_integration = {
    .version = WLCS_SERVER_INTEGRATION_VERSION,
    .create_server = wlcs_create_server,
    .destroy_server = wlcs_destroy_server,
};
