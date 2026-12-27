// Komiho (2026-10-27): MTK NPU（LiteRT + NeuroPilot）后端实现。
//
// 分工：
//   - 本文件只管「引擎 + 分块推理」，不含任何 JNI 符号（见 litert_jni.cpp）；
//   - 与 waifu2x-jni 的全局状态完全隔离（单独 .so，见 CMakeLists）；
//   - 运行期 dlopen：未初始化 / 非 MTK 设备不会打开任何 LiteRT 库。
//
// 状态机：shutdown → initialize（= 编译/加载）→ process*（可多次）→ shutdown。
// NPU 模式下 initialize 会**同步编译**模型（首次可达数十秒），调用方必须在后台线程。

#include "litert_backend.h"

#include "litert_api.h"

#include <android/log.h>
#include <dlfcn.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <mutex>
#include <sys/system_properties.h>
#include <time.h>

namespace litert_backend {

using namespace litert_api;

namespace {

constexpr const char *kTag = "LiteRtBackend";
constexpr const char *kRuntimeLibrary = "libLiteRt.so";

constexpr int kTileSize = 256;
constexpr int kDefaultPadding = 10;

/**
 * 编译缓存上限（NPU 模式下 LiteRT 会把 tflite 编成 APU 可执行格式，产物落在 cache_dir）。
 *
 * 与 QNN 的 context 不同，这些产物是**设备端生成的**，不清就有无限增长的可能：每个模型
 * 几 MB 到十几 MB，模型一多、或同一模型因设备指纹变化重新编译，目录会越滚越大。
 * 256MB / 每模型 2 份是足够宽裕的上限 —— 真触顶时 LiteRT 自己按 LRU 淘汰，不会失败。
 */
constexpr int64_t kCompilerCacheMaxBytes = 256LL * 1024 * 1024;
constexpr int64_t kCompilerCacheMaxConfigsPerModel = 2;

using Clock = std::chrono::steady_clock;

int64_t elapsedMs(Clock::time_point from) {
    return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - from).count();
}

// ---------------------------------------------------------------------------
// Process-local log ring (same line format as native_log.h, consumed by
// Kotlin via LiteRtNative.nativeGetLogs() -> Waifu2x.nativeLogs()).
// <epochMillis>|<V/D/I/W/E>|<tag>|<message>
// ---------------------------------------------------------------------------
struct RingLogEntry {
    int64_t wall_ms;
    char level;
    std::string message;
};

constexpr size_t kRingLogCapacity = 2000;
std::mutex g_ring_log_mutex;
std::deque<RingLogEntry> g_ring_log;

char ringLevel(int android_priority) {
    if (android_priority >= ANDROID_LOG_ERROR) return 'E';
    if (android_priority >= ANDROID_LOG_WARN) return 'W';
    if (android_priority >= ANDROID_LOG_INFO) return 'I';
    if (android_priority >= ANDROID_LOG_DEBUG) return 'D';
    return 'V';
}

int64_t wallMs() {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}

void litertLog(int android_priority, const char *fmt, ...)
    __attribute__((format(printf, 2, 3)));

void litertLog(int android_priority, const char *fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    __android_log_print(android_priority, kTag, "%s", buf);

    RingLogEntry entry;
    entry.wall_ms = wallMs();
    entry.level = ringLevel(android_priority);
    entry.message = buf;
    for (char &c : entry.message) {
        if (c == '\n' || c == '\r') c = ' ';
    }
    std::lock_guard<std::mutex> lock(g_ring_log_mutex);
    g_ring_log.push_back(std::move(entry));
    while (g_ring_log.size() > kRingLogCapacity) g_ring_log.pop_front();
}

#define LOGI(...) litertLog(ANDROID_LOG_INFO, __VA_ARGS__)
#define LOGW(...) litertLog(ANDROID_LOG_WARN, __VA_ARGS__)
#define LOGE(...) litertLog(ANDROID_LOG_ERROR, __VA_ARGS__)

struct Runtime {
    void *library = nullptr;
    Api api{};

    LiteRtEnvironment env = nullptr;
    LiteRtOptions options = nullptr;
    LiteRtModel model = nullptr;
    LiteRtCompiledModel compiled = nullptr;

    LiteRtTensorBuffer input_buffer = nullptr;
    LiteRtTensorBuffer output_buffer = nullptr;

    size_t input_bytes = 0;
    size_t output_bytes = 0;

    int tile = kTileSize;
    int scale = 2;
    int padding = kDefaultPadding;
    bool cpu_only = false;
    bool npu_active = false;
    bool fully_accelerated = false;
    bool initialized = false;

    // 复用缓冲：同一页内每个 tile 复用，避免每块重新分配（scale=3 时输出块 ≈ 7MB 浮点）。
    std::vector<float> input_host;
    std::vector<float> output_host;

