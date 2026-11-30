// SPDX-License-Identifier: Apache-2.0
//
// Toplevel icons (xdg-toplevel-icon-v1): a program gives the icon of its
// window itself, as pixels (wl_shm buffers, square) or as the name of an
// icon of its theme. Android shows it in the caption and in the recents of
// the window; the desktop entry of the program stays the fallback.

#include <wayland-server-core.h>
#include <wayland-server-protocol.h>

#include <algorithm>
#include <string>
#include <vector>

#include "compositor.h"
#include "xdg-shell-server-protocol.h"
#include "xdg-toplevel-icon-v1-server-protocol.h"

namespace lcfdisplay {

namespace {

/* An icon being made: its name and its largest buffer, unpremultiplied ARGB */
struct Icon {
    std::string name;
    int size = 0;
    std::vector<uint32_t> argb;
};

void Destroy(wl_client*, wl_resource* r) { wl_resource_destroy(r); }

void IconSetName(wl_client*, wl_resource* r, const char* name) {
    auto* icon = static_cast<Icon*>(wl_resource_get_user_data(r));
    if (icon && name) icon->name = name;
}

/* The pixels of a buffer (ARGB8888, premultiplied; XRGB8888 opaque), unpremultiplied */
void IconAddBuffer(wl_client*, wl_resource* r, wl_resource* buffer, int32_t scale) {
    auto* icon = static_cast<Icon*>(wl_resource_get_user_data(r));
    wl_shm_buffer* sb = wl_shm_buffer_get(buffer);
    if (!sb) {
        wl_resource_post_error(r, XDG_TOPLEVEL_ICON_V1_ERROR_INVALID_BUFFER, "not a wl_shm buffer");
        return;
    }
    int w = wl_shm_buffer_get_width(sb), h = wl_shm_buffer_get_height(sb);
    uint32_t format = wl_shm_buffer_get_format(sb);
    if (w != h || w <= 0 || (format != WL_SHM_FORMAT_ARGB8888 && format != WL_SHM_FORMAT_XRGB8888)) {
        wl_resource_post_error(r, XDG_TOPLEVEL_ICON_V1_ERROR_INVALID_BUFFER,
                               "a square ARGB8888 or XRGB8888 buffer");
        return;
    }
    if (!icon || w <= icon->size) return;  // the largest is kept
    int stride = wl_shm_buffer_get_stride(sb);
    icon->size = w;
    icon->argb.resize(static_cast<size_t>(w) * h);
    wl_shm_buffer_begin_access(sb);
    auto* data = static_cast<const uint8_t*>(wl_shm_buffer_get_data(sb));
    for (int y = 0; y < h; y++) {
        auto* row = reinterpret_cast<const uint32_t*>(data + static_cast<size_t>(y) * stride);
        for (int x = 0; x < w; x++) {
            uint32_t p = row[x];
            uint32_t a = format == WL_SHM_FORMAT_XRGB8888 ? 0xff : p >> 24;
            uint32_t rr = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
            if (a != 0 && a != 0xff) {
                rr = std::min(255u, rr * 255 / a);
                g = std::min(255u, g * 255 / a);
                b = std::min(255u, b * 255 / a);
            }
            icon->argb[static_cast<size_t>(y) * w + x] = a << 24 | rr << 16 | g << 8 | b;
        }
    }
    wl_shm_buffer_end_access(sb);
}

const struct xdg_toplevel_icon_v1_interface kIcon = {Destroy, IconSetName, IconAddBuffer};

void CreateIcon(wl_client* c, wl_resource* r, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &xdg_toplevel_icon_v1_interface, 1, id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kIcon, new Icon(), [](wl_resource* x) {
        delete static_cast<Icon*>(wl_resource_get_user_data(x));
    });
}

void SetIcon(wl_client*, wl_resource* r, wl_resource* toplevel, wl_resource* icon) {
    auto* d = static_cast<Display*>(wl_resource_get_user_data(r));
    auto* s = static_cast<Surface*>(wl_resource_get_user_data(toplevel));
    auto* i = icon ? static_cast<Icon*>(wl_resource_get_user_data(icon)) : nullptr;
    if (!s || !s->toplevel) return;
    static const std::vector<uint32_t> kNone;
    d->callbacks()->ToplevelIcon(s->toplevel->id, i ? i->name : "", i ? i->size : 0,
                                 i ? i->argb : kNone);
}

const struct xdg_toplevel_icon_manager_v1_interface kManager = {Destroy, CreateIcon, SetIcon};

/* The sizes the windows of Android show icons at best */
constexpr int32_t kSizes[] = {64, 128};

void BindManager(wl_client* c, void* data, uint32_t version, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &xdg_toplevel_icon_manager_v1_interface, 1, id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kManager, data, nullptr);
    for (int32_t size : kSizes) xdg_toplevel_icon_manager_v1_send_icon_size(res, size);
    xdg_toplevel_icon_manager_v1_send_done(res);
}

}  // namespace

void InitToplevelIcons(Display* d) {
    wl_global_create(d->display(), &xdg_toplevel_icon_manager_v1_interface, 1, d, BindManager);
}

}  // namespace lcfdisplay
