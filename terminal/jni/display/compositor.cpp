// SPDX-License-Identifier: Apache-2.0
//
// The display of a container: its thread, the layers of its windows, input.
// The protocol objects are in protocol.cpp.

#include "compositor.h"

#include <android/log.h>
#include <fcntl.h>
#include <linux/input-event-codes.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <unistd.h>
#include <vndk/hardware_buffer.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <set>

#include <wayland-server-protocol.h>

#include "xdg-shell-server-protocol.h"

#define LOG_TAG "LinuxDisplay"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace lcfdisplay {

void InitGlobals(Display* d);  // protocol.cpp
bool IsLiveFrame(wl_resource* r);

namespace {

std::mutex g_ids_mu;
int64_t g_next_id = 1;
std::map<int64_t, Display*> g_ids;

uint32_t g_ahb_format = 0;  // the layers' format: BGRA when the allocator has it

uint32_t NowMs() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint32_t>(ts.tv_sec * 1000 + ts.tv_nsec / 1000000);
}

/* Android buttons (MotionEvent.BUTTON_*) to evdev */
constexpr std::pair<uint32_t, uint32_t> kButtons[] = {
    {1, BTN_LEFT}, {2, BTN_RIGHT}, {4, BTN_MIDDLE}, {8, BTN_SIDE}, {16, BTN_EXTRA},
};

}  // namespace

int64_t NewToplevelId(Display* d) {
    std::lock_guard<std::mutex> l(g_ids_mu);
    int64_t id = g_next_id++;
    g_ids[id] = d;
    return id;
}

void ForgetToplevelId(int64_t id) {
    std::lock_guard<std::mutex> l(g_ids_mu);
    g_ids.erase(id);
}

Display* DisplayOfToplevel(int64_t id) {
    std::lock_guard<std::mutex> l(g_ids_mu);
    auto it = g_ids.find(id);
    return it == g_ids.end() ? nullptr : it->second;
}

Layer::~Layer() {
    if (dma_shown_ahb) {
        if (display) DmabufRelease(display, dma_shown, dma_shown_ahb, -1);
        else AHardwareBuffer_release(dma_shown_ahb);
    }
    if (sc) {
        ASurfaceTransaction* t = ASurfaceTransaction_create();
        ASurfaceTransaction_reparent(t, sc, nullptr);
        ASurfaceTransaction_apply(t);
        ASurfaceTransaction_delete(t);
        ASurfaceControl_release(sc);
    }
    for (auto& b : buffers) {
        if (b.release_fence >= 0) close(b.release_fence);
        if (b.ahb) AHardwareBuffer_release(b.ahb);
    }
}

int32_t Surface::Width() const {
    if (current.vp_width > 0) return current.vp_width;
    if (current.src_w > 0) return wl_fixed_to_int(current.src_w);
    return buf_width / std::max(1, current.scale);
}

int32_t Surface::Height() const {
    if (current.vp_height > 0) return current.vp_height;
    if (current.src_h > 0) return wl_fixed_to_int(current.src_h);
    return buf_height / std::max(1, current.scale);
}

Display::Display(const std::string& container, int listen_fd, Callbacks* callbacks,
                 std::shared_ptr<std::string> keymap, float density, const OutputInfo& output,
                 bool desktop)
    : container_(container), desktop_(desktop), callbacks_(callbacks), keymap_(std::move(keymap)),
      density_(density), output_(output) {
    if (!g_ahb_format) {
        AHardwareBuffer_Desc d = {};
        d.width = d.height = 64;
        d.layers = 1;
        d.format = AHARDWAREBUFFER_FORMAT_B8G8R8A8_UNORM;
        d.usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                  AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
        g_ahb_format = AHardwareBuffer_isSupported(&d) ? AHARDWAREBUFFER_FORMAT_B8G8R8A8_UNORM
                                                       : AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        ALOGI("layers in format %u", g_ahb_format);
    }

    xkb_context_ = xkb_context_new(
            static_cast<xkb_context_flags>(XKB_CONTEXT_NO_DEFAULT_INCLUDES |
                                           XKB_CONTEXT_NO_ENVIRONMENT_NAMES));
    if (xkb_context_) {
        xkb_keymap_ = xkb_keymap_new_from_string(xkb_context_, keymap_->c_str(),
                                                 XKB_KEYMAP_FORMAT_TEXT_V1,
                                                 XKB_KEYMAP_COMPILE_NO_FLAGS);
        if (xkb_keymap_) xkb_state_ = xkb_state_new(xkb_keymap_);
    }
    if (!xkb_state_) ALOGW("%s: no keymap", container_.c_str());

    display_ = wl_display_create();
    if (!display_) {
        close(listen_fd);
        return;
    }
    if (wl_display_add_socket_fd(display_, listen_fd) < 0) {
        ALOGW("%s: cannot use the socket", container_.c_str());
        close(listen_fd);
        wl_display_destroy(display_);
        display_ = nullptr;
        return;
    }
    wl_display_init_shm(display_);
    InitGlobals(this);
    loop_ = wl_display_get_event_loop(display_);
    task_fd_ = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    wl_event_loop_add_fd(
            loop_, task_fd_, WL_EVENT_READABLE,
            [](int fd, uint32_t, void* data) {
                uint64_t v;
                read(fd, &v, sizeof(v));
                static_cast<Display*>(data)->RunTasks();
                return 0;
            },
            this);
    thread_ = std::thread([this] { Run(); });
    ALOGI("%s: display up", container_.c_str());
}

Display::~Display() {
    if (thread_.joinable()) {
        Post([this] { quit_ = true; });
        thread_.join();
    }
    if (task_fd_ >= 0) close(task_fd_);
    if (xkb_state_) xkb_state_unref(xkb_state_);
    if (xkb_keymap_) xkb_keymap_unref(xkb_keymap_);
    if (xkb_context_) xkb_context_unref(xkb_context_);
}

void Display::Post(std::function<void()> fn) {
    {
        std::lock_guard<std::mutex> l(task_mu_);
        tasks_.push_back(std::move(fn));
    }
    uint64_t one = 1;
    write(task_fd_, &one, sizeof(one));
}

void Display::RunTasks() {
    std::vector<std::function<void()>> tasks;
    {
        std::lock_guard<std::mutex> l(task_mu_);
        tasks.swap(tasks_);
    }
    for (auto& t : tasks) t();
}

void Display::Run() {
    while (!quit_) {
        wl_display_flush_clients(display_);
        wl_event_loop_dispatch(loop_, -1);
    }
    /* The clients go with their resources: their windows close */
    wl_display_destroy_clients(display_);
    wl_display_destroy(display_);
    display_ = nullptr;
    ALOGI("%s: display down", container_.c_str());
}

