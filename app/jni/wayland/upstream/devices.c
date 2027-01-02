#include "wlbridge_priv.h"
#include "devices.h"
#include "data.h"
#include "oronix_wm_proto.h"
#include <math.h>
#include <drm_fourcc.h>
#include <wlr/types/wlr_buffer.h>
#include <wlr/interfaces/wlr_tablet_tool.h>
#include <wlr/types/wlr_pointer_constraints_v1.h>
#include <wlr/types/wlr_pointer_gestures_v1.h>
#include <wlr/types/wlr_tablet_v2.h>
#include <wlr/types/wlr_xdg_shell.h>
#include <wlr/util/region.h>

static void add(struct wl_signal *signal, struct wl_listener *l, wl_notify_func_t fn) {
    l->notify = fn;
    wl_signal_add(signal, l);
}

static void refresh_cursor(struct up_devices *d);

static void clear_cursor(struct up_devices *d) {
    if (d->cursor_surface) {
        wl_list_remove(&d->cursor_destroy.link);
        wl_list_remove(&d->cursor_commit.link);
        d->cursor_surface = NULL;
    }
    cursor_pix_unref(d->pixels);
    d->pixels = NULL;
}

static void cursor_gone(struct wl_listener *l, void *data) {
    (void)data;
    struct up_devices *d = wl_container_of(l, d, cursor_destroy);
    clear_cursor(d);
    refresh_cursor(d);
}

static void read_cursor(struct up_devices *d, struct wlr_surface *s) {
    struct wlr_buffer *b = s->current.buffer;
    if (!b && wlr_surface_has_buffer(s)) return;
    cursor_pix_unref(d->pixels);
    d->pixels = NULL;
    d->hidden = !b;
    if (!b || b->width > MAX_CURSOR_DIM || b->height > MAX_CURSOR_DIM) return;
    void *ptr;
    size_t stride;
    uint32_t format;
    if (!wlr_buffer_begin_data_ptr_access(b, WLR_BUFFER_DATA_PTR_ACCESS_READ, &ptr, &format, &stride)) return;
    if ((format == DRM_FORMAT_ARGB8888 || format == DRM_FORMAT_XRGB8888) && stride >= 4U*b->width) {
        d->pixels = cursor_pix_alloc(b->width, b->height);
        if (d->pixels && !wl_shm_copy_bgra(d->pixels->rgba, b->width, ptr, stride,
                                           b->width, b->height, format == DRM_FORMAT_XRGB8888)) {
            cursor_pix_unref(d->pixels);
            d->pixels = NULL;
        }
    }
    wlr_buffer_end_data_ptr_access(b);
}

static void cursor_commit(struct wl_listener *l, void *data) {
    struct up_devices *d = wl_container_of(l, d, cursor_commit);
    read_cursor(d, data);
    refresh_cursor(d);
}

static void set_cursor(struct wl_listener *l, void *data) {
    struct up_devices *d = wl_container_of(l, d, set_cursor);
    struct wlr_seat_pointer_request_set_cursor_event *ev = data;
    if (ev->seat_client != d->input->seat->pointer_state.focused_client) return;
    d->hx = ev->hotspot_x;
    d->hy = ev->hotspot_y;
    if (d->cursor_surface == ev->surface && ev->surface) {
        refresh_cursor(d);
        return;
    }
    clear_cursor(d);
    d->cursor_surface = ev->surface;
    d->hidden = !ev->surface;
    if (ev->surface) {
        add(&ev->surface->events.commit, &d->cursor_commit, cursor_commit);
        add(&ev->surface->events.destroy, &d->cursor_destroy, cursor_gone);
    } else refresh_cursor(d);
}

static void cursor_reset(struct up_cursor_layer *c) {
    wlgpu_win_destroy(&c->gpu);
    cursor_pix_unref(c->pix);
    *c = (struct up_cursor_layer){0};
}

static struct cursor_pix *cached_pix(struct cursor_pix **slot, int size, bool reticle) {
    if (!*slot || (*slot)->w != (uint32_t)size) {
        struct cursor_pix *pix = reticle ? cursor_rasterize_tablet_reticle(size)
                                         : cursor_rasterize_default_arrow(size);
        if (!pix) return NULL;
        cursor_pix_unref(*slot);
        *slot = pix;
    }
    return *slot;
}

void up_desktop_cursor_release(struct up_devices *d) {
    cursor_reset(&d->desktop_cursor);
    wlgpu_desktop_set_soft_cursor(0, 0, 0, 0, NULL, 0, 0, 0);
}

void up_device_release(struct up_device_state *st) {
    cursor_reset(&st->cursor);
    st->positioned = false;
}

