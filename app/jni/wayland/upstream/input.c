#include "input.h"

#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <wlr/types/wlr_compositor.h>
#include <wlr/types/wlr_relative_pointer_v1.h>
#include <wlr/types/wlr_seat.h>
#include <wlr/types/wlr_xdg_shell.h>
#include <wlr/types/wlr_text_input_v3.h>

enum { UP_IME_MAX_BYTES = 4000 };

struct up_ti {
    struct up_input *in;
    struct wlr_text_input_v3 *ti;
    struct wl_list link;
    struct wl_listener enable, disable, destroy;
};

static size_t utf8_floor(const uint8_t *s, size_t len, size_t pos) {
    if (pos >= len) return len;
    while (pos > 0 && (s[pos] & 0xC0) == 0x80) pos--;
    return pos;
}

static size_t utf8_clamp(const uint8_t *s, size_t len, size_t max) {
    if (len <= max) return len;
    size_t n = utf8_floor(s, len, max);
    return n > 0 ? n : max;
}

static void ti_detach(struct up_ti *u) {
    if (u->in->active_ti == u->ti) {
        u->in->active_ti = NULL;
        u->in->has_preedit = false;
    }
    wl_list_remove(&u->enable.link);
    wl_list_remove(&u->disable.link);
    wl_list_remove(&u->destroy.link);
    wl_list_remove(&u->link);
    free(u);
}

static void on_ti_enable(struct wl_listener *l, void *d) {
    (void)d;
    struct up_ti *u = wl_container_of(l, u, enable);
    struct up_input *in = u->in;
    if (!in->seat || !u->ti->current_enabled || !u->ti->focused_surface ||
        u->ti->focused_surface != in->seat->keyboard_state.focused_surface) return;
    if (in->active_ti && in->active_ti != u->ti) return;
    // Our wlroots emits enable for every committed enable, even on the same
    // object. An ordinary commit after leave/enter cannot resume the old editor.
    if (++in->editor == 0) ++in->editor;
    in->has_preedit = false;
    in->active_ti = u->ti;
}

static void on_ti_disable(struct wl_listener *l, void *d) {
    (void)d;
    struct up_ti *u = wl_container_of(l, u, disable);
    if (u->in->active_ti == u->ti) {
        u->in->active_ti = NULL;
        u->in->has_preedit = false;
    }
}

static void on_ti_destroy(struct wl_listener *l, void *d) {
    (void)d;
    struct up_ti *u = wl_container_of(l, u, destroy);
    ti_detach(u);
}

static void on_new_ti(struct wl_listener *l, void *d) {
    struct up_input *in = wl_container_of(l, in, new_ti);
    struct wlr_text_input_v3 *ti = d;
    if (!in->seat || ti->seat != in->seat) return;

    struct up_ti *u = calloc(1, sizeof(*u));
    if (!u) return;
    u->in = in;
    u->ti = ti;
    u->enable.notify = on_ti_enable;
    u->disable.notify = on_ti_disable;
    u->destroy.notify = on_ti_destroy;
    wl_signal_add(&ti->events.enable, &u->enable);
    wl_signal_add(&ti->events.disable, &u->disable);
    wl_signal_add(&ti->events.destroy, &u->destroy);
    wl_list_insert(&in->ti_items, &u->link);

    struct wlr_surface *focused = in->seat->keyboard_state.focused_surface;
    if (focused &&
        wl_resource_get_client(ti->resource) == wl_resource_get_client(focused->resource)) {
        wlr_text_input_v3_send_enter(ti, focused);
    }
}

static void clear_ti_items(struct up_input *in) {
    if (!in->ti_items.next) return;
    struct up_ti *u, *tmp;
    wl_list_for_each_safe(u, tmp, &in->ti_items, link) ti_detach(u);
    in->active_ti = NULL;
    in->has_preedit = false;
}

