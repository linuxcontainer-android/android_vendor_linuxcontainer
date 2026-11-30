// SPDX-License-Identifier: Apache-2.0
//
// The Wayland objects of the compositor: surfaces, regions, subsurfaces,
// xdg-shell, the seat, the output, and the small extensions (decorations,
// viewports, fractional scale, a data device with no clipboard yet).

#include <wayland-server-core.h>
#include <wayland-server-protocol.h>

#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <mutex>
#include <set>

#include "compositor.h"
#include "fractional-scale-v1-server-protocol.h"
#include "viewporter-server-protocol.h"
#include "xdg-decoration-unstable-v1-server-protocol.h"
#include "xdg-output-unstable-v1-server-protocol.h"
#include "xdg-shell-server-protocol.h"

namespace lcfdisplay {

namespace {

std::mutex g_frames_mu;
std::set<wl_resource*> g_frames;

template <typename T>
T* Data(wl_resource* r) {
    return static_cast<T*>(wl_resource_get_user_data(r));
}

void DestroyResource(wl_client*, wl_resource* r) {
    wl_resource_destroy(r);
}

Display* DisplayOf(wl_resource* r) {
    return static_cast<Display*>(wl_resource_get_user_data(r));
}

/* Regions: their bounding box is enough for input */

struct Region {
    bool empty = true;
    int32_t x0 = 0, y0 = 0, x1 = 0, y1 = 0;
};

void RegionAdd(wl_client*, wl_resource* r, int32_t x, int32_t y, int32_t w, int32_t h) {
    Region* g = Data<Region>(r);
    if (w <= 0 || h <= 0) return;
    if (g->empty) {
        *g = {false, x, y, x + w, y + h};
    } else {
        g->x0 = std::min(g->x0, x);
        g->y0 = std::min(g->y0, y);
        g->x1 = std::max(g->x1, x + w);
        g->y1 = std::max(g->y1, y + h);
    }
}

void RegionSubtract(wl_client*, wl_resource*, int32_t, int32_t, int32_t, int32_t) {}

const struct wl_region_interface kRegion = {DestroyResource, RegionAdd, RegionSubtract};

/* Surfaces */

void SurfaceAttach(wl_client*, wl_resource* r, wl_resource* buffer, int32_t x, int32_t y) {
    Surface* s = Data<Surface>(r);
    if (s->pending.buffer) wl_list_remove(&s->buffer_destroy.link);
    s->pending.buffer = buffer;
    s->pending.attached = true;
    s->pending.dx = x;
    s->pending.dy = y;
    if (buffer) wl_resource_add_destroy_listener(buffer, &s->buffer_destroy);
}

void AddDamage(Surface* s, int32_t x, int32_t y, int32_t w, int32_t h) {
    if (w <= 0 || h <= 0) return;
    ARect r = {x, y, x + std::min(w, 1 << 16), y + std::min(h, 1 << 16)};
    /* Up to 8 rectangles (distant changes stay apart), then merged into the last */
    if (s->pending_damage.size() < 8) {
        s->pending_damage.push_back(r);
        return;
    }
    ARect& d = s->pending_damage.back();
    d.left = std::min(d.left, r.left);
    d.top = std::min(d.top, r.top);
    d.right = std::max(d.right, r.right);
    d.bottom = std::max(d.bottom, r.bottom);
}

/* Damage in surface coordinates: to buffer pixels (all of it with a viewport) */
void SurfaceDamage(wl_client*, wl_resource* r, int32_t x, int32_t y, int32_t w, int32_t h) {
    Surface* s = Data<Surface>(r);
    if (s->pending.vp_width > 0 || s->pending.src_w > 0) {
        AddDamage(s, 0, 0, 1 << 16, 1 << 16);
        return;
    }
    int32_t k = std::max(1, s->pending.scale);
    AddDamage(s, x * k, y * k, w * k, h * k);
}

void FrameDestroyed(wl_resource* r) {
    std::lock_guard<std::mutex> l(g_frames_mu);
    g_frames.erase(r);
}

void SurfaceFrame(wl_client* c, wl_resource* r, uint32_t id) {
    Surface* s = Data<Surface>(r);
    wl_resource* cb = wl_resource_create(c, &wl_callback_interface, 1, id);
    if (!cb) {
        wl_client_post_no_memory(c);
        return;
    }
    wl_resource_set_implementation(cb, nullptr, nullptr, FrameDestroyed);
    {
        std::lock_guard<std::mutex> l(g_frames_mu);
        g_frames.insert(cb);
    }
    s->pending_frames.push_back(cb);
}

void SurfaceOpaque(wl_client*, wl_resource*, wl_resource*) {}

void SurfaceInput(wl_client*, wl_resource* r, wl_resource* region) {
    Surface* s = Data<Surface>(r);
    if (!region) {
        s->pending.has_input_region = false;
        return;
    }
    Region* g = Data<Region>(region);
    s->pending.has_input_region = true;
    s->pending.in_x = g->empty ? 0 : g->x0;
    s->pending.in_y = g->empty ? 0 : g->y0;
    s->pending.in_w = g->empty ? 0 : g->x1 - g->x0;
    s->pending.in_h = g->empty ? 0 : g->y1 - g->y0;
}

void SurfaceCommit(wl_client*, wl_resource* r) {
    Surface* s = Data<Surface>(r);
    if (s->pending.attached) {
        wl_resource* b = s->pending.buffer;
        s->has_content = false;
        /* A dmabuf committed before and never shown goes back now */
        if (s->dma_next) {
            DmabufRelease(s->display, std::move(s->dma_next_state), s->dma_next, -1);
            s->dma_next = nullptr;
            if (s->dma_next_fence >= 0) close(s->dma_next_fence);
            s->dma_next_fence = -1;
        }
        s->is_dma = false;
        DmabufBuffer* db = b ? DmabufFromResource(b) : nullptr;
        if (db) {
            /* Held until SurfaceFlinger has shown it and lets it go */
            wl_list_remove(&s->buffer_destroy.link);
            AHardwareBuffer_acquire(db->ahb);
            s->dma_next = db->ahb;
            s->dma_next_state = db->state;
            s->dma_next_fence = DmabufAcquireFence(db);
            s->is_dma = true;
            s->buf_width = db->width;
            s->buf_height = db->height;
            s->buf_format = db->opaque ? WL_SHM_FORMAT_XRGB8888 : WL_SHM_FORMAT_ARGB8888;
            s->pixels.clear();
            s->damage.clear();
            s->has_content = true;
            s->content_changed = true;
            b = nullptr;  // not released here
        }
        if (b) {
            wl_list_remove(&s->buffer_destroy.link);
            if (wl_shm_buffer* sb = wl_shm_buffer_get(b)) {
                int w = wl_shm_buffer_get_width(sb), h = wl_shm_buffer_get_height(sb);
                int stride = wl_shm_buffer_get_stride(sb);
                uint32_t format = wl_shm_buffer_get_format(sb);
                /* What changed: all of it with a new size */
                bool resized = w != s->buf_width || h != s->buf_height ||
                               format != s->buf_format || s->pixels.empty();
                std::vector<ARect> rects;
                if (resized) {
                    rects.push_back({0, 0, w, h});
                } else {
                    for (const ARect& p : s->pending_damage) {
                        ARect d = {std::clamp(p.left, 0, w), std::clamp(p.top, 0, h),
                                   std::clamp(p.right, 0, w), std::clamp(p.bottom, 0, h)};
                        if (d.right > d.left && d.bottom > d.top) rects.push_back(d);
                    }
                }
                s->buf_format = format;
                s->buf_width = w;
                s->buf_height = h;
                s->buf_stride = w * 4;
                s->pixels.resize(static_cast<size_t>(w) * h * 4);
                /* Only the damage: the rest of the copy is still right */
                if (!rects.empty()) {
                    wl_shm_buffer_begin_access(sb);
                    auto* src = static_cast<const uint8_t*>(wl_shm_buffer_get_data(sb));
                    for (const ARect& d : rects) {
                        size_t bytes = static_cast<size_t>(d.right - d.left) * 4;
                        for (int y = d.top; y < d.bottom; ++y) {
                            memcpy(s->pixels.data() + static_cast<size_t>(y) * w * 4 + d.left * 4,
                                   src + static_cast<size_t>(y) * stride + d.left * 4, bytes);
                        }
                    }
                    wl_shm_buffer_end_access(sb);
                }
                s->has_content = w > 0 && h > 0;
                s->content_changed = true;
                ++s->frame;
                if (resized) s->damage.clear();
                s->damage.push_back({s->frame, std::move(rects)});
                while (s->damage.size() > 8) s->damage.pop_front();
            }
            /* Copied: the client may reuse it */
            wl_buffer_send_release(b);
        }
        if (!s->has_content) s->pixels.clear();
    }
    wl_resource* keep_buffer = nullptr;
    s->current = s->pending;
    s->current.buffer = keep_buffer;
    s->current.attached = false;
    s->pending.buffer = nullptr;
    s->pending.attached = false;
    s->pending.dx = s->pending.dy = 0;
    s->pending_damage.clear();
    for (wl_resource* f : s->pending_frames) s->frames.push_back(f);
    s->pending_frames.clear();
    s->display->SurfaceCommitted(s);
}

void SurfaceTransform(wl_client*, wl_resource*, int32_t) {}

void SurfaceScale(wl_client*, wl_resource* r, int32_t scale) {
    if (scale < 1) {
        wl_resource_post_error(r, WL_SURFACE_ERROR_INVALID_SCALE, "scale %d", scale);
        return;
    }
    Data<Surface>(r)->pending.scale = scale;
}

void SurfaceDamageBuffer(wl_client*, wl_resource* r, int32_t x, int32_t y, int32_t w,
                         int32_t h) {
    AddDamage(Data<Surface>(r), x, y, w, h);
}

void SurfaceOffset(wl_client*, wl_resource* r, int32_t x, int32_t y) {
    Data<Surface>(r)->pending.dx = x;
    Data<Surface>(r)->pending.dy = y;
}

const struct wl_surface_interface kSurface = {
    DestroyResource, SurfaceAttach,    SurfaceDamage,       SurfaceFrame,
    SurfaceOpaque,   SurfaceInput,     SurfaceCommit,       SurfaceTransform,
    SurfaceScale,    SurfaceDamageBuffer, SurfaceOffset,
};

void SurfaceDestroyed(wl_resource* r) {
    Surface* s = Data<Surface>(r);
    Display* d = s->display;
    if (s->toplevel) d->ToplevelDestroyed(s);
    if (s->role == Role::POPUP && s->popup_parent) d->PopupDestroyed(s);
    if (s->parent) s->parent->children.remove(s);
    for (Surface* c : s->children) c->parent = nullptr;
    for (Surface* p : s->popups) {
        p->popup_parent = nullptr;
        if (p->role_resource) xdg_popup_send_popup_done(p->role_resource);
    }
    if (s->pending.buffer) wl_list_remove(&s->buffer_destroy.link);
    if (s->dma_next) {
        DmabufRelease(d, std::move(s->dma_next_state), s->dma_next, -1);
        if (s->dma_next_fence >= 0) close(s->dma_next_fence);
    }
    for (wl_resource* x : {s->xdg_surface, s->role_resource, s->viewport, s->fractional}) {
        if (x) wl_resource_set_user_data(x, nullptr);
    }
    Toplevel* t = d->RootToplevel(s->parent ? s->parent : s->popup_parent);
    s->layer.reset();
    d->SurfaceDestroyed(s);
    delete s;
    if (t) d->Redraw(t);
}

void BufferDestroyed(wl_listener* l, void*) {
    Surface* s = wl_container_of(l, s, buffer_destroy);
    wl_list_remove(&s->buffer_destroy.link);
    s->pending.buffer = nullptr;
}

/* wl_compositor */

void CreateSurface(wl_client* c, wl_resource* r, uint32_t id) {
    Display* d = DisplayOf(r);
    wl_resource* res = wl_resource_create(c, &wl_surface_interface, wl_resource_get_version(r), id);
    if (!res) {
        wl_client_post_no_memory(c);
        return;
    }
    auto* s = new Surface();
    s->display = d;
    s->resource = res;
    s->buffer_destroy.notify = BufferDestroyed;
    wl_resource_set_implementation(res, &kSurface, s, SurfaceDestroyed);
    d->EnterOutput(s);
    if (wl_resource_get_version(res) >= WL_SURFACE_PREFERRED_BUFFER_SCALE_SINCE_VERSION)
        wl_surface_send_preferred_buffer_scale(res, 2);
}

void CreateRegion(wl_client* c, wl_resource* r, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &wl_region_interface, 1, id);
    if (!res) {
        wl_client_post_no_memory(c);
        return;
    }
    wl_resource_set_implementation(res, &kRegion, new Region(),
                                   [](wl_resource* x) { delete Data<Region>(x); });
}

const struct wl_compositor_interface kCompositor = {CreateSurface, CreateRegion};

/* Subsurfaces */

void SubPosition(wl_client*, wl_resource* r, int32_t x, int32_t y) {
    if (Surface* s = Data<Surface>(r)) {
        s->pending_sub_x = x;
        s->pending_sub_y = y;
    }
}

void SubPlace(wl_resource* r, wl_resource* sibling, bool above) {
    Surface* s = Data<Surface>(r);
    Surface* o = sibling ? Data<Surface>(sibling) : nullptr;
    if (!s || !s->parent || !o || o == s->parent) return;
    auto& list = s->parent->children;
    list.remove(s);
    auto it = std::find(list.begin(), list.end(), o);
    if (it == list.end()) {
        list.push_back(s);
        return;
    }
    if (above) ++it;
    list.insert(it, s);
}

void SubAbove(wl_client*, wl_resource* r, wl_resource* sibling) {
    SubPlace(r, sibling, true);
}

void SubBelow(wl_client*, wl_resource* r, wl_resource* sibling) {
    SubPlace(r, sibling, false);
}

void SubSync(wl_client*, wl_resource*) {}

const struct wl_subsurface_interface kSubsurface = {DestroyResource, SubPosition, SubAbove,
                                                    SubBelow, SubSync, SubSync};

void GetSubsurface(wl_client* c, wl_resource* r, uint32_t id, wl_resource* surface,
                   wl_resource* parent) {
    Surface* s = Data<Surface>(surface);
    Surface* p = Data<Surface>(parent);
    if (s->role != Role::NONE && s->role != Role::SUBSURFACE) {
        wl_resource_post_error(r, WL_SUBCOMPOSITOR_ERROR_BAD_SURFACE, "surface has a role");
        return;
    }
    wl_resource* res = wl_resource_create(c, &wl_subsurface_interface, 1, id);
    if (!res) {
        wl_client_post_no_memory(c);
        return;
    }
    s->role = Role::SUBSURFACE;
    s->role_resource = res;
    s->parent = p;
    p->children.push_back(s);
    wl_resource_set_implementation(res, &kSubsurface, s, [](wl_resource* x) {
        Surface* s = Data<Surface>(x);
        if (!s) return;
        s->role_resource = nullptr;
        Toplevel* t = s->display->RootToplevel(s);
        if (s->parent) s->parent->children.remove(s);
        s->parent = nullptr;
        s->layer.reset();
        if (t) s->display->Redraw(t);
    });
}

const struct wl_subcompositor_interface kSubcompositor = {DestroyResource, GetSubsurface};

/* xdg-shell */

struct Positioner {
    int32_t w = 0, h = 0;
    int32_t ax = 0, ay = 0, aw = 0, ah = 0;
    uint32_t anchor = XDG_POSITIONER_ANCHOR_NONE;
    uint32_t gravity = XDG_POSITIONER_GRAVITY_NONE;
    uint32_t constraints = 0;
    int32_t ox = 0, oy = 0;
};

void PosSize(wl_client*, wl_resource* r, int32_t w, int32_t h) {
    Data<Positioner>(r)->w = w;
    Data<Positioner>(r)->h = h;
}

void PosAnchorRect(wl_client*, wl_resource* r, int32_t x, int32_t y, int32_t w, int32_t h) {
    auto* p = Data<Positioner>(r);
    p->ax = x;
    p->ay = y;
    p->aw = w;
    p->ah = h;
}

void PosAnchor(wl_client*, wl_resource* r, uint32_t a) { Data<Positioner>(r)->anchor = a; }
void PosGravity(wl_client*, wl_resource* r, uint32_t g) { Data<Positioner>(r)->gravity = g; }
void PosConstraint(wl_client*, wl_resource* r, uint32_t c) { Data<Positioner>(r)->constraints = c; }

void PosOffset(wl_client*, wl_resource* r, int32_t x, int32_t y) {
    Data<Positioner>(r)->ox = x;
    Data<Positioner>(r)->oy = y;
}

void PosReactive(wl_client*, wl_resource*) {}
void PosParentSize(wl_client*, wl_resource*, int32_t, int32_t) {}
void PosParentConfigure(wl_client*, wl_resource*, uint32_t) {}

const struct xdg_positioner_interface kPositioner = {
    DestroyResource, PosSize, PosAnchorRect, PosAnchor, PosGravity, PosConstraint, PosOffset,
    PosReactive, PosParentSize, PosParentConfigure,
};

bool Has(uint32_t v, uint32_t a, uint32_t b, uint32_t c) {
    return v == a || v == b || v == c;
}

/* Where the popup goes from its anchor and gravity (in the parent's geometry) */
void Place(const Positioner& p, uint32_t anchor, uint32_t gravity, int32_t* x, int32_t* y) {
    int32_t px = p.ax + p.aw / 2, py = p.ay + p.ah / 2;
    if (Has(anchor, XDG_POSITIONER_ANCHOR_LEFT, XDG_POSITIONER_ANCHOR_TOP_LEFT,
            XDG_POSITIONER_ANCHOR_BOTTOM_LEFT))
        px = p.ax;
    if (Has(anchor, XDG_POSITIONER_ANCHOR_RIGHT, XDG_POSITIONER_ANCHOR_TOP_RIGHT,
            XDG_POSITIONER_ANCHOR_BOTTOM_RIGHT))
        px = p.ax + p.aw;
    if (Has(anchor, XDG_POSITIONER_ANCHOR_TOP, XDG_POSITIONER_ANCHOR_TOP_LEFT,
            XDG_POSITIONER_ANCHOR_TOP_RIGHT))
        py = p.ay;
    if (Has(anchor, XDG_POSITIONER_ANCHOR_BOTTOM, XDG_POSITIONER_ANCHOR_BOTTOM_LEFT,
            XDG_POSITIONER_ANCHOR_BOTTOM_RIGHT))
        py = p.ay + p.ah;
    *x = px - p.w / 2;
    *y = py - p.h / 2;
    if (Has(gravity, XDG_POSITIONER_GRAVITY_LEFT, XDG_POSITIONER_GRAVITY_TOP_LEFT,
            XDG_POSITIONER_GRAVITY_BOTTOM_LEFT))
        *x = px - p.w;
    if (Has(gravity, XDG_POSITIONER_GRAVITY_RIGHT, XDG_POSITIONER_GRAVITY_TOP_RIGHT,
            XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT))
        *x = px;
    if (Has(gravity, XDG_POSITIONER_GRAVITY_TOP, XDG_POSITIONER_GRAVITY_TOP_LEFT,
            XDG_POSITIONER_GRAVITY_TOP_RIGHT))
        *y = py - p.h;
    if (Has(gravity, XDG_POSITIONER_GRAVITY_BOTTOM, XDG_POSITIONER_GRAVITY_BOTTOM_LEFT,
            XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT))
        *y = py;
    *x += p.ox;
    *y += p.oy;
}

uint32_t FlipV(uint32_t v, uint32_t top, uint32_t bottom, uint32_t tl, uint32_t bl, uint32_t tr,
               uint32_t br) {
    if (v == top) return bottom;
    if (v == bottom) return top;
    if (v == tl) return bl;
    if (v == bl) return tl;
    if (v == tr) return br;
    if (v == br) return tr;
    return v;
}

uint32_t FlipH(uint32_t v, uint32_t left, uint32_t right, uint32_t tl, uint32_t bl, uint32_t tr,
               uint32_t br) {
    if (v == left) return right;
    if (v == right) return left;
    if (v == tl) return tr;
    if (v == tr) return tl;
    if (v == bl) return br;
    if (v == br) return bl;
    return v;
}

/* The position of popup S, within the window as far as it may move */
void PositionPopup(Surface* s, const Positioner& p) {
    Display* d = s->display;
    Surface* parent = s->popup_parent;
    Toplevel* t = d->RootToplevel(parent);
    /* The parent's geometry origin in window coordinates */
    int32_t ox = 0, oy = 0;
    for (Surface* x = parent; x && x->role == Role::POPUP && x->popup_parent; x = x->popup_parent) {
        ox += x->popup_x;
        oy += x->popup_y;
    }
    int32_t win_w = t && t->configured_w ? t->configured_w : 1 << 20;
    int32_t win_h = t && t->configured_h ? t->configured_h : 1 << 20;
    int32_t x, y;
    Place(p, p.anchor, p.gravity, &x, &y);
    if ((p.constraints & XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_FLIP_Y) &&
        (oy + y + p.h > win_h || oy + y < 0)) {
        int32_t fx, fy;
        Place(p,
              FlipV(p.anchor, XDG_POSITIONER_ANCHOR_TOP, XDG_POSITIONER_ANCHOR_BOTTOM,
                    XDG_POSITIONER_ANCHOR_TOP_LEFT, XDG_POSITIONER_ANCHOR_BOTTOM_LEFT,
                    XDG_POSITIONER_ANCHOR_TOP_RIGHT, XDG_POSITIONER_ANCHOR_BOTTOM_RIGHT),
              FlipV(p.gravity, XDG_POSITIONER_GRAVITY_TOP, XDG_POSITIONER_GRAVITY_BOTTOM,
                    XDG_POSITIONER_GRAVITY_TOP_LEFT, XDG_POSITIONER_GRAVITY_BOTTOM_LEFT,
                    XDG_POSITIONER_GRAVITY_TOP_RIGHT, XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT),
              &fx, &fy);
        if (oy + fy >= 0 && oy + fy + p.h <= win_h) y = fy;
    }
    if ((p.constraints & XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_FLIP_X) &&
        (ox + x + p.w > win_w || ox + x < 0)) {
        int32_t fx, fy;
        Place(p,
              FlipH(p.anchor, XDG_POSITIONER_ANCHOR_LEFT, XDG_POSITIONER_ANCHOR_RIGHT,
                    XDG_POSITIONER_ANCHOR_TOP_LEFT, XDG_POSITIONER_ANCHOR_BOTTOM_LEFT,
                    XDG_POSITIONER_ANCHOR_TOP_RIGHT, XDG_POSITIONER_ANCHOR_BOTTOM_RIGHT),
              FlipH(p.gravity, XDG_POSITIONER_GRAVITY_LEFT, XDG_POSITIONER_GRAVITY_RIGHT,
                    XDG_POSITIONER_GRAVITY_TOP_LEFT, XDG_POSITIONER_GRAVITY_BOTTOM_LEFT,
                    XDG_POSITIONER_GRAVITY_TOP_RIGHT, XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT),
              &fx, &fy);
        if (ox + fx >= 0 && ox + fx + p.w <= win_w) x = fx;
    }
    if (p.constraints & XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_X) {
        if (ox + x + p.w > win_w) x = win_w - p.w - ox;
        if (ox + x < 0) x = -ox;
    }
    if (p.constraints & XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_Y) {
        if (oy + y + p.h > win_h) y = win_h - p.h - oy;
        if (oy + y < 0) y = -oy;
    }
    s->popup_x = x;
    s->popup_y = y;
    xdg_popup_send_configure(s->role_resource, x, y, p.w, p.h);
    xdg_surface_send_configure(s->xdg_surface, d->NextSerial());
    s->configured = true;
}

/* xdg_toplevel */

void TlSetParent(wl_client*, wl_resource*, wl_resource*) {}

void TlSetTitle(wl_client*, wl_resource* r, const char* title) {
    Surface* s = Data<Surface>(r);
    if (!s || !s->toplevel) return;
    s->toplevel->title = title;
    if (s->toplevel->mapped)
        s->display->callbacks()->ToplevelTitle(s->toplevel->id, s->toplevel->title,
                                               s->toplevel->app_id);
}

void TlSetAppId(wl_client*, wl_resource* r, const char* app_id) {
    Surface* s = Data<Surface>(r);
    if (!s || !s->toplevel) return;
    s->toplevel->app_id = app_id;
    if (s->toplevel->mapped)
        s->display->callbacks()->ToplevelTitle(s->toplevel->id, s->toplevel->title,
                                               s->toplevel->app_id);
}

void TlMenu(wl_client*, wl_resource*, wl_resource*, uint32_t, int32_t, int32_t) {}
void TlMove(wl_client*, wl_resource*, wl_resource*, uint32_t) {}
void TlResize(wl_client*, wl_resource*, wl_resource*, uint32_t, uint32_t) {}
void TlSize(wl_client*, wl_resource*, int32_t, int32_t) {}
void TlNoArgs(wl_client*, wl_resource*) {}
void TlFullscreen(wl_client*, wl_resource*, wl_resource*) {}

const struct xdg_toplevel_interface kToplevel = {
    DestroyResource, TlSetParent, TlSetTitle, TlSetAppId, TlMenu,    TlMove,
    TlResize,        TlSize,      TlSize,     TlNoArgs,   TlNoArgs,  TlFullscreen,
    TlNoArgs,        TlNoArgs,
};

/* xdg_popup */

void PopupGrab(wl_client*, wl_resource* r, wl_resource*, uint32_t) {
    if (Surface* s = Data<Surface>(r)) s->display->GrabPopup(s);
}

void PopupReposition(wl_client*, wl_resource* r, wl_resource* positioner, uint32_t token) {
    Surface* s = Data<Surface>(r);
    if (!s || !s->popup_parent) return;
    xdg_popup_send_repositioned(r, token);
    PositionPopup(s, *Data<Positioner>(positioner));
}

const struct xdg_popup_interface kPopup = {DestroyResource, PopupGrab, PopupReposition};

/* xdg_surface */

void XsGetToplevel(wl_client* c, wl_resource* r, uint32_t id) {
    Surface* s = Data<Surface>(r);
    if (!s) return;
    if (s->role != Role::NONE) {
        wl_resource_post_error(r, XDG_WM_BASE_ERROR_ROLE, "surface has a role");
        return;
    }
    wl_resource* res = wl_resource_create(c, &xdg_toplevel_interface, wl_resource_get_version(r), id);
    if (!res) {
        wl_client_post_no_memory(c);
        return;
    }
    s->role = Role::TOPLEVEL;
    s->role_resource = res;
    wl_resource_set_implementation(res, &kToplevel, s, [](wl_resource* x) {
        Surface* s = Data<Surface>(x);
        if (!s) return;
        s->display->ToplevelDestroyed(s);
        s->role_resource = nullptr;
    });
    s->display->ToplevelCreated(s);
}

void XsGetPopup(wl_client* c, wl_resource* r, uint32_t id, wl_resource* parent,
                wl_resource* positioner) {
    Surface* s = Data<Surface>(r);
    if (!s) return;
    if (s->role != Role::NONE) {
        wl_resource_post_error(r, XDG_WM_BASE_ERROR_ROLE, "surface has a role");
        return;
    }
    wl_resource* res = wl_resource_create(c, &xdg_popup_interface, wl_resource_get_version(r), id);
    if (!res) {
        wl_client_post_no_memory(c);
        return;
    }
    s->role = Role::POPUP;
    s->role_resource = res;
    wl_resource_set_implementation(res, &kPopup, s, [](wl_resource* x) {
        Surface* s = Data<Surface>(x);
        if (!s) return;
        s->display->PopupDestroyed(s);
        s->role_resource = nullptr;
    });
    Surface* p = parent ? Data<Surface>(parent) : nullptr;
    if (!p) return;  // a parent may come from elsewhere (layer shell): not here
    s->popup_parent = p;
    p->popups.push_back(s);
    PositionPopup(s, *Data<Positioner>(positioner));
}

void XsGeometry(wl_client*, wl_resource* r, int32_t x, int32_t y, int32_t w, int32_t h) {
    Surface* s = Data<Surface>(r);
    if (!s) return;
    s->pending_geo_x = x;
    s->pending_geo_y = y;
    s->pending_geo_w = w;
    s->pending_geo_h = h;
}

void XsAck(wl_client*, wl_resource*, uint32_t) {}

const struct xdg_surface_interface kXdgSurface = {DestroyResource, XsGetToplevel, XsGetPopup,
                                                  XsGeometry, XsAck};

/* xdg_wm_base */

void WmCreatePositioner(wl_client* c, wl_resource* r, uint32_t id) {
    wl_resource* res =
            wl_resource_create(c, &xdg_positioner_interface, wl_resource_get_version(r), id);
    if (!res) {
        wl_client_post_no_memory(c);
        return;
    }
    wl_resource_set_implementation(res, &kPositioner, new Positioner(),
                                   [](wl_resource* x) { delete Data<Positioner>(x); });
}

void WmGetXdgSurface(wl_client* c, wl_resource* r, uint32_t id, wl_resource* surface) {
    Surface* s = Data<Surface>(surface);
    wl_resource* res = wl_resource_create(c, &xdg_surface_interface, wl_resource_get_version(r), id);
    if (!res) {
        wl_client_post_no_memory(c);
        return;
    }
    s->xdg_surface = res;
    wl_resource_set_implementation(res, &kXdgSurface, s, [](wl_resource* x) {
        if (Surface* s = Data<Surface>(x)) s->xdg_surface = nullptr;
    });
}

void WmPong(wl_client*, wl_resource*, uint32_t) {}

const struct xdg_wm_base_interface kWmBase = {DestroyResource, WmCreatePositioner,
                                              WmGetXdgSurface, WmPong};

/* The seat */

void PointerSetCursor(wl_client*, wl_resource* r, uint32_t, wl_resource* surface, int32_t,
                      int32_t) {
    /* A cursor (shown): the end of a mouse look by warps */
    if (surface) {
        if (Display* d = DisplayOf(r)) d->CursorSet();
    }
    /* Android draws its own pointer: the cursor surface is not shown */
    if (surface) {
        Surface* s = Data<Surface>(surface);
        if (s->role == Role::NONE) s->role = Role::CURSOR;
    }
}

const struct wl_pointer_interface kPointer = {PointerSetCursor, DestroyResource};
const struct wl_keyboard_interface kKeyboard = {DestroyResource};
const struct wl_touch_interface kTouch = {DestroyResource};

void SeatResourceGone(wl_resource* r) {
    if (Display* d = DisplayOf(r)) d->RemoveResource(r);
}

void SeatGetPointer(wl_client* c, wl_resource* r, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &wl_pointer_interface, wl_resource_get_version(r), id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kPointer, DisplayOf(r), SeatResourceGone);
    DisplayOf(r)->AddPointer(res);
}