static bool bound(struct wl_list *list, struct wl_client *client) {
    struct wl_resource *resource;
    wl_resource_for_each(resource, list)
        if (wl_resource_get_client(resource) == client) return true;
    return false;
}

static void position(struct up_device_state *st, const struct up_view *v, double x, double y) {
    st->x = fmin(fmax(0, x), v->w - 1);
    st->y = fmin(fmax(0, y), v->h - 1);
    st->positioned = true;
}

static void paint(struct up_devices *d, struct up_cursor_layer *c, ANativeWindow *target,
                  int x, int y, int scale, int shape, bool visible) {
    if (!target) {
        cursor_reset(c);
        return;
    }
    if (!visible || (shape == WL_DESK_CURSOR_CLIENT && d->hidden)) {
        if (c->target != target) cursor_reset(c);
        else if (c->gpu && c->visible) {
            wlgpu_cursor_move(c->gpu, wlgpu_win_detach_gen(c->gpu), NULL, 0, 0, 0, 0, CURSOR_Z, 0);
            c->visible = false;
        }
        return;
    }
    struct cursor_pix *pix = shape == WL_DESK_CURSOR_CLIENT ? d->pixels : NULL;
    int size = cursor_default_size_px(scale);
    int hx = cursor_default_hotspot(size), hy = hx;
    if (pix) {
        hx = d->hx * d->cursor_surface->current.scale;
        hy = d->hy * d->cursor_surface->current.scale;
    } else if (shape < 0) {
        pix = cached_pix(&d->reticle, size, true);
        hx = hy = size / 2;
    } else {
        pix = cached_pix(&d->arrow, size, false);
    }
    if (!pix) return;
    if (c->gpu && c->target == target && c->pix == pix && c->gen == wlgpu_win_detach_gen(c->gpu)) {
        wlgpu_cursor_move(c->gpu, c->gen, target, x - hx, y - hy, pix->w, pix->h, CURSOR_Z, 1);
        c->visible = true;
        return;
    }
    if (!wlgpu_win_ensure(&c->gpu)) return;
    uint32_t gen = wlgpu_win_detach_gen(c->gpu);
    if (wlgpu_present_rgba(c->gpu, gen, target, x - hx, y - hy, pix->w, pix->h,
                           CURSOR_Z, pix->rgba, pix->w, pix->h) == 1 &&
        wlgpu_win_detach_gen(c->gpu) == gen) {
        cursor_pix_ref(pix);
        cursor_pix_unref(c->pix);
        c->pix = pix;
        c->target = target;
        c->gen = gen;
        c->visible = true;
    } else {
        cursor_pix_unref(c->pix);
        c->pix = NULL;
        c->target = NULL;
    }
}

void up_desktop_cursor(struct up_devices *d, const struct up_cursor *c) {
    if (c->target || !c->visible) {
        paint(d, &d->desktop_cursor, c->target, c->x, c->y, 120, c->shape, c->visible);
        wlgpu_desktop_set_soft_cursor(0, 0, 0, 0, NULL, 0, 0, 0);
    } else {
        cursor_reset(&d->desktop_cursor);
        bool hidden = c->shape == WL_DESK_CURSOR_CLIENT && d->hidden;
        struct cursor_pix *pix = hidden ? NULL :
            (c->shape == WL_DESK_CURSOR_CLIENT && d->pixels) ? d->pixels :
            cached_pix(&d->arrow, cursor_default_size_px(120), false);
        if (!pix) {
            wlgpu_desktop_set_soft_cursor(0, 0, 0, 0, NULL, 0, 0, 0);
            return;
        }
        int hx = pix == d->pixels ? d->hx * d->cursor_surface->current.scale : cursor_default_hotspot(pix->w);
        int hy = pix == d->pixels ? d->hy * d->cursor_surface->current.scale : hx;
        wlgpu_desktop_set_soft_cursor(c->x, c->y, hx, hy, pix->rgba, pix->w, pix->h, 1);
    }
}

static void paint_pointer(struct up_devices *d, const struct up_view *v) {
    struct up_device_state *st = v->devices;
    if (st->enabled && st->positioned && v->base->surface->mapped)
        paint(d, &st->cursor, v->target, st->x, st->y, v->scale, WL_DESK_CURSOR_CLIENT, true);
}

/* wl_pointer.set_cursor and cursor surface commits are independent of motion. */
static void refresh_cursor(struct up_devices *d) {
    struct wlr_surface *s = d->input->seat->pointer_state.focused_surface;
    if (!d->hover || !s || d->tool_v2[0]->focused_surface || d->tool_v2[1]->focused_surface) return;
    struct up_view v = up_window_view(d->hover);
    if (wlr_surface_get_root_surface(s) == v.base->surface) paint_pointer(d, &v);
}