static void on_ti_mgr_destroy(struct wl_listener *l, void *d) {
    (void)d;
    struct up_input *in = wl_container_of(l, in, ti_mgr_destroy);
    clear_ti_items(in);
    wl_list_remove(&in->new_ti.link);
    wl_list_remove(&in->ti_mgr_destroy.link);
    in->ti_mgr = NULL;
}

static void on_kb_focus(struct wl_listener *l, void *d) {
    struct up_input *in = wl_container_of(l, in, kb_focus);
    struct wlr_seat_keyboard_focus_change_event *ev = d;

    in->active_ti = NULL;
    in->has_preedit = false;
    if (!ev->new_surface) {
        in->kbd.modifiers.depressed = 0;
        in->kbd.modifiers.latched = 0;
        in->kbd.num_keycodes = 0;
    }
    if (!in->ti_mgr || !in->seat) return;

    struct wl_client *nc = ev->new_surface ? wl_resource_get_client(ev->new_surface->resource) : NULL;
    struct wlr_text_input_v3 *ti;
    wl_list_for_each(ti, &in->ti_mgr->text_inputs, link) {
        if (ti->seat != in->seat) continue;
        if (ti->focused_surface && ti->focused_surface != ev->new_surface) {
            wlr_text_input_v3_send_leave(ti);
        }
        if (ev->new_surface && !ti->focused_surface && wl_resource_get_client(ti->resource) == nc) {
            wlr_text_input_v3_send_enter(ti, ev->new_surface);
        }
    }
}

static void on_seat_destroy(struct wl_listener *l, void *d) {
    (void)d;
    struct up_input *in = wl_container_of(l, in, seat_destroy);
    wl_list_remove(&in->kb_focus.link);
    wl_list_remove(&in->seat_destroy.link);
    in->seat = NULL;
}

/* Inspect the event actually sent after grabs. Keyboard notify returns void,
 * and the display serial alone cannot identify the event or its recipient. */
uint32_t up_input_press_serial(const struct wl_protocol_logger_message *event) {
    const union wl_argument *args = event->arguments;
    if (event->message == &wl_keyboard_interface.events[WL_KEYBOARD_KEY]) {
        if (args[3].u != WL_KEYBOARD_KEY_STATE_PRESSED || virt_mod_index_for_key(args[2].u) >= 0) return 0;
    } else if (event->message == &wl_pointer_interface.events[WL_POINTER_BUTTON]) {
        if (args[3].u != WL_POINTER_BUTTON_STATE_PRESSED) return 0;
    } else if (event->message != &wl_touch_interface.events[WL_TOUCH_DOWN]) {
        return 0;
    }
    return args[0].u;
}

static bool send_ptr_button(struct wlr_seat *seat, uint32_t ms, uint32_t btn, bool down) {
    struct wlr_seat_pointer_state *ps = &seat->pointer_state;
    if (down) {
        for (size_t i = 0; i < ps->button_count; i++) {
            if (ps->buttons[i].button == btn) return false;
        }
    }
    return wlr_seat_pointer_notify_button(
        seat, ms, btn, down ? WL_POINTER_BUTTON_STATE_PRESSED : WL_POINTER_BUTTON_STATE_RELEASED) != 0;
}

void up_release_pointer_buttons(struct wlr_seat *seat, uint32_t ms) {
    struct wlr_seat_pointer_state *ps = &seat->pointer_state;
    bool sent = false;
    while (ps->button_count > 0) {
        sent |= send_ptr_button(seat, ms, ps->buttons[ps->button_count - 1].button, false);
    }
    if (sent) wlr_seat_pointer_notify_frame(seat);
}

static void send_ti_str(struct wlr_text_input_v3 *ti, const char *s, size_t len,
                        bool preedit, int32_t cur) {
    char buf[UP_IME_MAX_BYTES + 1];
    const char *out = s;
    if (s[len] != '\0') {
        memcpy(buf, s, len);
        buf[len] = '\0';
        out = buf;
    }
    if (preedit) wlr_text_input_v3_send_preedit_string(ti, out, cur, cur);
    else wlr_text_input_v3_send_commit_string(ti, out);
}

