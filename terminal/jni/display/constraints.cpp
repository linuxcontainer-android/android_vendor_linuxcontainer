// SPDX-License-Identifier: Apache-2.0
//
// Pointer constraints and relative pointer: games and 3D programs lock the
// pointer and take its motion as deltas. A lock captures the pointer of the
// Android window (View.requestPointerCapture), whose motion comes back as
// deltas, the touchpad's too.

#include <wayland-server-core.h>
#include <wayland-server-protocol.h>

#include "compositor.h"
#include "pointer-constraints-unstable-v1-server-protocol.h"
#include "pointer-warp-v1-server-protocol.h"
#include "relative-pointer-unstable-v1-server-protocol.h"

namespace lcfdisplay {

namespace {

void Destroy(wl_client*, wl_resource* r) { wl_resource_destroy(r); }

/* Locked pointers */

void LockHint(wl_client*, wl_resource*, wl_fixed_t, wl_fixed_t) {}
void LockRegion(wl_client*, wl_resource*, wl_resource*) {}

const struct zwp_locked_pointer_v1_interface kLocked = {Destroy, LockHint, LockRegion};

void LockGone(wl_resource* r) {
    auto* l = static_cast<PointerLock*>(wl_resource_get_user_data(r));
    if (!l) return;
    l->display->LockDestroyed(l);
    delete l;
}

void LockPointer(wl_client* c, wl_resource* r, uint32_t id, wl_resource* surface, wl_resource*,
                 wl_resource*, uint32_t lifetime) {
    auto* d = static_cast<Display*>(wl_resource_get_user_data(r));
    wl_resource* res = wl_resource_create(c, &zwp_locked_pointer_v1_interface, 1, id);
    if (!res) return wl_client_post_no_memory(c);
    auto* l = new PointerLock();
    l->display = d;
    l->resource = res;
    l->surface = static_cast<Surface*>(wl_resource_get_user_data(surface));
    l->persistent = lifetime == ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_PERSISTENT;
    wl_resource_set_implementation(res, &kLocked, l, LockGone);
    d->LockRequested(l);
}

/* Confinement: within the window anyway, nothing to do but say it */

const struct zwp_confined_pointer_v1_interface kConfined = {Destroy, LockRegion};

void ConfinePointer(wl_client* c, wl_resource* r, uint32_t id, wl_resource*, wl_resource*,
                    wl_resource*, uint32_t) {
    wl_resource* res = wl_resource_create(c, &zwp_confined_pointer_v1_interface, 1, id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kConfined, nullptr, nullptr);
    zwp_confined_pointer_v1_send_confined(res);
}

const struct zwp_pointer_constraints_v1_interface kConstraints = {Destroy, LockPointer,
                                                                 ConfinePointer};

/* Relative pointers */

const struct zwp_relative_pointer_v1_interface kRelative = {Destroy};

void GetRelative(wl_client* c, wl_resource* r, uint32_t id, wl_resource*) {
    auto* d = static_cast<Display*>(wl_resource_get_user_data(r));
    wl_resource* res = wl_resource_create(c, &zwp_relative_pointer_v1_interface, 1, id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kRelative, d, [](wl_resource* x) {
        static_cast<Display*>(wl_resource_get_user_data(x))->RemoveResource(x);
    });
    d->AddRelativePointer(res);
}

const struct zwp_relative_pointer_manager_v1_interface kRelativeManager = {Destroy, GetRelative};

/* Warps: the X11 way of mouse look (to the center, each frame), as SDL does it */

void WarpPointer(wl_client*, wl_resource* r, wl_resource* surface, wl_resource*, wl_fixed_t x,
                 wl_fixed_t y, uint32_t) {
    auto* d = static_cast<Display*>(wl_resource_get_user_data(r));
    d->Warp(static_cast<Surface*>(wl_resource_get_user_data(surface)), wl_fixed_to_double(x),
            wl_fixed_to_double(y));
}

const struct wp_pointer_warp_v1_interface kWarp = {Destroy, WarpPointer};

void BindWarp(wl_client* c, void* data, uint32_t version, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &wp_pointer_warp_v1_interface, version, id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kWarp, data, nullptr);
}

void BindConstraints(wl_client* c, void* data, uint32_t version, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &zwp_pointer_constraints_v1_interface, version, id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kConstraints, data, nullptr);
}

void BindRelative(wl_client* c, void* data, uint32_t version, uint32_t id) {
    wl_resource* res =
            wl_resource_create(c, &zwp_relative_pointer_manager_v1_interface, version, id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kRelativeManager, data, nullptr);
}

}  // namespace

void SendLocked(PointerLock* l) { zwp_locked_pointer_v1_send_locked(l->resource); }
void SendUnlocked(PointerLock* l) { zwp_locked_pointer_v1_send_unlocked(l->resource); }

void SendRelativeMotion(wl_resource* r, uint64_t usec, double dx, double dy) {
    zwp_relative_pointer_v1_send_relative_motion(
            r, static_cast<uint32_t>(usec >> 32), static_cast<uint32_t>(usec & 0xffffffff),
            wl_fixed_from_double(dx), wl_fixed_from_double(dy), wl_fixed_from_double(dx),
            wl_fixed_from_double(dy));
}

void InitConstraints(Display* d) {
    wl_global_create(d->display(), &zwp_pointer_constraints_v1_interface, 1, d, BindConstraints);
    wl_global_create(d->display(), &zwp_relative_pointer_manager_v1_interface, 1, d, BindRelative);
    wl_global_create(d->display(), &wp_pointer_warp_v1_interface, 1, d, BindWarp);
}

}  // namespace lcfdisplay