static void place_pointer(struct up_devices *d, const struct up_view *v, double x, double y) {
    d->hover = v->window;
    d->hover_x = x;
    d->hover_y = y;
    position(v->devices, v, x, y);
    paint_pointer(d, v);
}

static struct wlr_pointer_constraint_v1 *active_constraint(const struct up_devices *d) {
    return d->constraint_state == CONSTRAINT_ACTIVE ? d->constraint : NULL;
}

void up_device_publish(const struct up_devices *d, const struct up_view *v) {
    const struct up_device_state *st = v->devices;
    struct wlr_surface *s = v->base->surface;
    struct wl_client *client = wl_resource_get_client(s->resource);
    struct wlr_seat_client *sc = wlr_seat_client_for_wl_client(d->input->seat, client);
    struct wlr_pointer_constraint_v1 *constraint = active_constraint(d);
    bool active = constraint && wlr_surface_get_root_surface(constraint->surface) == s;
    bool pinch = bound(&d->gestures->pinches, client);
    bool cursor = st->enabled && st->positioned && s->mapped && v->target;
    up_set_caps(v->id, (struct up_capabilities){
        .touch = sc && !wl_list_empty(&sc->touches), .tablet = wlr_surface_accepts_tablet_v2(s, d->tablet_v2),
        .pinch = pinch, .gestures = pinch || bound(&d->gestures->swipes, client) || bound(&d->gestures->holds, client),
        .constraint = active, .locked = active && constraint->type == WLR_POINTER_CONSTRAINT_V1_LOCKED,
        .cursor = cursor && !d->hidden, .x = cursor ? st->x : -1, .y = cursor ? st->y : -1,
    });
}

struct grab_point {
    struct wlr_surface *grab;
    struct up_point point;
};

static void localize(struct wlr_surface *s, int x, int y, void *data) {
    struct grab_point *p = data;
    if (s == p->grab) {
        p->point.surface = s;
        p->point.x -= x;
        p->point.y -= y;
    }
}

// Hit testing and implicit grabs follow the committed tree, even before
// the first successful Android submission of a child.
struct up_point up_locate(const struct up_view *v, struct wlr_surface *grab, double x, double y) {
    struct grab_point p = { .grab = grab, .point = { NULL, (x - v->ox) / v->dx, (y - v->oy) / v->dy } };
    if (grab) wlr_xdg_surface_for_each_surface(v->base, localize, &p);
    else p.point.surface = wlr_xdg_surface_surface_at(v->base, p.point.x, p.point.y, &p.point.x, &p.point.y);
    return p.point;
}

/* Invert up_locate for a point on the committed (possibly nested) surface. */
static bool surface_position(const struct up_view *v, struct wlr_surface *surface,
                             double sx, double sy, double *x, double *y) {
    struct up_point origin = up_locate(v, surface, v->ox, v->oy);
    if (!origin.surface) return false;
    *x = v->ox + (sx - origin.x) * v->dx;
    *y = v->oy + (sy - origin.y) * v->dy;
    return true;
}

static void restore_hint(struct up_devices *d, struct up_point hint) {
    if (!hint.surface || !d->hover || hint.surface != d->input->seat->pointer_state.focused_surface ||
        !hint.surface->mapped || !wlr_surface_point_accepts_input(hint.surface, hint.x, hint.y)) return;
    struct up_view v = up_window_view(d->hover);
    double x, y;
    if (!v.target || !surface_position(&v, hint.surface, hint.x, hint.y, &x, &y) ||
        x < 0 || y < 0 || x >= v.w || y >= v.h || up_locate(&v, NULL, x, y).surface != hint.surface) return;
    d->sample = (struct up_absolute){0};
    place_pointer(d, &v, x, y);
    up_pointer(d->input, hint.surface, UP_PTR_MOTION, now_ms(), hint.x, hint.y, 0, NULL);
}

/* Stop observing before deactivation, which can destroy a one-shot object.
 * Only an active lock can provide a committed, surface-local position hint. */
static struct up_point unwatch_constraint(struct up_devices *d) {
    struct wlr_pointer_constraint_v1 *c = active_constraint(d);
    struct up_point hint = {0};
    if (c && c->type == WLR_POINTER_CONSTRAINT_V1_LOCKED && c->current.cursor_hint.enabled)
        hint = (struct up_point){ c->surface, c->current.cursor_hint.x, c->current.cursor_hint.y };
    wl_list_remove(&d->constraint_destroy.link);
    wl_list_remove(&d->constraint_commit.link);
    d->constraint = NULL;
    d->constraint_state = CONSTRAINT_WAITING;
    return hint;
}

