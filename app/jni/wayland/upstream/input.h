#ifndef ORONIX_UPSTREAM_INPUT_H
#define ORONIX_UPSTREAM_INPUT_H

#include <stdbool.h>
#include <stdint.h>
#include <wayland-server-core.h>
#include <wlr/types/wlr_keyboard.h>
#include "wl_modifiers.h"

struct wlr_seat;
struct wlr_surface;
struct wlr_text_input_manager_v3;
struct wlr_text_input_v3;

enum up_pointer_kind {
    UP_PTR_MOTION   = 0,
    UP_PTR_BTN_DOWN = 1,
    UP_PTR_BTN_UP   = 2,
    UP_PTR_AXIS     = 3,
    UP_PTR_LEAVE    = 4,
    UP_PTR_REL_DOWN = 5,
    UP_PTR_REL_UP   = 6,
};

struct up_input {
    struct wlr_seat *seat;
    struct wlr_relative_pointer_manager_v1 *relative;
    struct wlr_text_input_manager_v3 *ti_mgr;
    struct wlr_keyboard kbd;
    uint32_t physical, soft, synthetic[WL_VIRT_MOD_COUNT];
    struct wlr_text_input_v3 *active_ti;
    uint32_t editor;
    bool has_preedit;
    struct wl_list ti_items;
    struct wl_listener kb_focus;
    struct wl_listener seat_destroy;
    struct wl_listener new_ti;
    struct wl_listener ti_mgr_destroy;
};

struct up_motion {
    uint64_t us;
    double dx, dy;
};

bool up_input_init(struct up_input *in, struct wl_display *display, int keymap_fd);
uint32_t up_input_press_serial(const struct wl_protocol_logger_message *event);
void up_focus(struct up_input *in, struct wlr_surface *surface_or_null);
void up_release_pointer_buttons(struct wlr_seat *seat, uint32_t ms);
void up_pointer(struct up_input *in, struct wlr_surface *hit_or_null, int kind,
                uint32_t ms, double sx, double sy, int arg, const struct up_motion *motion);
void up_key(struct up_input *in, uint32_t ms, uint32_t key, int state,
            int depressed, int locked);
void up_modifiers(struct up_input *in, uint32_t ms, uint32_t mask);
void up_ime_key(struct up_input *in, uint32_t ms, uint32_t key, uint32_t mods, int count);
void up_ime(struct up_input *in, int before, int after, const char *commit,
            const char *preedit, int cursor);
bool up_has_text(struct up_input *in, struct wlr_surface *surface, bool active_only);
void up_input_finish(struct up_input *in);

#endif /* ORONIX_UPSTREAM_INPUT_H */
