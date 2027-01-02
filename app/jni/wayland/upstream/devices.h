#pragma once
#include "host.h"
#include "input.h"
#include <wlr/types/wlr_tablet_tool.h>

struct window;
struct up_view {
    int id, w, h, scale;
    // Root surface (0,0) in target pixels and pixels per surface unit.
    double ox, oy, dx, dy;
    ANativeWindow *target;
    struct wlr_xdg_surface *base;
    struct up_device_state *devices;
    struct window *window;
};

struct up_view up_window_view(struct window *);

struct up_point {
    struct wlr_surface *surface;
    double x, y;
};
struct up_point up_locate(const struct up_view *, struct wlr_surface *grab, double x, double y);

struct up_cursor_layer {
    struct wlgpu_win *gpu;
    ANativeWindow *target;
    struct cursor_pix *pix;
    uint32_t gen;
    bool visible;
};

struct up_device_state {
    double x, y;
    bool positioned, enabled;
    struct up_cursor_layer cursor;
};

/* The last host sample is independent of the constrained cursor position. */
struct up_absolute {
    double x, y, ox, oy, dx, dy;
    int w, h, scale;
};

struct up_devices {
    struct up_input *input;
    struct window *hover;
    double hover_x, hover_y;
    struct up_absolute sample;
    struct wlr_pointer_gestures_v1 *gestures;
    struct wlr_pointer_constraints_v1 *constraints;
    /* Watch only the constraint eligible for this seat's current focus. */
    struct wlr_pointer_constraint_v1 *constraint;
    enum { CONSTRAINT_WAITING, CONSTRAINT_ACTIVE, CONSTRAINT_ESCAPED } constraint_state;
    struct wl_listener new_constraint, pointer_focus, keyboard_focus;
    struct wl_listener constraint_commit, constraint_destroy;
    struct wlr_surface *gesture_target;
    int gesture;
    struct wlr_tablet tablet;
    struct wlr_tablet_v2_tablet *tablet_v2;
    struct wlr_tablet_tool tools[2];
    struct wlr_tablet_v2_tablet_tool *tool_v2[2];
    int buttons[2], style;
    struct wl_listener set_cursor, cursor_commit, cursor_destroy;
    struct wlr_surface *cursor_surface;
    struct cursor_pix *pixels, *arrow, *reticle;
    int hx, hy;
    bool hidden;
    struct up_cursor_layer desktop_cursor;
};

bool up_devices_init(struct up_devices *, struct wl_display *, struct up_input *);
void up_devices_finish(struct up_devices *);
void up_device_unmap(struct up_devices *, struct wlr_surface *);
void up_device_cancel(struct up_devices *, struct wlr_surface *);
void up_device_release(struct up_device_state *);
void up_device_publish(const struct up_devices *, const struct up_view *);
void up_device_forget_hover(struct up_devices *, struct window *);
void up_device_rehit(struct up_devices *, const struct up_view *);
void up_device_apply(struct up_devices *, const struct up_view *, const struct up_device_event *);
void up_desktop_cursor(struct up_devices *, const struct up_cursor *);
void up_desktop_cursor_release(struct up_devices *);