static void constraint_gone(struct wl_listener *l, void *data) {
    (void)data;
    struct up_devices *d = wl_container_of(l, d, constraint_destroy);
    restore_hint(d, unwatch_constraint(d));
}

static void check_region(struct up_devices *d) {
    struct wlr_pointer_constraint_v1 *c = d->constraint;
    if (!c) return;
    struct wlr_seat_pointer_state *ps = &d->input->seat->pointer_state;
    bool inside = pixman_region32_contains_point(&c->region, floor(ps->sx), floor(ps->sy), NULL);
    if (inside && !active_constraint(d)) {
        d->constraint_state = CONSTRAINT_ACTIVE;
        wlr_pointer_constraint_v1_send_activated(c);
    } else if (!inside && active_constraint(d)) {
        d->constraint_state = CONSTRAINT_WAITING;
        wlr_pointer_constraint_v1_send_deactivated(c);
    }
}

static void constraint_commit(struct wl_listener *l, void *data) {
    (void)data;
    struct up_devices *d = wl_container_of(l, d, constraint_commit);
    /* Region updates finish during wlroots' synced-state iteration. Wait for
     * surface commit before possibly retiring a one-shot constraint. */
    check_region(d);
}

static void select_constraint(struct up_devices *d) {
    if (d->constraint_state == CONSTRAINT_ESCAPED) return;
    struct wlr_seat *seat = d->input->seat;
    struct wlr_surface *s = seat->pointer_state.focused_surface;
    struct wlr_pointer_constraint_v1 *next = NULL;
    if (s && seat->keyboard_state.focused_surface == wlr_surface_get_root_surface(s))
        next = wlr_pointer_constraints_v1_constraint_for_surface(d->constraints, s, seat);
    if (next == d->constraint) return;
    if (d->constraint) {
        struct wlr_pointer_constraint_v1 *old = active_constraint(d);
        unwatch_constraint(d);
        if (old) wlr_pointer_constraint_v1_send_deactivated(old);
    }
    if (next) {
        d->constraint = next;
        add(&next->events.destroy, &d->constraint_destroy, constraint_gone);
        add(&s->events.commit, &d->constraint_commit, constraint_commit);
        check_region(d);
    }
}

static void constraint_created(struct wl_listener *l, void *data) {
    struct up_devices *d = wl_container_of(l, d, new_constraint);
    struct wlr_pointer_constraint_v1 *c = data;
    if (c->surface == d->input->seat->pointer_state.focused_surface) select_constraint(d);
}

static void pointer_focus(struct wl_listener *l, void *data) {
    (void)data;
    struct up_devices *d = wl_container_of(l, d, pointer_focus);
    select_constraint(d);
}

/* Only a new keyboard focus or an explicit click ends a host escape.
 * Pointer re-entry and a replacement protocol object keep it in effect. */
static void allow_constraints(struct up_devices *d) {
    if (d->constraint_state == CONSTRAINT_ESCAPED) d->constraint_state = CONSTRAINT_WAITING;
    select_constraint(d);
}

static void keyboard_focus(struct wl_listener *l, void *data) {
    (void)data;
    struct up_devices *d = wl_container_of(l, d, keyboard_focus);
    allow_constraints(d);
}

static void escape_constraint(struct up_devices *d, const struct up_view *v) {
    struct wlr_pointer_constraint_v1 *c = active_constraint(d);
    if (!c || wlr_surface_get_root_surface(c->surface) != v->base->surface) return;
    struct up_point hint = unwatch_constraint(d);
    d->constraint_state = CONSTRAINT_ESCAPED;
    d->sample = (struct up_absolute){0};
    wlr_pointer_constraint_v1_send_deactivated(c);
    up_release_pointer_buttons(d->input->seat, now_ms());
    restore_hint(d, hint);
}

void up_device_forget_hover(struct up_devices *d, struct window *window) {
    if (d->hover != window) return;
    d->hover = NULL;
    d->sample = (struct up_absolute){0};
}

void up_device_rehit(struct up_devices *d, const struct up_view *v) {
    struct wlr_seat_pointer_state *ps = &d->input->seat->pointer_state;
    if (d->hover != v->window || up_data_hovering() || ps->button_count || active_constraint(d)) return;
    struct up_point p = up_locate(v, NULL, d->hover_x, d->hover_y);
    if (p.surface != ps->focused_surface) d->sample = (struct up_absolute){0};
    else if (!p.surface || (ps->sx == p.x && ps->sy == p.y)) return;
    up_pointer(d->input, p.surface, UP_PTR_MOTION, now_ms(), p.x, p.y, 0, NULL);
    check_region(d);
}

/* A sample has one source of displacement. Keep the host position separate
 * from the constrained cursor, and rebase when the source or view changes. */
