#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <string>

#include "gpu.h"
#include "mat.h"
#include "net.h"

namespace {

// Extra border processed around each tile and thrown away afterwards,
// so tile seams don't show up in the result.
constexpr int kPad = 10;

ncnn::Net* g_net = nullptr;
std::string g_loaded;
bool g_gpu_ready = false;
std::atomic<bool> g_cancel{false};

void release_net() {
    delete g_net;
    g_net = nullptr;
    g_loaded.clear();
}

inline uint8_t to_byte(float v) {
    return static_cast<uint8_t>(std::min(255.f, std::max(0.f, v)) + 0.5f);
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_dev_yunze_upscale_Upscaler_nativeInit(JNIEnv*, jobject) {
    if (!g_gpu_ready) {
        ncnn::create_gpu_instance();
        g_gpu_ready = true;
    }
    return ncnn::get_gpu_count() > 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_yunze_upscale_Upscaler_nativeLoadModel(JNIEnv* env, jobject, jobject assets,
                                                jstring name, jboolean use_gpu) {
    const char* chars = env->GetStringUTFChars(name, nullptr);
    std::string base(chars);
    env->ReleaseStringUTFChars(name, chars);

    const bool gpu = use_gpu && g_gpu_ready && ncnn::get_gpu_count() > 0;
    const std::string key = base + (gpu ? ":gpu" : ":cpu");
    if (g_net && g_loaded == key) return JNI_TRUE;

    release_net();

    AAssetManager* mgr = AAssetManager_fromJava(env, assets);
    auto* net = new ncnn::Net();
    net->opt.use_vulkan_compute = gpu;
    if (gpu) net->set_vulkan_device(0);

    if (net->load_param(mgr, (base + ".param").c_str()) != 0 ||
        net->load_model(mgr, (base + ".bin").c_str()) != 0) {
        delete net;
        return JNI_FALSE;
    }

    g_net = net;
    g_loaded = key;
    return JNI_TRUE;
}

// Returns 0 on success, 1 if cancelled, -1 for bad arguments, -2 if inference failed.
JNIEXPORT jint JNICALL
Java_dev_yunze_upscale_Upscaler_nativeUpscale(JNIEnv* env, jobject, jobject in_bitmap,
                                              jobject out_bitmap, jint scale, jint tile,
                                              jobject listener) {
    if (!g_net || scale < 1 || tile < 16) return -1;

    AndroidBitmapInfo in_info, out_info;
    if (AndroidBitmap_getInfo(env, in_bitmap, &in_info) < 0 ||
        AndroidBitmap_getInfo(env, out_bitmap, &out_info) < 0) {
        return -1;
    }
    if (in_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        out_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return -1;
    }
    if (out_info.width != in_info.width * scale || out_info.height != in_info.height * scale) {
        return -1;
    }

    void* in_pixels = nullptr;
    void* out_pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, in_bitmap, &in_pixels) < 0) return -1;
    if (AndroidBitmap_lockPixels(env, out_bitmap, &out_pixels) < 0) {
        AndroidBitmap_unlockPixels(env, in_bitmap);
        return -1;
    }

    jclass listener_class = env->GetObjectClass(listener);
    jmethodID on_progress = env->GetMethodID(listener_class, "onProgress", "(F)V");

    const int w = static_cast<int>(in_info.width);
    const int h = static_cast<int>(in_info.height);
    const int tiles_x = (w + tile - 1) / tile;
    const int tiles_y = (h + tile - 1) / tile;
    const int total = tiles_x * tiles_y;

    const float to_unit[3] = {1.f / 255.f, 1.f / 255.f, 1.f / 255.f};
    const float to_byte_scale[3] = {255.f, 255.f, 255.f};

    int status = 0;
    int done = 0;
    g_cancel = false;

    for (int ty = 0; ty < tiles_y && status == 0; ty++) {
        for (int tx = 0; tx < tiles_x; tx++) {
            if (g_cancel) {
                status = 1;
                break;
            }

            const int x = tx * tile;
            const int y = ty * tile;
            const int tw = std::min(tile, w - x);
            const int th = std::min(tile, h - y);

            const int x0 = std::max(x - kPad, 0);
            const int y0 = std::max(y - kPad, 0);
            const int x1 = std::min(x + tw + kPad, w);
            const int y1 = std::min(y + th + kPad, h);

            ncnn::Mat in = ncnn::Mat::from_pixels_roi(
                static_cast<const unsigned char*>(in_pixels), ncnn::Mat::PIXEL_RGBA2RGB, w, h,
                static_cast<int>(in_info.stride), x0, y0, x1 - x0, y1 - y0);
            in.substract_mean_normalize(nullptr, to_unit);

            ncnn::Mat out;
            {
                ncnn::Extractor ex = g_net->create_extractor();
                if (ex.input("data", in) != 0 || ex.extract("output", out) != 0) {
                    status = -2;
                    break;
                }
            }
            out.substract_mean_normalize(nullptr, to_byte_scale);

            const int crop_x = (x - x0) * scale;
            const int crop_y = (y - y0) * scale;
            const int ow = tw * scale;
            const int oh = th * scale;
            if (out.c != 3 || out.w < crop_x + ow || out.h < crop_y + oh) {
                status = -2;
                break;
            }

            const float* r = out.channel(0);
            const float* g = out.channel(1);
            const float* b = out.channel(2);

            for (int j = 0; j < oh; j++) {
                uint8_t* dst = static_cast<uint8_t*>(out_pixels) +
                               static_cast<size_t>(y * scale + j) * out_info.stride +
                               static_cast<size_t>(x) * scale * 4;
                const int row = (crop_y + j) * out.w + crop_x;
                for (int i = 0; i < ow; i++) {
                    dst[i * 4 + 0] = to_byte(r[row + i]);
                    dst[i * 4 + 1] = to_byte(g[row + i]);
                    dst[i * 4 + 2] = to_byte(b[row + i]);
                    dst[i * 4 + 3] = 255;
                }
            }

            done++;
            env->CallVoidMethod(listener, on_progress,
                                static_cast<jfloat>(done) / static_cast<jfloat>(total));
        }
    }

    AndroidBitmap_unlockPixels(env, out_bitmap);
    AndroidBitmap_unlockPixels(env, in_bitmap);
    return status;
}

JNIEXPORT void JNICALL
Java_dev_yunze_upscale_Upscaler_nativeCancel(JNIEnv*, jobject) {
    g_cancel = true;
}

JNIEXPORT void JNICALL
Java_dev_yunze_upscale_Upscaler_nativeRelease(JNIEnv*, jobject) {
    release_net();
}

}  // extern "C"