Toplevel* Display::FindToplevel(int64_t id) {
    auto it = toplevels_.find(id);
    return it == toplevels_.end() ? nullptr : it->second;
}

Toplevel* Display::RootToplevel(Surface* s) {
    while (s) {
        if (s->toplevel) return s->toplevel;
        s = s->parent ? s->parent : s->popup_parent;
    }
    return nullptr;
}

/* Surfaces */

void Display::SurfaceCommitted(Surface* s) {
    /* Subsurface positions apply with the commit of their parent */
    for (Surface* c : s->children) {
        c->sub_x = c->pending_sub_x;
        c->sub_y = c->pending_sub_y;
    }
    if (s->xdg_surface) {
        s->geo_x = s->pending_geo_x;
        s->geo_y = s->pending_geo_y;
        s->geo_w = s->pending_geo_w;
        s->geo_h = s->pending_geo_h;
    }

    if (s->role == Role::TOPLEVEL || s->role == Role::POPUP) {
        if (!s->initial_commit_done) {
            s->initial_commit_done = true;
            if (s->role == Role::TOPLEVEL) SendConfigure(s);
            /* A popup was configured when made */
        }
    }

    if (s->role == Role::TOPLEVEL && s->toplevel) {
        Toplevel* t = s->toplevel;
        if (s->has_content && !t->mapped) {
            t->mapped = true;
            int w = s->geo_w > 0 ? s->geo_w : s->Width();
            int h = s->geo_h > 0 ? s->geo_h : s->Height();
            callbacks_->ToplevelTitle(t->id, t->title, t->app_id);
            callbacks_->ToplevelMapped(container_, t->id, w, h, desktop_);
        } else if (!s->has_content && t->mapped) {
            t->mapped = false;
            callbacks_->ToplevelUnmapped(t->id);
        }
    }

    Toplevel* t = RootToplevel(s);
    if (s->role == Role::CURSOR || !t || !t->root) {
        /* Nothing on screen: let the client go on */
        std::vector<wl_resource*> frames;
        frames.swap(s->frames);
        FrameDone(std::move(frames), NowMs());
        return;
    }
    Redraw(t);
}

/* The lock of the surface with the pointer, if any, active; any other not */
void Display::UpdateLock() {
    PointerLock* want = nullptr;
    for (PointerLock* l : locks_) {
        if (!l->dead && l->surface && l->surface == pointer_focus_) want = l;
    }
    if (want == active_lock_) return;
    if (active_lock_) {
        PointerLock* old = active_lock_;
        active_lock_ = nullptr;
        old->active = false;
        SendUnlocked(old);
        if (!old->persistent) old->dead = true;
        if (Toplevel* t = RootToplevel(old->surface)) callbacks_->PointerCapture(t->id, false);
    }
    if (want) {
        Toplevel* t = RootToplevel(want->surface);
        if (!t) return;
        active_lock_ = want;
        ALOGI("pointer locked (window %lld)", static_cast<long long>(t->id));
        want->active = true;
        SendLocked(want);
        callbacks_->PointerCapture(t->id, true);
    }
}

void Display::LockRequested(PointerLock* l) {
    locks_.push_back(l);
    UpdateLock();
}

void Display::LockDestroyed(PointerLock* l) {
    locks_.erase(std::remove(locks_.begin(), locks_.end(), l), locks_.end());
    if (active_lock_ == l) {
        active_lock_ = nullptr;
        if (Toplevel* t = RootToplevel(l->surface)) callbacks_->PointerCapture(t->id, false);
    }
}

void Display::Warp(Surface* s, double x, double y) {
    if (!s || s != pointer_focus_ || active_lock_) return;
    warp_x_ = x;
    warp_y_ = y;
    wl_client* c = wl_resource_get_client(s->resource);
    for (wl_resource* p : pointers_) {
        if (wl_resource_get_client(p) != c) continue;
        wl_pointer_send_motion(p, NowMs(), wl_fixed_from_double(x), wl_fixed_from_double(y));
        if (wl_resource_get_version(p) >= WL_POINTER_FRAME_SINCE_VERSION) wl_pointer_send_frame(p);
    }
    if (warp_mode_) return;
    /* Two warps within half a second: mouse look */
    uint32_t now = NowMs();
    if (last_warp_ms_ && now - last_warp_ms_ < 500) {
        Toplevel* t = RootToplevel(s);
        if (!t) return;
        warp_mode_ = true;
        warp_surface_ = s;
        ALOGI("warps: pointer captured (window %lld)", static_cast<long long>(t->id));
        callbacks_->PointerCapture(t->id, true);
    }
    last_warp_ms_ = now;
}

void Display::CursorSet() {
    last_warp_ms_ = 0;
    if (!warp_mode_) return;
    warp_mode_ = false;
    if (Toplevel* t = RootToplevel(warp_surface_)) callbacks_->PointerCapture(t->id, false);
    warp_surface_ = nullptr;
}

void Display::CaptureLost(int64_t id) {
    if (warp_mode_) {
        warp_mode_ = false;
        warp_surface_ = nullptr;
        last_warp_ms_ = 0;
    }
    if (!active_lock_) return;
    Toplevel* t = RootToplevel(active_lock_->surface);
    if (!t || t->id != id) return;
    PointerLock* l = active_lock_;
    active_lock_ = nullptr;
    l->active = false;
    SendUnlocked(l);
    if (!l->persistent) l->dead = true;
}

void Display::Relative(int64_t id, float dx, float dy, int buttons, uint32_t time) {
    Toplevel* t = FindToplevel(id);
    Surface* s = pointer_focus_;
    if (!t || !s) return;
    wl_client* c = wl_resource_get_client(s->resource);
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    uint64_t usec = static_cast<uint64_t>(ts.tv_sec) * 1000000 + ts.tv_nsec / 1000;
    for (wl_resource* r : relatives_) {
        if (wl_resource_get_client(r) == c)
            SendRelativeMotion(r, usec, dx / t->density, dy / t->density);
    }
    /* Mouse look by warps: the pointer moves from where it was warped to */
    if (warp_mode_ && s == warp_surface_ && (dx != 0 || dy != 0)) {
        warp_x_ = std::clamp(warp_x_ + dx / t->density, 0.0, std::max(0.0, s->Width() - 1.0));
        warp_y_ = std::clamp(warp_y_ + dy / t->density, 0.0, std::max(0.0, s->Height() - 1.0));
        for (wl_resource* p : pointers_) {
            if (wl_resource_get_client(p) == c)
                wl_pointer_send_motion(p, time, wl_fixed_from_double(warp_x_),
                                       wl_fixed_from_double(warp_y_));
        }
    }
    for (auto& [bit, code] : kButtons) {
        bool was = buttons_ & bit, is = buttons & bit;
        if (was == is) continue;
        uint32_t serial = NextSerial();
        for (wl_resource* p : pointers_) {
            if (wl_resource_get_client(p) != c) continue;
            wl_pointer_send_button(p, serial, time, code,
                                   is ? WL_POINTER_BUTTON_STATE_PRESSED
                                      : WL_POINTER_BUTTON_STATE_RELEASED);
        }
    }
    buttons_ = buttons;
    for (wl_resource* p : pointers_) {
        if (wl_resource_get_client(p) == c &&
            wl_resource_get_version(p) >= WL_POINTER_FRAME_SINCE_VERSION)
            wl_pointer_send_frame(p);
    }
}