static struct up_motion sample_motion(struct up_devices *d, const struct up_view *v,
                                       const struct up_device_event *e, int kind, double x, double y) {
    struct up_absolute prev = d->sample;
    d->sample = (struct up_absolute){0};
    uint64_t us = (uint64_t)e->ms * 1000;
    switch (e->type) {
    case DEV_RELATIVE:
        us = e->us > 0 ? (uint64_t)e->us : now_us();
        return (struct up_motion){ us, e->dx, e->dy };
    case DEV_DELTA:
        return (struct up_motion){ us, e->dx, e->dy };
    case DEV_WM_POINTER:
        if (e->kind == ORWM_PTR_SCROLL_H || e->kind == ORWM_PTR_SCROLL_V) break;
        /* fall through */
    case DEV_POINTER:
    case DEV_TOUCH:
        d->sample = (struct up_absolute){ x, y, v->ox, v->oy, v->dx, v->dy, v->w, v->h, v->scale };
        if (kind == UP_PTR_MOTION && d->hover == v->window && prev.dx == v->dx && prev.dy == v->dy &&
            prev.ox == v->ox && prev.oy == v->oy && prev.w == v->w && prev.h == v->h && prev.scale == v->scale)
            return (struct up_motion){ us, (x - prev.x) / v->dx, (y - prev.y) / v->dy };
        break;
    default: break; /* Synthetic placement for gestures, scrolling or cursor setup. */
    }
    return (struct up_motion){0};
}

/* Captured input carries no absolute position. Only a press can restore
 * pointer focus, at the saved cursor of the window with keyboard focus. */
static void captured_pointer(struct up_devices *d, const struct up_view *v,
                             const struct up_device_event *e, int kind, int arg) {
    struct wlr_seat *seat = d->input->seat;
    struct wlr_seat_pointer_state *ps = &seat->pointer_state;
    if (seat->keyboard_state.focused_surface != v->base->surface ||
        d->constraint_state == CONSTRAINT_ESCAPED) return;
    struct up_point p = { ps->focused_surface, ps->sx, ps->sy };
    if (!p.surface && kind == UP_PTR_REL_DOWN)
        p = up_locate(v, NULL, v->devices->x, v->devices->y);
    if (!p.surface || wlr_surface_get_root_surface(p.surface) != v->base->surface) return;
    if (!ps->focused_surface) place_pointer(d, v, v->devices->x, v->devices->y);

    struct up_motion motion = {0};
    if (kind == UP_PTR_REL_DOWN) kind = UP_PTR_BTN_DOWN;
    else if (kind == UP_PTR_REL_UP) kind = UP_PTR_BTN_UP;
    else motion = sample_motion(d, v, e, kind, 0, 0);
    up_pointer(d->input, p.surface, kind, e->ms, p.x, p.y, arg, &motion);
}

static void pointer(struct up_devices *d, const struct up_view *v, const struct up_device_event *e,
                    int kind, double x, double y, int arg) {
    struct wlr_seat *seat = d->input->seat;
    struct wlr_seat_pointer_state *ps = &seat->pointer_state;
    struct wlr_pointer_constraint_v1 *constraint = active_constraint(d);
    bool other = d->hover && d->hover != v->window;
    if (kind == UP_PTR_AXIS || kind == UP_PTR_LEAVE) {
        if (other) return;
        if (kind == UP_PTR_LEAVE) up_device_forget_hover(d, v->window);
        up_pointer(d->input, NULL, kind, e->ms, x, y, arg, NULL);
        return;
    }
    if (kind == UP_PTR_REL_DOWN || kind == UP_PTR_REL_UP || e->type == DEV_RELATIVE) {
        if (!other) captured_pointer(d, v, e, kind, arg);
        return;
    }
    if (other && (constraint || ps->button_count)) return;
    struct up_motion motion = sample_motion(d, v, e, kind, x, y);
    struct wlr_surface *grab = ps->button_count ? ps->focused_surface : NULL;
    struct up_point p;
    if (constraint) {
        p = (struct up_point){ constraint->surface, ps->sx, ps->sy };
        /* Apply the same unclipped delta to both paths. A host coordinate
         * may still be far beyond the edge after the user reverses. */
        if (constraint->type == WLR_POINTER_CONSTRAINT_V1_CONFINED) {
            if (!wlr_region_confine(&constraint->region, ps->sx, ps->sy,
                    ps->sx + motion.dx, ps->sy + motion.dy, &p.x, &p.y) ||
                !surface_position(v, p.surface, p.x, p.y, &x, &y)) return;
            place_pointer(d, v, x, y);
        } else if (e->type == DEV_ENABLE) paint_pointer(d, v);
    } else {
        p = up_locate(v, grab, x, y);
        if (grab && !p.surface) return;
        place_pointer(d, v, x, y);
    }
    up_pointer(d->input, p.surface, kind, e->ms, p.x, p.y, arg, &motion);
    if (d->constraint_state == CONSTRAINT_ESCAPED && kind == UP_PTR_BTN_DOWN &&
        p.surface && ps->focused_surface == p.surface && seat->keyboard_state.focused_surface == v->base->surface)
        allow_constraints(d);
    else if (!constraint) check_region(d);
    if (grab && kind == UP_PTR_BTN_UP && !ps->button_count) up_device_rehit(d, v);
}