void SeatGetKeyboard(wl_client* c, wl_resource* r, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &wl_keyboard_interface, wl_resource_get_version(r), id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kKeyboard, DisplayOf(r), SeatResourceGone);
    DisplayOf(r)->AddKeyboard(res);
}

void SeatGetTouch(wl_client* c, wl_resource* r, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &wl_touch_interface, wl_resource_get_version(r), id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kTouch, DisplayOf(r), SeatResourceGone);
    DisplayOf(r)->AddTouch(res);
}

const struct wl_seat_interface kSeat = {SeatGetPointer, SeatGetKeyboard, SeatGetTouch,
                                        DestroyResource};

/* The output */

const struct wl_output_interface kOutput = {DestroyResource};

/* xdg-output: the logical size of the screen (SDL scales with it) */

const struct zxdg_output_v1_interface kXdgOutput = {DestroyResource};

void GetXdgOutput(wl_client* c, wl_resource* r, uint32_t id, wl_resource* output) {
    Display* d = DisplayOf(r);
    wl_resource* res =
            wl_resource_create(c, &zxdg_output_v1_interface, wl_resource_get_version(r), id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kXdgOutput, nullptr, nullptr);
    int32_t w = static_cast<int32_t>(std::lround(d->output().width / d->density()));
    int32_t h = static_cast<int32_t>(std::lround(d->output().height / d->density()));
    zxdg_output_v1_send_logical_position(res, 0, 0);
    zxdg_output_v1_send_logical_size(res, w, h);
    if (wl_resource_get_version(res) >= ZXDG_OUTPUT_V1_NAME_SINCE_VERSION) {
        zxdg_output_v1_send_name(res, "Android");
        zxdg_output_v1_send_description(res, "Android display");
    }
    /* From version 3 the output's done ends it */
    if (wl_resource_get_version(res) >= 3) {
        if (wl_resource_get_version(output) >= WL_OUTPUT_DONE_SINCE_VERSION)
            wl_output_send_done(output);
    } else {
        zxdg_output_v1_send_done(res);
    }
}