    std::string error;
    std::string error_detail;
    std::atomic<bool> abort{false};
    std::atomic<int> progress{0};
    Timing timing{};
};

Runtime g_runtime;
std::mutex g_mutex;

// Lock-free snapshot for last_timing(): the production path gets its timing from
// process(..., out_timing), so nothing needs to take g_mutex just to read numbers (taking it
// used to block the finished page behind the next queued inference).
std::atomic<int64_t> g_last_inference_ms{-1};
std::atomic<int64_t> g_last_total_ms{-1};

std::string normalizeAlnum(const char *raw) {
    std::string out;
    if (raw == nullptr) return out;
    for (const char *p = raw; *p != '\0'; ++p) {
        const unsigned char c = static_cast<unsigned char>(*p);
        if (std::isalnum(c)) out.push_back(static_cast<char>(std::toupper(c)));
    }
    return out;
}

/** SoC identifier such as "MT6991" (ro.soc.model first, board/hardware as fallback). */
std::string readSocModel() {
    char buf[PROP_VALUE_MAX] = {0};
    if (__system_property_get("ro.soc.model", buf) > 0) {
        const std::string soc = normalizeAlnum(buf);
        if (!soc.empty()) return soc;
    }
    if (__system_property_get("ro.board.platform", buf) > 0) {
        const std::string soc = normalizeAlnum(buf);
        if (!soc.empty()) return soc;
    }
    return std::string();
}

/**
 * MediaTek compile options are skipped on the new-architecture NPU generations
 * (MT6993 / Dimensity 9500 NPU 990, MT6995 / Dimensity 9600 Pro NPU 1090) and unknown SoCs.
 *
 * On MT6995 the vendor runtime aborted inside compilation right after these hints were applied,
 * and that generation is not supported by the bundled LiteRT 2.3.0 MediaTek plugin anyway.
 * MT6993 is officially supported (and exposed for testing), but we keep vendor defaults on it
 * until NPU 990 has been verified on-device; enabling TurboBoost/LowLatency hints can follow.
 * All older MTK SoCs (7/8 series, 9300/9400, including JIT-only models such as MT6881 that
 * are absent from the AOT SoC table) keep the validated TurboBoost + LowLatency|DeepFusion hosts.
 */
bool allowMtkCompileOptions(const std::string &soc) {
    if (soc.empty()) return false;
    // MT6990 is the typo used for Dimensity 9500 (MT6993) in Google's docs; keep both skipped.
    return soc.rfind("MT6990", 0) != 0 && soc.rfind("MT6993", 0) != 0 &&
        soc.rfind("MT6995", 0) != 0;
}

void setError(const char *message, const std::string &detail = std::string()) {
    g_runtime.error = message != nullptr ? message : "";
    g_runtime.error_detail = detail;
    if (detail.empty()) {
        LOGE("%s", g_runtime.error.c_str());
    } else {
        LOGE("%s: %s", g_runtime.error.c_str(), detail.c_str());
    }
}

/** 把 LiteRtStatus 与符号名拼成可读细节（排查时最有用的一条）。 */
std::string where(const char *symbol, LiteRtStatus status) {
    std::string s(symbol);
    s += " -> status=";
    s += std::to_string(status);
    if (g_runtime.api.get_status_string != nullptr) {
        const char *name = g_runtime.api.get_status_string(status);
        if (name != nullptr && name[0] != '\0') {
            s += "(";
            s += name;
            s += ")";
        }
    }
    return s;
}

Any stringOption(const char *value) {
    Any any{};
    any.type = ANY_STRING;
    any.str_value = value;
    return any;
}

Any intOption(int64_t value) {
    Any any{};
    any.type = ANY_INT;
    any.int_value = value;
    return any;
}

template <typename T>
bool resolve(void *library, const char *name, T *out) {
    void *symbol = dlsym(library, name);
    if (symbol == nullptr) {
        LOGW("missing symbol: %s", name);
        return false;
    }
    *out = reinterpret_cast<T>(symbol);
    return true;
}

bool loadRuntime(Runtime &rt) {
    if (rt.library != nullptr) return true;
    rt.library = dlopen(kRuntimeLibrary, RTLD_NOW | RTLD_LOCAL);
    if (rt.library == nullptr) {
        const char *err = dlerror();
        setError("dlopen libLiteRt.so failed", err != nullptr ? err : "");
        return false;
    }

    Api &api = rt.api;
    bool ok = true;
    ok &= resolve(rt.library, "LiteRtCreateEnvironment", &api.create_environment);
    ok &= resolve(rt.library, "LiteRtDestroyEnvironment", &api.destroy_environment);
    ok &= resolve(rt.library, "LiteRtCreateOptions", &api.create_options);
    ok &= resolve(rt.library, "LiteRtDestroyOptions", &api.destroy_options);
    ok &= resolve(rt.library, "LiteRtSetOptionsHardwareAccelerators", &api.set_hw_accelerators);
    ok &= resolve(rt.library, "LiteRtCreateOpaqueOptions", &api.create_opaque_options);
    ok &= resolve(rt.library, "LiteRtDestroyOpaqueOptions", &api.destroy_opaque_options);
    ok &= resolve(rt.library, "LiteRtAddOpaqueOptions", &api.add_opaque_options);
    ok &= resolve(rt.library, "LiteRtCreateModelFromFile", &api.create_model_from_file);
    ok &= resolve(rt.library, "LiteRtDestroyModel", &api.destroy_model);
    ok &= resolve(rt.library, "LiteRtGetModelSignature", &api.get_model_signature);
    ok &= resolve(rt.library, "LiteRtGetNumSignatureInputs", &api.get_num_signature_inputs);
    ok &= resolve(rt.library, "LiteRtGetNumSignatureOutputs", &api.get_num_signature_outputs);
    ok &= resolve(rt.library, "LiteRtGetSignatureInputTensorByIndex",
                  &api.get_signature_input_tensor);
    ok &= resolve(rt.library, "LiteRtGetSignatureOutputTensorByIndex",
                  &api.get_signature_output_tensor);
    ok &= resolve(rt.library, "LiteRtGetRankedTensorType", &api.get_ranked_tensor_type);
    ok &= resolve(rt.library, "LiteRtCreateCompiledModel", &api.create_compiled_model);
    ok &= resolve(rt.library, "LiteRtDestroyCompiledModel", &api.destroy_compiled_model);
    ok &= resolve(rt.library, "LiteRtCompiledModelIsFullyAccelerated", &api.is_fully_accelerated);
    ok &= resolve(rt.library, "LiteRtSetCompiledModelCancellationFunction", &api.set_cancellation);
    ok &= resolve(rt.library, "LiteRtRunCompiledModel", &api.run_compiled_model);
    ok &= resolve(rt.library, "LiteRtGetCompiledModelInputBufferRequirements",
                  &api.get_input_buffer_requirements);
    ok &= resolve(rt.library, "LiteRtGetCompiledModelOutputBufferRequirements",
                  &api.get_output_buffer_requirements);
    ok &= resolve(rt.library, "LiteRtCreateManagedTensorBufferFromRequirements",
                  &api.create_managed_tensor_buffer_from_requirements);
    ok &= resolve(rt.library, "LiteRtLockTensorBuffer", &api.lock_tensor_buffer);
    ok &= resolve(rt.library, "LiteRtUnlockTensorBuffer", &api.unlock_tensor_buffer);
    ok &= resolve(rt.library, "LiteRtDestroyTensorBuffer", &api.destroy_tensor_buffer);
    ok &= resolve(rt.library, "LiteRtGetTensorBufferSize", &api.get_tensor_buffer_size);

    if (!ok) {
        const char *missing = api.firstMissing();
        setError("LiteRT runtime is missing symbols", missing != nullptr ? missing : "");
        return false;
    }
    // Optional symbol: translates status codes to names in diagnostics.
    if (void *symbol = dlsym(rt.library, "LiteRtGetStatusString"); symbol != nullptr) {
        api.get_status_string = reinterpret_cast<FnGetStatusString>(symbol);
    }
    return true;
}

/** 模型声明必须是连续的 FP32 NHWC [1, side, side, 3]。 */
bool isExpectedTensor(const RankedTensorType &type, int side) {
    const Layout &l = type.layout;
    return type.element_type == ELEMENT_FLOAT32 && l.rank == 4 && l.has_strides == 0 &&
           l.dimensions[0] == 1 && l.dimensions[1] == side && l.dimensions[2] == side &&
           l.dimensions[3] == 3;
}

/** 供诊断日志打印真实张量类型，例如 `f32[1,256,256,3] strides=0`。 */
std::string describeTensor(const RankedTensorType &type) {
    const Layout &l = type.layout;
    char buf[128];
    int pos = std::snprintf(buf, sizeof(buf), "%s[",
                       type.element_type == ELEMENT_FLOAT32 ? "f32" : "etype");
    if (pos < 0) pos = 0;
    for (uint32_t i = 0; i < l.rank && i < 8 && pos < static_cast<int>(sizeof(buf)) - 24; ++i) {
        pos += std::snprintf(buf + pos, sizeof(buf) - static_cast<size_t>(pos), "%s%d", i == 0 ? "" : ",",
                        l.dimensions[i]);
    }
    std::snprintf(buf + std::min(pos, static_cast<int>(sizeof(buf)) - 1),
             sizeof(buf) - static_cast<size_t>(std::min(pos, static_cast<int>(sizeof(buf)) - 1)),
             "] strides=%u",
             static_cast<unsigned>(l.has_strides));
    return std::string(buf);
}

/** 打印 nativeLibraryDir 里三个关键文件是否存在（权限不足/缺失一目了然）。 */
bool fileReadable(const std::string &dir, const char *name) {
    std::string path = dir;
    if (!path.empty() && path.back() != '/') path += '/';
    path += name;
    return access(path.c_str(), R_OK) == 0;
}

/** 注册给 LiteRT 的取消回调：单个 tile 推理内部也能被打断。 */
bool checkCancelled(void *) {
    return g_runtime.abort.load(std::memory_order_relaxed);
}

void releaseBuffers(Runtime &rt) {
    if (rt.output_buffer != nullptr) {
        rt.api.destroy_tensor_buffer(rt.output_buffer);
        rt.output_buffer = nullptr;
    }
    if (rt.input_buffer != nullptr) {
        rt.api.destroy_tensor_buffer(rt.input_buffer);
        rt.input_buffer = nullptr;
    }
}

/** 释放句柄（保留 dlopen 的库句柄，下次初始化省一次开销）。 */
void releaseHandles(Runtime &rt) {
    releaseBuffers(rt);
    if (rt.compiled != nullptr && rt.api.destroy_compiled_model != nullptr) {
        rt.api.destroy_compiled_model(rt.compiled);
        rt.compiled = nullptr;
    }
    if (rt.model != nullptr && rt.api.destroy_model != nullptr) {
        rt.api.destroy_model(rt.model);
        rt.model = nullptr;
    }
    if (rt.options != nullptr && rt.api.destroy_options != nullptr) {
        rt.api.destroy_options(rt.options);
        rt.options = nullptr;
    }
    if (rt.env != nullptr && rt.api.destroy_environment != nullptr) {
        rt.api.destroy_environment(rt.env);
        rt.env = nullptr;
    }
    rt.input_host.clear();
    rt.output_host.clear();
    rt.input_bytes = 0;
    rt.output_bytes = 0;
    rt.initialized = false;
    rt.npu_active = false;
    rt.fully_accelerated = false;
}

void shutdownLocked() {
    releaseHandles(g_runtime);
    if (g_runtime.library != nullptr) {
        dlclose(g_runtime.library);
        g_runtime.library = nullptr;
    }
    g_runtime.api = Api{};
}

inline uint8_t toByte(float value) {
    // Branchless clamp (NaN -> 0 via the first comparison): keeps the hot output-paste loop
    // vectorisable instead of branching per channel.
    float x = value;
    x = x > 0.0f ? x : 0.0f;
    x = x < 1.0f ? x : 1.0f;
    return static_cast<uint8_t>(x * 255.0f + 0.5f);
}

}  // namespace