static void touch(struct up_devices *d, const struct up_view *v, const struct up_device_event *ev, double x, double y) {
    struct wlr_seat *seat = d->input->seat;
    struct wlr_seat_client *sc = wlr_seat_client_for_wl_client(seat, wl_resource_get_client(v->base->surface->resource));
    int id = ev->detail;
    if (!sc || wl_list_empty(&sc->touches)) {
        if (ev->logical && ev->kind != 3) {
            int kind = ev->kind == 4 ? UP_PTR_LEAVE : ev->kind == 1 ? UP_PTR_MOTION :
                       ev->kind == 2 ? UP_PTR_BTN_UP : UP_PTR_BTN_DOWN;
            pointer(d, v, ev, kind, x, y, 0x110);
        }
        return;
    }
    struct wlr_touch_point *old = wlr_seat_touch_get_point(seat, id);
    if (ev->kind == 0 && !old) {
        struct up_point p = up_locate(v, NULL, x, y);
        if (p.surface) wlr_seat_touch_notify_down(seat, p.surface, ev->ms, id, p.x, p.y);
    } else if (ev->kind == 1 && old && old->surface) {
        struct up_point p = up_locate(v, old->surface, x, y);
        if (p.surface) wlr_seat_touch_notify_motion(seat, ev->ms, id, p.x, p.y);
    } else if (ev->kind == 2 && old && old->client == sc) {
        wlr_seat_touch_notify_up(seat, ev->ms, id);
    } else if (ev->kind == 4) {
        wlr_seat_touch_notify_cancel(seat, sc);
    }
    if (ev->kind == 3 || ev->logical) wlr_seat_touch_notify_frame(seat);
}

static void tablet(struct up_devices *d, struct up_device_state *st, const struct up_view *v,
                   const struct up_device_event *ev) {
    int i = ev->detail == 1;
    struct wlr_tablet_v2_tablet_tool *tool = d->tool_v2[i];
    if (ev->kind >= 4) {
        for (int j = 0; j < 2; ++j) {
            if (d->tool_v2[j]->focused_surface) wlr_tablet_v2_tablet_tool_notify_proximity_out(d->tool_v2[j]);
            d->buttons[j] = 0;
        }
        paint(d, &st->cursor, v->target, 0, 0, v->scale, 0, false);
        return;
    }
    struct up_point p = up_locate(v, tool->is_down ? tool->focused_surface : NULL, ev->x, ev->y);
    if (!p.surface || !wlr_surface_accepts_tablet_v2(p.surface, d->tablet_v2)) return;
    if (d->tool_v2[!i]->focused_surface) wlr_tablet_v2_tablet_tool_notify_proximity_out(d->tool_v2[!i]);
    if (tool->focused_surface != p.surface) wlr_tablet_v2_tablet_tool_notify_proximity_in(tool, d->tablet_v2, p.surface);
    wlr_tablet_v2_tablet_tool_notify_motion(tool, p.x, p.y);
    wlr_tablet_v2_tablet_tool_notify_pressure(tool, ev->scale);
    wlr_tablet_v2_tablet_tool_notify_distance(tool, ev->rotation);
    wlr_tablet_v2_tablet_tool_notify_tilt(tool, ev->dx, ev->dy);
    if (ev->kind == 1 && !tool->is_down) wlr_tablet_v2_tablet_tool_notify_down(tool);
    if ((ev->kind == 3 || ev->kind == 0) && tool->is_down) wlr_tablet_v2_tablet_tool_notify_up(tool);
    for (int b = 0; b < 2; ++b) {
        if ((d->buttons[i] ^ ev->value) & (1 << b))
            wlr_tablet_v2_tablet_tool_notify_button(tool, 0x14b + b, !!(ev->value & (1 << b)));
    }
    d->buttons[i] = ev->value;
    if (st->enabled || d->style == WL_TABLET_CURSOR_RETICLE)
        paint(d, &st->cursor, v->target, ev->x, ev->y, v->scale, d->style ? -1 : 0, true);
}