bool up_input_init(struct up_input *in, struct wl_display *display, int keymap_fd) {
    if (!in || !display) return false;
    memset(in, 0, sizeof(*in));
    in->kbd.keymap_fd = -1;
    wl_list_init(&in->ti_items);

    size_t keymap_size = 0;
    if (keymap_fd >= 0) {
        struct stat st;
        if (fstat(keymap_fd, &st) != 0 || st.st_size <= 0 || (uint64_t)st.st_size > UINT32_MAX) {
            return false;
        }
        keymap_size = (size_t)st.st_size;
    }

    in->seat = wlr_seat_create(display, "seat0");
    if (!in->seat) return false;
    in->relative = wlr_relative_pointer_manager_v1_create(display);
    in->ti_mgr = wlr_text_input_manager_v3_create(display);
    if (!in->relative || !in->ti_mgr) {
        wlr_seat_destroy(in->seat);
        in->seat = NULL;
        return false;
    }

    wl_signal_init(&in->kbd.base.events.destroy);
    wl_signal_init(&in->kbd.events.key);
    wl_signal_init(&in->kbd.events.modifiers);
    wl_signal_init(&in->kbd.events.keymap);
    wl_signal_init(&in->kbd.events.repeat_info);
    in->kbd.base.type = WLR_INPUT_DEVICE_KEYBOARD;
    in->kbd.repeat_info.rate = 25;
    in->kbd.repeat_info.delay = 400;
    in->kbd.keymap_fd = keymap_fd;
    in->kbd.keymap_size = keymap_size;

    in->kb_focus.notify = on_kb_focus;
    wl_signal_add(&in->seat->keyboard_state.events.focus_change, &in->kb_focus);
    in->seat_destroy.notify = on_seat_destroy;
    wl_signal_add(&in->seat->events.destroy, &in->seat_destroy);
    in->new_ti.notify = on_new_ti;
    wl_signal_add(&in->ti_mgr->events.new_text_input, &in->new_ti);
    in->ti_mgr_destroy.notify = on_ti_mgr_destroy;
    wl_signal_add(&in->ti_mgr->events.destroy, &in->ti_mgr_destroy);

    wlr_seat_set_capabilities(in->seat, WL_SEAT_CAPABILITY_POINTER | WL_SEAT_CAPABILITY_KEYBOARD | WL_SEAT_CAPABILITY_TOUCH);
    wlr_seat_set_keyboard(in->seat, &in->kbd);
    return true;
}

void up_focus(struct up_input *in, struct wlr_surface *surface_or_null) {
    if (!in || !in->seat) return;
    struct wlr_surface *prev = in->seat->keyboard_state.focused_surface;
    if (prev == surface_or_null) return;

    if (prev && (in->kbd.modifiers.depressed != 0 || in->kbd.modifiers.latched != 0)) {
        in->kbd.modifiers.depressed = 0;
        in->kbd.modifiers.latched = 0;
        wlr_seat_keyboard_notify_modifiers(in->seat, &in->kbd.modifiers);
    }
    in->kbd.num_keycodes = 0;
    in->physical = in->soft = 0;
    memset(in->synthetic, 0, sizeof(in->synthetic));

    struct wlr_xdg_popup *popup = surface_or_null ? wlr_xdg_popup_try_from_wlr_surface(surface_or_null) : NULL;
    if (popup && popup->seat == in->seat) {
        // The xdg keyboard grab ignores notify_enter. Focus its own mapped popup.
        wlr_seat_keyboard_enter(in->seat, surface_or_null, NULL, 0, &in->kbd.modifiers);
    } else if (surface_or_null) {
        wlr_seat_keyboard_notify_enter(in->seat, surface_or_null, NULL, 0, &in->kbd.modifiers);
    } else {
        wlr_seat_keyboard_notify_clear_focus(in->seat);
    }
}

