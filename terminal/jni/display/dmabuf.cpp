// SPDX-License-Identifier: Apache-2.0
//
// linux-dmabuf: the GPU buffers of the programs, shown as they are. Each
// dmabuf becomes a gralloc buffer (a minigbm handle on its planes) that
// SurfaceFlinger and the composer use directly; the buffer goes back to the
// program when SurfaceFlinger releases it.

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <cutils/native_handle.h>
#include <drm_fourcc.h>
#include <linux/dma-buf.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <vndk/hardware_buffer.h>
#include <wayland-server-core.h>
#include <wayland-server-protocol.h>

#include <atomic>
#include <cstring>

#include "compositor.h"
#include "cros_gralloc_handle.h"
#include "linux-dmabuf-unstable-v1-server-protocol.h"

#define LOG_TAG "LinuxDisplay"
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace lcfdisplay {

namespace {

constexpr uint32_t kCrosGrallocMagic = 0xABCDDCBA;  // cros_gralloc_helpers.h
constexpr uint64_t kUseTexture = 1ull << 5;           // BO_USE_TEXTURE (drv.h)
/* The modifiers the GPU and the display share: linear and UBWC */
constexpr uint64_t kModifiers[] = {DRM_FORMAT_MOD_LINEAR, DRM_FORMAT_MOD_QCOM_COMPRESSED};

struct Format {
    uint32_t drm;
    uint32_t hal;  // AHardwareBuffer format minigbm maps it to
    bool opaque;
};

constexpr Format kFormats[] = {
    {DRM_FORMAT_ARGB8888, AHARDWAREBUFFER_FORMAT_B8G8R8A8_UNORM, false},
    {DRM_FORMAT_XRGB8888, AHARDWAREBUFFER_FORMAT_B8G8R8A8_UNORM, true},
    {DRM_FORMAT_ABGR8888, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM, false},
    {DRM_FORMAT_XBGR8888, AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM, true},
};

const Format* FindFormat(uint32_t drm) {
    for (const Format& f : kFormats) {
        if (f.drm == drm) return &f;
    }
    return nullptr;
}

/* Ids of our handles: unique in every process that imports them, away from
 * those of the allocator (which counts from 1) */
std::atomic<uint32_t> g_next_id{0xC0000000u | ((static_cast<uint32_t>(getpid()) & 0x3fff) << 16)};

struct Params {
    int fds[4] = {-1, -1, -1, -1};
    uint32_t offsets[4] = {}, strides[4] = {};
    uint64_t modifier = DRM_FORMAT_MOD_INVALID;
    bool used = false;
    ~Params() {
        for (int fd : fds) {
            if (fd >= 0) close(fd);
        }
    }
};

void Destroy(wl_client*, wl_resource* r) { wl_resource_destroy(r); }

const struct wl_buffer_interface kBuffer = {Destroy};

void BufferDestroyed(wl_resource* r) {
    auto* b = static_cast<DmabufBuffer*>(wl_resource_get_user_data(r));
    b->state->alive = false;
    if (b->ahb) AHardwareBuffer_release(b->ahb);
    delete b;
}

/* The gralloc buffer of planes P: null when minigbm cannot import them */
AHardwareBuffer* Import(Params* p, int nplanes, int32_t w, int32_t h, const Format* f) {
    int num_ints = static_cast<int>((sizeof(cros_gralloc_handle) - sizeof(native_handle_t)) /
                                    sizeof(int)) - nplanes;
    native_handle_t* nh = native_handle_create(nplanes, num_ints);
    if (!nh) return nullptr;
    auto* hnd = reinterpret_cast<cros_gralloc_handle*>(nh);
    for (int i = 0; i < DRV_MAX_FDS; ++i) hnd->fds[i] = -1;
    uint64_t total = 0;
    for (int i = 0; i < nplanes; ++i) {
        hnd->fds[i] = p->fds[i];  // cloned below: ours stay with the params
        hnd->strides[i] = p->strides[i];
        hnd->offsets[i] = p->offsets[i];
        off_t size = lseek(p->fds[i], 0, SEEK_END);
        hnd->sizes[i] = size > 0 ? static_cast<uint32_t>(size - p->offsets[i]) : 0;
        if (size > 0 && static_cast<uint64_t>(size) > total) total = size;
    }
    hnd->id = g_next_id++;
    hnd->width = w;
    hnd->height = h;
    hnd->format = f->drm;
    hnd->tiling = 0;
    hnd->format_modifier = p->modifier;
    hnd->use_flags = kUseTexture;
    hnd->magic = kCrosGrallocMagic;
    hnd->pixel_stride = p->strides[0] / 4;
    hnd->droid_format = static_cast<int32_t>(f->hal);
    hnd->usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
    hnd->num_planes = nplanes;
    hnd->reserved_region_size = 0;
    hnd->total_size = total;

    AHardwareBuffer_Desc desc = {};
    desc.width = w;
    desc.height = h;
    desc.layers = 1;
    desc.format = f->hal;
    desc.usage = hnd->usage;
    desc.stride = hnd->pixel_stride;
    AHardwareBuffer* ahb = nullptr;
    int err = AHardwareBuffer_createFromHandle(&desc, nh,
                                               AHARDWAREBUFFER_CREATE_FROM_HANDLE_METHOD_CLONE,
                                               &ahb);
    native_handle_delete(nh);  // the fds are the params' still
    if (err != 0) {
        ALOGW("dmabuf %dx%d %.4s modifier %llx: no gralloc buffer (%d)", w, h,
              reinterpret_cast<const char*>(&f->drm),
              static_cast<unsigned long long>(p->modifier), err);
        return nullptr;
    }
    return ahb;
}

wl_resource* CreateBuffer(wl_client* c, wl_resource* params, uint32_t id, int32_t w, int32_t h,
                          uint32_t format) {
    auto* p = static_cast<Params*>(wl_resource_get_user_data(params));
    if (p->used) {
        wl_resource_post_error(params, ZWP_LINUX_BUFFER_PARAMS_V1_ERROR_ALREADY_USED,
                               "params already used");
        return nullptr;
    }
    p->used = true;
    const Format* f = FindFormat(format);
    int nplanes = 0;
    while (nplanes < 4 && p->fds[nplanes] >= 0) ++nplanes;
    if (!f || nplanes != 1 || w <= 0 || h <= 0) return nullptr;
    AHardwareBuffer* ahb = Import(p, nplanes, w, h, f);
    if (!ahb) return nullptr;
    wl_resource* res = wl_resource_create(c, &wl_buffer_interface, 1, id);
    if (!res) {
        AHardwareBuffer_release(ahb);
        wl_client_post_no_memory(c);
        return nullptr;
    }
    auto* b = new DmabufBuffer();
    b->resource = res;
    b->width = w;
    b->height = h;
    b->opaque = f->opaque;
    b->ahb = ahb;
    b->sync_fd = dup(p->fds[0]);
    b->state = std::make_shared<DmabufState>();
    b->state->resource = res;
    wl_resource_set_implementation(res, &kBuffer, b, BufferDestroyed);
    return res;
}

void ParamsAdd(wl_client*, wl_resource* r, int32_t fd, uint32_t plane, uint32_t offset,
               uint32_t stride, uint32_t mod_hi, uint32_t mod_lo) {
    auto* p = static_cast<Params*>(wl_resource_get_user_data(r));
    if (plane >= 4 || p->fds[plane] >= 0) {
        close(fd);
        wl_resource_post_error(r, ZWP_LINUX_BUFFER_PARAMS_V1_ERROR_PLANE_SET, "plane %u", plane);
        return;
    }
    p->fds[plane] = fd;
    p->offsets[plane] = offset;
    p->strides[plane] = stride;
    p->modifier = (static_cast<uint64_t>(mod_hi) << 32) | mod_lo;
}

void ParamsCreate(wl_client* c, wl_resource* r, int32_t w, int32_t h, uint32_t format, uint32_t) {
    wl_resource* b = CreateBuffer(c, r, 0, w, h, format);
    if (b)
        zwp_linux_buffer_params_v1_send_created(r, b);
    else
        zwp_linux_buffer_params_v1_send_failed(r);
}

void ParamsCreateImmed(wl_client* c, wl_resource* r, uint32_t id, int32_t w, int32_t h,
                       uint32_t format, uint32_t) {
    if (!CreateBuffer(c, r, id, w, h, format))
        wl_resource_post_error(r, ZWP_LINUX_BUFFER_PARAMS_V1_ERROR_INVALID_WL_BUFFER,
                               "cannot import the dmabuf");
}

const struct zwp_linux_buffer_params_v1_interface kParams = {Destroy, ParamsAdd, ParamsCreate,
                                                            ParamsCreateImmed};

void CreateParams(wl_client* c, wl_resource* r, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &zwp_linux_buffer_params_v1_interface,
                                          wl_resource_get_version(r), id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kParams, new Params(), [](wl_resource* x) {
        delete static_cast<Params*>(wl_resource_get_user_data(x));
    });
}

const struct zwp_linux_dmabuf_v1_interface kDmabuf = {Destroy, CreateParams};

void Bind(wl_client* c, void* data, uint32_t version, uint32_t id) {
    wl_resource* res = wl_resource_create(c, &zwp_linux_dmabuf_v1_interface, version, id);
    if (!res) return wl_client_post_no_memory(c);
    wl_resource_set_implementation(res, &kDmabuf, data, nullptr);
    for (const Format& f : kFormats) {
        if (version >= ZWP_LINUX_DMABUF_V1_MODIFIER_SINCE_VERSION) {
            for (uint64_t m : kModifiers)
                zwp_linux_dmabuf_v1_send_modifier(res, f.drm, m >> 32, m & 0xffffffff);
        } else {
            zwp_linux_dmabuf_v1_send_format(res, f.drm);
        }
    }
}

}  // namespace

DmabufBuffer* DmabufFromResource(wl_resource* r) {
    if (!r || !wl_resource_instance_of(r, &wl_buffer_interface, &kBuffer)) return nullptr;
    return static_cast<DmabufBuffer*>(wl_resource_get_user_data(r));
}

int DmabufAcquireFence(DmabufBuffer* b) {
    struct dma_buf_export_sync_file arg = {};
    arg.flags = DMA_BUF_SYNC_READ;
    arg.fd = -1;
    if (b->sync_fd < 0 || ioctl(b->sync_fd, DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &arg) != 0) return -1;
    return arg.fd;
}

void InitDmabuf(Display* d) {
    wl_global_create(d->display(), &zwp_linux_dmabuf_v1_interface, 3, d, Bind);
}

}  // namespace lcfdisplay