static void gesture(struct up_devices *d, const struct up_device_event *e) {
    struct wlr_seat *seat = d->input->seat;
    struct wlr_pointer_gestures_v1 *g = d->gestures;
    switch (e->kind) {
    case 1:
        if (!e->detail) wlr_pointer_gestures_v1_send_swipe_begin(g, seat, e->ms, e->value);
        else if (e->detail == 1) wlr_pointer_gestures_v1_send_swipe_update(g, seat, e->ms, e->dx, e->dy);
        else wlr_pointer_gestures_v1_send_swipe_end(g, seat, e->ms, e->detail == 3);
        break;
    case 2:
        if (!e->detail) wlr_pointer_gestures_v1_send_pinch_begin(g, seat, e->ms, e->value);
        else if (e->detail == 1) wlr_pointer_gestures_v1_send_pinch_update(g, seat, e->ms, e->dx, e->dy, e->scale, e->rotation);
        else wlr_pointer_gestures_v1_send_pinch_end(g, seat, e->ms, e->detail == 3);
        break;
    case 3:
        if (!e->detail) wlr_pointer_gestures_v1_send_hold_begin(g, seat, e->ms, e->value);
        else if (e->detail != 1) wlr_pointer_gestures_v1_send_hold_end(g, seat, e->ms, e->detail == 3);
    }
}

/* An unmapped surface retires its own points only. Protocol cancel would
 * also invalidate other windows of the same client. */
void up_device_unmap(struct up_devices *d, struct wlr_surface *surface) {
    struct wlr_seat *seat = d->input->seat;
    struct wlr_touch_point *point, *tmp;
    bool frame = false;
    wl_list_for_each_safe(point, tmp, &seat->touch_state.touch_points, link) {
        if (point->surface == surface) {
            wlr_seat_touch_notify_up(seat, now_ms(), point->touch_id);
            frame = true;
        }
    }
    if (frame) wlr_seat_touch_notify_frame(seat);
    up_device_cancel(d, surface);
}

/* End only sequences owned by this surface, before losing the old target.
 * wl_touch.cancel ends all points for the affected seat client. */
void up_device_cancel(struct up_devices *d, struct wlr_surface *surface) {
    struct wlr_seat *seat = d->input->seat;
    struct wlr_touch_point *point;
    wl_list_for_each(point, &seat->touch_state.touch_points, link) {
        if (point->surface != surface) continue;
        wlr_seat_touch_notify_cancel(seat, point->client);
        break;
    }
    if (d->gesture_target == surface) {
        gesture(d, &(struct up_device_event){ .kind = d->gesture, .detail = 3, .ms = now_ms() });
        d->gesture_target = NULL;
    }
    for (int i = 0; i < 2; i++) {
        if (d->tool_v2[i]->focused_surface == surface) {
            wlr_tablet_v2_tablet_tool_notify_proximity_out(d->tool_v2[i]);
            d->buttons[i] = 0;
        }
    }
    if (seat->pointer_state.focused_surface == surface) {
        d->sample = (struct up_absolute){0};
        up_pointer(d->input, NULL, UP_PTR_LEAVE, now_ms(), 0, 0, 0, NULL);
    }
}

