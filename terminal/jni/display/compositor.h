// SPDX-License-Identifier: Apache-2.0
//
// Linux Container Framework: the Wayland compositor of the Terminal app. Each
// running container has a display (its own wl_display and thread, on the
// listening socket linuxcontainerd made in it); each toplevel of its programs
// is an Android window, and each of its surfaces a layer (ASurfaceControl) of
// that window, which SurfaceFlinger places, scales and blends.

#pragma once

#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <android/surface_control.h>
#include <jni.h>
#include <wayland-server-core.h>
#include <xkbcommon/xkbcommon.h>

#include <cstdint>
#include <deque>
#include <functional>
#include <list>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace lcfdisplay {

class Display;
struct Surface;
struct Toplevel;

/* A locked pointer (pointer constraints), active while its surface has the pointer */
struct PointerLock {
    Display* display = nullptr;
    wl_resource* resource = nullptr;
    Surface* surface = nullptr;
    bool persistent = false;
    bool active = false;
    bool dead = false;  // a oneshot lock that was released
};

void SendLocked(PointerLock* l);
void SendUnlocked(PointerLock* l);
void SendRelativeMotion(wl_resource* r, uint64_t usec, double dx, double dy);

/* What Java gets told: implemented in jni.cpp */
struct Callbacks {
    virtual ~Callbacks() = default;
    /* A toplevel has its first buffer: open a window for it (sizes logical);
     * DESKTOP: of the display for desktops (a nested compositor) */
    virtual void ToplevelMapped(const std::string& container, int64_t id, int width,
                                int height, bool desktop) = 0;
    virtual void ToplevelTitle(int64_t id, const std::string& title,
                               const std::string& app_id) = 0;
    /* The toplevel is gone (or unmapped): close its window */
    virtual void ToplevelUnmapped(int64_t id) = 0;
    /* The icon a program gives its toplevel: a name of its theme, pixels
     * (SIZE x SIZE, ARGB), either, or neither (none: back to the desktop entry) */
    virtual void ToplevelIcon(int64_t id, const std::string& name, int size,
                              const std::vector<uint32_t>& argb) = 0;
    /* A program locks the pointer in the window (or lets it go) */
    virtual void PointerCapture(int64_t id, bool capture) = 0;
};

/* A dmabuf wl_buffer, alive or not (its client may destroy it while shown) */
struct DmabufState {
    wl_resource* resource = nullptr;
    bool alive = true;
};

/* A dmabuf of a program, as a gralloc buffer */
struct DmabufBuffer {
    wl_resource* resource = nullptr;
    int32_t width = 0, height = 0;
    bool opaque = false;
    AHardwareBuffer* ahb = nullptr;
    int sync_fd = -1;  // its first plane: for the fence of its rendering
    std::shared_ptr<DmabufState> state;
};

DmabufBuffer* DmabufFromResource(wl_resource* r);
/* The fence of the rendering into B (a sync file), or -1 */
int DmabufAcquireFence(DmabufBuffer* b);
/* Back to its program, once FENCE (if any) signals: the event loop of D waits */
void DmabufRelease(Display* d, std::shared_ptr<DmabufState> state, AHardwareBuffer* ahb,
                   int fence);

/* A buffer of a layer, as SurfaceFlinger has it or not */
struct LayerBuffer {
    AHardwareBuffer* ahb = nullptr;
    int width = 0, height = 0;
    bool busy = false;      // set on a layer, not released yet
    int release_fence = -1; // when it was released, to wait for
    uint64_t frame = 0;     // the frame of the surface it holds (0: none)
};

/* The layer of a surface in its window */
struct Layer {
    ASurfaceControl* sc = nullptr;
    std::vector<LayerBuffer> buffers;
    int current = -1;  // the buffer the layer shows
    bool visible = false;
    /* Or the dmabuf it shows */
    std::shared_ptr<DmabufState> dma_shown;
    AHardwareBuffer* dma_shown_ahb = nullptr;
    Display* display = nullptr;
    ~Layer();
};

struct SurfaceState {
    /* The attached buffer: pending only */
    wl_resource* buffer = nullptr;
    bool attached = false;
    int32_t dx = 0, dy = 0;
    int32_t scale = 1;
    /* wp_viewport: destination size, -1 unset; source rect, wl_fixed, -1 unset */
    int32_t vp_width = -1, vp_height = -1;
    wl_fixed_t src_x = -1, src_y = -1, src_w = -1, src_h = -1;
    bool has_input_region = false;  // whole surface unless set
    int32_t in_x = 0, in_y = 0, in_w = 0, in_h = 0;  // its bounding box
};

enum class Role { NONE, TOPLEVEL, POPUP, SUBSURFACE, CURSOR };

