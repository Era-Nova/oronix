#ifndef ORONIX_WL_CLIENT_DEVICE_HOST_H
#define ORONIX_WL_CLIENT_DEVICE_HOST_H

#include <stdint.h>

struct dev_cursor {
    int uploads, moves, destroys;
    int target, dx, dy, dw, vis, soft_vis;
    int shown;
    float x, y;
    uint32_t px;
};

enum {
    DEV_CAP_TOUCH = 1 << 0,
    DEV_CAP_TABLET = 1 << 1,
    DEV_CAP_GESTURES = 1 << 2,
    DEV_CAP_PINCH = 1 << 3,
    DEV_CAP_CONSTRAINT = 1 << 4,
    DEV_CAP_LOCKED = 1 << 5,
};

const char *dev_host_start(void);
void dev_host_open(void);
void dev_host_bind(int target_tag, int w, int h, int scale);
void dev_host_focus(int focused);
int dev_host_moves(void);
void dev_host_stop(void);

void dev_host_soft_cursor(int enabled);
void dev_host_tablet_mode(int mode);
void dev_host_pointer(int kind, int ms, float x, float y, int arg);
void dev_host_pointer_delta(int ms, float dx, float dy);
void dev_host_pointer_relative(float dx, float dy, int64_t us);
void dev_host_pointer_unlock(void);

void dev_host_desktop(int cur_tag); /* >=0 open/replace cursor target (0=soft), <0 close */
void dev_host_desktop_cursor(float x, float y, int shape, int visible);

void dev_host_touch(int kind, int ms, int pid, float x, float y, int logical);
void dev_host_tablet(int kind, int tool, int ms, float x, float y,
                     float pressure, float tx, float ty, int buttons);
void dev_host_gesture(int kind, int phase, int ms, int fingers,
                      float x, float y, float dx, float dy, float scale, float rot, int at_cursor);

int dev_host_caps(void);
void dev_host_wait_ptr_lock(int expected_locked);
void dev_host_hud_enable(int enabled);
uint64_t dev_host_hud_stats(int unknown_win);
void dev_host_set_rgba_rc(int rc);
void dev_host_set_gpu_caps(int driver_mode, int ubwc, int sync_flags);
struct dev_cursor dev_cursor_snap(void);

#endif
