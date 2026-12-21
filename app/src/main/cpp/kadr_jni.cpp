#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <fstream>
#include <mutex>
#include <string>
#include <vector>

#include "stable-diffusion.h"

extern "C" {
void sd_set_abort_flag(bool abort);
void ggml_vk_set_abort_flag(bool abort);
}

#define LOG_TAG "KadrNative"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex g_state_mutex;
std::atomic<sd_ctx_t*> g_active_ctx{nullptr};
std::atomic<bool> g_cancel_requested{false};

std::mutex g_log_mutex;
std::deque<std::string> g_log_ring;
constexpr size_t kMaxLogLines = 240;

void append_log(enum sd_log_level_t level, const char* text) {
    if (!text) return;
    const char* prefix = "[I] ";
    switch (level) {
        case SD_LOG_DEBUG: prefix = "[D] "; break;
        case SD_LOG_VERBOSE: prefix = "[V] "; break;
        case SD_LOG_INFO: prefix = "[I] "; break;
        case SD_LOG_WARN: prefix = "[W] "; break;
        case SD_LOG_ERROR: prefix = "[E] "; break;
    }
    std::string line(prefix);
    line += text;
    while (!line.empty() && (line.back() == '\n' || line.back() == '\r')) {
        line.pop_back();
    }
    if (line.empty()) return;

    if (level == SD_LOG_ERROR) {
        ALOGE("%s", line.c_str());
    } else {
        ALOGI("%s", line.c_str());
    }

    std::lock_guard<std::mutex> lock(g_log_mutex);
    g_log_ring.push_back(std::move(line));
    while (g_log_ring.size() > kMaxLogLines) {
        g_log_ring.pop_front();
    }
}

void log_callback(enum sd_log_level_t level, const char* text, void* /*data*/) {
    if (level < SD_LOG_INFO) return;
    append_log(level, text);
}

std::string jstring_to_std(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

struct ProgressBridge {
    JNIEnv* env = nullptr;
    jobject listener = nullptr;
    jmethodID on_progress = nullptr;
    jmethodID on_preview = nullptr;
};

void progress_callback(const sd_generation_progress_t* progress, void* userdata) {
    auto* bridge = static_cast<ProgressBridge*>(userdata);
    if (!bridge || !bridge->env || !bridge->listener || !progress) return;
    JNIEnv* env = bridge->env;

    std::string stage = progress->stage ? progress->stage : "";
    std::string detail = progress->detail ? progress->detail : "";
    float step_sec = 0.0f;

    const sd_sampling_progress_t* sampling = nullptr;
    if (stage == "sampling" && progress->stage_data) {
        sampling = static_cast<const sd_sampling_progress_t*>(progress->stage_data);
        step_sec = sampling->step_seconds;
    }

    jstring jstage = env->NewStringUTF(stage.c_str());
    jstring jdetail = env->NewStringUTF(detail.c_str());
    env->CallVoidMethod(
        bridge->listener,
        bridge->on_progress,
        jstage,
        jdetail,
        static_cast<jint>(progress->completed),
        static_cast<jint>(progress->total),
        static_cast<jfloat>(step_sec)
    );
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(jstage);
    env->DeleteLocalRef(jdetail);

    if (sampling && bridge->on_preview && sampling->denoised.frame_count > 0 && sampling->denoised.frames) {
        const sd_tensor_t* frame = sampling->denoised.frames[0];
        if (frame && sd_tensor_type(frame) == SD_TENSOR_U8 && sd_tensor_rank(frame) == 3) {
            int64_t c = sd_tensor_dim(frame, 0);
            int64_t w = sd_tensor_dim(frame, 1);
            int64_t h = sd_tensor_dim(frame, 2);
            size_t bytes = sd_tensor_byte_size(frame);
            if (c == 3 && w > 0 && h > 0 && bytes == static_cast<size_t>(3 * w * h)) {
                jbyteArray arr = env->NewByteArray(static_cast<jsize>(bytes));
                if (arr) {
                    env->SetByteArrayRegion(
                        arr, 0, static_cast<jsize>(bytes),
                        static_cast<const jbyte*>(sd_tensor_data(frame))
                    );
                    env->CallVoidMethod(
                        bridge->listener,
                        bridge->on_preview,
                        arr,
                        static_cast<jint>(w),
                        static_cast<jint>(h)
                    );
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                    }
                    env->DeleteLocalRef(arr);
                }
            }
        }
    }
}