struct Surface {
    Display* display;
    wl_resource* resource;
    SurfaceState pending, current;
    wl_listener buffer_destroy;  // on pending.buffer
    std::vector<wl_resource*> pending_frames, frames;

    /* The pixels of the current buffer, kept for the layer (a copy: the
     * client's buffer goes back to it at once) */
    std::vector<uint8_t> pixels;
    int buf_width = 0, buf_height = 0, buf_stride = 0;
    uint32_t buf_format = 0;
    bool has_content = false;
    bool content_changed = false;
    /* Damage, in buffer pixels: pending, and that of the last frames (to
     * bring each layer buffer up to date with only what changed) */
    std::vector<ARect> pending_damage;  // a few rectangles, merged beyond
    /* A dmabuf committed and not shown yet (held from its program until then) */
    bool is_dma = false;
    std::shared_ptr<DmabufState> dma_next_state;
    AHardwareBuffer* dma_next = nullptr;
    int dma_next_fence = -1;
    uint64_t frame = 0;
    std::deque<std::pair<uint64_t, std::vector<ARect>>> damage;

    Role role = Role::NONE;
    wl_resource* xdg_surface = nullptr;
    wl_resource* role_resource = nullptr;  // xdg_toplevel, xdg_popup, wl_subsurface
    /* xdg_surface window geometry, 0 width: the whole surface */
    int32_t geo_x = 0, geo_y = 0, geo_w = 0, geo_h = 0;
    int32_t pending_geo_x = 0, pending_geo_y = 0, pending_geo_w = 0, pending_geo_h = 0;
    bool configured = false;  // the first configure went out
    bool initial_commit_done = false;

    /* Subsurfaces: the parent, the position in it, the children in order */
    Surface* parent = nullptr;
    int32_t sub_x = 0, sub_y = 0, pending_sub_x = 0, pending_sub_y = 0;
    std::list<Surface*> children;  // subsurfaces, bottom to top
    /* xdg_popup: position from the parent's geometry */
    Surface* popup_parent = nullptr;
    int32_t popup_x = 0, popup_y = 0;
    std::list<Surface*> popups;

    Toplevel* toplevel = nullptr;  // for a toplevel surface
    wl_resource* viewport = nullptr;
    wl_resource* fractional = nullptr;

    std::shared_ptr<Layer> layer;  // shared with the transactions in flight

    int32_t Width() const;   // logical size
    int32_t Height() const;
};

struct Toplevel {
    int64_t id;
    Surface* surface;
    std::string title, app_id;
    bool mapped = false;  // has a buffer: the window exists or is coming
    /* The Android window: its surface (its root layer), size in pixels */
    ANativeWindow* window = nullptr;
    ASurfaceControl* root = nullptr;
    int win_width = 0, win_height = 0;
    /* Where the toplevel's geometry starts in the window (pixels): centered
     * when the program takes less than the window (sizes by cells) */
    int off_x = 0, off_y = 0;
    /* Under the surfaces: the color of the frame, where the program does not draw */
    ASurfaceControl* background = nullptr;
    uint32_t background_color = 0xff000000;
    /* Pacing: transactions not completed yet, and the frame callbacks that
     * wait for the one before to complete (one frame in flight) */
    int in_flight = 0;
    std::vector<wl_resource*> waiting_frames;
    float density = 1.5f;
    bool focused = false;
    int32_t configured_w = 0, configured_h = 0;
};

/* The screen of the device, as Android describes it */
struct OutputInfo {
    int32_t width = 0, height = 0;    // pixels
    int32_t mm_width = 0, mm_height = 0;
    int32_t refresh_mhz = 60000;
    std::string make, model;
};

class Display {
  public:
    /* DESKTOP: the display for desktops (nested compositors), one window each */
    Display(const std::string& container, int listen_fd, Callbacks* callbacks,
            std::shared_ptr<std::string> keymap, float density, const OutputInfo& output,
            bool desktop);
    ~Display();

    bool ok() const { return display_ != nullptr; }
    const std::string& container() const { return container_; }
    bool desktop() const { return desktop_; }

    /* From any thread: runs FN on the thread of the display */
    void Post(std::function<void()> fn);

    /* On the thread of the display, from Java through Post() */
    void SetWindow(int64_t id, ANativeWindow* window, int width, int height, float density);
    void SetBackground(int64_t id, uint32_t argb);
    void SetFocus(int64_t id, bool focused);
    void Close(int64_t id);
    void Pointer(int64_t id, int action, float x, float y, int buttons, float vscroll,
                 float hscroll, uint32_t time);
    void Touch(int64_t id, int action, int pointer, float x, float y, uint32_t time);
    void Key(int64_t id, int code, bool down, uint32_t time);