const struct zxdg_output_manager_v1_interface kXdgOutputManager = {DestroyResource, GetXdgOutput};

/* Decorations: always the system's (the caption of the Android window) */

void DecoMode(wl_client*, wl_resource* r, uint32_t) {
    zxdg_toplevel_decoration_v1_send_configure(r, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
}

void DecoUnset(wl_client*, wl_resource* r) {
    zxdg_toplevel_decoration_v1_send_configure(r, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
}

const struct zxdg_toplevel_decoration_v1_interface kDecoration = {DestroyResource, DecoMode,
                                                                  DecoUnset};

void GetDecoration(wl_client* c, wl_resource* r, uint32_t id, wl_resource*) {
    wl_resource* res = wl_resource_create(c, &zxdg_toplevel_decoration_v1_interface,
                                          wl_resource_get_version(r), id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kDecoration, nullptr, nullptr);
    zxdg_toplevel_decoration_v1_send_configure(res, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
}

const struct zxdg_decoration_manager_v1_interface kDecorationManager = {DestroyResource,
                                                                        GetDecoration};

/* Viewports */

void VpSource(wl_client*, wl_resource* r, wl_fixed_t x, wl_fixed_t y, wl_fixed_t w,
              wl_fixed_t h) {
    Surface* s = Data<Surface>(r);
    if (!s) return;
    if (x == wl_fixed_from_int(-1)) {
        s->pending.src_x = s->pending.src_y = s->pending.src_w = s->pending.src_h = -1;
        return;
    }
    s->pending.src_x = x;
    s->pending.src_y = y;
    s->pending.src_w = w;
    s->pending.src_h = h;
}

void VpDestination(wl_client*, wl_resource* r, int32_t w, int32_t h) {
    Surface* s = Data<Surface>(r);
    if (!s) return;
    s->pending.vp_width = w;
    s->pending.vp_height = h;
}

const struct wp_viewport_interface kViewport = {DestroyResource, VpSource, VpDestination};

void GetViewport(wl_client* c, wl_resource* r, uint32_t id, wl_resource* surface) {
    Surface* s = Data<Surface>(surface);
    wl_resource* res = wl_resource_create(c, &wp_viewport_interface, 1, id);
    if (!res) return wl_client_post_no_memory(c);
    s->viewport = res;
    wl_resource_set_implementation(res, &kViewport, s, [](wl_resource* x) {
        Surface* s = Data<Surface>(x);
        if (!s) return;
        s->viewport = nullptr;
        s->pending.vp_width = s->pending.vp_height = -1;
        s->pending.src_x = s->pending.src_y = s->pending.src_w = s->pending.src_h = -1;
    });
}

const struct wp_viewporter_interface kViewporter = {DestroyResource, GetViewport};

/* Fractional scale: the density of the screen (1.5 on the tablet) */

const struct wp_fractional_scale_v1_interface kFractional = {DestroyResource};

void GetFractional(wl_client* c, wl_resource* r, uint32_t id, wl_resource* surface) {
    Surface* s = Data<Surface>(surface);
    wl_resource* res = wl_resource_create(c, &wp_fractional_scale_v1_interface, 1, id);
    if (!res) return wl_client_post_no_memory(c);
    s->fractional = res;
    wl_resource_set_implementation(res, &kFractional, s, [](wl_resource* x) {
        if (Surface* s = Data<Surface>(x)) s->fractional = nullptr;
    });
    wp_fractional_scale_v1_send_preferred_scale(
            res, static_cast<uint32_t>(std::lround(s->display->density() * 120)));
}

const struct wp_fractional_scale_manager_v1_interface kFractionalManager = {DestroyResource,
                                                                            GetFractional};

/* A data device with nothing to share yet (the clipboard comes later) */

void SourceOffer(wl_client*, wl_resource*, const char*) {}
void SourceActions(wl_client*, wl_resource*, uint32_t) {}
const struct wl_data_source_interface kSource = {SourceOffer, DestroyResource, SourceActions};

void DeviceDrag(wl_client*, wl_resource*, wl_resource*, wl_resource*, wl_resource*, uint32_t) {}
void DeviceSelection(wl_client*, wl_resource*, wl_resource*, uint32_t) {}
const struct wl_data_device_interface kDevice = {DeviceDrag, DeviceSelection, DestroyResource};

void CreateSource(wl_client* c, wl_resource* r, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &wl_data_source_interface, wl_resource_get_version(r), id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kSource, nullptr, nullptr);
}

void GetDevice(wl_client* c, wl_resource* r, uint32_t id, wl_resource*) {
    wl_resource* res = wl_resource_create(c, &wl_data_device_interface, wl_resource_get_version(r), id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kDevice, nullptr, nullptr);
}

const struct wl_data_device_manager_interface kDataDeviceManager = {CreateSource, GetDevice};

/* Globals */

#define SIMPLE_BIND(name, iface, impl)                                              \
    void name(wl_client* c, void* data, uint32_t version, uint32_t id) {            \
        wl_resource* res = wl_resource_create(c, &iface, version, id);              \
        if (!res) return wl_client_post_no_memory(c);                               \
        wl_resource_set_implementation(res, &impl, data, nullptr);                  \
    }

SIMPLE_BIND(BindCompositor, wl_compositor_interface, kCompositor)
SIMPLE_BIND(BindSubcompositor, wl_subcompositor_interface, kSubcompositor)
SIMPLE_BIND(BindWmBase, xdg_wm_base_interface, kWmBase)
SIMPLE_BIND(BindDecoration, zxdg_decoration_manager_v1_interface, kDecorationManager)
SIMPLE_BIND(BindViewporter, wp_viewporter_interface, kViewporter)
SIMPLE_BIND(BindFractional, wp_fractional_scale_manager_v1_interface, kFractionalManager)
SIMPLE_BIND(BindDataDevice, wl_data_device_manager_interface, kDataDeviceManager)
SIMPLE_BIND(BindXdgOutput, zxdg_output_manager_v1_interface, kXdgOutputManager)

void BindSeat(wl_client* c, void* data, uint32_t version, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &wl_seat_interface, version, id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kSeat, data, nullptr);
    wl_seat_send_capabilities(res, WL_SEAT_CAPABILITY_POINTER | WL_SEAT_CAPABILITY_KEYBOARD |
                                           WL_SEAT_CAPABILITY_TOUCH);
    if (version >= WL_SEAT_NAME_SINCE_VERSION) wl_seat_send_name(res, "seat0");
}

void BindOutput(wl_client* c, void* data, uint32_t version, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &wl_output_interface, version, id);
    if (!res) return wl_client_post_no_memory(c);
    auto* d = static_cast<Display*>(data);
    wl_resource_set_implementation(res, &kOutput, d, SeatResourceGone);
    d->AddOutput(res);
    d->SendOutput(res);
}

}  // namespace