bool initialize(const Config &config, std::string *error) {
    std::lock_guard<std::mutex> lock(g_mutex);
    shutdownLocked();
    g_runtime.abort.store(false);
    g_runtime.progress.store(0);
    g_runtime.timing = Timing{};
    g_last_inference_ms.store(-1);
    g_last_total_ms.store(-1);
    g_runtime.error.clear();
    g_runtime.error_detail.clear();

    Runtime &rt = g_runtime;

    const auto fail = [&](const char *message, const std::string &detail) {
        setError(message, detail);
        releaseHandles(rt);
        if (error != nullptr) *error = detail.empty() ? rt.error : (rt.error + ": " + detail);
        return false;
    };

    if (config.scale != 2 && config.scale != 3) {
        return fail("unsupported scale", std::to_string(config.scale));
    }
    if (config.model_path.empty() || config.cache_dir.empty() || config.library_dir.empty()) {
        return fail("initialize requires model_path / cache_dir / library_dir", std::string());
    }

    rt.scale = config.scale;
    rt.padding = config.padding > 0 ? config.padding : kDefaultPadding;
    rt.tile = kTileSize;
    rt.cpu_only = config.cpu_only;

    LOGI("init begin model=%s cache=%s libs=%s scale=%d padding=%d cpuOnly=%d",
         config.model_path.c_str(),
         config.cache_dir.c_str(),
         config.library_dir.c_str(),
         config.scale,
         rt.padding,
         rt.cpu_only ? 1 : 0);
    LOGI("runtime files: libLiteRt.so=dlopen plugin=%d dispatch=%d",
         fileReadable(config.library_dir, "libLiteRtCompilerPlugin_MediaTek.so") ? 1 : 0,
         fileReadable(config.library_dir, "libLiteRtDispatch_MediaTek.so") ? 1 : 0);

    if (!loadRuntime(rt)) {
        const std::string detail = rt.error_detail;
        if (error != nullptr) *error = detail.empty() ? rt.error : (rt.error + ": " + detail);
        return false;
    }

    // 1) 环境：目录选项是 NeuroPilot「编译器插件 / 调度器 / 编译缓存」的唯一入口；
    //    后两个是缓存上限 —— 编译产物由设备端生成，不设闸就会无界增长。
    const EnvOption env_options[5] = {
        {ENV_COMPILER_PLUGIN_LIBRARY_DIR, stringOption(config.library_dir.c_str())},
        {ENV_DISPATCH_LIBRARY_DIR, stringOption(config.library_dir.c_str())},
        {ENV_COMPILER_CACHE_DIR, stringOption(config.cache_dir.c_str())},
        {ENV_COMPILER_CACHE_MAX_TOTAL_SIZE, intOption(kCompilerCacheMaxBytes)},
        {ENV_COMPILER_CACHE_MAX_CONFIGS_PER_MODEL, intOption(kCompilerCacheMaxConfigsPerModel)},
    };
    LiteRtStatus status = rt.api.create_environment(5, env_options, &rt.env);
    if (status != STATUS_OK || rt.env == nullptr) {
        return fail("LiteRtCreateEnvironment failed", where("create_environment", status));
    }

    // 2) 选项：CPU 验证模式显式只要 CPU；其余请求 NPU。
    status = rt.api.create_options(&rt.options);
    if (status != STATUS_OK || rt.options == nullptr) {
        return fail("LiteRtCreateOptions failed", where("create_options", status));
    }
    const int32_t accelerators = rt.cpu_only ? ACCEL_CPU : ACCEL_NPU;
    status = rt.api.set_hw_accelerators(rt.options, accelerators);
    if (status != STATUS_OK) {
        return fail("LiteRtSetOptionsHardwareAccelerators failed",
                    where("set_hw_accelerators", status));
    }
    LOGI("environment/options ok; accel=%s", rt.cpu_only ? "CPU" : "NPU");

    // MediaTek NeuroPilot compile options (opaque options payload identifier "mediatek",
    // TOML-style lines parsed by litert_mediatek_options.cc):
    //   performance_mode: 3 = TurboBoost; optimization_hint bitmask 3 = LowLatency|DeepFusion.
    // Only scheduling/QoS hints (no math change); upstream PR #34 verified byte-identical
    // output with these on/off on Dimensity 9400+. Failure here is non-fatal (defaults used).
    // Gate by SoC generation: new-architecture NPUs / unknown SoCs keep vendor defaults (see
    // allowMtkCompileOptions()).
    const std::string soc = readSocModel();
    LOGI("soc model=%s", soc.empty() ? "unknown" : soc.c_str());
    const bool inject_mtk_options = !rt.cpu_only && allowMtkCompileOptions(soc);
    if (inject_mtk_options) {
        static constexpr char kMtkOptionsPayload[] =
            "performance_mode = 3\noptimization_hint = 3\n";
        auto *data = static_cast<char *>(std::malloc(sizeof(kMtkOptionsPayload)));
        if (data != nullptr) {
            std::memcpy(data, kMtkOptionsPayload, sizeof(kMtkOptionsPayload));
            LiteRtOpaqueOptions opaque = nullptr;
            status = rt.api.create_opaque_options(
                "mediatek", data, [](void *p) { std::free(p); }, &opaque);
            if (status == STATUS_OK && opaque != nullptr) {
                status = rt.api.add_opaque_options(rt.options, opaque);
                if (status == STATUS_OK) {
                    LOGI("mediatek compile options injected: performance_mode=3 optimization_hint=3");
                } else {
                    LOGW("LiteRtAddOpaqueOptions failed: %s; using default NPU scheduling",
                         where("add_opaque_options", status).c_str());
                    rt.api.destroy_opaque_options(opaque);
                }
            } else {
                LOGW("LiteRtCreateOpaqueOptions failed: %s; using default NPU scheduling",
                     where("create_opaque_options", status).c_str());
                std::free(data);
            }
        }
    } else if (!rt.cpu_only) {
        LOGI("mediatek compile options skipped (soc=%s new-arch/unknown); using NPU defaults",
             soc.empty() ? "unknown" : soc.c_str());
    }

    // 3) 模型：签名/输入输出类型直接从模型读取（不硬编码），再编译。
    status = rt.api.create_model_from_file(rt.env, config.model_path.c_str(), &rt.model);
    if (status != STATUS_OK || rt.model == nullptr) {
        return fail("LiteRtCreateModelFromFile failed", where("create_model_from_file", status));
    }

    LiteRtSignature signature = nullptr;
    LiteRtTensor in_tensor = nullptr;
    LiteRtTensor out_tensor = nullptr;
    LiteRtParamIndex input_count = 0;
    LiteRtParamIndex output_count = 0;
    status = rt.api.get_model_signature(rt.model, 0, &signature);
    if (status != STATUS_OK || signature == nullptr) {
        return fail("LiteRtGetModelSignature failed", where("get_model_signature", status));
    }
    status = rt.api.get_num_signature_inputs(signature, &input_count);
    if (status != STATUS_OK) {
        return fail("LiteRtGetNumSignatureInputs failed", where("get_num_signature_inputs", status));
    }
    status = rt.api.get_num_signature_outputs(signature, &output_count);
    if (status != STATUS_OK) {
        return fail("LiteRtGetNumSignatureOutputs failed", where("get_num_signature_outputs", status));
    }
    if (input_count != 1 || output_count != 1) {
        return fail("model must have exactly 1 input and 1 output",
                    "inputs=" + std::to_string(input_count) +
                        " outputs=" + std::to_string(output_count));
    }
    status = rt.api.get_signature_input_tensor(signature, 0, &in_tensor);
    if (status != STATUS_OK || in_tensor == nullptr) {
        return fail("LiteRtGetSignatureInputTensorByIndex failed",
                    where("get_signature_input_tensor", status));
    }
    status = rt.api.get_signature_output_tensor(signature, 0, &out_tensor);
    if (status != STATUS_OK || out_tensor == nullptr) {
        return fail("LiteRtGetSignatureOutputTensorByIndex failed",
                    where("get_signature_output_tensor", status));
    }
    RankedTensorType input_type{};
    RankedTensorType output_type{};
    status = rt.api.get_ranked_tensor_type(in_tensor, &input_type);
    if (status != STATUS_OK) {
        return fail("LiteRtGetRankedTensorType(input) failed",
                    where("get_ranked_tensor_type_input", status));
    }
    status = rt.api.get_ranked_tensor_type(out_tensor, &output_type);
    if (status != STATUS_OK) {
        return fail("LiteRtGetRankedTensorType(output) failed",
                    where("get_ranked_tensor_type_output", status));
    }
    const int out_hw = rt.tile * rt.scale;
    LOGI("model io: input=%s output=%s",
         describeTensor(input_type).c_str(),
         describeTensor(output_type).c_str());
    if (!isExpectedTensor(input_type, rt.tile)) {
        return fail("model input tensor is not contiguous FP32 NHWC [1,256,256,3]",
                    describeTensor(input_type));
    }
    if (!isExpectedTensor(output_type, out_hw)) {
        return fail("model output tensor does not match the tile scale",
                    describeTensor(output_type) + " expected [1," + std::to_string(out_hw) + "," +
                        std::to_string(out_hw) + ",3]");
    }

    LOGI("compile begin (first MTK NPU compile can take seconds)");
    const auto compile_start = Clock::now();
    status = rt.api.create_compiled_model(rt.env, rt.model, rt.options, &rt.compiled);
    if (status != STATUS_OK || rt.compiled == nullptr) {
        return fail("LiteRtCreateCompiledModel failed", where("create_compiled_model", status));
    }
    const int64_t compile_ms = elapsedMs(compile_start);
    LOGI("compile end ok compileMs=%lld", static_cast<long long>(compile_ms));

    // 4) 全量委托校验：NPU 模式必须全量，否则按失败处理（绝不把 CPU 回退冒充 NPU）。
    bool fully = false;
    if (rt.api.is_fully_accelerated(rt.compiled, &fully) == STATUS_OK) {
        rt.fully_accelerated = fully;
    }
    if (!rt.cpu_only && !rt.fully_accelerated) {
        return fail("model is not fully delegated to NPU", std::string());
    }
    rt.npu_active = !rt.cpu_only && rt.fully_accelerated;

    // 5) 取消回调 —— 单个 tile 内部的长时间推理也能被打断。
    rt.api.set_cancellation(rt.compiled, nullptr, &checkCancelled);

    // 6) 张量缓冲：按 compiled model 的 buffer requirements 创建（与 LiteRT/MTK
    //    dispatch 的要求一致）。之前硬编码 BUFFER_HOST_MEMORY 是移植时与上游的差异，
    //    在真正执行 NPU 时可能不满足 dispatch 的 buffer 类型/对齐约束。
    LiteRtTensorBufferRequirements in_requirements = nullptr;
    LiteRtTensorBufferRequirements out_requirements = nullptr;
    status = rt.api.get_input_buffer_requirements(rt.compiled, 0, 0, &in_requirements);
    if (status != STATUS_OK || in_requirements == nullptr) {
        return fail("get input buffer requirements failed",
                    where("get_input_buffer_requirements", status));
    }
    status = rt.api.get_output_buffer_requirements(rt.compiled, 0, 0, &out_requirements);
    if (status != STATUS_OK || out_requirements == nullptr) {
        return fail("get output buffer requirements failed",
                    where("get_output_buffer_requirements", status));
    }
    rt.input_bytes = static_cast<size_t>(rt.tile) * rt.tile * 3 * sizeof(float);
    rt.output_bytes = static_cast<size_t>(out_hw) * out_hw * 3 * sizeof(float);

    status = rt.api.create_managed_tensor_buffer_from_requirements(
        rt.env, &input_type, in_requirements, &rt.input_buffer);
    if (status != STATUS_OK || rt.input_buffer == nullptr) {
        return fail("create input tensor buffer failed",
                    where("create_managed_tensor_buffer_from_requirements", status));
    }
    status = rt.api.create_managed_tensor_buffer_from_requirements(
        rt.env, &output_type, out_requirements, &rt.output_buffer);
    if (status != STATUS_OK || rt.output_buffer == nullptr) {
        return fail("create output tensor buffer failed",
                    where("create_managed_tensor_buffer_from_requirements", status));
    }
    LOGI("buffers created from requirements");

    rt.input_host.assign(rt.input_bytes / sizeof(float), 0.0f);
    rt.output_host.assign(rt.output_bytes / sizeof(float), 0.0f);
    rt.initialized = true;

    LOGI("Ready: npu=%d fully=%d scale=%d padding=%d compileMs=%lld cache=%s",
         rt.npu_active ? 1 : 0,
         rt.fully_accelerated ? 1 : 0,
         rt.scale,
         rt.padding,
         static_cast<long long>(compile_ms),
         config.cache_dir.c_str());
    if (error != nullptr) error->clear();
    return true;
}