void Display::SurfaceDestroyed(Surface* s) {
    if (warp_surface_ == s) {
        warp_surface_ = nullptr;
        warp_mode_ = false;
    }
    for (PointerLock* l : locks_) {
        if (l->surface == s) l->surface = nullptr;
    }
    if (active_lock_ && !active_lock_->surface) active_lock_ = nullptr;
    if (pointer_focus_ == s) pointer_focus_ = nullptr;
    if (keyboard_focus_ == s) keyboard_focus_ = nullptr;
    for (auto it = touch_focus_.begin(); it != touch_focus_.end();) {
        if (it->second == s) it = touch_focus_.erase(it); else ++it;
    }
    popup_grab_.erase(std::remove(popup_grab_.begin(), popup_grab_.end(), s), popup_grab_.end());
}

void Display::FrameDone(std::vector<wl_resource*> frames, uint32_t time) {
    for (wl_resource* f : frames) {
        if (!IsLiveFrame(f)) continue;
        wl_callback_send_done(f, time);
        wl_resource_destroy(f);
    }
}

/* Toplevels */

void Display::ToplevelCreated(Surface* s) {
    auto* t = new Toplevel();
    t->id = NewToplevelId(this);
    t->surface = s;
    t->density = density_;
    s->toplevel = t;
    toplevels_[t->id] = t;
}

void Display::ToplevelDestroyed(Surface* s) {
    Toplevel* t = s->toplevel;
    if (!t) return;
    std::vector<Surface*> stack = {s};
    while (!stack.empty()) {  // the layers go with the window
        Surface* x = stack.back();
        stack.pop_back();
        x->layer.reset();
        for (Surface* c : x->children) stack.push_back(c);
        for (Surface* p : x->popups) stack.push_back(p);
    }
    if (t->mapped) callbacks_->ToplevelUnmapped(t->id);
    if (t->background) ASurfaceControl_release(t->background);
    if (t->root) ASurfaceControl_release(t->root);
    if (t->window) ANativeWindow_release(t->window);
    toplevels_.erase(t->id);
    ForgetToplevelId(t->id);
    s->toplevel = nullptr;
    delete t;
}

void Display::SendConfigure(Surface* s) {
    if (s->role != Role::TOPLEVEL || !s->toplevel || !s->role_resource) return;
    Toplevel* t = s->toplevel;
    wl_array states;
    wl_array_init(&states);
    auto add = [&](uint32_t state) {
        *static_cast<uint32_t*>(wl_array_add(&states, sizeof(uint32_t))) = state;
    };
    if (t->focused) add(XDG_TOPLEVEL_STATE_ACTIVATED);
    /* Tiled on every side: the Android window has the frame, the caption and
     * the resizing, so the program draws no shadows nor rounded corners */
    if (wl_resource_get_version(s->role_resource) >= XDG_TOPLEVEL_STATE_TILED_LEFT_SINCE_VERSION) {
        add(XDG_TOPLEVEL_STATE_TILED_LEFT);
        add(XDG_TOPLEVEL_STATE_TILED_RIGHT);
        add(XDG_TOPLEVEL_STATE_TILED_TOP);
        add(XDG_TOPLEVEL_STATE_TILED_BOTTOM);
    }
    int w = 0, h = 0;
    if (t->window && t->win_width > 0) {
        w = static_cast<int>(t->win_width / t->density);
        h = static_cast<int>(t->win_height / t->density);
    }
    t->configured_w = w;
    t->configured_h = h;
    xdg_toplevel_send_configure(s->role_resource, w, h, &states);
    wl_array_release(&states);
    xdg_surface_send_configure(s->xdg_surface, NextSerial());
    s->configured = true;
}

/* Layers */

void Display::CollectLayers(Surface* s, int32_t x, int32_t y,
                            std::vector<std::pair<Surface*, std::pair<int32_t, int32_t>>>* out) {
    out->push_back({s, {x, y}});
    for (Surface* c : s->children) CollectLayers(c, x + c->sub_x, y + c->sub_y, out);
    for (Surface* p : s->popups) {
        if (!p->configured) continue;
        /* The popup's position is from this surface's window geometry */
        CollectLayers(p, x + s->geo_x + p->popup_x - p->geo_x,
                      y + s->geo_y + p->popup_y - p->geo_y, out);
    }
}

