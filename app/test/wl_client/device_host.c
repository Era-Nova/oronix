/* Host-side JNI/GPU adapter for real libwayland-client device & HUD tests. */
#include "wl_test_harness.h"
#include "device_host.h"
#include <assert.h>
#include <semaphore.h>

static struct {
    char dir[64], path[96];
    ANativeWindow targets[4], desk_sink; /* tags 1..4 -> targets[0..3] */
    sem_t opened, closed, ptr_lock;
    int last_ptr_lock, id, moves;
    jlong desk_token;
} host;

#define JNI(name) Java_today_honkai_oronix_WaylandServer_native##name
#define ENV &g_wl_jni_env, g_cls

static int tag_of(const ANativeWindow *nw) {
    for (int i = 0; i < 4; i++) if (nw == &host.targets[i]) return i + 1;
    return 0;
}

static void on_event(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)env; (void)cls;
    if (mid == g_mid_open) {
        host.id = va_arg(ap, jint);
        (void)va_arg(ap, jstring); (void)va_arg(ap, jstring);
        assert(host.id > 0 && va_arg(ap, jint) == getpid() && !sem_post(&host.opened));
    } else if (mid == g_mid_toplevel_req) {
        assert(va_arg(ap, jint) == host.id && va_arg(ap, jint) == WL_TOPLEVEL_REQ_MOVE);
        __atomic_fetch_add(&host.moves, 1, __ATOMIC_RELEASE);
    } else if (mid == g_mid_ptr_lock) {
        assert(va_arg(ap, jint) == host.id);
        __atomic_store_n(&host.last_ptr_lock, va_arg(ap, jint), __ATOMIC_RELEASE);
        assert(!sem_post(&host.ptr_lock));
    } else if (mid == g_mid_close) {
        assert(host.id && va_arg(ap, jint) == host.id && !sem_post(&host.closed));
    }
}

const char *dev_host_start(void) {
    memset(&host, 0, sizeof(host));
    strcpy(host.dir, "/tmp/oronix-dev-XXXXXX");
    assert(mkdtemp(host.dir));
    snprintf(host.path, sizeof(host.path), "%s/w", host.dir);
    assert(!sem_init(&host.opened, 0, 0) && !sem_init(&host.closed, 0, 0) && !sem_init(&host.ptr_lock, 0, 0));
    wl_test_gpu_enable_mock(1);
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){ .call_static_void = on_event });
    assert(wl_test_server_start(&g_wl_jni_env, (jclass)1, (jstring)host.path, 320, 200, 240, 150, 120, 60000));
    return host.path;
}

void dev_host_bind(int tag, int w, int h, int scale) {
    if (tag >= 1 && tag <= 4 && w > 0 && h > 0)
        assert(JNI(AttachSurface)(ENV, host.id, (jobject)&host.targets[tag - 1], w, h, 0, 0, scale, 0));
    else JNI(DetachSurface)(ENV, host.id);
}

void dev_host_open(void) { assert(!sem_wait(&host.opened)); dev_host_bind(1, 320, 200, 120); }
int dev_host_moves(void) { return __atomic_load_n(&host.moves, __ATOMIC_ACQUIRE); }
void dev_host_focus(int f) { JNI(SetFocus)(ENV, host.id, f ? JNI_TRUE : JNI_FALSE); }

void dev_host_stop(void) {
    assert(!sem_wait(&host.closed) && !wl_test_server_stop());
    assert(!sem_destroy(&host.opened) && !sem_destroy(&host.closed) && !sem_destroy(&host.ptr_lock));
    assert(!g_wl_gpu.live_gws && !g_wl_gpu.live_gbufs && !rmdir(host.dir));
}

void dev_host_soft_cursor(int on) { JNI(SetSoftCursor)(ENV, host.id, on ? JNI_TRUE : JNI_FALSE); }
void dev_host_tablet_mode(int mode) { JNI(SetTabletCursorMode)(ENV, mode); }
void dev_host_pointer(int k, int ms, float x, float y, int a) { JNI(Pointer)(ENV, host.id, 0, k, ms, x, y, a); }
void dev_host_pointer_delta(int ms, float dx, float dy) { JNI(PointerMoveDelta)(ENV, host.id, ms, dx, dy); }
void dev_host_pointer_relative(float dx, float dy, int64_t us) { JNI(PointerRelative)(ENV, host.id, dx, dy, us); }
void dev_host_pointer_unlock(void) { JNI(PointerUnlock)(ENV, host.id); }