jobject make_result(
    JNIEnv* env,
    int status_code,
    const std::string& error,
    jbyteArray rgb_bytes,
    int out_w,
    int out_h,
    double elapsed_sec,
    const std::string& used_backend
) {
    jclass cls = env->FindClass("ua/personal/kadr/engine/NativeOutpaintResult");
    if (!cls) return nullptr;
    jmethodID ctor = env->GetMethodID(
        cls, "<init>", "(ILjava/lang/String;[BIIDLjava/lang/String;)V"
    );
    if (!ctor) return nullptr;
    jstring jerr = env->NewStringUTF(error.c_str());
    jstring jbackend = env->NewStringUTF(used_backend.c_str());
    jobject obj = env->NewObject(
        cls, ctor,
        static_cast<jint>(status_code),
        jerr,
        rgb_bytes,
        static_cast<jint>(out_w),
        static_cast<jint>(out_h),
        static_cast<jdouble>(elapsed_sec),
        jbackend
    );
    env->DeleteLocalRef(jerr);
    env->DeleteLocalRef(jbackend);
    return obj;
}

bool set_ok(sd_status_t st, const char* what, std::string& err_out) {
    if (st == SD_STATUS_OK) return true;
    const char* last = sd_get_last_error();
    err_out = std::string(what) + " failed (status=" + std::to_string(st) + "): " + (last ? last : "unknown");
    return false;
}

double read_available_ram_gib() {
    std::ifstream meminfo("/proc/meminfo");
    if (!meminfo.is_open()) return 0.0;
    std::string key;
    long long kib = 0;
    std::string unit;
    while (meminfo >> key >> kib >> unit) {
        if (key == "MemAvailable:" && kib > 0) {
            return static_cast<double>(kib) / (1024.0 * 1024.0);
        }
    }
    return 0.0;
}