bool is_initialized() {
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_runtime.initialized;
}

bool is_npu_active() {
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_runtime.npu_active;
}

int tile_size() {
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_runtime.tile;
}

int scale_value() {
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_runtime.scale;
}

void request_abort() {
    g_runtime.abort.store(true, std::memory_order_relaxed);
}

void clear_abort() {
    g_runtime.abort.store(false, std::memory_order_relaxed);
}

int progress() {
    return g_runtime.progress.load(std::memory_order_relaxed);
}

Timing last_timing() {
    // Lock-free: never block the finished page's Kotlin thread behind another inference.
    Timing t;
    t.inference_ms = g_last_inference_ms.load(std::memory_order_relaxed);
    t.total_ms = g_last_total_ms.load(std::memory_order_relaxed);
    return t;
}

const char *last_error() {
    return g_runtime.error.c_str();
}

const char *last_error_detail() {
    return g_runtime.error_detail.c_str();
}

bool process(const uint8_t *rgba, int width, int height, std::vector<uint8_t> *out, int *out_width,
             int *out_height, std::string *error, Timing *out_timing) {
    if (out_timing != nullptr) {
        out_timing->inference_ms = -1;
        out_timing->total_ms = -1;
    }
    std::lock_guard<std::mutex> lock(g_mutex);
    Runtime &rt = g_runtime;
    if (!rt.initialized) {
        setError("backend not initialized");
        if (error != nullptr) *error = rt.error;
        return false;
    }
    if (rgba == nullptr || width <= 0 || height <= 0 || out == nullptr) {
        setError("invalid input image");
        if (error != nullptr) *error = rt.error;
        return false;
    }

    const int scale = rt.scale;
    const int pad = rt.padding;
    const int tile = rt.tile;
    const int stride = tile - 2 * pad;  // 每块真正推进的输入像素数（中央有效区）
    if (stride <= 0) {
        setError("padding too large for tile", std::to_string(pad));
        if (error != nullptr) *error = rt.error + ": " + rt.error_detail;
        return false;
    }

    const int out_w = width * scale;
    const int out_h = height * scale;
    out->assign(static_cast<size_t>(out_w) * out_h * 4, 255);

    const int tiles_x = (width + stride - 1) / stride;
    const int tiles_y = (height + stride - 1) / stride;
    const int total_tiles = tiles_x * tiles_y;

    rt.abort.store(false, std::memory_order_relaxed);
    rt.progress.store(0, std::memory_order_relaxed);
    const auto page_start = Clock::now();
    int64_t inference_ms = 0;
    int done = 0;

    float *input_host = rt.input_host.data();
    const int out_hw = tile * scale;

    for (int ty = 0; ty < tiles_y; ++ty) {
        for (int tx = 0; tx < tiles_x; ++tx) {
            if (rt.abort.load(std::memory_order_relaxed)) {
                setError("aborted");
                if (error != nullptr) *error = rt.error;
                return false;
            }
            const int ox = tx * stride;
            const int oy = ty * stride;

            // 1) 灌入 tile×tile 窗口：左上角 = (ox-pad, oy-pad)，越界按边缘复制。
            //    x 方向的源偏移/夹取按列预计算一次（每行复用），内层循环去掉 clamp。
            int sx_map[kTileSize];
            for (int x = 0; x < tile; ++x) {
                const int sx = std::clamp(ox - pad + x, 0, width - 1);
                sx_map[x] = sx * 4;
            }
            static constexpr float kInv255 = 1.0f / 255.0f;
            for (int y = 0; y < tile; ++y) {
                const int sy = std::clamp(oy - pad + y, 0, height - 1);
                const uint8_t *src_row = rgba + static_cast<size_t>(sy) * width * 4;
                float *dst_row = input_host + static_cast<size_t>(y) * tile * 3;
                for (int x = 0; x < tile; ++x) {
                    const uint8_t *px = src_row + sx_map[x];
                    float *dst = dst_row + static_cast<size_t>(x) * 3;
                    dst[0] = px[0] * kInv255;
                    dst[1] = px[1] * kInv255;
                    dst[2] = px[2] * kInv255;
                }
            }

            // 2) 上传
            void *host = nullptr;
            LiteRtStatus status = rt.api.lock_tensor_buffer(rt.input_buffer, &host, LOCK_WRITE);
            if (status != STATUS_OK || host == nullptr) {
                setError("lock input buffer failed", where("lock_tensor_buffer", status));
                if (error != nullptr) *error = rt.error + ": " + rt.error_detail;
                return false;
            }
            std::memcpy(host, input_host, rt.input_bytes);
            status = rt.api.unlock_tensor_buffer(rt.input_buffer);
            if (status != STATUS_OK) {
                setError("unlock input buffer failed", where("unlock_tensor_buffer", status));
                if (error != nullptr) *error = rt.error + ": " + rt.error_detail;
                return false;
            }

            // 3) 推理
            LiteRtTensorBuffer inputs[1] = {rt.input_buffer};
            LiteRtTensorBuffer outputs[1] = {rt.output_buffer};
            const auto run_start = Clock::now();
            status = rt.api.run_compiled_model(rt.compiled, 0, 1, inputs, 1, outputs);
            inference_ms += elapsedMs(run_start);
            if (status != STATUS_OK) {
                setError("LiteRtRunCompiledModel failed", where("run_compiled_model", status));
                if (error != nullptr) *error = rt.error + ": " + rt.error_detail;
                return false;
            }

            // 4) 下载并只取中央有效区拼回输出（halo 丢弃，避免拼缝）。
            status = rt.api.lock_tensor_buffer(rt.output_buffer, &host, LOCK_READ);
            if (status != STATUS_OK || host == nullptr) {
                setError("lock output buffer failed", where("lock_tensor_buffer", status));
                if (error != nullptr) *error = rt.error + ": " + rt.error_detail;
                return false;
            }
            const float *out_floats = static_cast<const float *>(host);
            const int valid = stride * scale;
            const int origin = pad * scale;
            const int dst_x0 = ox * scale;
            const int dst_y0 = oy * scale;
            const int valid_w = std::min(valid, out_w - dst_x0);
            const int valid_h = std::min(valid, out_h - dst_y0);
            for (int dy = 0; dy < valid_h; ++dy) {
                const float *src_row =
                    out_floats + (static_cast<size_t>(origin + dy) * out_hw + origin) * 3;
                uint8_t *dst_row =
                    out->data() + (static_cast<size_t>(dst_y0 + dy) * out_w + dst_x0) * 4;
                for (int dx = 0; dx < valid_w; ++dx) {
                    const float *p = src_row + static_cast<size_t>(dx) * 3;
                    uint8_t *q = dst_row + static_cast<size_t>(dx) * 4;
                    q[0] = toByte(p[0]);
                    q[1] = toByte(p[1]);
                    q[2] = toByte(p[2]);
                    q[3] = 255;
                }
            }
            status = rt.api.unlock_tensor_buffer(rt.output_buffer);
            if (status != STATUS_OK) {
                setError("unlock output buffer failed", where("unlock_tensor_buffer", status));
                if (error != nullptr) *error = rt.error + ": " + rt.error_detail;
                return false;
            }

            ++done;
            rt.progress.store(done * 100 / total_tiles, std::memory_order_relaxed);
        }
    }

    rt.timing.inference_ms = inference_ms;
    rt.timing.total_ms = elapsedMs(page_start);
    g_last_inference_ms.store(inference_ms, std::memory_order_relaxed);
    g_last_total_ms.store(rt.timing.total_ms, std::memory_order_relaxed);
    if (out_timing != nullptr) *out_timing = rt.timing;
    rt.progress.store(100, std::memory_order_relaxed);
    if (out_width != nullptr) *out_width = out_w;
    if (out_height != nullptr) *out_height = out_h;
    LOGI("process done: %dx%d -> %dx%d tiles=%d inferenceMs=%lld totalMs=%lld",
         width,
         height,
         out_w,
         out_h,
         total_tiles,
         static_cast<long long>(inference_ms),
         static_cast<long long>(rt.timing.total_ms));
    if (error != nullptr) error->clear();
    return true;
}