void up_device_apply(struct up_devices *d, const struct up_view *v, const struct up_device_event *e) {
    if (e->type == DEV_STYLE) { d->style = e->kind; return; }
    if (!v) return;
    struct up_device_state *st = v->devices;
    if (e->type == DEV_ENABLE) {
        st->enabled = e->kind;
        if (!st->enabled) { up_device_release(st); return; }
    }
    if (!v->target || v->w <= 0 || v->h <= 0 || !v->base->surface->mapped) return;
    struct wlr_seat *seat = d->input->seat;
    if (!st->positioned) position(st, v, v->w/2., v->h/2.);
    double dx = v->dx, dy = v->dy;
    double x = e->logical ? e->x * dx : e->x, y = e->logical ? e->y * dy : e->y;
    switch (e->type) {
    case DEV_TOUCH: touch(d, v, e, x, y); return;
    case DEV_TABLET: tablet(d, st, v, e); return;
    case DEV_STYLE: return;
    case DEV_POINTER: pointer(d, v, e, e->kind, x, y, e->detail); return;
    case DEV_RELATIVE: pointer(d, v, e, UP_PTR_MOTION, 0, 0, 0); return;
    case DEV_UNLOCK: escape_constraint(d, v); return;
    case DEV_GESTURE:
        if (!e->detail) {
            pointer(d, v, e, UP_PTR_MOTION, e->at_cursor ? st->x : x, e->at_cursor ? st->y : y, 0);
            d->gesture = e->kind;
            d->gesture_target = seat->pointer_state.focused_surface;
        }
        if (d->gesture_target && e->kind == d->gesture) gesture(d, e);
        if (e->detail >= 2) d->gesture_target = NULL;
        return;
    case DEV_WM_POINTER:
        if (e->kind == ORWM_PTR_SCROLL_H || e->kind == ORWM_PTR_SCROLL_V) {
            if (x >= 0 && y >= 0) pointer(d, v, e, UP_PTR_MOTION, x, y, 0);
            pointer(d, v, e, UP_PTR_AXIS, e->kind == ORWM_PTR_SCROLL_V ? e->detail : 0,
                    e->kind == ORWM_PTR_SCROLL_H ? e->detail : 0, 0);
        } else pointer(d, v, e, e->kind == ORWM_PTR_LEAVE ? UP_PTR_LEAVE : e->kind, x, y, e->detail);
        return;
    case DEV_ENABLE: pointer(d, v, e, UP_PTR_MOTION, st->x, st->y, 0); return;
    case DEV_DELTA:
        pointer(d, v, e, UP_PTR_MOTION, fmin(fmax(st->x + e->dx * dx, 0), v->w - 1),
                fmin(fmax(st->y + e->dy * dy, 0), v->h - 1), 0);
        return;
    case DEV_BUTTON: pointer(d, v, e, e->kind ? UP_PTR_BTN_DOWN : UP_PTR_BTN_UP, st->x, st->y, e->detail); return;
    case DEV_AXIS:
        pointer(d, v, e, UP_PTR_MOTION, st->x, st->y, 0);
        pointer(d, v, e, UP_PTR_AXIS, e->dx, e->dy, e->detail);
        return;
    case DEV_CTRL_WHEEL: {
        pointer(d, v, e, UP_PTR_MOTION, st->x, st->y, 0);
        struct wlr_keyboard_modifiers m = d->input->kbd.modifiers;
        m.depressed |= WL_VIRT_MOD_CTRL;
        wlr_seat_keyboard_notify_modifiers(seat, &m);
        pointer(d, v, e, UP_PTR_AXIS, 15 * clamp_f32(e->detail, -4, 4), 0, 0);
        wlr_seat_keyboard_notify_modifiers(seat, &d->input->kbd.modifiers);
        return;
    }
    }
}

bool up_devices_init(struct up_devices *d, struct wl_display *display, struct up_input *in) {
    d->input = in;
    d->constraints = wlr_pointer_constraints_v1_create(display);
    d->gestures = wlr_pointer_gestures_v1_create(display);
    struct wlr_tablet_manager_v2 *manager = wlr_tablet_v2_create(display);
    if (!d->constraints || !d->gestures || !manager) return false;
    add(&in->seat->events.request_set_cursor, &d->set_cursor, set_cursor);
    add(&in->seat->pointer_state.events.focus_change, &d->pointer_focus, pointer_focus);
    add(&in->seat->keyboard_state.events.focus_change, &d->keyboard_focus, keyboard_focus);
    add(&d->constraints->events.new_constraint, &d->new_constraint, constraint_created);
    static const struct wlr_tablet_impl impl = { .name = "Android" };
    wlr_tablet_init(&d->tablet, &impl, "Android stylus");
    d->tablet_v2 = wlr_tablet_create(manager, in->seat, &d->tablet.base);
    if (!d->tablet_v2) return false;
    for (int i = 0; i < 2; ++i) {
        struct wlr_tablet_tool *tool = &d->tools[i];
        tool->type = i ? WLR_TABLET_TOOL_TYPE_ERASER : WLR_TABLET_TOOL_TYPE_PEN;
        tool->hardware_serial = i + 1;
        tool->tilt = tool->pressure = tool->distance = true;
        wl_signal_init(&tool->events.destroy);
        d->tool_v2[i] = wlr_tablet_tool_create(manager, in->seat, tool);
        if (!d->tool_v2[i]) return false;
    }
    return true;
}

void up_devices_finish(struct up_devices *d) {
    if (d->set_cursor.link.next) {
        wl_list_remove(&d->set_cursor.link);
        wl_list_remove(&d->pointer_focus.link);
        wl_list_remove(&d->keyboard_focus.link);
        wl_list_remove(&d->new_constraint.link);
    }
    clear_cursor(d);
    cursor_reset(&d->desktop_cursor);
    cursor_pix_unref(d->arrow);
    cursor_pix_unref(d->reticle);
    d->arrow = d->reticle = NULL;
    for (int i = 0; i < 2; ++i) {
        if (d->tool_v2[i]) wl_signal_emit_mutable(&d->tools[i].events.destroy, &d->tools[i]);
    }
    if (d->tablet.impl) wlr_tablet_finish(&d->tablet);
}