static bool send_relative(struct up_input *in, const struct up_motion *m) {
    if (!m || !isfinite(m->dx) || !isfinite(m->dy) ||
        (!wl_fixed_from_double(m->dx) && !wl_fixed_from_double(m->dy))) return false;
    struct wlr_seat *seat = in->seat;
    struct wlr_relative_pointer_v1 *p;
    wl_list_for_each(p, &in->relative->relative_pointers, link) {
        if (p->seat != seat || wlr_seat_client_from_pointer_resource(p->pointer_resource) !=
                               seat->pointer_state.focused_client) continue;
        wlr_relative_pointer_manager_v1_send_relative_motion(in->relative, seat, m->us,
                                                            m->dx, m->dy, m->dx, m->dy);
        return true;
    }
    return false;
}

void up_pointer(struct up_input *in, struct wlr_surface *hit_or_null, int kind,
                uint32_t ms, double sx, double sy, int arg, const struct up_motion *motion) {
    if (!in || !in->seat) return;
    struct wlr_seat *seat = in->seat;
    struct wlr_seat_pointer_state *ps = &seat->pointer_state;

    switch (kind) {
    case UP_PTR_LEAVE:
        if (ps->focused_surface) {
            up_release_pointer_buttons(seat, ms);
            wlr_seat_pointer_notify_clear_focus(seat);
        }
        return;

    case UP_PTR_AXIS: {
        if (!ps->focused_surface) return;
        int mode = arg & 3;
        enum wl_pointer_axis_source src =
            mode == 0 ? WL_POINTER_AXIS_SOURCE_WHEEL : WL_POINTER_AXIS_SOURCE_FINGER;
        const double vals[2] = { mode == 2 ? 0.0 : sx, mode == 2 ? 0.0 : sy };
        const bool emit[2] = {
            mode == 2 ? (arg & 4) != 0 : (isfinite(sx) && sx != 0.0),
            mode == 2 ? (arg & 8) != 0 : (isfinite(sy) && sy != 0.0),
        };
        for (int a = 0; a < 2; a++) {
            if (emit[a]) {
                wlr_seat_pointer_notify_axis(seat, ms, (enum wl_pointer_axis)a, vals[a], 0,
                                             src, WL_POINTER_AXIS_RELATIVE_DIRECTION_IDENTICAL);
            }
        }
        if (emit[0] || emit[1]) wlr_seat_pointer_notify_frame(seat);
        return;
    }

    case UP_PTR_MOTION:
    case UP_PTR_BTN_DOWN:
    case UP_PTR_BTN_UP:
        break;
    default:
        return;
    }

    if (!isfinite(sx)) sx = 0.0;
    if (!isfinite(sy)) sy = 0.0;

    if (!hit_or_null) {
        if (!ps->focused_surface) return;
        if (kind == UP_PTR_BTN_UP) {
            if (send_ptr_button(seat, ms, (uint32_t)arg, false)) wlr_seat_pointer_notify_frame(seat);
            if (ps->button_count == 0) wlr_seat_pointer_notify_clear_focus(seat);
        } else {
            up_release_pointer_buttons(seat, ms);
            wlr_seat_pointer_notify_clear_focus(seat);
        }
        return;
    }

    struct wlr_surface *prev = ps->focused_surface;
    if (prev != hit_or_null) {
        if (kind == UP_PTR_BTN_UP && prev) {
            if (send_ptr_button(seat, ms, (uint32_t)arg, false)) wlr_seat_pointer_notify_frame(seat);
            if (ps->button_count == 0) wlr_seat_pointer_notify_enter(seat, hit_or_null, sx, sy);
            return;
        }
        if (prev && ps->button_count > 0) up_release_pointer_buttons(seat, ms);
        wlr_seat_pointer_notify_enter(seat, hit_or_null, sx, sy);
        if (kind == UP_PTR_BTN_DOWN && send_ptr_button(seat, ms, (uint32_t)arg, true)) {
            wlr_seat_pointer_notify_frame(seat);
        }
        return;
    }

    /* Xwayland dispatches pending relative motion on wl_pointer.frame, even
     * when a lock or a boundary prevents wl_pointer.motion altogether. */
    bool relative = send_relative(in, motion);
    bool moved = wl_fixed_from_double(ps->sx) != wl_fixed_from_double(sx) ||
                 wl_fixed_from_double(ps->sy) != wl_fixed_from_double(sy);
    if (moved) wlr_seat_pointer_notify_motion(seat, ms, sx, sy);
    bool btn = kind != UP_PTR_MOTION && send_ptr_button(seat, ms, (uint32_t)arg, kind == UP_PTR_BTN_DOWN);
    if (relative || moved || btn) wlr_seat_pointer_notify_frame(seat);
}