void dev_host_desktop(int cur_tag) {
    if (cur_tag < 0) {
        assert(host.desk_token > 0 && JNI(StreamSinkCloseToken)(ENV, host.desk_token, JNI_TRUE, 150));
        host.desk_token = 0;
        return;
    }
    ANativeWindow *cur = (cur_tag >= 1 && cur_tag <= 4) ? &host.targets[cur_tag - 1] : NULL;
    jlong tok = JNI(StreamSinkOpenEx)(ENV, (jobject)&host.desk_sink, (jobject)cur,
                                      320, 200, 60, WLGPU_SINK_MODE_DESKTOP,
                                      host.desk_token, wl_test_server_generation());
    assert(tok > 0);
    host.desk_token = tok;
}

void dev_host_desktop_cursor(float x, float y, int shape, int vis) {
    JNI(DesktopUpdateCursor)(ENV, host.desk_token, host.id, x, y, shape, vis ? JNI_TRUE : JNI_FALSE);
}

void dev_host_touch(int k, int ms, int pid, float x, float y, int logical) {
    if (logical) wl_input_route_touch_logical_c(host.id, 0, k, (uint32_t)ms, pid, x, y);
    else JNI(Touch)(ENV, host.id, 0, k, ms, pid, x, y);
}

void dev_host_tablet(int k, int tool, int ms, float x, float y, float p, float tx, float ty, int btns) {
    JNI(Tablet)(ENV, host.id, 0, k, tool, ms, x, y, p, 0.25f, tx, ty, btns);
}

void dev_host_gesture(int k, int phase, int ms, int fingers, float x, float y,
                      float dx, float dy, float scale, float rot, int at_cursor) {
    if (at_cursor) JNI(PointerGestureAtCursor)(ENV, host.id, k, phase, ms, fingers, dx, dy, scale, rot);
    else JNI(PointerGesture)(ENV, host.id, 0, k, phase, ms, fingers, x, y, dx, dy, scale, rot);
}

int dev_host_caps(void) {
    return (JNI(HasTouch)(ENV, host.id) ? DEV_CAP_TOUCH : 0) |
           (JNI(HasTablet)(ENV, host.id) ? DEV_CAP_TABLET : 0) |
           (JNI(HasPointerGestures)(ENV, host.id) ? DEV_CAP_GESTURES : 0) |
           (JNI(HasPointerPinch)(ENV, host.id) ? DEV_CAP_PINCH : 0) |
           (JNI(HasActivePointerConstraint)(ENV, host.id) ? DEV_CAP_CONSTRAINT : 0) |
           (__atomic_load_n(&host.last_ptr_lock, __ATOMIC_ACQUIRE) ? DEV_CAP_LOCKED : 0);
}

void dev_host_wait_ptr_lock(int expected) {
    assert(!sem_wait(&host.ptr_lock) && __atomic_load_n(&host.last_ptr_lock, __ATOMIC_ACQUIRE) == expected);
}

void dev_host_hud_enable(int on) { JNI(SetHudEnabled)(ENV, on ? JNI_TRUE : JNI_FALSE); }
uint64_t dev_host_hud_stats(int unknown) { return (uint64_t)JNI(WindowHudStats)(ENV, unknown ? 9999 : host.id); }
void dev_host_set_rgba_rc(int rc) { __atomic_store_n(&g_wl_gpu.present_rgba_rc, rc, __ATOMIC_RELEASE); }

void dev_host_set_gpu_caps(int mode, int ubwc, int sync_flags) {
    g_wl_gpu.driver_mode = mode;
    g_wl_gpu.has_ubwc = ubwc;
    g_wl_gpu.sync_fd_flags = sync_flags;
}

struct dev_cursor dev_cursor_snap(void) {
    struct wl_test_float_array xy = { .len = 2 };
    int shown = JNI(GetSoftCursorPos)(ENV, host.id, (jfloatArray)&xy);
    return (struct dev_cursor){
        .shown = shown, .x = xy.data[0], .y = xy.data[1],
        .uploads = __atomic_load_n(&g_wl_gpu.cnt_present_rgba, __ATOMIC_RELAXED),
        .moves = __atomic_load_n(&g_wl_gpu.cnt_cursor_move, __ATOMIC_RELAXED),
        .destroys = __atomic_load_n(&g_wl_gpu.cnt_destroy, __ATOMIC_RELAXED),
        .target = tag_of(g_wl_gpu.last_rgba.nw),
        .dx = g_wl_gpu.last_move.dx,
        .dy = g_wl_gpu.last_move.dy,
        .dw = g_wl_gpu.last_rgba.w_px,
        .vis = g_wl_gpu.last_move.visible,
        .soft_vis = g_wl_gpu.desk_soft_cursor_vis,
        .px = g_wl_gpu.last_rgba.first_px,
    };
}