void shutdown() {
    std::lock_guard<std::mutex> lock(g_mutex);
    shutdownLocked();
    LOGI("shutdown");
}

std::string diag_logs() {
    std::lock_guard<std::mutex> lock(g_ring_log_mutex);
    std::string out;
    char prefix[64];
    for (const auto &entry : g_ring_log) {
        std::snprintf(prefix,
                 sizeof(prefix),
                 "%lld|%c|%s|",
                 static_cast<long long>(entry.wall_ms),
                 entry.level,
                 kTag);
        out += prefix;
        out += entry.message;
        out += '\n';
    }
    return out;
}

}  // namespace litert_backend

namespace litert_api {

const char *Api::firstMissing() const {
    if (create_environment == nullptr) return "LiteRtCreateEnvironment";
    if (destroy_environment == nullptr) return "LiteRtDestroyEnvironment";
    if (create_options == nullptr) return "LiteRtCreateOptions";
    if (destroy_options == nullptr) return "LiteRtDestroyOptions";
    if (set_hw_accelerators == nullptr) return "LiteRtSetOptionsHardwareAccelerators";
    if (create_opaque_options == nullptr) return "LiteRtCreateOpaqueOptions";
    if (destroy_opaque_options == nullptr) return "LiteRtDestroyOpaqueOptions";
    if (add_opaque_options == nullptr) return "LiteRtAddOpaqueOptions";
    if (create_model_from_file == nullptr) return "LiteRtCreateModelFromFile";
    if (destroy_model == nullptr) return "LiteRtDestroyModel";
    if (get_model_signature == nullptr) return "LiteRtGetModelSignature";
    if (get_num_signature_inputs == nullptr) return "LiteRtGetNumSignatureInputs";
    if (get_num_signature_outputs == nullptr) return "LiteRtGetNumSignatureOutputs";
    if (get_signature_input_tensor == nullptr) return "LiteRtGetSignatureInputTensorByIndex";
    if (get_signature_output_tensor == nullptr) return "LiteRtGetSignatureOutputTensorByIndex";
    if (get_ranked_tensor_type == nullptr) return "LiteRtGetRankedTensorType";
    if (create_compiled_model == nullptr) return "LiteRtCreateCompiledModel";
    if (destroy_compiled_model == nullptr) return "LiteRtDestroyCompiledModel";
    if (is_fully_accelerated == nullptr) return "LiteRtCompiledModelIsFullyAccelerated";
    if (set_cancellation == nullptr) return "LiteRtSetCompiledModelCancellationFunction";
    if (run_compiled_model == nullptr) return "LiteRtRunCompiledModel";
    if (get_input_buffer_requirements == nullptr) {
        return "LiteRtGetCompiledModelInputBufferRequirements";
    }
    if (get_output_buffer_requirements == nullptr) {
        return "LiteRtGetCompiledModelOutputBufferRequirements";
    }
    if (create_managed_tensor_buffer_from_requirements == nullptr) {
        return "LiteRtCreateManagedTensorBufferFromRequirements";
    }
    if (lock_tensor_buffer == nullptr) return "LiteRtLockTensorBuffer";
    if (unlock_tensor_buffer == nullptr) return "LiteRtUnlockTensorBuffer";
    if (destroy_tensor_buffer == nullptr) return "LiteRtDestroyTensorBuffer";
    if (get_tensor_buffer_size == nullptr) return "LiteRtGetTensorBufferSize";
    return nullptr;
}

}  // namespace litert_api