void Display::Redraw(Toplevel* t) {
    if (!t->root) return;
    Surface* top = t->surface;
    std::vector<std::pair<Surface*, std::pair<int32_t, int32_t>>> layers;
    /* Window coordinates: the toplevel's geometry at 0, 0 */
    CollectLayers(top, -top->geo_x, -top->geo_y, &layers);

    struct Pending {
        std::shared_ptr<Layer> layer;
        int prev = -1;
        /* A dmabuf the layer showed until this transaction */
        bool dma = false;
        std::shared_ptr<DmabufState> prev_dma;
        AHardwareBuffer* prev_dma_ahb = nullptr;
    };
    struct Ctx {
        Display* display;
        int64_t toplevel;
        std::vector<Pending> layers;
        std::vector<wl_resource*> frames;
    };
    auto* ctx = new Ctx{this, t->id, {}, {}};
    ASurfaceTransaction* tr = ASurfaceTransaction_create();
    float d = t->density;
    int gw = top->geo_w > 0 ? top->geo_w : top->Width();
    int gh = top->geo_h > 0 ? top->geo_h : top->Height();
    t->off_x = std::max(0, (t->win_width - static_cast<int>(std::lround(gw * d))) / 2);
    t->off_y = std::max(0, (t->win_height - static_cast<int>(std::lround(gh * d))) / 2);
    {
        static int last[8];
        int now[8] = {t->win_width, t->win_height, top->geo_x, top->geo_y, gw, gh,
                      top->buf_width, top->buf_height};
        if (memcmp(now, last, sizeof(now)) != 0) {
            memcpy(last, now, sizeof(now));
            ALOGI("window %dx%d geometry %d,%d %dx%d buffer %dx%d scale %d vp %dx%d off %d,%d",
                  t->win_width, t->win_height, top->geo_x, top->geo_y, gw, gh, top->buf_width,
                  top->buf_height, top->current.scale, top->current.vp_width,
                  top->current.vp_height, t->off_x, t->off_y);
        }
    }
    if (!t->background) {
        t->background = ASurfaceControl_create(t->root, "wayland-background");
        if (t->background) {
            ASurfaceTransaction_setVisibility(tr, t->background,
                                              ASURFACE_TRANSACTION_VISIBILITY_SHOW);
        }
    }
    if (t->background) {
        uint32_t c = t->background_color;
        ASurfaceTransaction_setColor(tr, t->background, ((c >> 16) & 0xff) / 255.f,
                                     ((c >> 8) & 0xff) / 255.f, (c & 0xff) / 255.f, 1.f,
                                     ADATASPACE_SRGB);
        ARect all = {0, 0, t->win_width, t->win_height};
        ASurfaceTransaction_setCrop(tr, t->background, all);
        ASurfaceTransaction_setZOrder(tr, t->background, 0);
    }
    int z = 0;
    for (auto& [s, pos] : layers) {
        ++z;
        for (wl_resource* f : s->frames) ctx->frames.push_back(f);
        s->frames.clear();
        if (!s->has_content || s->role == Role::CURSOR) {
            if (s->layer && s->layer->visible) {
                ASurfaceTransaction_setVisibility(tr, s->layer->sc,
                                                  ASURFACE_TRANSACTION_VISIBILITY_HIDE);
                s->layer->visible = false;
            }
            continue;
        }
        if (!s->layer) {
            s->layer = std::make_shared<Layer>();
            s->layer->sc = ASurfaceControl_create(t->root, "wayland-surface");
            s->layer->display = this;
            if (!s->layer->sc) {
                s->layer.reset();
                continue;
            }
            s->content_changed = true;
        }
        Layer* L = s->layer.get();
        if (s->content_changed && s->is_dma && !s->dma_next) s->content_changed = false;
        if (s->content_changed && s->is_dma) {
            /* The program's own buffer: to SurfaceFlinger as it is */
            s->content_changed = false;
            ASurfaceTransaction_setBuffer(tr, L->sc, s->dma_next, s->dma_next_fence);
            s->dma_next_fence = -1;
            Pending p;
            p.layer = s->layer;
            p.prev = L->current;
            p.prev_dma = L->dma_shown;
            p.prev_dma_ahb = L->dma_shown_ahb;
            p.dma = true;
            ctx->layers.push_back(std::move(p));
            L->current = -1;
            L->dma_shown = std::move(s->dma_next_state);
            L->dma_shown_ahb = s->dma_next;
            s->dma_next = nullptr;
        } else if (s->content_changed) {
            s->content_changed = false;
            /* A free buffer of the size, or a new one */
            int idx = -1;
            for (size_t i = 0; i < L->buffers.size(); ++i) {
                LayerBuffer& b = L->buffers[i];
                if (b.busy || static_cast<int>(i) == L->current) continue;
                if (b.width != s->buf_width || b.height != s->buf_height) {
                    if (b.release_fence >= 0) close(b.release_fence);
                    AHardwareBuffer_release(b.ahb);
                    b = LayerBuffer();
                }
                idx = static_cast<int>(i);
                break;
            }
            if (idx < 0 && L->buffers.size() < 4) {
                L->buffers.emplace_back();
                idx = static_cast<int>(L->buffers.size()) - 1;
            }
            if (idx < 0) {
                /* All on screen still: the next commit shows it */
                s->content_changed = true;
                continue;
            }
            LayerBuffer& b = L->buffers[idx];
            if (!b.ahb) {
                AHardwareBuffer_Desc desc = {};
                desc.width = s->buf_width;
                desc.height = s->buf_height;
                desc.layers = 1;
                desc.format = g_ahb_format;
                desc.usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN |
                             AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                             AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
                if (AHardwareBuffer_allocate(&desc, &b.ahb) != 0) {
                    ALOGW("cannot allocate %dx%d", s->buf_width, s->buf_height);
                    b = LayerBuffer();
                    continue;
                }
                b.width = s->buf_width;
                b.height = s->buf_height;
            }
            int fence = b.release_fence;
            b.release_fence = -1;
            void* addr = nullptr;
            if (AHardwareBuffer_lock(b.ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, fence,
                                     nullptr, &addr) != 0) {
                continue;
            }
            AHardwareBuffer_Desc desc;
            AHardwareBuffer_describe(b.ahb, &desc);
            auto* dst = static_cast<uint8_t*>(addr);
            const uint8_t* src = s->pixels.data();
            /* What changed since this buffer had the surface: the damage of
             * the frames after it, or all of it when they are not known */
            std::vector<ARect> rects = {{0, 0, s->buf_width, s->buf_height}};
            if (b.frame > 0 && !s->damage.empty() && s->damage.front().first <= b.frame + 1) {
                rects.clear();
                for (auto& [f, ds] : s->damage) {
                    if (f > b.frame) rects.insert(rects.end(), ds.begin(), ds.end());
                }
            }
            b.frame = s->frame;
            for (const ARect& r : rects) {
            size_t row = static_cast<size_t>(std::max(0, r.right - r.left)) * 4;
            for (int y = r.top; y < r.bottom; ++y) {
                uint8_t* drow = dst + static_cast<size_t>(y) * desc.stride * 4 + r.left * 4;
                const uint8_t* srow =
                        src + static_cast<size_t>(y) * s->buf_stride + r.left * 4;
                if (g_ahb_format == AHARDWAREBUFFER_FORMAT_B8G8R8A8_UNORM) {
                    memcpy(drow, srow, row);
                } else {
                    for (int x = 0; x < r.right - r.left; ++x) {
                        drow[4 * x] = srow[4 * x + 2];
                        drow[4 * x + 1] = srow[4 * x + 1];
                        drow[4 * x + 2] = srow[4 * x];
                        drow[4 * x + 3] = srow[4 * x + 3];
                    }
                }
            }
            }
            int acquire = -1;
            AHardwareBuffer_unlock(b.ahb, &acquire);
            ASurfaceTransaction_setBuffer(tr, L->sc, b.ahb, acquire);
            b.busy = true;
            Pending p;
            p.layer = s->layer;
            p.prev = L->current;
            /* From a dmabuf to copies: the dmabuf goes back when released */
            p.prev_dma = std::move(L->dma_shown);
            p.prev_dma_ahb = L->dma_shown_ahb;
            p.dma = p.prev_dma_ahb != nullptr;
            L->dma_shown_ahb = nullptr;
            ctx->layers.push_back(std::move(p));
            L->current = idx;
        }
        /* Where it goes: its logical rectangle in window pixels */
        ARect src = {0, 0, s->buf_width, s->buf_height};
        if (s->current.src_w > 0) {
            src.left = wl_fixed_to_int(s->current.src_x) * s->current.scale;
            src.top = wl_fixed_to_int(s->current.src_y) * s->current.scale;
            src.right = src.left + wl_fixed_to_int(s->current.src_w) * s->current.scale;
            src.bottom = src.top + wl_fixed_to_int(s->current.src_h) * s->current.scale;
        }
        int32_t x0 = static_cast<int32_t>(std::lround(pos.first * d)) + t->off_x;
        int32_t y0 = static_cast<int32_t>(std::lround(pos.second * d)) + t->off_y;
        ARect dst = {x0, y0, x0 + static_cast<int32_t>(std::lround(s->Width() * d)),
                     y0 + static_cast<int32_t>(std::lround(s->Height() * d))};
        /* Clipped to the window here: the layer takes no negative destination
         * (the shadows of client-side decorations start outside it) */
        {
            float sx = static_cast<float>(src.right - src.left) / std::max(1, dst.right - dst.left);
            float sy = static_cast<float>(src.bottom - src.top) / std::max(1, dst.bottom - dst.top);
            if (dst.left < 0) {
                src.left += static_cast<int32_t>(std::lround(-dst.left * sx));
                dst.left = 0;
            }
            if (dst.top < 0) {
                src.top += static_cast<int32_t>(std::lround(-dst.top * sy));
                dst.top = 0;
            }
            if (dst.right > t->win_width) {
                src.right -= static_cast<int32_t>(std::lround((dst.right - t->win_width) * sx));
                dst.right = t->win_width;
            }
            if (dst.bottom > t->win_height) {
                src.bottom -= static_cast<int32_t>(std::lround((dst.bottom - t->win_height) * sy));
                dst.bottom = t->win_height;
            }
        }
        if (dst.right <= dst.left || dst.bottom <= dst.top || src.right <= src.left ||
            src.bottom <= src.top) {
            if (L->visible) {
                ASurfaceTransaction_setVisibility(tr, L->sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
                L->visible = false;
            }
            continue;
        }
        ASurfaceTransaction_setGeometry(tr, L->sc, src, dst, 0);
        ASurfaceTransaction_setBufferTransparency(
                tr, L->sc,
                s->buf_format == WL_SHM_FORMAT_XRGB8888 ? ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE
                                                         : ASURFACE_TRANSACTION_TRANSPARENCY_TRANSLUCENT);
        ASurfaceTransaction_setZOrder(tr, L->sc, z);
        if (!L->visible) {
            ASurfaceTransaction_setVisibility(tr, L->sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
            L->visible = true;
        }
    }
    ASurfaceTransaction_setOnComplete(tr, ctx, [](void* c, ASurfaceTransactionStats* stats) {
        auto* ctx = static_cast<Ctx*>(c);
        /* Here on a binder thread: the fences now, the rest on the display's */
        std::vector<int> fences;
        for (auto& p : ctx->layers) {
            fences.push_back(p.prev >= 0 || p.prev_dma_ahb
                                     ? ASurfaceTransactionStats_getPreviousReleaseFenceFd(
                                               stats, p.layer->sc)
                                     : -1);
        }
        ctx->display->Post([ctx, fences] {
            for (size_t i = 0; i < ctx->layers.size(); ++i) {
                Pending& p = ctx->layers[i];
                if (p.prev_dma_ahb) {
                    DmabufRelease(ctx->display, p.prev_dma, p.prev_dma_ahb, fences[i]);
                } else if (p.prev >= 0 && p.prev < static_cast<int>(p.layer->buffers.size())) {
                    LayerBuffer& b = p.layer->buffers[p.prev];
                    b.busy = false;
                    if (b.release_fence >= 0) close(b.release_fence);
                    b.release_fence = fences[i];
                } else if (fences[i] >= 0) {
                    close(fences[i]);
                }
            }
            /* The next frame may come: the one this let wait */
            if (Toplevel* tl = ctx->display->FindToplevel(ctx->toplevel)) {
                tl->in_flight = std::max(0, tl->in_flight - 1);
                std::vector<wl_resource*> frames;
                frames.swap(tl->waiting_frames);
                ctx->display->FrameDone(std::move(frames), NowMs());
            }
            delete ctx;
        });
    });
    ASurfaceTransaction_apply(tr);
    ASurfaceTransaction_delete(tr);
    /*
     * The client draws its next frame while SurfaceFlinger shows this one:
     * at once if nothing else is in flight, else when that completes (waiting
     * for this transaction's own completion halves the rate)
     */
    if (++t->in_flight <= 1) {
        FrameDone(std::move(ctx->frames), NowMs());
    } else {
        t->waiting_frames.insert(t->waiting_frames.end(), ctx->frames.begin(), ctx->frames.end());
    }
    ctx->frames.clear();
}

/* From Java */

void Display::SetWindow(int64_t id, ANativeWindow* window, int width, int height,
                        float density) {
    Toplevel* t = FindToplevel(id);
    if (!t) {
        if (window) ANativeWindow_release(window);
        return;
    }
    t->density = density;
    if (window != t->window) {
        /* A new surface: the layers start over on it */
        std::vector<Surface*> stack = {t->surface};
        while (!stack.empty()) {
            Surface* x = stack.back();
            stack.pop_back();
            x->layer.reset();
            for (Surface* c : x->children) stack.push_back(c);
            for (Surface* p : x->popups) stack.push_back(p);
        }
        if (t->background) ASurfaceControl_release(t->background);
        t->background = nullptr;
        if (t->root) ASurfaceControl_release(t->root);
        if (t->window) ANativeWindow_release(t->window);
        t->root = nullptr;
        t->window = window;
        if (window) t->root = ASurfaceControl_createFromWindow(window, "wayland-window");
    } else if (window) {
        ANativeWindow_release(window);  // the same: one reference is enough
    }
    t->win_width = width;
    t->win_height = height;
    if (t->window) {
        int w = static_cast<int>(width / density), h = static_cast<int>(height / density);
        if (w != t->configured_w || h != t->configured_h) SendConfigure(t->surface);
        Redraw(t);
    }
}

void Display::SetBackground(int64_t id, uint32_t argb) {
    Toplevel* t = FindToplevel(id);
    if (!t) return;
    t->background_color = argb;
    Redraw(t);
}

void Display::SetFocus(int64_t id, bool focused) {
    Toplevel* t = FindToplevel(id);
    if (!t || t->focused == focused) return;
    t->focused = focused;
    if (focused) {
        KeyboardFocus(t->surface);
    } else if (keyboard_focus_ && RootToplevel(keyboard_focus_) == t) {
        DismissPopups(nullptr);
        KeyboardFocus(nullptr);
    }
    SendConfigure(t->surface);
}

void Display::Close(int64_t id) {
    Toplevel* t = FindToplevel(id);
    if (t && t->surface->role_resource) xdg_toplevel_send_close(t->surface->role_resource);
}

/* Input */

Surface* Display::SurfaceAt(Toplevel* t, float x, float y, float* sx, float* sy) {
    std::vector<std::pair<Surface*, std::pair<int32_t, int32_t>>> layers;
    CollectLayers(t->surface, -t->surface->geo_x, -t->surface->geo_y, &layers);
    for (auto it = layers.rbegin(); it != layers.rend(); ++it) {
        Surface* s = it->first;
        if (!s->has_content || s->role == Role::CURSOR) continue;
        float lx = x - it->second.first, ly = y - it->second.second;
        int32_t x0 = 0, y0 = 0, x1 = s->Width(), y1 = s->Height();
        if (s->current.has_input_region) {
            x0 = std::max(x0, s->current.in_x);
            y0 = std::max(y0, s->current.in_y);
            x1 = std::min(x1, s->current.in_x + s->current.in_w);
            y1 = std::min(y1, s->current.in_y + s->current.in_h);
        }
        if (lx >= x0 && ly >= y0 && lx < x1 && ly < y1) {
            *sx = lx;
            *sy = ly;
            return s;
        }
    }
    return nullptr;
}

void Display::PointerFocus(Surface* s, float sx, float sy, uint32_t time) {
    if (s == pointer_focus_) return;
    if (pointer_focus_) {
        uint32_t serial = NextSerial();
        wl_client* c = wl_resource_get_client(pointer_focus_->resource);
        for (wl_resource* p : pointers_) {
            if (wl_resource_get_client(p) != c) continue;
            wl_pointer_send_leave(p, serial, pointer_focus_->resource);
            if (wl_resource_get_version(p) >= WL_POINTER_FRAME_SINCE_VERSION)
                wl_pointer_send_frame(p);
        }
    }
    pointer_focus_ = s;
    if (s) {
        uint32_t serial = NextSerial();
        wl_client* c = wl_resource_get_client(s->resource);
        for (wl_resource* p : pointers_) {
            if (wl_resource_get_client(p) != c) continue;
            wl_pointer_send_enter(p, serial, s->resource, wl_fixed_from_double(sx),
                                  wl_fixed_from_double(sy));
        }
    }
    prev_x_ = prev_y_ = -1;
    UpdateLock();
}

void Display::KeyboardFocus(Surface* s) {
    if (s == keyboard_focus_) return;
    if (keyboard_focus_) {
        uint32_t serial = NextSerial();
        wl_client* c = wl_resource_get_client(keyboard_focus_->resource);
        for (wl_resource* k : keyboards_) {
            if (wl_resource_get_client(k) == c)
                wl_keyboard_send_leave(k, serial, keyboard_focus_->resource);
        }
    }
    keyboard_focus_ = s;
    if (s) {
        uint32_t serial = NextSerial();
        wl_client* c = wl_resource_get_client(s->resource);
        wl_array keys;
        wl_array_init(&keys);
        for (uint32_t k : keys_down_) {
            *static_cast<uint32_t*>(wl_array_add(&keys, sizeof(uint32_t))) = k;
        }
        for (wl_resource* k : keyboards_) {
            if (wl_resource_get_client(k) != c) continue;
            wl_keyboard_send_enter(k, serial, s->resource, &keys);
            wl_keyboard_send_modifiers(k, serial, mods_[0], mods_[1], mods_[2], mods_[3]);
        }
        wl_array_release(&keys);
    }
}

void Display::GrabPopup(Surface* p) {
    popup_grab_.push_back(p);
    KeyboardFocus(p);
}

void Display::PopupDestroyed(Surface* s) {
    bool had_focus = keyboard_focus_ == s;
    popup_grab_.erase(std::remove(popup_grab_.begin(), popup_grab_.end(), s), popup_grab_.end());
    if (s->popup_parent) s->popup_parent->popups.remove(s);
    s->layer.reset();
    Toplevel* t = RootToplevel(s->popup_parent);
    s->popup_parent = nullptr;
    if (had_focus) {
        keyboard_focus_ = nullptr;  // it is going: no leave
        KeyboardFocus(!popup_grab_.empty() ? popup_grab_.back()
                      : t && t->focused  ? t->surface
                                         : nullptr);
    }
    if (t) Redraw(t);
}

void Display::DismissPopups(Surface* keep) {
    /* The grabbing popups that do not hold KEEP, from the innermost */
    while (!popup_grab_.empty()) {
        Surface* p = popup_grab_.back();
        bool holds = false;
        for (Surface* x = keep; x; x = x->parent ? x->parent : x->popup_parent) {
            if (x == p) holds = true;
        }
        if (holds) break;
        popup_grab_.pop_back();
        if (p->role_resource) xdg_popup_send_popup_done(p->role_resource);
    }
}

void Display::Pointer(int64_t id, int action, float x, float y, int buttons, float vscroll,
                      float hscroll, uint32_t time) {
    Toplevel* t = FindToplevel(id);
    if (!t) return;
    /* Locked: the pointer stays with its surface (the capture ends the hover) */
    if (active_lock_ && action == 4) return;
    float lx = (x - t->off_x) / t->density, ly = (y - t->off_y) / t->density;
    float sx = 0, sy = 0;
    /* Two fingers on the touchpad: scrolling (5, distances in pixels), its end (6) */
    if (action == 5 || action == 6) {
        Surface* s = pointer_focus_;
        if (!s && last_toplevel_ == id) {
            float fx, fy;
            s = SurfaceAt(t, last_x_, last_y_, &fx, &fy);
            if (s) PointerFocus(s, fx, fy, time);
        }
        if (!s) return;
        wl_client* c = wl_resource_get_client(s->resource);
        for (wl_resource* p : pointers_) {
            if (wl_resource_get_client(p) != c) continue;
            int v = wl_resource_get_version(p);
            if (v >= WL_POINTER_AXIS_SOURCE_SINCE_VERSION)
                wl_pointer_send_axis_source(p, WL_POINTER_AXIS_SOURCE_FINGER);
            if (action == 6) {
                if (v >= WL_POINTER_AXIS_STOP_SINCE_VERSION) {
                    wl_pointer_send_axis_stop(p, time, WL_POINTER_AXIS_VERTICAL_SCROLL);
                    wl_pointer_send_axis_stop(p, time, WL_POINTER_AXIS_HORIZONTAL_SCROLL);
                }
            } else {
                if (vscroll != 0)
                    wl_pointer_send_axis(p, time, WL_POINTER_AXIS_VERTICAL_SCROLL,
                                         wl_fixed_from_double(vscroll / t->density));
                if (hscroll != 0)
                    wl_pointer_send_axis(p, time, WL_POINTER_AXIS_HORIZONTAL_SCROLL,
                                         wl_fixed_from_double(hscroll / t->density));
            }
            if (v >= WL_POINTER_FRAME_SINCE_VERSION) wl_pointer_send_frame(p);
        }
        return;
    }
    /* While a button is down the pointer stays with its surface */
    Surface* s = nullptr;
    if (buttons_ && pointer_focus_ && action != 4) {
        s = pointer_focus_;
        std::vector<std::pair<Surface*, std::pair<int32_t, int32_t>>> layers;
        CollectLayers(t->surface, -t->surface->geo_x, -t->surface->geo_y, &layers);
        for (auto& [ls, pos] : layers) {
            if (ls == s) {
                sx = lx - pos.first;
                sy = ly - pos.second;
            }
        }
    } else if (action != 4) {
        s = SurfaceAt(t, lx, ly, &sx, &sy);
    }
    if (action != 4) {
        last_toplevel_ = id;
        last_x_ = lx;
        last_y_ = ly;
    }
    if (s != pointer_focus_) PointerFocus(s, sx, sy, time);
    if (!s) {
        uint32_t pressed = 0;
        for (auto& [bit, code] : kButtons) {
            if (buttons & bit) pressed |= bit;
        }
        if (pressed & ~buttons_) DismissPopups(nullptr);
        buttons_ = buttons;
        return;
    }
    wl_client* c = wl_resource_get_client(s->resource);
    /* Relative motion too, for those who want it (from where it was) */
    if (prev_x_ >= 0 && (lx != prev_x_ || ly != prev_y_)) {
        struct timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        uint64_t usec = static_cast<uint64_t>(ts.tv_sec) * 1000000 + ts.tv_nsec / 1000;
        for (wl_resource* r : relatives_) {
            if (wl_resource_get_client(r) == c)
                SendRelativeMotion(r, usec, lx - prev_x_, ly - prev_y_);
        }
    }
    prev_x_ = lx;
    prev_y_ = ly;
    for (wl_resource* p : pointers_) {
        if (wl_resource_get_client(p) != c) continue;
        wl_pointer_send_motion(p, time, wl_fixed_from_double(sx), wl_fixed_from_double(sy));
    }
    for (auto& [bit, code] : kButtons) {
        bool was = buttons_ & bit, is = buttons & bit;
        if (was == is) continue;
        if (is) DismissPopups(s);
        uint32_t serial = NextSerial();
        for (wl_resource* p : pointers_) {
            if (wl_resource_get_client(p) != c) continue;
            wl_pointer_send_button(p, serial, time, code,
                                   is ? WL_POINTER_BUTTON_STATE_PRESSED
                                      : WL_POINTER_BUTTON_STATE_RELEASED);
        }
    }
    buttons_ = buttons;
    if (vscroll != 0 || hscroll != 0) {
        for (wl_resource* p : pointers_) {
            if (wl_resource_get_client(p) != c) continue;
            int v = wl_resource_get_version(p);
            if (v >= WL_POINTER_AXIS_SOURCE_SINCE_VERSION)
                wl_pointer_send_axis_source(p, WL_POINTER_AXIS_SOURCE_WHEEL);
            if (vscroll != 0) {
                if (v >= WL_POINTER_AXIS_DISCRETE_SINCE_VERSION)
                    wl_pointer_send_axis_discrete(p, WL_POINTER_AXIS_VERTICAL_SCROLL,
                                                  -static_cast<int>(std::lround(vscroll)));
                wl_pointer_send_axis(p, time, WL_POINTER_AXIS_VERTICAL_SCROLL,
                                     wl_fixed_from_double(-vscroll * 15));
            }
            if (hscroll != 0) {
                if (v >= WL_POINTER_AXIS_DISCRETE_SINCE_VERSION)
                    wl_pointer_send_axis_discrete(p, WL_POINTER_AXIS_HORIZONTAL_SCROLL,
                                                  static_cast<int>(std::lround(hscroll)));
                wl_pointer_send_axis(p, time, WL_POINTER_AXIS_HORIZONTAL_SCROLL,
                                     wl_fixed_from_double(hscroll * 15));
            }
        }
    }
    for (wl_resource* p : pointers_) {
        if (wl_resource_get_client(p) == c &&
            wl_resource_get_version(p) >= WL_POINTER_FRAME_SINCE_VERSION)
            wl_pointer_send_frame(p);
    }
}

void Display::Touch(int64_t id, int action, int pointer, float x, float y, uint32_t time) {
    Toplevel* t = FindToplevel(id);
    if (!t) return;
    float lx = (x - t->off_x) / t->density, ly = (y - t->off_y) / t->density;
    if (action == 3) {  // cancel
        std::set<wl_client*> clients;
        for (auto& [p, s] : touch_focus_) clients.insert(wl_resource_get_client(s->resource));
        for (wl_resource* r : touches_) {
            if (clients.count(wl_resource_get_client(r))) wl_touch_send_cancel(r);
        }
        touch_focus_.clear();
        return;
    }
    Surface* s = nullptr;
    float sx = 0, sy = 0;
    if (action == 0) {
        s = SurfaceAt(t, lx, ly, &sx, &sy);
        DismissPopups(s);
        if (!s) return;
        touch_focus_[pointer] = s;
    } else {
        auto it = touch_focus_.find(pointer);
        if (it == touch_focus_.end()) return;
        s = it->second;
        std::vector<std::pair<Surface*, std::pair<int32_t, int32_t>>> layers;
        CollectLayers(t->surface, -t->surface->geo_x, -t->surface->geo_y, &layers);
        for (auto& [ls, pos] : layers) {
            if (ls == s) {
                sx = lx - pos.first;
                sy = ly - pos.second;
            }
        }
        if (action == 2) touch_focus_.erase(it);
    }
    wl_client* c = wl_resource_get_client(s->resource);
    for (wl_resource* r : touches_) {
        if (wl_resource_get_client(r) != c) continue;
        if (action == 0)
            wl_touch_send_down(r, NextSerial(), time, s->resource, pointer,
                               wl_fixed_from_double(sx), wl_fixed_from_double(sy));
        else if (action == 1)
            wl_touch_send_motion(r, time, pointer, wl_fixed_from_double(sx),
                                 wl_fixed_from_double(sy));
        else
            wl_touch_send_up(r, NextSerial(), time, pointer);
        wl_touch_send_frame(r);
    }
}

void Display::Key(int64_t id, int code, bool down, uint32_t time) {
    if (code <= 0) return;
    auto it = std::find(keys_down_.begin(), keys_down_.end(), static_cast<uint32_t>(code));
    if (down && it == keys_down_.end()) keys_down_.push_back(code);
    if (!down && it != keys_down_.end()) keys_down_.erase(it);
    bool mods_changed = false;
    if (xkb_state_) {
        xkb_state_update_key(xkb_state_, code + 8, down ? XKB_KEY_DOWN : XKB_KEY_UP);
        uint32_t m[4] = {
            xkb_state_serialize_mods(xkb_state_, XKB_STATE_MODS_DEPRESSED),
            xkb_state_serialize_mods(xkb_state_, XKB_STATE_MODS_LATCHED),
            xkb_state_serialize_mods(xkb_state_, XKB_STATE_MODS_LOCKED),
            xkb_state_serialize_layout(xkb_state_, XKB_STATE_LAYOUT_EFFECTIVE),
        };
        mods_changed = memcmp(m, mods_, sizeof(m)) != 0;
        memcpy(mods_, m, sizeof(m));
    }
    Surface* s = keyboard_focus_;
    if (!s) return;
    wl_client* c = wl_resource_get_client(s->resource);
    uint32_t serial = NextSerial();
    for (wl_resource* k : keyboards_) {
        if (wl_resource_get_client(k) != c) continue;
        wl_keyboard_send_key(k, serial, time, code,
                             down ? WL_KEYBOARD_KEY_STATE_PRESSED : WL_KEYBOARD_KEY_STATE_RELEASED);
        if (mods_changed)
            wl_keyboard_send_modifiers(k, serial, mods_[0], mods_[1], mods_[2], mods_[3]);
    }
}

void Display::AddKeyboard(wl_resource* r) {
    keyboards_.push_back(r);
    /* The keymap, in a sealed memfd the client maps */
    const std::string& km = *keymap_;
    int fd = memfd_create("keymap", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (fd >= 0 && write(fd, km.c_str(), km.size() + 1) == static_cast<ssize_t>(km.size() + 1)) {
        fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL);
        wl_keyboard_send_keymap(r, WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1, fd, km.size() + 1);
    }
    if (fd >= 0) close(fd);
    if (wl_resource_get_version(r) >= WL_KEYBOARD_REPEAT_INFO_SINCE_VERSION)
        wl_keyboard_send_repeat_info(r, 25, 500);
    /* Already focused on one of its surfaces */
    if (keyboard_focus_ &&
        wl_resource_get_client(keyboard_focus_->resource) == wl_resource_get_client(r)) {
        wl_array keys;
        wl_array_init(&keys);
        uint32_t serial = NextSerial();
        wl_keyboard_send_enter(r, serial, keyboard_focus_->resource, &keys);
        wl_keyboard_send_modifiers(r, serial, mods_[0], mods_[1], mods_[2], mods_[3]);
        wl_array_release(&keys);
    }
}

void Display::RemoveResource(wl_resource* r) {
    for (auto* v : {&pointers_, &keyboards_, &touches_, &outputs_, &relatives_}) {
        v->erase(std::remove(v->begin(), v->end(), r), v->end());
    }
}

void Display::SendOutput(wl_resource* r) {
    /* The screen of the device (one output), as Android describes it */
    const OutputInfo& o = output_;
    wl_output_send_geometry(r, 0, 0, o.mm_width, o.mm_height, WL_OUTPUT_SUBPIXEL_UNKNOWN,
                            o.make.c_str(), o.model.c_str(), WL_OUTPUT_TRANSFORM_NORMAL);
    wl_output_send_mode(r, WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED, o.width, o.height,
                        o.refresh_mhz);
    if (wl_resource_get_version(r) >= WL_OUTPUT_SCALE_SINCE_VERSION) wl_output_send_scale(r, 2);
    if (wl_resource_get_version(r) >= WL_OUTPUT_NAME_SINCE_VERSION) {
        wl_output_send_name(r, "Android");
        wl_output_send_description(r, "Android display");
    }
    if (wl_resource_get_version(r) >= WL_OUTPUT_DONE_SINCE_VERSION) wl_output_send_done(r);
}

void Display::EnterOutput(Surface* s) {
    wl_client* c = wl_resource_get_client(s->resource);
    for (wl_resource* o : outputs_) {
        if (wl_resource_get_client(o) == c) wl_surface_send_enter(s->resource, o);
    }
}

void DmabufRelease(Display* d, std::shared_ptr<DmabufState> state, AHardwareBuffer* ahb,
                   int fence) {
    struct Wait {
        std::shared_ptr<DmabufState> state;
        AHardwareBuffer* ahb;
        int fence;
        wl_event_source* source = nullptr;
    };
    auto done = [](Wait* w) {
        if (w->state && w->state->alive) wl_buffer_send_release(w->state->resource);
        if (w->ahb) AHardwareBuffer_release(w->ahb);
        if (w->fence >= 0) close(w->fence);
        if (w->source) wl_event_source_remove(w->source);
        delete w;
    };
    auto* w = new Wait{std::move(state), ahb, fence};
    if (fence < 0 || !d->display()) {
        done(w);
        return;
    }
    /* SurfaceFlinger still reads it: when the fence signals */
    w->source = wl_event_loop_add_fd(
            wl_display_get_event_loop(d->display()), fence, WL_EVENT_READABLE,
            [](int, uint32_t, void* data) {
                auto* w = static_cast<Wait*>(data);
                if (w->state && w->state->alive) wl_buffer_send_release(w->state->resource);
                if (w->ahb) AHardwareBuffer_release(w->ahb);
                close(w->fence);
                wl_event_source_remove(w->source);
                delete w;
                return 0;
            },
            w);
    if (!w->source) done(w);
}

}  // namespace lcfdisplay