static bool held(struct up_input *in, uint32_t key) {
    for (size_t i = 0; i < in->kbd.num_keycodes; ++i)
        if (in->kbd.keycodes[i] == key) return true;
    return false;
}

static void send_modifiers(struct up_input *in, uint32_t locked) {
    struct wlr_keyboard_modifiers *mods = &in->kbd.modifiers;
    uint32_t depressed = in->physical | in->soft;
    if (mods->depressed == depressed && mods->locked == locked) return;
    mods->depressed = depressed;
    mods->locked = locked;
    wlr_seat_keyboard_notify_modifiers(in->seat, mods);
}

void up_modifiers(struct up_input *in, uint32_t ms, uint32_t mask) {
    for (int i = 0; i < WL_VIRT_MOD_COUNT; i++) {
        const struct virt_mod_entry *m = &k_virt_mods[i];
        if (!((in->soft ^ mask) & m->bit)) continue;
        if (mask & m->bit) {
            if (!held(in, m->left_key) && !held(in, m->right_key)) {
                in->synthetic[i] = m->left_key;
                wlr_seat_keyboard_notify_key(in->seat, ms, m->left_key, WL_KEYBOARD_KEY_STATE_PRESSED);
            }
        } else if (in->synthetic[i]) {
            uint32_t key = in->synthetic[i];
            in->synthetic[i] = 0;
            if (!held(in, key)) wlr_seat_keyboard_notify_key(in->seat, ms, key, WL_KEYBOARD_KEY_STATE_RELEASED);
        }
    }
    in->soft = mask;
    send_modifiers(in, in->kbd.modifiers.locked);
}

void up_key(struct up_input *in, uint32_t ms, uint32_t key, int state, int depressed, int locked) {
    // The Java keyboard sends -1 to preserve the current physical state.
    if (depressed >= 0) in->physical = (uint32_t)depressed;
    send_modifiers(in, locked < 0 ? in->kbd.modifiers.locked : (uint32_t)locked);
    if (!key) return;
    int m = virt_mod_index_for_key(key);
    if (state) {
        if (held(in, key) || in->kbd.num_keycodes >= WLR_KEYBOARD_KEYS_CAP) return;
        in->kbd.keycodes[in->kbd.num_keycodes++] = key;
    } else {
        size_t i = 0;
        while (i < in->kbd.num_keycodes && in->kbd.keycodes[i] != key) ++i;
        if (i == in->kbd.num_keycodes) return;
        in->kbd.keycodes[i] = in->kbd.keycodes[--in->kbd.num_keycodes];
        if (m >= 0 && !in->synthetic[m] && (in->soft & k_virt_mods[m].bit) &&
            !held(in, k_virt_mods[m].left_key) && !held(in, k_virt_mods[m].right_key))
            in->synthetic[m] = key;
    }
    if (m >= 0 && in->synthetic[m] == key) return;
    wlr_seat_keyboard_notify_key(in->seat, ms, key,
        state ? WL_KEYBOARD_KEY_STATE_PRESSED : WL_KEYBOARD_KEY_STATE_RELEASED);
}

