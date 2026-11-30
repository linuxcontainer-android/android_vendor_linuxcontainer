// SPDX-License-Identifier: Apache-2.0
//
// The compositor for Java: WaylandCompositor in the app, one display per
// running container, the toplevels by their ids.

#include <android/native_window_jni.h>
#include <fcntl.h>
#include <stdlib.h>
#include <sys/system_properties.h>
#include <jni.h>
#include <pthread.h>
#include <unistd.h>

#include <map>
#include <memory>
#include <mutex>
#include <string>

#include "compositor.h"

namespace lcfdisplay {
namespace {

JavaVM* g_vm;
jclass g_class;
jmethodID g_mapped, g_title, g_unmapped, g_capture, g_icon;
pthread_key_t g_detach_key;

std::mutex g_mu;
std::map<std::string, std::unique_ptr<Display>> g_displays;

/* The env of this thread: the display threads attach once, and detach as they end */
JNIEnv* Env() {
    JNIEnv* env = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
    JavaVMAttachArgs args = {JNI_VERSION_1_6, "LinuxDisplay", nullptr};
    if (g_vm->AttachCurrentThread(&env, &args) != JNI_OK) return nullptr;
    pthread_setspecific(g_detach_key, env);
    return env;
}

jstring Str(JNIEnv* env, const std::string& s) {
    return env->NewStringUTF(s.c_str());
}

struct JavaCallbacks : Callbacks {
    void ToplevelMapped(const std::string& container, int64_t id, int width, int height,
                        bool desktop) override {
        JNIEnv* env = Env();
        if (!env) return;
        jstring c = Str(env, container);
        env->CallStaticVoidMethod(g_class, g_mapped, c, static_cast<jlong>(id), width, height,
                                  static_cast<jboolean>(desktop));
        env->DeleteLocalRef(c);
        env->ExceptionClear();
    }
    void ToplevelTitle(int64_t id, const std::string& title, const std::string& app_id) override {
        JNIEnv* env = Env();
        if (!env) return;
        jstring t = Str(env, title), a = Str(env, app_id);
        env->CallStaticVoidMethod(g_class, g_title, static_cast<jlong>(id), t, a);
        env->DeleteLocalRef(t);
        env->DeleteLocalRef(a);
        env->ExceptionClear();
    }
    void ToplevelIcon(int64_t id, const std::string& name, int size,
                      const std::vector<uint32_t>& argb) override {
        JNIEnv* env = Env();
        if (!env) return;
        jstring n = Str(env, name);
        jintArray pixels = env->NewIntArray(static_cast<jsize>(argb.size()));
        if (pixels && !argb.empty()) {
            env->SetIntArrayRegion(pixels, 0, static_cast<jsize>(argb.size()),
                                   reinterpret_cast<const jint*>(argb.data()));
        }
        env->CallStaticVoidMethod(g_class, g_icon, static_cast<jlong>(id), n, size, pixels);
        env->DeleteLocalRef(n);
        if (pixels) env->DeleteLocalRef(pixels);
        env->ExceptionClear();
    }
    void PointerCapture(int64_t id, bool capture) override {
        JNIEnv* env = Env();
        if (!env) return;
        env->CallStaticVoidMethod(g_class, g_capture, static_cast<jlong>(id),
                                  static_cast<jboolean>(capture));
        env->ExceptionClear();
    }
    void ToplevelUnmapped(int64_t id) override {
        JNIEnv* env = Env();
        if (!env) return;
        env->CallStaticVoidMethod(g_class, g_unmapped, static_cast<jlong>(id));
        env->ExceptionClear();
    }
};

JavaCallbacks g_callbacks;

void PostTo(jlong id, std::function<void(Display*)> fn) {
    Display* d = DisplayOfToplevel(id);
    if (d) d->Post([d, fn] { fn(d); });
}

std::string Utf(JNIEnv* env, jstring s) {
    if (!s) return "";
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

/* The displays of a container: its own, and the one for desktops */
std::string DisplayKey(const std::string& container, bool desktop) {
    return desktop ? container + "\n" + "desktop" : container;
}

jboolean AddDisplay(JNIEnv* env, jclass, jstring jcontainer, jint fd, jbyteArray jkeymap,
                    jfloat density, jint width, jint height, jint mm_width, jint mm_height,
                    jint refresh_mhz, jstring make, jstring model, jboolean desktop) {
    OutputInfo output;
    output.width = width;
    output.height = height;
    output.mm_width = mm_width;
    output.mm_height = mm_height;
    output.refresh_mhz = refresh_mhz;
    output.make = Utf(env, make);
    output.model = Utf(env, model);
    std::string container = Utf(env, jcontainer);
    std::string key = DisplayKey(container, desktop);
    auto keymap = std::make_shared<std::string>();
    jsize n = env->GetArrayLength(jkeymap);
    keymap->resize(n);
    env->GetByteArrayRegion(jkeymap, 0, n, reinterpret_cast<jbyte*>(keymap->data()));

    std::unique_ptr<Display> old;
    std::lock_guard<std::mutex> l(g_mu);
    if (auto it = g_displays.find(key); it != g_displays.end()) {
        old = std::move(it->second);
        g_displays.erase(it);
    }
    old.reset();
    auto d = std::make_unique<Display>(container, fd, &g_callbacks, keymap, density, output,
                                       desktop);
    if (!d->ok()) return JNI_FALSE;
    g_displays[key] = std::move(d);
    return JNI_TRUE;
}

void RemoveDisplay(JNIEnv* env, jclass, jstring jcontainer, jboolean desktop) {
    std::string key = DisplayKey(Utf(env, jcontainer), desktop);
    std::unique_ptr<Display> d;
    {
        std::lock_guard<std::mutex> l(g_mu);
        auto it = g_displays.find(key);
        if (it == g_displays.end()) return;
        d = std::move(it->second);
        g_displays.erase(it);
    }
    d.reset();  // its thread ends: its windows get unmapped
}

void SetWindow(JNIEnv* env, jclass, jlong id, jobject surface, jint w, jint h, jfloat density) {
    ANativeWindow* win = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    Display* d = DisplayOfToplevel(id);
    if (!d) {
        if (win) ANativeWindow_release(win);
        return;
    }
    d->Post([d, id, win, w, h, density] { d->SetWindow(id, win, w, h, density); });
}

void Background(JNIEnv*, jclass, jlong id, jint argb) {
    PostTo(id, [id, argb](Display* d) { d->SetBackground(id, static_cast<uint32_t>(argb)); });
}

void Focus(JNIEnv*, jclass, jlong id, jboolean focused) {
    PostTo(id, [id, focused](Display* d) { d->SetFocus(id, focused); });
}

void CloseToplevel(JNIEnv*, jclass, jlong id) {
    PostTo(id, [id](Display* d) { d->Close(id); });
}

void Pointer(JNIEnv*, jclass, jlong id, jint action, jfloat x, jfloat y, jint buttons, jfloat v,
             jfloat h, jlong time) {
    PostTo(id, [=](Display* d) {
        d->Pointer(id, action, x, y, buttons, v, h, static_cast<uint32_t>(time));
    });
}

void Touch(JNIEnv*, jclass, jlong id, jint action, jint pointer, jfloat x, jfloat y, jlong time) {
    PostTo(id, [=](Display* d) { d->Touch(id, action, pointer, x, y, static_cast<uint32_t>(time)); });
}

void Relative(JNIEnv*, jclass, jlong id, jfloat dx, jfloat dy, jint buttons, jlong time) {
    PostTo(id, [=](Display* d) { d->Relative(id, dx, dy, buttons, static_cast<uint32_t>(time)); });
}

void CaptureLost(JNIEnv*, jclass, jlong id) {
    PostTo(id, [id](Display* d) { d->CaptureLost(id); });
}

void Key(JNIEnv*, jclass, jlong id, jint code, jboolean down, jlong time) {
    PostTo(id, [=](Display* d) { d->Key(id, code, down, static_cast<uint32_t>(time)); });
}

const JNINativeMethod kMethods[] = {
    {"nativeAddDisplay", "(Ljava/lang/String;I[BFIIIIILjava/lang/String;Ljava/lang/String;Z)Z",
     reinterpret_cast<void*>(AddDisplay)},
    {"nativeRemoveDisplay", "(Ljava/lang/String;Z)V", reinterpret_cast<void*>(RemoveDisplay)},
    {"nativeSetWindow", "(JLandroid/view/Surface;IIF)V", reinterpret_cast<void*>(SetWindow)},
    {"nativeFocus", "(JZ)V", reinterpret_cast<void*>(Focus)},
    {"nativeSetBackground", "(JI)V", reinterpret_cast<void*>(Background)},
    {"nativeClose", "(J)V", reinterpret_cast<void*>(CloseToplevel)},
    {"nativePointer", "(JIFFIFFJ)V", reinterpret_cast<void*>(Pointer)},
    {"nativeTouch", "(JIIFFJ)V", reinterpret_cast<void*>(Touch)},
    {"nativeKey", "(JIZJ)V", reinterpret_cast<void*>(Key)},
    {"nativeRelative", "(JFFIJ)V", reinterpret_cast<void*>(Relative)},
    {"nativeCaptureLost", "(J)V", reinterpret_cast<void*>(CaptureLost)},
};

}  // namespace
}  // namespace lcfdisplay

using namespace lcfdisplay;

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    /*
     * For debugging: debug.linuxcontainer.wayland=1 has libwayland trace the
     * protocol of the displays opened from then on, into the cache of the app
     */
    char debug[PROP_VALUE_MAX] = {};
    if (__system_property_get("debug.linuxcontainer.wayland", debug) > 0 && debug[0] == '1') {
        int fd = open("/data/user/0/linuxcontainer.terminal/cache/wayland.log",
                      O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        if (fd >= 0) {
            dup2(fd, STDERR_FILENO);
            close(fd);
            setenv("WAYLAND_DEBUG", "server", 1);
        }
    }
    JNIEnv* env;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    pthread_key_create(&g_detach_key, [](void*) { g_vm->DetachCurrentThread(); });
    jclass c = env->FindClass("linuxcontainer/terminal/display/WaylandCompositor");
    if (!c) return JNI_ERR;
    g_class = static_cast<jclass>(env->NewGlobalRef(c));
    g_mapped = env->GetStaticMethodID(c, "onToplevelMapped", "(Ljava/lang/String;JIIZ)V");
    g_title = env->GetStaticMethodID(c, "onToplevelTitle",
                                     "(JLjava/lang/String;Ljava/lang/String;)V");
    g_icon = env->GetStaticMethodID(c, "onToplevelIcon", "(JLjava/lang/String;I[I)V");
    g_unmapped = env->GetStaticMethodID(c, "onToplevelUnmapped", "(J)V");
    g_capture = env->GetStaticMethodID(c, "onPointerCapture", "(JZ)V");
    if (!g_mapped || !g_title || !g_unmapped || !g_capture) return JNI_ERR;
    if (env->RegisterNatives(c, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) != 0)
        return JNI_ERR;
    return JNI_VERSION_1_6;
}