bool IsLiveFrame(wl_resource* r) {
    std::lock_guard<std::mutex> l(g_frames_mu);
    return g_frames.count(r) != 0;
}

void InitDmabuf(Display* d);  // dmabuf.cpp
void InitConstraints(Display* d);  // constraints.cpp
void InitToplevelIcons(Display* d);  // icon.cpp

void InitGlobals(Display* d) {
    wl_display* w = d->display();
    InitDmabuf(d);
    InitConstraints(d);
    InitToplevelIcons(d);
    wl_global_create(w, &wl_compositor_interface, 6, d, BindCompositor);
    wl_global_create(w, &wl_subcompositor_interface, 1, d, BindSubcompositor);
    wl_global_create(w, &xdg_wm_base_interface, xdg_wm_base_interface.version, d, BindWmBase);
    wl_global_create(w, &wl_seat_interface, 7, d, BindSeat);
    wl_global_create(w, &wl_output_interface, 4, d, BindOutput);
    wl_global_create(w, &zxdg_decoration_manager_v1_interface, 1, d, BindDecoration);
    wl_global_create(w, &wp_viewporter_interface, 1, d, BindViewporter);
    wl_global_create(w, &wp_fractional_scale_manager_v1_interface, 1, d, BindFractional);
    wl_global_create(w, &wl_data_device_manager_interface, 3, d, BindDataDevice);
    wl_global_create(w, &zxdg_output_manager_v1_interface, 3, d, BindXdgOutput);
}

}  // namespace lcfdisplay