// Run the complete IME keystroke in one dispatch, including temporary modifiers.
void up_ime_key(struct up_input *in, uint32_t ms, uint32_t key, uint32_t mods, int count) {
    if (held(in, key)) return;
    uint32_t saved = in->soft;
    if (saved != mods) up_modifiers(in, ms, mods);
    for (int i = 0; i < count; ++i) {
        up_key(in, ms, key, 1, -1, -1);
        up_key(in, ms, key, 0, -1, -1);
    }
    if (saved != mods) up_modifiers(in, ms, saved);
}

void up_ime(struct up_input *in, int before, int after, const char *commit,
            const char *preedit, int cursor) {
    if (!in || !in->seat) return;
    struct wlr_text_input_v3 *ti = in->active_ti;
    if (!ti || !ti->current_enabled || !ti->focused_surface ||
        ti->focused_surface != in->seat->keyboard_state.focused_surface) return;

    if (before > 0 || after > 0) {
        wlr_text_input_v3_send_delete_surrounding_text(
            ti, before > 0 ? (uint32_t)before : 0U, after > 0 ? (uint32_t)after : 0U);
    }

    size_t clen = commit ? strlen(commit) : 0;
    for (size_t off = 0; off < clen; ) {
        size_t chunk = utf8_clamp((const uint8_t *)commit + off, clen - off, UP_IME_MAX_BYTES);
        send_ti_str(ti, commit + off, chunk, false, 0);
        off += chunk;
        if (off < clen) {
            if (in->has_preedit) {
                wlr_text_input_v3_send_preedit_string(ti, NULL, 0, 0);
                in->has_preedit = false;
            }
            wlr_text_input_v3_send_done(ti);
        }
    }

    size_t plen = preedit ? strlen(preedit) : 0;
    if (plen > 0) {
        size_t pl = utf8_clamp((const uint8_t *)preedit, plen, UP_IME_MAX_BYTES);
        int32_t cur = cursor < 0 ? 0 : ((size_t)cursor > pl ? (int32_t)pl : cursor);
        cur = (int32_t)utf8_floor((const uint8_t *)preedit, pl, (size_t)cur);
        send_ti_str(ti, preedit, pl, true, cur);
        in->has_preedit = true;
    } else if (in->has_preedit) {
        wlr_text_input_v3_send_preedit_string(ti, NULL, 0, 0);
        in->has_preedit = false;
    }

    wlr_text_input_v3_send_done(ti);
}

bool up_has_text(struct up_input *in, struct wlr_surface *surface, bool active_only) {
    if (!in || !in->seat || !in->ti_mgr || !surface) return false;
    if (active_only) {
        return in->active_ti && in->active_ti->current_enabled &&
               in->active_ti->focused_surface == surface &&
               in->seat->keyboard_state.focused_surface == surface;
    }
    struct wl_client *c = wl_resource_get_client(surface->resource);
    struct wlr_text_input_v3 *ti;
    wl_list_for_each(ti, &in->ti_mgr->text_inputs, link) {
        if (ti->seat == in->seat && wl_resource_get_client(ti->resource) == c) return true;
    }
    return false;
}

void up_input_finish(struct up_input *in) {
    if (!in) return;
    clear_ti_items(in);
    if (in->ti_mgr) {
        wl_list_remove(&in->new_ti.link);
        wl_list_remove(&in->ti_mgr_destroy.link);
        in->ti_mgr = NULL;
    }
    if (in->seat) {
        wl_list_remove(&in->kb_focus.link);
        wl_list_remove(&in->seat_destroy.link);
        wlr_seat_set_keyboard(in->seat, NULL);
        struct wlr_seat *seat = in->seat;
        in->seat = NULL;
        wlr_seat_destroy(seat);
    }
    in->kbd.keymap_fd = -1;
    in->kbd.keymap_size = 0;
}