std::string format_gib(double v) {
    char buf[32];
    std::snprintf(buf, sizeof(buf), "%.2f", v);
    return std::string(buf);
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_ua_personal_kadr_engine_KadrNative_nativeInit(JNIEnv* /*env*/, jobject /*thiz*/) {
    static std::once_flag once;
    std::call_once(once, []() {
        setenv("GGML_VK_MAX_NODES_PER_SUBMIT", "16", 0);
        sd_set_log_callback(log_callback, nullptr, false);
        append_log(SD_LOG_INFO, "Kadr native engine initialized (GGML_VK_MAX_NODES_PER_SUBMIT=16)");
    });
}

JNIEXPORT jstring JNICALL
Java_ua_personal_kadr_engine_KadrNative_nativeVersion(JNIEnv* env, jobject /*thiz*/) {
    std::string v = sd_version() ? sd_version() : "unknown";
    std::string c = sd_commit() ? sd_commit() : "";
    if (!c.empty()) v += " (" + c + ")";
    return env->NewStringUTF(v.c_str());
}

JNIEXPORT jstring JNICALL
Java_ua_personal_kadr_engine_KadrNative_nativeSystemInfo(JNIEnv* env, jobject /*thiz*/) {
    const char* info = sd_get_system_info();
    return env->NewStringUTF(info ? info : "");
}

JNIEXPORT jint JNICALL
Java_ua_personal_kadr_engine_KadrNative_nativePhysicalCores(JNIEnv* /*env*/, jobject /*thiz*/) {
    return static_cast<jint>(sd_get_num_physical_cores());
}

JNIEXPORT jstring JNICALL
Java_ua_personal_kadr_engine_KadrNative_nativeListDevices(JNIEnv* env, jobject /*thiz*/) {
    size_t needed = sd_list_devices(nullptr, 0);
    if (needed == 0) {
        return env->NewStringUTF("CPU\tARM CPU");
    }
    std::vector<char> buf(needed + 1, 0);
    sd_list_devices(buf.data(), buf.size());
    return env->NewStringUTF(buf.data());
}

JNIEXPORT jlongArray JNICALL
Java_ua_personal_kadr_engine_KadrNative_nativeDeviceMemory(JNIEnv* env, jobject /*thiz*/, jstring jdevice) {
    std::string dev = jstring_to_std(env, jdevice);
    size_t free_b = 0;
    size_t total_b = 0;
    sd_device_memory(dev.c_str(), &free_b, &total_b);
    jlongArray arr = env->NewLongArray(2);
    jlong vals[2] = { static_cast<jlong>(free_b), static_cast<jlong>(total_b) };
    env->SetLongArrayRegion(arr, 0, 2, vals);
    return arr;
}

JNIEXPORT jstring JNICALL
Java_ua_personal_kadr_engine_KadrNative_nativeGetLogs(JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    std::string out;
    for (const auto& l : g_log_ring) {
        out += l;
        out += '\n';
    }
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT void JNICALL
Java_ua_personal_kadr_engine_KadrNative_nativeClearLogs(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    g_log_ring.clear();
}

JNIEXPORT void JNICALL
Java_ua_personal_kadr_engine_KadrNative_nativeCancel(JNIEnv* /*env*/, jobject /*thiz*/) {
    g_cancel_requested.store(true);
    sd_set_abort_flag(true);
    ggml_vk_set_abort_flag(true);
    sd_ctx_t* ctx = g_active_ctx.load();
    if (ctx) {
        sd_cancel_generation(ctx, SD_CANCEL_ALL);
        append_log(SD_LOG_INFO, "Cancel signal sent to native engine (abort flags + sd_cancel_generation)");
    } else {
        append_log(SD_LOG_INFO, "Cancel signal queued (abort flags set)");
    }
}

JNIEXPORT jobject JNICALL
Java_ua_personal_kadr_engine_KadrNative_nativeRunOutpaint(
    JNIEnv* env,
    jobject /*thiz*/,
    jint pipeline_code,        // 0 = FLUX2_KLEIN_OUTPAINT, 1 = SD15_INPAINT, 2 = FLUX3_KLEIN_EDIT
    jstring j_model_path,      // SD1.5 single checkpoint
    jstring j_diffusion_path,  // FLUX DiT
    jstring j_llm_path,        // Qwen3 / Qwen3-VL
    jstring j_vae_path,        // FLUX.2 small decoder
    jstring j_lora_path,       // Outpaint LoRA
    jfloat lora_strength,
    jstring j_backend,         // "vulkan0" or "cpu"
    jstring j_params_backend,  // "disk" or "cpu"
    jstring j_attn_type,       // "auto" | "flash" | "off"
    jint n_threads,
    jstring j_prompt,
    jstring j_negative_prompt,
    jint width,
    jint height,
    jint steps,
    jfloat cfg_scale,
    jfloat strength,
    jfloat eta,
    jstring j_sample_method,
    jstring j_scheduler,
    jlong seed,
    jboolean preview_enabled,
    jbyteArray j_input_rgb,
    jbyteArray j_mask_gray,
    jobject listener
) {
    g_cancel_requested.store(false);
    sd_set_abort_flag(false);
    ggml_vk_set_abort_flag(false);
    auto t0 = std::chrono::steady_clock::now();

    std::string model_path = jstring_to_std(env, j_model_path);
    std::string diffusion_path = jstring_to_std(env, j_diffusion_path);
    std::string llm_path = jstring_to_std(env, j_llm_path);
    std::string vae_path = jstring_to_std(env, j_vae_path);
    std::string lora_path = jstring_to_std(env, j_lora_path);
    std::string backend = jstring_to_std(env, j_backend);
    std::string params_backend = jstring_to_std(env, j_params_backend);
    std::string attn_type = jstring_to_std(env, j_attn_type);
    std::string prompt = jstring_to_std(env, j_prompt);
    std::string negative = jstring_to_std(env, j_negative_prompt);
    std::string method = jstring_to_std(env, j_sample_method);
    std::string scheduler = jstring_to_std(env, j_scheduler);

    const double avail_gib = read_available_ram_gib();
    const bool use_vulkan = !backend.empty() && backend != "cpu";
    const double vram_gib = avail_gib > 0.5 ? std::clamp(avail_gib * 0.52, 1.8, 3.0) : 2.6;
    const double ram_gib = avail_gib > 0.5 ? std::clamp(avail_gib * 0.68, 2.0, 4.4) : 3.4;
    const std::string max_ram_str = format_gib(ram_gib);
    const std::string max_vram_str = format_gib(vram_gib);
    // On Mali-G610, non-flash attention measured faster for FLUX.2 (171s vs 197s/step).
    // On CPU, flash attention lowers peak RAM and improves speed on larger canvases.
    // Respect explicit user overrides ("flash" / "off").
    const std::string resolved_attn = (attn_type.empty() || attn_type == "auto")
        ? (use_vulkan ? "off" : "flash")
        : attn_type;
    // Skip VAE tiling for compact canvases: 1-pass VAE is much faster on Mali-G610.
    // SD 1.5/SDXL VAE needs more VRAM than FLUX.2 small-decoder; keep 512x512 (262,144 px) 1-pass.
    const long long px = static_cast<long long>(width) * static_cast<long long>(height);
    const bool use_vae_tiling = (pipeline_code == 1) ? (px > 270000LL) : (px > 450000LL);

    const float effective_strength = std::clamp(static_cast<float>(strength), 0.1f, 1.0f);
    const float effective_eta = std::clamp(static_cast<float>(eta), 0.0f, 1.0f);

    append_log(
        SD_LOG_INFO,
        ("Start outpaint: pipeline=" + std::to_string(pipeline_code) +
         " backend=" + backend +
         " params=" + params_backend +
         " attn=" + resolved_attn +
         " lora=auto" +
         " tiling=" + std::to_string(use_vae_tiling ? 1 : 0) +
         " size=" + std::to_string(width) + "x" + std::to_string(height) +
         " steps=" + std::to_string(steps) +
         " strength=" + std::to_string(effective_strength) +
         " eta=" + std::to_string(effective_eta) +
         " threads=" + std::to_string(n_threads) +
         " avail_gib=" + format_gib(avail_gib) +
         " max_ram=" + max_ram_str +
         (use_vulkan ? (" max_vram=" + max_vram_str) : "")).c_str()
    );

    sd_ctx_opt_t* ctx_opt = sd_ctx_opt_create();
    sd_img_gen_opt_t* img_opt = sd_img_gen_opt_create();
    sd_ctx_t* ctx = nullptr;
    sd_result_t* result = nullptr;
    sd_tensor_t* input_tensor = nullptr;
    sd_tensor_t* mask_tensor = nullptr;
    ProgressBridge bridge{};
    std::string err;
    sd_status_t st = SD_STATUS_OK;

    if (!ctx_opt || !img_opt) {
        err = "Out of memory allocating options";
        st = SD_STATUS_OUT_OF_MEMORY;
        goto cleanup;
    }

    // Core low-RAM Android configuration: release each stage immediately after use + mmap
    if (!set_ok(sd_opt_set_bool(ctx_opt, "run_once", true), "run_once", err) ||
        !set_ok(sd_opt_set_bool(ctx_opt, "enable_mmap", true), "enable_mmap", err) ||
        !set_ok(sd_opt_set_bool(ctx_opt, "auto_fit", true), "auto_fit", err) ||
        !set_ok(sd_opt_set_int(ctx_opt, "n_threads", n_threads > 0 ? n_threads : 4), "n_threads", err) ||
        !set_ok(sd_opt_set_string(ctx_opt, "backend", backend.empty() ? "cpu" : backend.c_str()), "backend", err) ||
        !set_ok(sd_opt_set_string(ctx_opt, "params_backend", params_backend.empty() ? "disk" : params_backend.c_str()), "params_backend", err) ||
        !set_ok(sd_opt_set_string(ctx_opt, "attn_type", resolved_attn.c_str()), "attn_type", err) ||
        !set_ok(sd_opt_set_string(ctx_opt, "conv_direct_mode", "auto"), "conv_direct_mode", err) ||
        !set_ok(sd_opt_set_string(ctx_opt, "lora_apply_mode", "auto"), "lora_apply_mode", err) ||
        !set_ok(sd_opt_set_string(ctx_opt, "max_ram", max_ram_str.c_str()), "max_ram", err) ||
        (use_vulkan && !set_ok(sd_opt_set_string(ctx_opt, "max_vram", max_vram_str.c_str()), "max_vram", err)) ||
        !set_ok(sd_opt_set_string(ctx_opt, "rng_type", "cpu"), "rng_type", err)) {
        st = SD_STATUS_INVALID_ARGUMENT;
        goto cleanup;
    }

    if (pipeline_code == 1) {
        // SD 1.5 Inpainting
        if (!set_ok(sd_opt_set_string(ctx_opt, "model_path", model_path.c_str()), "model_path", err)) {
            st = SD_STATUS_INVALID_ARGUMENT;
            goto cleanup;
        }
    } else {
        // FLUX.2 Klein 4B / FLUX.3 Image Klein
        if (!set_ok(sd_opt_set_string(ctx_opt, "diffusion_model_path", diffusion_path.c_str()), "diffusion_model_path", err) ||
            !set_ok(sd_opt_set_string(ctx_opt, "llm_path", llm_path.c_str()), "llm_path", err) ||
            !set_ok(sd_opt_set_string(ctx_opt, "vae_path", vae_path.c_str()), "vae_path", err)) {
            st = SD_STATUS_INVALID_ARGUMENT;
            goto cleanup;
        }
    }

    st = sd_ctx_create(ctx_opt, &ctx);
    if (st != SD_STATUS_OK || !ctx) {
        const char* last = sd_get_last_error();
        err = std::string("Не вдалося створити контекст: ") + (last ? last : "unknown");
        goto cleanup;
    }

    g_active_ctx.store(ctx);

    if (listener) {
        jclass lcls = env->GetObjectClass(listener);
        bridge.env = env;
        bridge.listener = listener;
        bridge.on_progress = env->GetMethodID(lcls, "onProgress", "(Ljava/lang/String;Ljava/lang/String;IIF)V");
        bridge.on_preview = env->GetMethodID(lcls, "onPreviewRgb", "([BII)V");
        env->DeleteLocalRef(lcls);

        sd_progress_options_t popts{};
        popts.console_progress = false;
        popts.preview.mode = preview_enabled ? "proj" : "none";
        popts.preview.interval = 1;
        popts.preview.denoised = preview_enabled;
        popts.preview.noisy = false;
        sd_ctx_set_progress_callback(ctx, progress_callback, &bridge, &popts);
    }

    // Prepare input RGB tensor [3, W, H]
    if (!j_input_rgb) {
        err = "Missing input RGB buffer";
        st = SD_STATUS_INVALID_ARGUMENT;
        goto cleanup;
    }
    {
        jsize len = env->GetArrayLength(j_input_rgb);
        size_t expected = static_cast<size_t>(width) * static_cast<size_t>(height) * 3u;
        if (static_cast<size_t>(len) != expected) {
            err = "Input RGB size mismatch";
            st = SD_STATUS_INVALID_ARGUMENT;
            goto cleanup;
        }
        jbyte* ptr = env->GetByteArrayElements(j_input_rgb, nullptr);
        int64_t shape[3] = { 3, width, height };
        input_tensor = sd_tensor_create(SD_TENSOR_U8, 3, shape, ptr, expected);
        env->ReleaseByteArrayElements(j_input_rgb, ptr, JNI_ABORT);
        if (!input_tensor) {
            err = "Failed to allocate input tensor";
            st = SD_STATUS_OUT_OF_MEMORY;
            goto cleanup;
        }
    }

    // Image generation options
    if (!set_ok(sd_opt_set_string(img_opt, "prompt", prompt.c_str()), "prompt", err) ||
        !set_ok(sd_opt_set_int(img_opt, "width", width), "width", err) ||
        !set_ok(sd_opt_set_int(img_opt, "height", height), "height", err) ||
        !set_ok(sd_opt_set_int(img_opt, "batch_count", 1), "batch_count", err) ||
        !set_ok(sd_opt_set_int(img_opt, "seed", static_cast<int64_t>(seed)), "seed", err) ||
        !set_ok(sd_opt_set_int(img_opt, "sample.steps", steps), "sample.steps", err) ||
        !set_ok(sd_opt_set_float(img_opt, "sample.eta", static_cast<double>(effective_eta)), "sample.eta", err) ||
        !set_ok(sd_opt_set_float(img_opt, "sample.guidance.txt_cfg", cfg_scale), "txt_cfg", err) ||
        !set_ok(sd_opt_set_bool(img_opt, "vae_tiling.enabled", use_vae_tiling), "vae_tiling.enabled", err) ||
        !set_ok(sd_opt_set_int(img_opt, "vae_tiling.tile_size_w", 512), "vae_tiling.tile_size_w", err) ||
        !set_ok(sd_opt_set_int(img_opt, "vae_tiling.tile_size_h", 512), "vae_tiling.tile_size_h", err) ||
        !set_ok(sd_opt_set_float(img_opt, "vae_tiling.target_overlap", 0.25), "vae_tiling.target_overlap", err)) {
        st = SD_STATUS_INVALID_ARGUMENT;
        goto cleanup;
    }

    if (!method.empty() && method != "auto") {
        if (!set_ok(sd_opt_set_string(img_opt, "sample.method", method.c_str()), "sample.method", err)) {
            st = SD_STATUS_INVALID_ARGUMENT;
            goto cleanup;
        }
    }
    if (!scheduler.empty() && scheduler != "auto") {
        if (!set_ok(sd_opt_set_string(img_opt, "sample.scheduler", scheduler.c_str()), "sample.scheduler", err)) {
            st = SD_STATUS_INVALID_ARGUMENT;
            goto cleanup;
        }
    }

    if (pipeline_code == 1) {
        // SD 1.5 / SDXL native inpainting (with optional Hyper-SD LoRA)
        if (!negative.empty() && cfg_scale > 1.05f) {
            sd_opt_set_string(img_opt, "negative_prompt", negative.c_str());
        }
        if (!set_ok(sd_opt_set_tensor(img_opt, "init_image", input_tensor), "init_image", err) ||
            !set_ok(sd_opt_set_float(img_opt, "strength", static_cast<double>(effective_strength)), "strength", err)) {
            st = SD_STATUS_INVALID_ARGUMENT;
            goto cleanup;
        }
        if (!lora_path.empty()) {
            sd_lora_t lora{};
            lora.is_high_noise = false;
            lora.multiplier = lora_strength;
            lora.path = lora_path.c_str();
            if (!set_ok(sd_opt_set_loras(img_opt, "loras", &lora, 1), "loras", err)) {
                st = SD_STATUS_INVALID_ARGUMENT;
                goto cleanup;
            }
        }
        if (j_mask_gray) {
            jsize mlen = env->GetArrayLength(j_mask_gray);
            size_t mexp = static_cast<size_t>(width) * static_cast<size_t>(height);
            if (static_cast<size_t>(mlen) == mexp) {
                jbyte* mptr = env->GetByteArrayElements(j_mask_gray, nullptr);
                int64_t mshape[3] = { 1, width, height };
                mask_tensor = sd_tensor_create(SD_TENSOR_U8, 3, mshape, mptr, mexp);
                env->ReleaseByteArrayElements(j_mask_gray, mptr, JNI_ABORT);
                if (mask_tensor) {
                    set_ok(sd_opt_set_tensor(img_opt, "mask_image", mask_tensor), "mask_image", err);
                }
            }
        }
    } else {
        // FLUX.2 Klein 4B / FLUX.3 Klein reference editing
        sd_opt_set_float(img_opt, "sample.guidance.distilled_guidance", 1.0);
        const sd_tensor_t* refs[1] = { input_tensor };
        if (!set_ok(sd_opt_set_tensors(img_opt, "ref_images", refs, 1), "ref_images", err)) {
            st = SD_STATUS_INVALID_ARGUMENT;
            goto cleanup;
        }
        if (pipeline_code == 0 && !lora_path.empty()) {
            sd_lora_t lora{};
            lora.is_high_noise = false;
            lora.multiplier = lora_strength;
            lora.path = lora_path.c_str();
            if (!set_ok(sd_opt_set_loras(img_opt, "loras", &lora, 1), "loras", err)) {
                st = SD_STATUS_INVALID_ARGUMENT;
                goto cleanup;
            }
        }
    }

    if (g_cancel_requested.load()) {
        st = SD_STATUS_CANCELLED;
        err = "Скасовано користувачем";
        goto cleanup;
    }

    st = sd_generate_image(ctx, img_opt, &result);
    if (g_cancel_requested.load()) {
        st = SD_STATUS_CANCELLED;
        err = "Скасовано користувачем";
        goto cleanup;
    }
    if (st != SD_STATUS_OK || !result || sd_result_get_image_count(result) == 0) {
        const char* last = sd_get_last_error();
        if (st == SD_STATUS_CANCELLED) {
            err = "Скасовано користувачем";
        } else {
            err = std::string("Помилка генерації (status=") + std::to_string(st) + "): " +
                  (last ? last : "empty result");
        }
        goto cleanup;
    }

    {
        const sd_tensor_t* out_tensor = sd_result_get_image(result, 0);
        int64_t oc = sd_tensor_dim(out_tensor, 0);
        int64_t ow = sd_tensor_dim(out_tensor, 1);
        int64_t oh = sd_tensor_dim(out_tensor, 2);
        size_t obytes = sd_tensor_byte_size(out_tensor);
        if (!out_tensor || oc != 3 || ow <= 0 || oh <= 0) {
            st = SD_STATUS_GENERATION_FAILED;
            err = "Некоректний формат вихідного тензора";
            goto cleanup;
        }
        jbyteArray out_arr = env->NewByteArray(static_cast<jsize>(obytes));
        if (!out_arr) {
            st = SD_STATUS_OUT_OF_MEMORY;
            err = "Не вдалося виділити буфер результату";
            goto cleanup;
        }
        env->SetByteArrayRegion(
            out_arr, 0, static_cast<jsize>(obytes),
            static_cast<const jbyte*>(sd_tensor_data(out_tensor))
        );

        double elapsed = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        append_log(SD_LOG_INFO, ("Outpaint complete in " + std::to_string(elapsed) + "s").c_str());

        g_active_ctx.store(nullptr);
        sd_tensor_free(mask_tensor);
        sd_tensor_free(input_tensor);
        sd_result_free(result);
        sd_ctx_free(ctx);
        sd_opt_free(img_opt);
        sd_opt_free(ctx_opt);
        return make_result(env, SD_STATUS_OK, "", out_arr, static_cast<int>(ow), static_cast<int>(oh), elapsed, backend);
    }

cleanup:
    g_active_ctx.store(nullptr);
    sd_set_abort_flag(false);
    ggml_vk_set_abort_flag(false);
    if (g_cancel_requested.load()) {
        st = SD_STATUS_CANCELLED;
        err = "Скасовано користувачем";
    }
    sd_tensor_free(mask_tensor);
    sd_tensor_free(input_tensor);
    sd_result_free(result);
    sd_ctx_free(ctx);
    sd_opt_free(img_opt);
    sd_opt_free(ctx_opt);

    double elapsed = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    append_log(SD_LOG_ERROR, err.c_str());
    return make_result(env, static_cast<int>(st), err, nullptr, 0, 0, elapsed, backend);
}

} // extern "C"