    /* Used by the protocol code */
    wl_display* display() { return display_; }
    Callbacks* callbacks() { return callbacks_; }
    float density() const { return density_; }
    const OutputInfo& output() const { return output_; }
    uint32_t NextSerial() { return wl_display_next_serial(display_); }
    void SurfaceCommitted(Surface* s);
    void SurfaceDestroyed(Surface* s);
    void ToplevelCreated(Surface* s);
    void ToplevelDestroyed(Surface* s);
    void PopupCreated(Surface* s, Surface* parent, wl_resource* positioner);
    void PopupDestroyed(Surface* s);
    void SendConfigure(Surface* s);
    Toplevel* RootToplevel(Surface* s);
    void Redraw(Toplevel* t);

    /* Seat */
    void AddPointer(wl_resource* r) { pointers_.push_back(r); }
    void AddKeyboard(wl_resource* r);
    void AddTouch(wl_resource* r) { touches_.push_back(r); }
    void RemoveResource(wl_resource* r);
    void AddOutput(wl_resource* r) { outputs_.push_back(r); }
    void SendOutput(wl_resource* r);
    void EnterOutput(Surface* s);
    /* An xdg_popup grab: it takes the keyboard, a click elsewhere dismisses it */
    void GrabPopup(Surface* p);

    /* Pointer constraints */
    void AddRelativePointer(wl_resource* r) { relatives_.push_back(r); }
    void LockRequested(PointerLock* l);
    void LockDestroyed(PointerLock* l);
    /* From Java: the capture ended (the window lost the focus), or motion while captured */
    void CaptureLost(int64_t id);
    void Relative(int64_t id, float dx, float dy, int buttons, uint32_t time);
    /* wp_pointer_warp_v1: warps to the center over and over capture the pointer,
     * which then moves from where it was warped to, by the deltas; a cursor set
     * again (a menu) lets it go */
    void Warp(Surface* s, double x, double y);
    void CursorSet();

  private:
    void Run();
    void RunTasks();
    Toplevel* FindToplevel(int64_t id);
    /* The surface at X, Y (logical, in the toplevel's window): and where in it */
    Surface* SurfaceAt(Toplevel* t, float x, float y, float* sx, float* sy);
    void PointerFocus(Surface* s, float sx, float sy, uint32_t time);
    void KeyboardFocus(Surface* s);
    void DismissPopups(Surface* keep);
    void CollectLayers(Surface* s, int32_t x, int32_t y, std::vector<std::pair<Surface*,
                       std::pair<int32_t, int32_t>>>* out);
    void FrameDone(std::vector<wl_resource*> frames, uint32_t time);

    std::string container_;
    bool desktop_;
    Callbacks* callbacks_;
    std::shared_ptr<std::string> keymap_;
    float density_;
    OutputInfo output_;
    wl_display* display_ = nullptr;
    wl_event_loop* loop_ = nullptr;
    int task_fd_ = -1;
    std::mutex task_mu_;
    std::vector<std::function<void()>> tasks_;
    std::thread thread_;
    bool quit_ = false;

    std::map<int64_t, Toplevel*> toplevels_;
    std::vector<wl_resource*> pointers_, keyboards_, touches_, outputs_, relatives_;
    std::vector<PointerLock*> locks_;
    PointerLock* active_lock_ = nullptr;
    bool warp_mode_ = false;
    Surface* warp_surface_ = nullptr;
    double warp_x_ = 0, warp_y_ = 0;
    uint32_t last_warp_ms_ = 0;
    void UpdateLock();
    Surface* pointer_focus_ = nullptr;
    Surface* keyboard_focus_ = nullptr;
    std::map<int, Surface*> touch_focus_;
    std::vector<Surface*> popup_grab_;  // grabbing popups, the innermost last
    uint32_t buttons_ = 0;
    /* Where the pointer was last, in window coordinates: for scrolling with
     * two fingers, which starts with the pointer leaving */
    int64_t last_toplevel_ = 0;
    float last_x_ = 0, last_y_ = 0;
    float prev_x_ = -1, prev_y_ = -1;  // for relative motion
    xkb_context* xkb_context_ = nullptr;
    xkb_keymap* xkb_keymap_ = nullptr;
    xkb_state* xkb_state_ = nullptr;
    uint32_t mods_[4] = {};
    std::vector<uint32_t> keys_down_;
    friend struct Globals;
};

/* Ids of the toplevels, unique in the process; the display that has each */
int64_t NewToplevelId(Display* d);
void ForgetToplevelId(int64_t id);
Display* DisplayOfToplevel(int64_t id);

}  // namespace lcfdisplay
