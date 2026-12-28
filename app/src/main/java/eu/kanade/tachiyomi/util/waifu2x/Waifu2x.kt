package eu.kanade.tachiyomi.util.waifu2x

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import eu.kanade.tachiyomi.diagnostic.DiagLog
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Komiho: ncnn + Vulkan AI upscaler.
 *
 * Ported from HaoweiLi97/mihon_img_upscale and trimmed to the Vulkan backend (no
 * Qualcomm NPU, no Anime4K, no depth estimation). The native side lives in
 * `libwaifu2x-jni.so` (`app/src/main/cpp/waifu2x{,_jni}.cpp`) and is only built for
 * ABIs whose ncnn SDK is present under `third_party/`.
 *
 * Models come from [UpscaleModelSpec]: scale and tile padding are per-model properties, and
 * the native engine is rebuilt whenever the selected model differs from the running one.
 * Unlike the CPU resamplers there is still no free-form scale factor — the scale is baked
 * into the network itself.
 */
object Waifu2x {

    /**
     * Komiho: 单次推理的耗时拆分，用调用方传入的持有对象回传（不用共享字段，避免并发串号）。
     *
     * `process()` 里其实是**两次**拿 `g_lock`：
     * - [waitMs]：第一次（`nativeClearAbortProcessing()` 要拿锁）—— 等**别人**推理跑完的排队时间；
     * - `nativeProcess` 内部**再拿一次**，那段排队被并进了 [procMs]。
     *
     * ⇒ 单看 [waitMs] **不足以**剔除排队：实测某页 `wait=2413ms`、`procMs=4913ms`，而原生自报
     * 本次只跑了 2449ms —— 多出来的 2464ms 就是第二次排队。所以引入 [nativeInferenceMs]
     * （原生在每次运行结束时登记），由 [totalWaitMs] 把两段等锁一起算出来。
     *
     * 「显示增强状态」角标要的是「从 0 开始解码 + 增强的实际消耗」，必须把**两段**等锁都剔除，
     * 否则并发时一页会被显示成 4–9 秒（实测 `wait` 可到 4.4s / 9.7s）。
     */
    class Timing {
        @Volatile var waitMs = -1L
        @Volatile var procMs = -1L

        /** 原生自报的**纯推理**耗时；-1 = 未知（失败 / 被抢占 / 没拿到）。 */
        @Volatile var nativeInferenceMs = -1L

        /**
         * Komiho (2026-10-16): **可见页重试时白扔掉的墙钟**（ms，被抢占那几次尝试的总耗时，含它们
         * 自己的等锁）。由调用方（`MihonSyEnhancer.enhanceWithGpu`）累加 —— 那次推理产出的图根本
         * 没被用上，纯属重试代价。
         *
         * 为什么算进「要剔除的时间」：角标口径是「最终这张图从 0 解码 + 增强的实际消耗」。
         * 不剔的话，罕见情况下（连撞两次抢占）角标会凭空多出 0.5~1s。
         */
        @Volatile var retryLossMs = 0L

        /** 需要从「总流程」里剔除的等锁总时长（两段之和 + 重试损失）；拿不到拆分的部分按 0 计。 */
        fun totalWaitMs(): Long {
            if (waitMs < 0) return retryLossMs
            val secondWait = if (nativeInferenceMs > 0 && procMs > nativeInferenceMs) {
                procMs - nativeInferenceMs
            } else {
                0L
            }
            return waitMs + secondWait + retryLossMs
        }
    }

    /**
     * ncnn precision mode。**0 = FP16**（见 `waifu2x.cpp:191`：`case 0` 与 `default` 同一分支，
     * 置 fp16 packed/storage/arithmetic；`waifu2x.h:48` 亦注明 `0 = fp16`）。
     * 1 = FP32、2 = INT8、3 = BF16 —— 与上游 `realCuganPrecision()` 的
     * 0:FP16 / 1:FP32 / 2:INT8 / 3:BF16 编号一致。
     *
     * 这里固定用 0（FP16），不暴露成设置项：
     *  - 最终输出只有 8 bit/通道，中间多几位精度肉眼看不见，FP32 反而慢约一倍、内存翻倍；
     *  - INT8 需要自行量化模型（本项目只有原始 fp32 权重，缺 scale/zero-point，硬跑会出错值），
     *    且超分是回归任务，量化误差会直接变成色带与噪点；
     *  - **只有 0/1 能启用 fused 快路径**：`waifu2x.cpp:208-211` 的 `gpu_pipeline_available`
     *    要求 `precision_mode == 1 || (precision_mode == 0 && support_fp16_storage())`，
     *    选 INT8/BF16 会掉回慢的 Staged 路径。
     * 日志实证（Adreno 750）：`Precision=0 FP16 arithmetic requested=1 supported=1 enabled=1`，
     * 且 `Embedded fused pipeline create: precision=fp16`。
     */
    private const val PRECISION = 0

    /**
     * fp16 arithmetic (accumulators in fp16, on top of fp16 storage).
     *
     * `waifu2x.cpp` gates this on `vkdev->info.support_fp16_arithmetic()`, so devices that do
     * not support it silently keep fp32 arithmetic — safe to request unconditionally.
     * Verified supported on the Adreno 750 (log: `FP16 arithmetic ... supported=1`).
     */
    private const val FP16_ARITHMETIC = true

    /** 引擎初始化与单次推理的原生边界 breadcrumb tag（进 DiagLog 落盘缓冲与 logcat）。 */
    private const val TAG_ENGINE = "Waifu2xEngine"

    /**
     * Bump when the bundled model assets change so existing installs re-extract.
     *
     * 2026-09-17 v2: QNN contexts moved from a single v81 target to a per-arch set
     * (v75 + v79), and the cached file name changed with them. Without a bump, an install
     * that had already extracted `*.v81.bin` would keep that stale file and the new finger
     * print would never be honoured.
     *
     * 2026-09-19 v3: the (then-bundled) Universal-Fast V2 contexts were recompiled —
     * same *file names*, different bytes (NHWC-wrapped so the graph I/O matches this code's
     * contract). Note that an app **update does not clear `cacheDir`** on AOSP, so a plain
     * reinstall would otherwise keep serving the old file: during debugging two different
     * builds reported the exact same loader error because of this.
     *
     * 2026-09-19 v4: **re-extracts everything to flush corrupted copies.** The extraction used
     * to write straight into the destination file, and [initQnnEngine] is reached from several
     * prewarm threads at once, so two of them could interleave writes into the same context and
     * leave a *corrupt but non-empty* file behind. The reuse test (`exists()` + non-zero length
     * + matching marker) accepted it, so the bad bytes were served forever — on a v79 device
     * this showed up as `QNN context tensor layout is not square NHWC with an integer scale`
     * (the graph name parsed fine, the tensors were garbage). **Clearing the app cache made the
     * same model report `NPU OK`**, which is what pinned it on the cached copy rather than on
     * the context itself. Extraction is now atomic (see [extractAsset]), so this bump is the
     * one-time cleanup for installs that already hold a corrupted file.
     *
     * 2026-09-19 v5: NPU contexts moved out of the host APK into plugin model packages
     * (see [NpuModelPluginScanner]). Bumping flushes the stale host-extracted context files
     * under `cacheDir/qnn-contexts/` on upgrade; plugin models re-extract from their
     * owning APK on first use. (GPU model assets are unchanged, so this only costs one
     * harmless re-extraction pass.)
     */
    private const val MODEL_CACHE_VERSION = "8"

    /**
     * Komiho: picks the context asset for [model] on a device whose on-chip HTP is [arch].
     *
     * Each plugin model ships one context per generation ([UpscaleModelSpec.qnnArches]) because
     * QNN context binaries are **not** Flexible Context Binaries — byte-level comparison of
     * the v75/v79/v81 builds of one model shows 85–94% differing bytes and different file
     * lengths, so a context only loads on the generation it was compiled for.
     *
     * A device whose arch a family does not cover returns null; [ensureEngine] then logs the
     * mismatch and falls back to Vulkan rather than handing the engine a file that cannot
     * load. This is intentionally a *runtime* lookup: the choice is made from the probed
     * hardware, not a build-time constant.
     */
    fun contextAssetFor(model: UpscaleModelSpec, arch: Int): String? {
        if (arch <= 0) return null
        if (arch !in model.qnnArches) return null
        return model.stem + ".v" + arch + ".bin"
    }

    /**
     * Komiho: AI tile edge (px) 兜底值，与「阅读设置 → AI tile」偏好的默认保持一致
     * （2026-10-01 由 128 上调到 192；依据与实测数据见 ReaderPreferences.aiTileSize 的 KDoc：
     * 单页耗时正比于加了 padding 的总像素数，128 在实测的两类页面上都是最差档）。
     *
     * Each tile allocates `(tilesize + 2*prepadding)` input and `tilesize * scale` output,
     * so the GPU working set grows with the square of this value.
     */
    private const val DEFAULT_TILE_SIZE = 192

    /**
     * 256 is the ceiling the bundled `prepadding = 18` is documented safe for
     * (`waifu2x.cpp:151`); below 64 the per-tile overhead starts to dominate.
     */
    private const val MIN_TILE_SIZE = 64
    private const val MAX_TILE_SIZE = 256

    /**
     * `tile_sleep_ms` — inter-tile sleep for thermal throttling, 0 = full speed.
     * Kept at the engine default (`waifu2x.h:44`); forwarded only because
     * `nativeUpdatePerformanceConfig` sets both fields in one call.
     */
    private const val TILE_SLEEP_MS = 0

    @Volatile
    private var libraryLoaded = false

    @Volatile
    private var isInitialized = false

    /** Tile size the caller asked for; applied on the next [process] call. */
    @Volatile
    private var requestedTileSize = DEFAULT_TILE_SIZE

    /** Tile size currently pushed to the native engine; -1 = not yet applied. */
    @Volatile
    private var appliedTileSize = -1

    /** Model the caller asked for; the engine is (re)built for it on the next [process]. */
    @Volatile
    private var requestedModel: UpscaleModelSpec = AiUpscaleModel.Default

    /** Model the running native engine was built for; null = no engine yet. */
    @Volatile
    private var activeModel: UpscaleModelSpec? = null

    /**
     * MTK LiteRT 编译挂死标记。LiteRT 2.3.0 JIT 的编译期取消不存在，一旦某模型编译阻塞超过
     * [LITE_RT_INIT_TIMEOUT_MS]，native 编译线程会持有 backend mutex 卡住；此后本进程内
     * 绝不再调用任何 LiteRT 接口（包括 shutdown），直接回落 Vulkan。
     */
    @Volatile
    private var liteRtHung = false

    /** How long a single LiteRT compile may block before we give up and fall back to Vulkan. */
    private const val LITE_RT_INIT_TIMEOUT_MS = 180_000L

    init {
        libraryLoaded = try {
            System.loadLibrary("waifu2x-jni")
            true
        } catch (e: UnsatisfiedLinkError) {
            // No GPU build for this ABI (only arm64-v8a ships the ncnn SDK for now).
            logcat(LogPriority.WARN, e) { "Waifu2x: native library unavailable" }
            false
        }
    }

    /** False when this ABI has no GPU build — callers should fall back to the CPU resamplers. */
    val isSupported: Boolean get() = libraryLoaded

    /**
     * Komiho: sets the AI tile edge (px) for subsequent inferences, clamped to 64..256.
     *
     * The value is applied lazily on the next [process] call rather than here — the native
     * engine only exists after [init], so pushing it eagerly would be a no-op on a cold
     * start. Forwarding is guarded by a change check because the native side takes the
     * engine lock.
     */
    fun setTileSize(size: Int) {
        requestedTileSize = size.coerceIn(MIN_TILE_SIZE, MAX_TILE_SIZE)
    }

    /**
     * Komiho: selects the AI model ([UpscaleModelSpec]) for subsequent inferences.
     *
     * Applied lazily on the next [process] call. Switching models is expensive — the native
     * engine is torn down and re-initialised (model load + Vulkan pipeline creation) — so
     * this only records the intent; [ensureEngine] compares it against the running model and
     * short-circuits when they match, keeping the hot path free of extra work.
     *
     * Note for the cross-HTP experiment: a QNN model is **never blacklisted** on failure, so
     * every attempt still probes the real device. [lastFailedQnnModel] exists only for
     * observability, letting the diagnostics distinguish "NPU actually ran" from
     * "NPU was selected but the context did not load".
     */
    fun setModel(model: UpscaleModelSpec) {
        requestedModel = model
    }

    /**
     * 预热 LiteRT（MTK）模型 —— 选中模型时立刻编译，避免用户第一页干等。
     *
     * 编译产物落设备 compiler-cache，引擎常驻后阅读器首次 [process] 直接复用。
     * 必须在 IO 线程调用；返回 true 表示该模型确实编译成功并已激活（不是回落到了 Vulkan）。
     */
    fun warmUp(context: Context, model: UpscaleModelSpec): Boolean {
        if (!libraryLoaded) return false
        if (model.backend != UpscaleModelSpec.Backend.LITERT_NPU) return false
        setModel(model)
        val ok = ensureEngine(context)
        return ok && activeModel?.id == model.id
    }

    /**
     * Last QNN model whose context failed to initialise on this device, or null if the most
     * recent attempt succeeded. Diagnostic only — nothing consults it to change behaviour.
     */
    @Volatile
    var lastFailedQnnModel: UpscaleModelSpec? = null
        private set

    /**
     * The engine that actually produced the most recent successful inference.
     *
     * Komiho (2026-09-17): the reader badge used to report success/failure only, so a
     * **silent fallback** looked identical to a real NPU run — the v81-on-v75 experiment was
     * misread as "NPU works" for exactly that reason. The badge now reports the engine that
     * genuinely ran, which is derived here from the live engine state rather than from what
     * the user selected.
     *
     * [EngineKind.QNN_HTP] is reported only when the QNN engine is the one currently loaded
     * ([activeModel] has the QNN backend); if init failed, [ensureEngine] has already swapped
     * [requestedModel] to [AiUpscaleModel.Default], so the next successful run reports
     * [EngineKind.NCNN_VULKAN] instead.
     */
    enum class EngineKind { NONE, NCNN_VULKAN, QNN_HTP, LITERT_NPU }

    /** Engine that ran the last successful [process] call; [EngineKind.NONE] if none yet. */
    @Volatile
    var lastEngine: EngineKind = EngineKind.NONE
        private set

    /**
     * Komiho (2026-09-19): engine recorded **per page index**, because the reader badge is
     * drawn per page while [lastEngine] is one global slot.
     *
     * Why the global slot alone was wrong: enhancements run concurrently for neighbouring
     * pages (background prewarm + the page on screen), and the old CPU-fallback marker used to clear
     * the global value for *any* page that produced no result — including pages whose
     * inference the pager deliberately aborted when the user swiped. The next badge to be
     * drawn then read `NONE` and printed `CPU OK` on a page that had in fact run on the NPU.
     *
     * Never evicted: the key space is the current chapter's page count, so it stays tiny and
     * is simply overwritten when another chapter is opened.
     */
    private val engineByPage = java.util.concurrent.ConcurrentHashMap<Int, EngineKind>()

    /**
     * Komiho: engine that produced the image for [pageIndex].
     *
     * Falls back to the global [lastEngine] when this page has no record yet and for callers
     * that have no page number (prepared-cache reuse), so the badge never goes blank.
     */
    fun engineFor(pageIndex: Int): EngineKind =
        if (pageIndex >= 0) engineByPage[pageIndex] ?: lastEngine else lastEngine

    // Komiho (2026-10-25): `markCpuFallback` 已删除。
    // GPU / NPU 档不再有 CPU Lanczos 兜底 —— 引擎没结果就保持原图并登记「可重试」
    // （见 `MihonSyEnhancer` 与 `EnhanceTimings.markInterrupted`）。角标按
    // [EngineKind.NONE] 显示 SKIP，不再冒充 CPU 完成。CPU 重采样档（mode 2/3）的角标
    // 由 `ReaderPageImageView` 直接按档位显示 CPU OK，与本方法无关。

    /**
     * Komiho (2026-10-01): 当前可见页的页号（-1 = 未知）。阅读器**准备可见页**时写入 ——
     * pager 见 `PagerViewer.onPrepareStart`，条漫在 `WebtoonViewer.onScrolled` 里按视口中线
     * 所在页写（条漫原先从不写，闸门对它曾完全失效）。
     *
     * 三个消费方：[prioritizeEnhancement]（可见页永不排在预取之后）、[abortProcessing] 的守卫
     * （不打断可见页的推理）、以及 `MihonSyEnhancer` 的可见页重试 —— 后两者是 2026-10-16 为
     * issue #8 加的，所以「值过期」不再是「没有副作用」：
     *
     * ⚠️ 它是**章内页号**（`ReaderPage.index`），跨章会与新章的页号数值重复。因此：
     * - 阅读器销毁 / 切换阅读模式时由 `PagerViewer.destroy()` 复位为 -1；
     * - 引擎释放时由 [destroy] 复位为 -1；
     * - 章内换章**没有**复位点（换章不销毁 viewer），残留值最坏的后果是「少打断一次」或
     *   「让一张预取页多等一次有界重试」——方向安全，故不为此引入跨章判断。
     * - 条漫侧（`WebtoonViewer.onScrolled`）也写它，但 webtoon 没有 abort 调用点，所以那边
     *   只会影响优先级判定与可见页重试。
     */
    @Volatile
    var visiblePageIndex: Int = -1

    /**
     * Komiho: 「准可见页」—— 条漫跨章预载的目标页（下一章第一页），-1 = 无。
     *
     * 为什么需要：`LinearLayoutManager` 正向逐项布局 ⇒ 目标页在同批预载里**最后**入队，而刚落进
     * 预载区的中间页会先占住原生推理锁，「提前几屏 bind」换来的提前量就被它们吃光。这里把它按
     * 可见页处理（见 [prioritizeEnhancement]）：跳过排队，并让其它预取等它跑完再进。
     *
     * 与 [visiblePageIndex] 同一套语义：只服务优先级判定，页号是**章内序号**，跨章撞号最多让某个
     * 预取多插一次队，无副作用。由 `WebtoonViewer` 在跨章预载窗口开/关、目标渲染完成时登记或撤销。
     */
    @Volatile
    var urgentPageIndex: Int = -1

    /**
     * Komiho (2026-10-01): 可见页优先闸门。
     *
     * 要解决的问题：进阅读器时 pager 窗口的 3 页会同时发起增强，而原生 `g_lock` 覆盖整次推理
     * ⇒ 谁先到谁先跑。实测进入后 3 页串行 9.9 秒，可见页排在队尾（10.7 秒才出图）。
     * `abortProcessing` 只能打断**正在跑**的那次，对「已发起、还在等锁」的无效。
     *
     * 规则：可见页**永不等待**（直接进）；预取在「有可见页正在跑」时等待，等它跑完再进。
     * 因此最坏情况只是「预取被顺延」，不可能死锁 —— 可见页不受任何人阻塞，而预取等待的那个
     * 计数只由可见页自己的 finally 递减。
     *
     * Komiho: 加入 [urgentPageIndex]（条漫跨章预载目标页）后变成**三档**，见 [Priority]：
     * 准可见只插在预取之前，**绝不抢正在看的可见页**（否则等于削弱「可见页优先」这条保证）。
     * 等待关系依旧无环（可见页不等任何人）⇒ 仍然不可能死锁。
     *
     * 包住的只有「进原生锁 → 推理 → 释放」这一段，[Timing] 的 wait/proc 口径不变。
     */
    private val gateLock = Object()
    private var visibleInFlight = 0
    private var urgentInFlight = 0

    /**
     * Komiho: 闸门档位。数值越大优先级越高，只影响「谁能先抢到原生推理锁」。
     *
     * - [VISIBLE]：用户正在看的那页（`visiblePageIndex`）—— 永不等待，且不受准可见页阻塞。
     * - [URGENT]：条漫跨章预载目标页（[urgentPageIndex]）—— 只等可见页，插在预取之前。
     * - [PREFETCH]：其余预取 —— 等可见页与准可见页都跑完才进。
     */
    private enum class Priority { PREFETCH, URGENT, VISIBLE }

    private fun <T> prioritizeEnhancement(priority: Priority, block: () -> T): T {
        // 先按优先级排队（可见页这一档直接跳过，是本闸门不会死锁的依据）。
        if (priority != Priority.VISIBLE) {
            synchronized(gateLock) {
                while (visibleInFlight > 0 || (priority == Priority.PREFETCH && urgentInFlight > 0)) {
                    try {
                        gateLock.wait()
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
        // 登记自己在飞，让更低优先级排队；预取谁也不挡，不需要计数。
        when (priority) {
            Priority.VISIBLE -> synchronized(gateLock) { visibleInFlight++ }
            Priority.URGENT -> synchronized(gateLock) { urgentInFlight++ }
            Priority.PREFETCH -> Unit
        }
        try {
            return block()
        } finally {
            when (priority) {
                // 无条件 notifyAll：等待方都在 while 里复核自己的条件，多唤醒只会多一次判断。
                Priority.VISIBLE -> synchronized(gateLock) {
                    visibleInFlight--
                    gateLock.notifyAll()
                }
                Priority.URGENT -> synchronized(gateLock) {
                    urgentInFlight--
                    gateLock.notifyAll()
                }
                Priority.PREFETCH -> Unit
            }
        }
    }

    // ── LiteRT（MTK NPU）单飞 + 可见页优先调度器 ─────────────────────────────────────
    // 原生 litert_backend 的 process() 全程持锁，Kotlin 侧收敛为单飞：可见页可打断非可见
    // 预取（tile 边界退出），过期预取按 seq 丢弃，避免批次切换时黑屏卡顿。
    private val liteRtGateLock = ReentrantLock()
    private val liteRtGateCondition = liteRtGateLock.newCondition()
    private var liteRtGateSeq = 0L
    private var liteRtGateRunning = false
    private var liteRtGateRunningVisible = false
    private var liteRtVisibleWaiters = 0
    @Volatile
    private var liteRtGateRunningPage: Int = -1
    /** 被抢占打断的页号；供 [wasAborted] 判定。 */
    @Volatile
    private var liteRtAbortedPage: Int = Int.MIN_VALUE

    /**
     * 在 LiteRT 调度器里拿到唯一执行槽后执行 [block]。
     * 非可见请求在拿到槽之前被更新的请求取代时返回 null（此时 [onAcquired]/[block] 均未执行）。
     */
    private fun <T> runLiteRtSlot(
        visible: Boolean,
        pageId: Int,
        onAcquired: () -> Unit,
        block: () -> T,
    ): T? {
        val lock = liteRtGateLock
        val cond = liteRtGateCondition
        val staleVisible = { visible && pageId >= 0 && visiblePageIndex >= 0 && pageId != visiblePageIndex }
        lock.lock()
        val mySeq = ++liteRtGateSeq
        var visibleRegistered = false
        try {
            if (staleVisible()) {
                DiagLog.d("Waifu2xSlot", "drop stale-visible page=$pageId visible=$visiblePageIndex")
                return null
            }
            if (!visible) {
                while ((liteRtGateRunning || liteRtVisibleWaiters > 0) && mySeq == liteRtGateSeq) {
                    try {
                        cond.await()
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
                if (mySeq != liteRtGateSeq) {
                    DiagLog.d("Waifu2xSlot", "drop page=$pageId seq=$mySeq newer=${liteRtGateSeq}")
                    return null
                }
            } else {
                liteRtVisibleWaiters++
                visibleRegistered = true
                while (liteRtGateRunning && !liteRtGateRunningVisible) {
                    val runningPage = liteRtGateRunningPage
                    if (runningPage == pageId && pageId >= 0) {
                        try {
                            cond.await()
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return null
                        }
                        if (staleVisible()) return null
                        continue
                    }
                    if (runningPage >= 0) liteRtAbortedPage = runningPage
                    LiteRtNative.abort()
                    try {
                        cond.await()
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                    if (staleVisible()) return null
                }
                while (liteRtGateRunning) {
                    val runningPage = liteRtGateRunningPage
                    if (visiblePageIndex >= 0 && visiblePageIndex == pageId &&
                        runningPage >= 0 && runningPage != pageId
                    ) {
                        liteRtAbortedPage = runningPage
                        LiteRtNative.abort()
                    }
                    try {
                        cond.await()
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                    if (staleVisible()) return null
                }
                if (staleVisible()) return null
            }
            liteRtGateRunning = true
            liteRtGateRunningVisible = visible
            liteRtGateRunningPage = pageId
            if (visibleRegistered) {
                liteRtVisibleWaiters--
                visibleRegistered = false
            }
        } finally {
            if (visibleRegistered) liteRtVisibleWaiters--
            lock.unlock()
        }
        try {
            onAcquired()
            return block()
        } finally {
            lock.lock()
            liteRtGateRunning = false
            liteRtGateRunningVisible = false
            liteRtGateRunningPage = -1
            cond.signalAll()
            lock.unlock()
        }
    }

    /**
     * Runs AI upscaling on [input]. **Blocking** — call it from a background thread.
     * Returns the upscaled bitmap, or null when unavailable / failed (caller keeps the original).
     *
     * @param tag Komiho 诊断：请求来源标识（如 `prewarm#12` / `holder#12`），只写进日志。
     * @param timing Komiho：非空时回传本次的等锁/纯推理耗时拆分（角标要用「剔除等锁」的口径）。
     */
    fun process(
        context: Context,
        input: Bitmap,
        id: Int = -1,
        tag: String = "",
        timing: Timing? = null,
    ): Bitmap? {
        if (!libraryLoaded || input.isRecycled) return null
        if (!ensureEngine(context)) return null
        applyTileSizeIfNeeded()

        val argb = if (input.config != Bitmap.Config.ARGB_8888) {
            try {
                input.copy(Bitmap.Config.ARGB_8888, false)
            } catch (e: Exception) {
                null
            }
        } else {
            input
        } ?: return null

        return try {
            // Komiho 临时诊断（量完可删）：把「排队等待」与「纯推理」拆开。
            // nativeClearAbortProcessing() 内部要拿 g_lock（waifu2x_jni.cpp:357-362），
            // 所以它的耗时 ≈ 等上一个推理（可能 1–3 秒）释放锁的时间 = 排队等待。
            // ⚠️ 这**只是第一段**排队：nativeProcess 内部还会再拿一次同样的锁，
            // 那段被计入下面的 `inference`（用 pure= 才能摘出来，见 [Timing] 的说明）。
            // 判据：wait 常年 ≈0 → 解码线程没被占住，方案 A 不必做；wait 经常上千毫秒
            // → 线程饥饿真实存在，再考虑把增强搬出解码器。
            // Komiho (2026-10-01): 优先闸门 —— 只包住「进原生锁 → 推理 → 释放」这一段，
            // wait/proc 的计时口径完全不变。档位见 [Priority]：可见页 > 准可见页（条漫跨章预载的
            // 目标页）> 预取；准可见只插在预取之前，绝不抢用户正在看的那一页。
            val priority = when {
                id < 0 -> Priority.PREFETCH
                id == visiblePageIndex -> Priority.VISIBLE
                urgentPageIndex >= 0 && id == urgentPageIndex -> Priority.URGENT
                else -> Priority.PREFETCH
            }
            var waitMs = 0L
            var procMs = 0L
            // 闸门排队与原生锁排队是同一件事（都在等 GPU 空出来），所以一起计入 [waitMs]
            // —— 角标据此剔除的总排队时间才不会漏掉这一段。
            // 用 exh.log.DiagLog 而非项目 logcat()：release 构建下 XLog 级别是 WARN
            // （App.kt 的 setupExhLogging），logcat() 的 DEBUG/INFO 会被整条吞掉；DiagLog
            // 同时写 android.util.Log 与进程内缓冲，所以 logcat 与「导出诊断日志」都能拿到。
            val litert = activeModel?.backend == UpscaleModelSpec.Backend.LITERT_NPU
            // LiteRT：页号信息缺失（条漫/PDF）时按不可丢弃处理；URGENT 只用于 ncnn/QNN 三档闸门，
            // 在 LiteRT 槽里不算用户可见页（可被真正的可见页抢占）。
            val litertVisible = when {
                id < 0 || visiblePageIndex < 0 -> true
                priority == Priority.VISIBLE -> true
                else -> false
            }
            val waitStart = android.os.SystemClock.uptimeMillis()
            var litertEntered = false
            var litertPureMs = -1L
            val out: Bitmap? = if (litert) {
                runLiteRtSlot(
                    visible = litertVisible,
                    pageId = id,
                    onAcquired = {
                        waitMs = android.os.SystemClock.uptimeMillis() - waitStart
                        litertEntered = true
                    },
                ) {
                    LiteRtNative.clearAbort()
                    DiagLog.d(
                        TAG_ENGINE,
                        "infer begin page=$id ${argb.width}x${argb.height} engine=litert visible=$litertVisible",
                    )
                    val timingOut = LongArray(2) { -1L }
                    val procStart = android.os.SystemClock.uptimeMillis()
                    val result = LiteRtNative.processBitmap(argb, timingOut)
                    procMs = android.os.SystemClock.uptimeMillis() - procStart
                    litertPureMs = timingOut[1]
                    DiagLog.d(
                        TAG_ENGINE,
                        "infer end page=$id engine=litert ok=${result != null} " +
                            "nativeTotal=${timingOut[0]}ms nativeInference=${timingOut[1]}ms",
                    )
                    result
                }
            } else {
                prioritizeEnhancement(priority) {
                    nativeClearAbortProcessing()
                    waitMs = android.os.SystemClock.uptimeMillis() - waitStart

                    DiagLog.d(
                        TAG_ENGINE,
                        "infer begin page=$id ${argb.width}x${argb.height} engine=${activeModel?.backend}",
                    )
                    val procStart = android.os.SystemClock.uptimeMillis()
                    val result = nativeProcess(argb, id)
                    procMs = android.os.SystemClock.uptimeMillis() - procStart
                    result
                }
            }

            if (litert && !litertEntered) {
                // 过期预取在进 native 前已被更新请求取代：不跑推理，也不覆盖上一页的角标/计时。
                DiagLog.d("Waifu2xSlot", "cancelled page=$id from=${tag.ifEmpty { "?" }} before native")
            } else {
                if (out != null && out !== argb) {
                    val kind = when (activeModel?.backend) {
                        UpscaleModelSpec.Backend.QNN_HTP -> EngineKind.QNN_HTP
                        UpscaleModelSpec.Backend.NCNN_VULKAN -> EngineKind.NCNN_VULKAN
                        UpscaleModelSpec.Backend.LITERT_NPU -> EngineKind.LITERT_NPU
                        null -> null
                    }
                    if (kind != null) {
                        lastEngine = kind
                        if (id >= 0) {
                            engineByPage[id] = kind
                        }
                    }
                }

                val pureMs = if (litert) {
                    litertPureMs
                } else {
                    try {
                        nativeGetLastInferenceMs()
                    } catch (e: Throwable) {
                        -1L
                    }
                }

                timing?.waitMs = waitMs
                timing?.procMs = procMs
                timing?.nativeInferenceMs = pureMs

                DiagLog.d(
                    "Waifu2xTiming",
                    "wait=${waitMs}ms inference=${procMs}ms total=${waitMs + procMs}ms " +
                        "src=${argb.width}x${argb.height} from=${tag.ifEmpty { "?" }} " +
                        "pure=${pureMs}ms queue2=${if (pureMs > 0) procMs - pureMs else -1}ms",
                )
            }

            out?.takeUnless { it === argb }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Waifu2x: processing failed" }
            null
        } finally {
            if (argb !== input) argb.recycle()
        }
    }

    /** Releases native resources. Safe to call when nothing is loaded. */
    fun destroy() {
        if (!libraryLoaded) return
        try {
            nativeDestroy()
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Waifu2x: destroy failed" }
        } finally {
            // LiteRT 引擎与 waifu2x-jni 是两套独立状态，必须各自释放；编译挂死时跳过 shutdown 防死锁。
            if (liteRtHung) {
                DiagLog.w(TAG_ENGINE, "litert shutdown skipped: native compiler thread hung in this process")
            } else {
                runCatching { LiteRtNative.shutdown() }
            }
            isInitialized = false
            activeModel = null
            appliedTileSize = -1
            // Komiho (2026-10-16): 引擎已释放，「当前可见页」不再有意义 —— 它是**章内页号**，
            // 留着会被下一次阅读会话/另一种阅读模式当成同一页（守卫会少打断一次、
            // 可见页重试也可能被误触发）。见 [visiblePageIndex] 的说明。
            visiblePageIndex = -1
        }
    }

    /**
     * Komiho (2026-10-16): 当前**正在推理**的页号（-1 = 空闲 / 未知 / 原生库未加载）。
     *
     * 数据来源是原生已有的 `g_current_id`：它在拿到 `g_lock` 之后写入
     * （`waifu2x_jni.cpp:361`，即「真正在跑的那一次」），而 `nativeGetProgress()` 本来就把它
     * 放在返回值的**高 32 位**（低 32 位是进度）—— 所以不需要新增 JNI 符号、也不用改 C++。
     *
     * 用途：打断之前先判断「这一枪会打中谁」。issue #8 的根因就是打断无差别 ——
     * 快速翻页时被打中的往往正是刚变成可见页自己的预解码（日志 `from=prewarm#N` 被打断后
     * 立刻 `enhanceMs=-1 visible=true`）。
     *
     * 注意：`g_current_id` 只在 `destroy` 时归 -1，推理跑完后会**残留**上一次页号；这只会让
     * [abortProcessing] 的守卫「多保护一次」（本来也没有推理可打断），方向安全。
     */
    fun currentInferencePage(): Int = try {
        if (activeModel?.backend == UpscaleModelSpec.Backend.LITERT_NPU) {
            liteRtGateRunningPage
        } else if (libraryLoaded) {
            (nativeGetProgress() ushr 32).toInt()
        } else {
            -1
        }
    } catch (_: Throwable) {
        -1
    }

    /**
     * Asks an in-flight inference to stop at its next cancellation check.
     *
     * Komiho (2026-10-16): 默认**不打断当前可见页的推理**（[protectVisiblePage]）。可见页是用户
     * 正在看的图，把它打断只会让它降级成未增强原图（issue #8）。要立刻停的场景（E-Ink 模式切
     * 换、引擎释放）传 `false` 绕过守卫 —— 那边紧接着还会 [destroy]，原生侧自己也会先置
     * abort 标志再等锁，所以绕过与否都停得下来。
     *
     * 守卫放在收方而不是三处调用点：调用点语义完全不变，且将来新增调用点自动受保护。
     */
    fun abortProcessing(protectVisiblePage: Boolean = true) {
        if (!libraryLoaded) return
        val running = currentInferencePage()
        if (protectVisiblePage && running >= 0 && running == visiblePageIndex) {
            DiagLog.d(
                "Waifu2xAbort",
                "skip reason=protect-visible running=$running visible=$visiblePageIndex",
            )
            return
        }
        DiagLog.d(
            "Waifu2xAbort",
            "abort running=$running visible=$visiblePageIndex protect=$protectVisiblePage",
        )
        if (activeModel?.backend == UpscaleModelSpec.Backend.LITERT_NPU) {
            if (running >= 0) liteRtAbortedPage = running
            LiteRtNative.abort()
            return
        }
        try {
            nativeAbortProcessing()
        } catch (_: Exception) {
            // ignored — abort is best-effort
        }
    }

    /** Real progress (0..100) of the current inference, or -1 when idle. */
    fun progressPercent(): Int = try {
        if (activeModel?.backend == UpscaleModelSpec.Backend.LITERT_NPU) {
            LiteRtNative.progress()
        } else {
            (nativeGetProgress() and 0xFFFFFFFFL).toInt()
        }
    } catch (_: Exception) {
        -1
    }

    /**
     * Komiho (2026-10-01): 原生日志环快照（`Waifu2xNative` / `Waifu2xJNI`），供「导出诊断日志」。
     *
     * 为什么需要：原生日志走 `__android_log_print`，只进系统 logcat；而 App 侧的
     * [exh.log.DiagnosticLogBuffer] 是进程内缓冲，读不到它 —— 于是导出文件里恰好缺掉
     * `Fused Vulkan scheduling` / `adaptive batch` / `processing completed in N ms` 这几行，
     * 也就无法判断瓶颈在排队、批次还是纯计算。原生自己另写一份进程内环，这里取出来。
     *
     * 每行格式 `<epochMillis>|<level>|<tag>|<message>`，解析与合并见
     * [exh.log.DiagnosticLogBuffer.getLogsMerged]。老 .so 没有这个符号时返回空串
     * （导出退化为「只有 Kotlin 侧两个来源」，不阻断导出）。
     */
    fun nativeLogs(): String = try {
        val ncnnLogs = if (libraryLoaded) {
            runCatching { nativeGetLogs() }.getOrNull().orEmpty()
        } else {
            ""
        }
        val litertLogs = LiteRtNative.logs()
        listOf(ncnnLogs, litertLogs).filter { it.isNotEmpty() }.joinToString("\n")
    } catch (_: Throwable) {
        ""
    }

    /**
     * Komiho (2026-10-01): 告诉原生「UI 正在占用 GPU」（手指按下/拖动期间）。
     *
     * 原生的批次循环会在每个 tile 之前、以及每次提交之前检查这个标志：为真就停在那里不
     * 提交新批次，抬手立刻继续。之所以要它 —— `submit_and_wait()` 是**不可中断**的 fence
     * 等待，一批占住 GPU 的这段时间里 SurfaceFlinger 抢不到 GPU 时间，这正是「滚动掉帧」的
     * 直接来源。批次大小本身已由时间窗口封顶（`waifu2x.cpp`），这个标志再保证「手指还在
     * 屏幕上时」完全不新开批次。
     *
     * 只按「手指按下」判、不按「滚动进行中」判：条漫连续滚动时后者几乎恒为真，会直接把
     * 增强饿死。
     *
     * 接线点见 `PagerViewer` / `WebtoonViewer` 的手势监听（原先没有任何调用点，这套让位
     * 逻辑一直是死代码）。
     */
    fun setUiBusy(busy: Boolean) {
        if (!libraryLoaded) return
        try {
            nativeSetUiBusy(busy)
        } catch (_: Throwable) {
            // 老 .so 没有这个符号：让位退化为「不接线」，不影响功能。
        }
    }

    /**
     * Komiho (2026-10-01): [id] 那次推理是否被 [abortProcessing] 打断。
     *
     * 用途：[MihonSyEnhancer] 判定「这次没出结果还要不要跑 CPU Lanczos 兜底」。被抢占的页
     * 跑兜底是纯浪费 —— 一整幅重采样要占住 CPU 0.5~1 秒，而且该页的 AI 结果稍后重算时还会
     * 再来一遍；它的原始解码图本来就已经在屏幕上，不会留黑帧。
     * 与 [abortProcessing] 同款竞态：下一次 nativeProcess 会清掉这份记录，此时返回 false
     * 只会退回「照旧跑兜底」，方向安全。
     *
     * ⚠️ Komiho (2026-10-16)：正因为「下一次推理一起步就把它清成 -1」，这个查询**不能**用来
     * 判断「某页曾被抢占」（实测停顿 400ms 后必为 false，导致补算闸门从未放过行）。
     * 「本页被抢占过」改由解码器当场登记到 `EnhanceTimings`（见 `markInterrupted`），
     * 补算与降级判定一律读那份应用层登记；这里只保留「这次失败要不要跑 CPU 兜底」的当场判断。
     */
    fun wasAborted(id: Int): Boolean = try {
        if (activeModel?.backend == UpscaleModelSpec.Backend.LITERT_NPU) {
            liteRtAbortedPage == id
        } else {
            nativeWasAborted(id)
        }
    } catch (_: Throwable) {
        false
    }

    // Internals -----------------------------------------------------------------------

    /**
     * Forwards [requestedTileSize] to the native engine, skipping the call when unchanged.
     * Must run after [init] — `nativeUpdatePerformanceConfig` is a no-op while no engine exists.
     */
    private fun applyTileSizeIfNeeded() {
        val size = requestedTileSize
        if (size == appliedTileSize) return
        if (activeModel?.backend == UpscaleModelSpec.Backend.LITERT_NPU) {
            appliedTileSize = size
            return
        }
        try {
            nativeUpdatePerformanceConfig(TILE_SLEEP_MS, size)
            appliedTileSize = size
        } catch (e: Throwable) {
            // Symbol missing in an older .so — keep the engine default rather than failing
            // the pass. Caught as Throwable because JNI resolution failures surface as
            // UnsatisfiedLinkError (an Error, not an Exception).
            logcat(LogPriority.WARN, e) { "Waifu2x: failed to apply tile size $size" }
        }
    }

    /**
     * Makes sure a native engine is running for [requestedModel], building it if needed.
     *
     * Also covers model switches: a different entry means a different network (weights,
     * scale, tile padding), and the native side cannot swap that in place —
     * `nativeInitW2xEx` deletes the previous instance and constructs a new one, waiting for
     * any in-flight inference to release the engine lock first.
     *
     * Komiho: QNN models take the [UpscaleModelSpec.Backend.QNN_HTP] branch — they load a
     * prebuilt context binary instead of the ncnn engine. When that fails (unsupported HTP
     * arch, missing runtime, corrupt context) the request silently falls back to the Vulkan
     * engine with [AiUpscaleModel.Default], so an NPU selection can never degrade below the
     * status quo.
     */
    private fun ensureEngine(context: Context): Boolean = synchronized(this) {
        val model = requestedModel
        if (isInitialized && activeModel == model) return true
        // 本进程已确认该 LiteRT 模型不可用（编译超时/失败）且当前已跑着 Vulkan Default 时直接复用，
        // 不再每页 fallback→nativeInitW2xEx 重建引擎打断并发预取。
        if (model.backend == UpscaleModelSpec.Backend.LITERT_NPU &&
            isInitialized && activeModel?.id == AiUpscaleModel.Default.id &&
            (liteRtHung || liteRtFailureReason(context, model.id) != null)
        ) {
            requestedModel = AiUpscaleModel.Default
            return true
        }
        DiagLog.d(TAG_ENGINE, "engine init begin model=${model.id} backend=${model.backend}")

        if (model.backend == UpscaleModelSpec.Backend.QNN_HTP) {
            val ok = initQnnEngine(context, model)
            if (ok) {
                isInitialized = true
                activeModel = model
                lastFailedQnnModel = null
                logcat(LogPriority.WARN) { "Waifu2x: NPU ACTIVE — ${model.id} running on HTP" }
                // QNN 的 tile 几何来自 context（设置项对它不生效）——标记为「已应用」，
                // 免得第一次 process 还去 nativeUpdatePerformanceConfig 白拿一次引擎锁。
                appliedTileSize = requestedTileSize
                return true
            }
            // Komiho（2026-09-17 跨 HTP 试验期）：**故意不回写偏好、也不拉黑**。
            // 这次是在多台高通机上试「v81 context 到底能不能跑」，一旦失败就把设置改回
            // Default，用户在界面上看不到自己选了什么，也无法重试 —— 测试就做不下去。
            // 因此这里只做两件事：留痕（下面这条 WARN 带 arch，一眼可判）+ 回落到 Vulkan
            // 保证当页仍能出图。恢复正常行为时再把 onQnnFallback 接回去即可。
            lastFailedQnnModel = model
            logcat(LogPriority.WARN) {
                "Waifu2x: NPU UNAVAILABLE — QNN init failed for ${model.id} " +
                    "(on-chip HTP v$detectedQnnArchitecture vs packed arches " +
                    "${model.qnnArches.joinToString { it.toString() }}); " +
                    "falling back to Vulkan Default"
            }
            requestedModel = AiUpscaleModel.Default
            onQnnFallback?.invoke(model)
            if (isInitialized && activeModel?.id == AiUpscaleModel.Default.id) return true
            return ensureEngineLocked(context, AiUpscaleModel.Default)
        }

        // LiteRT（MTK APU）分支：失败回落 Vulkan Default，且要求全量委托。
        if (model.backend == UpscaleModelSpec.Backend.LITERT_NPU) {
            if (initLiteRtEngine(context, model)) {
                isInitialized = true
                activeModel = model
                lastFailedQnnModel = null
                appliedTileSize = requestedTileSize
                DiagLog.w(TAG_ENGINE, "NPU ACTIVE (MTK/LiteRT) — ${model.id}")
                return true
            }
            DiagLog.w(
                TAG_ENGINE,
                "NPU UNAVAILABLE — LiteRT init failed for ${model.id} " +
                    "(device mtk=${LiteRtNative.isMtkDevice()} soc=${LiteRtNative.socDescription()}); " +
                    "falling back to Vulkan Default",
            )
            requestedModel = AiUpscaleModel.Default
            onQnnFallback?.invoke(model)
            if (isInitialized && activeModel?.id == AiUpscaleModel.Default.id) return true
            return ensureEngineLocked(context, AiUpscaleModel.Default)
        }
        return ensureEngineLocked(context, model)
    }

    /**
     * Invoked when a QNN model had to fall back to Vulkan at init time. The UI layer uses it
     * to persist the correction so the setting stops lying about the active engine.
     */
    var onQnnFallback: ((UpscaleModelSpec) -> Unit)? = null

    /** Vulkan/ncnn branch of [ensureEngine] (kept out of the dispatcher for clarity). */
    private fun ensureEngineLocked(context: Context, model: UpscaleModelSpec): Boolean {
        val dir = prepareModel(context, model)
        if (dir == null) {
            logcat(LogPriority.WARN) { "Waifu2x: model assets missing for ${model.id}" }
            return false
        }

        DiagLog.d(TAG_ENGINE, "ncnn init begin stem=${model.stem}")
        val ok = try {
            nativeInitW2xEx(dir, model.stem, model.scale, PRECISION, FP16_ARITHMETIC, model.padding)
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Waifu2x: native init threw" }
            false
        }
        DiagLog.d(TAG_ENGINE, "ncnn init end ok=$ok")
        isInitialized = ok
        activeModel = if (ok) model else null
        if (ok) {
            // 新引擎回到原生默认 tilesize(128)，旧值随上一个引擎一起释放 —— 标记为待重新下发。
            appliedTileSize = -1
        } else {
            logcat(LogPriority.WARN) { "Waifu2x: native init failed (Vulkan device missing?)" }
        }
        return ok
    }

    /**
     * Komiho: loads a QNN context binary for [model] and initialises the HTP engine.
     *
     * The context is extracted from its owning APK (host assets for built-ins, the plugin
     * APK's assets for [PluginUpscaleModel]s — see [assetsFor]) into `cacheDir/qnn-contexts/`
     * (versioned like the ncnn models), then handed to [nativeInitQnn] together with the
     * app's `nativeLibraryDir` — the HTP Skel library is loaded by the DSP runtime, which
     * resolves `ADSP_LIBRARY_PATH` against that directory. The padding travels with the
     * model entry.
     *
     * The file is chosen from the **probed** on-chip arch ([contextAssetFor]). An arch the
     * family does not cover fails here — before the DSP is asked to do anything — and the
     * caller falls back to Vulkan.
     */
    private fun initQnnEngine(context: Context, model: UpscaleModelSpec): Boolean {
        val arch = detectedQnnArchitecture
        val asset = contextAssetFor(model, arch)
        if (asset == null) {
            logcat(LogPriority.WARN) {
                "Waifu2x: no QNN context for ${model.id} on HTP v$arch " +
                    "(packed arches: ${model.qnnArches.joinToString { it.toString() }})"
            }
            return false
        }
        val contextPath = prepareQnnContext(context, model, asset) ?: return false
        val libraryDir = context.applicationInfo.nativeLibraryDir
        DiagLog.d(TAG_ENGINE, "qnn init begin model=${model.id} arch=$arch context=$contextPath")
        val ok = try {
            nativeInitQnn(contextPath, libraryDir, model.padding)
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Waifu2x: nativeInitQnn threw (missing symbol?)" }
            false
        }
        // Komiho: 模型加载成功后按用户选的功耗档配置 HTP。默认 0（性能/Burst）与改造前的
        // 固定行为一致，所以不选的话手感不变。
        if (ok) {
            runCatching { Injekt.get<ReaderPreferences>().qnnPowerMode.get() }
                .onSuccess { applyQnnPowerMode(it) }
        }
        DiagLog.d(TAG_ENGINE, "qnn init end ok=$ok")
        return ok
    }

    /**
     * LiteRT（MTK APU）引擎初始化：单个 `.tflite`，设备端同步编译，带失败记忆与超时保护。
     * 失败一律返回 false —— 上层回落 Vulkan Default，绝不把 CPU 回退当 NPU。
     */
    private fun initLiteRtEngine(context: Context, model: UpscaleModelSpec): Boolean {
        if (!LiteRtNative.isSupportedSoc()) {
            DiagLog.w(
                TAG_ENGINE,
                "litert init skipped model=${model.id}: soc=${LiteRtNative.socDescription()} " +
                    "is a blocked MTK SoC",
            )
            return false
        }
        if (liteRtHung) {
            DiagLog.w(TAG_ENGINE, "litert init skipped model=${model.id}: native compiler hung earlier in this process")
            return false
        }
        liteRtFailureReason(context, model.id)?.let { recorded ->
            logcat(LogPriority.WARN) {
                "Waifu2x: skip LiteRT init for ${model.id} — failed before on this exact build " +
                    "($recorded); a new APK / OTA / backend change retries once"
            }
            return false
        }
        val modelFile = prepareLiteRtModel(context, model) ?: return false
        val workDir = File(context.noBackupFilesDir, "mediatek-npu/${model.id}").apply { mkdirs() }
        DiagLog.d(
            TAG_ENGINE,
            "litert init begin model=${model.id} model=$modelFile " +
                "soc=${LiteRtNative.socDescription()} api=${android.os.Build.VERSION.SDK_INT}",
        )
        val resultRef = AtomicReference<String?>()
        val done = CountDownLatch(1)
        val worker = Thread({
            val result = runCatching {
                LiteRtNative.initialize(
                    model = modelFile,
                    cacheDir = workDir,
                    libraryDir = context.applicationInfo.nativeLibraryDir,
                    scale = model.scale,
                    padding = model.padding,
                    cpuOnly = false,
                )
            }.getOrElse { it.message ?: "initialize failed" }
            resultRef.set(result)
            done.countDown()
        }, "litert-init-${model.id}")
        worker.isDaemon = true
        worker.start()
        val finished = try {
            done.await(LITE_RT_INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            liteRtHung = true
            val timeoutError = "LiteRT compile timed out after ${LITE_RT_INIT_TIMEOUT_MS}ms " +
                "(native compiler hung; LiteRT disabled for this process)"
            DiagLog.w(TAG_ENGINE, "litert init timeout model=${model.id}: $timeoutError")
            logcat(LogPriority.WARN) { "Waifu2x: $timeoutError (${model.id})" }
            recordLiteRtFailure(context, model.id, timeoutError)
            return false
        }
        val error = resultRef.get()
        DiagLog.d(TAG_ENGINE, "litert init end error=$error")
        if (error != null) {
            logcat(LogPriority.WARN) { "Waifu2x: LiteRT init failed for ${model.id}: $error" }
            recordLiteRtFailure(context, model.id, error)
            return false
        }
        if (!LiteRtNative.isNpuActive()) {
            DiagLog.w(TAG_ENGINE, "LiteRT initialized but not fully delegated (${model.id}) — treating as failure")
            runCatching { LiteRtNative.shutdown() }
            recordLiteRtFailure(context, model.id, "not fully delegated")
            return false
        }
        clearLiteRtFailure(context, model.id)
        return true
    }

    /**
     * 失败记忆的环境指纹：系统指纹 + App 安装时间 + 后端版本 + 模型缓存版本。
     */
    private fun liteRtFailureKey(context: Context): String {
        val installed = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(-1L)
        return "${android.os.Build.FINGERPRINT}|$installed|${LiteRtNative.version().orEmpty()}|" +
            "models=$MODEL_CACHE_VERSION"
    }

    private fun liteRtFailureFile(context: Context, modelId: String): File =
        File(File(context.noBackupFilesDir, "mediatek-npu/$modelId").apply { mkdirs() }, "failure.txt")

    /** 本环境下这个模型之前失败过的话返回原因，否则 null。 */
    private fun liteRtFailureReason(context: Context, modelId: String): String? = runCatching {
        val file = liteRtFailureFile(context, modelId)
        if (!file.exists()) return null
        val lines = file.readLines()
        if (lines.isEmpty()) return null
        val key = lines.first().trim()
        val reason = lines.drop(1).joinToString(" ").trim()
        if (key == liteRtFailureKey(context)) reason.ifEmpty { "unknown" } else null
    }.getOrNull()

    private fun recordLiteRtFailure(context: Context, modelId: String, reason: String) {
        runCatching {
            liteRtFailureFile(context, modelId)
                .writeText(liteRtFailureKey(context) + "\n" + reason.replace('\n', ' ').take(500))
        }
    }

    private fun clearLiteRtFailure(context: Context, modelId: String) {
        runCatching { liteRtFailureFile(context, modelId).takeIf { it.exists() }?.delete() }
    }

    /** 清掉某模型的 LiteRT 失败记忆（自检跑通后调用，也给将来的「重试」入口留用）。 */
    fun clearLiteRtFailureRecord(context: Context, modelId: String) = clearLiteRtFailure(context, modelId)

    /** 把插件包里的 `.tflite` 落到 `noBackupFilesDir/mediatek-npu/<id>/`（原子拷贝 + 版本标记）。 */
    private fun prepareLiteRtModel(context: Context, model: UpscaleModelSpec): File? = try {
        val dir = File(context.noBackupFilesDir, "mediatek-npu/${model.id}").apply { mkdirs() }
        val out = File(dir, "${model.stem}.tflite")
        val versionFile = File(dir, ".model-version")
        val refresh = versionFile.takeIf { it.exists() }?.readText() != MODEL_CACHE_VERSION
        if (refresh || !out.exists() || out.length() == 0L) {
            extractAsset(assetsFor(context, model), "${model.assetDir}/${model.stem}.tflite", out)
        }
        if (refresh) versionFile.writeText(MODEL_CACHE_VERSION)
        out.takeIf { it.exists() && it.length() > 0L }
    } catch (e: Exception) {
        logcat(LogPriority.WARN, e) { "Waifu2x: failed to prepare LiteRT model ${model.id}" }
        null
    }

    /**
     * Komiho: 应用 QNN/HTP 功耗档（0 = 性能 / 1 = 平衡）。
     *
     * 未初始化时原生只记住档位，下次 [initQnnEngine] 生效；已初始化则立刻重设 perf 配置
     * （不重建 QNN context，切换是即时的）。QNN 引擎重建时由 [ensureEngine] 重新应用，
     * 所以这里只需要在「设置页改档」时调一次。
     */
    fun applyQnnPowerMode(mode: Int) {
        if (!libraryLoaded) return
        try {
            nativeSetQnnPowerMode(mode)
        } catch (e: Throwable) {
            // 老 .so 没有这个符号（本地 ABI 没更新）——降级为「按旧的固定 Burst 跑」。
            logcat(LogPriority.WARN, e) { "Waifu2x: nativeSetQnnPowerMode 不可用，沿用默认功耗档" }
        }
    }

    /**
     * Komiho: copies one asset into [target] **atomically**.
     *
     * Everything under `cacheDir` is read back on a background thread while other prewarm
     * threads may still be extracting, so the destination must never be observable in a
     * half-written state. Writing to a sibling `.tmp` first and then renaming gives every
     * reader either the previous complete file or the new complete file — a rename inside one
     * directory is atomic.
     *
     * This replaced a plain `target.outputStream()` copy. With that, two threads extracting the
     * same context could interleave their writes and produce a *corrupt but non-empty* file;
     * the reuse test in the callers (`exists()` + non-zero length + matching version marker)
     * then treated it as valid and kept serving it, so the model failed permanently until the
     * app cache was cleared (see [MODEL_CACHE_VERSION] v4).
     */
    private fun extractAsset(assets: AssetManager, assetPath: String, target: File) {
        val temp = File(target.parentFile, target.name + ".tmp")
        try {
            assets.open(assetPath).use { input ->
                temp.outputStream().use(input::copyTo)
            }
            if (!temp.renameTo(target)) {
                // A refused rename must not leave the model unusable: fall back to the old
                // in-place copy, which is still better than returning no path at all.
                assets.open(assetPath).use { input ->
                    target.outputStream().use(input::copyTo)
                }
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /**
     * Komiho (2026-09-19 模型插件化): the [AssetManager] that owns [model]'s files —
     * the host APK's own assets for built-in models, the model-package APK's assets
     * (via `createPackageContext`) for plugin models. The extraction/caching below is
     * identical for both: the bytes land in `cacheDir` exactly the same way.
     */
    private fun assetsFor(context: Context, model: UpscaleModelSpec): AssetManager =
        model.sourcePackage
            ?.let { context.createPackageContext(it, Context.CONTEXT_IGNORE_SECURITY).assets }
            ?: context.assets

    private fun prepareQnnContext(context: Context, model: UpscaleModelSpec, asset: String): String? = try {
        val dir = File(context.cacheDir, "qnn-contexts")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            null
        } else {
            val out = File(dir, asset)
            val versionFile = File(dir, ".model-version")
            val refresh = versionFile.takeIf { it.exists() }?.readText() != MODEL_CACHE_VERSION
            if (refresh || !out.exists() || out.length() == 0L) {
                extractAsset(assetsFor(context, model), "${model.assetDir}/$asset", out)
            }
            if (refresh) versionFile.writeText(MODEL_CACHE_VERSION)
            out.absolutePath
        }
    } catch (e: Exception) {
        logcat(LogPriority.WARN, e) { "Waifu2x: failed to prepare QNN context" }
        null
    }

    // Komiho: NPU 门控 ————————————————————————————————————————————————————————————

    /** Cached result of [nativeIsQnnRuntimeAvailable]; null = not probed yet. */
    @Volatile
    private var qnnRuntimeAvailable: Boolean? = null

    /** Cached result of [nativeGetQnnArchitecture]; -1 = not probed yet. */
    @Volatile
    private var qnnArchitecture: Int = -1

    /** Cached result of the CDSP control-node probe; null = not probed yet. */
    @Volatile
    private var cdspAvailable: Boolean? = null

    /** Functional device nodes a working CDSP publishes under `/dev`. Used as a fallback when
     *  the app context cannot readdir `/dev` (SELinux). Names vary a little by kernel/OEM, but a
     *  CDSP that is actually up always exposes at least one of these; when the DSP is disabled in
     *  firmware only the debug node `rdbg_cdsp` remains. */
    private val cdspFunctionalNodes = listOf(
        "/dev/glink_pkt_ctrl_cdsp",
        "/dev/glink_pkt_data_cdsp",
        "/dev/remoteproc-cdsp-md",
        "/dev/fastrpc-cdsp",
        "/dev/fastrpc-cdsp-unsigned",
    )

    /**
     * Whether this device actually exposes a compute DSP the QNN HTP backend could run on.
     *
     * Komiho (2026-09-21): some devices carry Qualcomm silicon but have the CDSP switched
     * off in firmware (observed: only the debug node `rdbg_cdsp` exists, every functional
     * CDSP node is absent). Those still report a plausible HTP generation from
     * [nativeGetQnnArchitecture], so [isQnnRuntimeAvailable] passed and the NPU group was
     * offered — only for every model to fail deep inside with
     * `Transport layer setup failed: 14001` and silently fall back to Vulkan.
     *
     * Detection: prefer scanning `/dev` for any node whose name contains `cdsp` *other than*
     * the debug node `rdbg_cdsp` (covers every OEM naming). If the app context cannot readdir
     * `/dev` (SELinux may deny it), fall back to `stat`-ing the known functional node names.
     * We never `open()` a node — SELinux may deny even that, but `stat`/`readdir` are what the
     * QNN backend itself needs, so they are permitted on any device where NPU can work.
     *
     * This probe is cheap, and every NPU gate evaluates it **first**, so a disabled DSP
     * short-circuits before we even dlopen `libQnnHtp.so`.
     */
    val isCdspAvailable: Boolean
        get() {
            cdspAvailable?.let { return it }
            // 联发科平台没有高通 CDSP，避免打印误导性的 CDSP unavailable 警告（MTK 走 LiteRT_NPU）。
            if (LiteRtNative.isMtkDevice()) {
                cdspAvailable = false
                return false
            }
            val devFiles = File("/dev").listFiles()
            val found: String? = devFiles
                ?.firstOrNull { f -> "cdsp" in f.name && f.name != "rdbg_cdsp" }
                ?.name
                ?: cdspFunctionalNodes.firstOrNull { File(it).exists() }
            val available = found != null
            logcat(LogPriority.WARN) {
                if (available) {
                    "Waifu2x: CDSP available (control node /dev/$found)"
                } else {
                    "Waifu2x: CDSP unavailable — no functional CDSP node under /dev " +
                        "(only rdbg_cdsp or none); hiding NPU models (compute DSP is switched off)"
                }
            }
            cdspAvailable = available
            return available
        }

    /**
     * Whether an NPU model entry should be offered on this device.
     *
     * Komiho (2026-09-17): the original probe only dlopen'd `libQnnHtp.so`, but those
     * libraries ship inside our own APK, so the call succeeds on **every** device —
     * including non-Qualcomm ones, where it used to leak the whole NPU group into the
     * model list and then silently fall back to Vulkan at inference time.
     *
     * The real discriminator is the on-chip HTP: a non-Qualcomm device gets no
     * `ON_CHIP` hardware device from `deviceGetPlatformInfo`, so [nativeGetQnnArchitecture]
     * reports 0. NPU entries are then hidden and stored ids normalise to [AiUpscaleModel.Default].
     */
    val isQnnRuntimeAvailable: Boolean
        get() {
            if (!libraryLoaded) return false
            return qnnRuntimeAvailable ?: run {
                val available = try {
                    nativeIsQnnRuntimeAvailable() && detectedQnnArchitecture > 0
                } catch (e: Throwable) {
                    logcat(LogPriority.WARN, e) { "Waifu2x: QNN probe failed" }
                    false
                }
                qnnRuntimeAvailable = available
                available
            }
        }

    /**
     * Detected on-chip HTP architecture (75 / 79 / 81 …), or 0 when this device has no
     * usable HTP. Probed once and cached — it dlopens the QNN runtime.
     */
    val detectedQnnArchitecture: Int
        get() {
            if (!libraryLoaded) return 0
            if (qnnArchitecture >= 0) return qnnArchitecture
            val arch = try {
                nativeGetQnnArchitecture()
            } catch (e: Throwable) {
                logcat(LogPriority.WARN, e) { "Waifu2x: QNN architecture probe failed" }
                0
            }
            logcat(LogPriority.WARN) { "Waifu2x: detected HTP architecture v$arch" }
            qnnArchitecture = arch
            return arch
        }

    /**
     * UI filter: an NPU model is offered on any device with a real Qualcomm HTP.
     * Per-generation coverage is decided separately by [contextAssetFor] / the settings
     * UI (a family that skips this device's generation simply lists no matching model).
     *
     * Non-Qualcomm hardware reports architecture 0 (no `ON_CHIP` HTP device) and stays hidden.
     * Vulkan entries are always shown (their failure path is the CPU resampler fallback).
     */
    fun isModelSupported(model: UpscaleModelSpec): Boolean = when (model.backend) {
        UpscaleModelSpec.Backend.NCNN_VULKAN -> true
        // CDSP first: no compute DSP means no model could ever run on this device.
        UpscaleModelSpec.Backend.QNN_HTP -> isCdspAvailable && isQnnRuntimeAvailable
        // MTK 走 LiteRT+NeuroPilot：SoC 支持且不在黑名单（9600 / 9600 Pro）+ litert-jni 随包可加载。
        UpscaleModelSpec.Backend.LITERT_NPU ->
            LiteRtNative.isSupportedSoc() && LiteRtNative.isLoaded
    }

    /** 本机是否存在任何 NPU 路线（决定设置页是否显示「NPU」一行）。 */
    fun isNpuAvailable(): Boolean =
        (isCdspAvailable && isQnnRuntimeAvailable) ||
            (LiteRtNative.isSupportedSoc() && LiteRtNative.isLoaded)

    /**
     * Extracts the given model's assets into the cache dir and returns its absolute path.
     *
     * Each model gets its own directory keyed by [UpscaleModelSpec.id] so switching models
     * never mixes files; [MODEL_CACHE_VERSION] invalidates previously extracted copies.
     */
    private fun prepareModel(context: Context, model: UpscaleModelSpec): String? = try {
        val dir = File(context.cacheDir, "waifu2x-models/${model.id}")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            null
        } else {
            val assets = assetsFor(context, model)
            val files = assets.list(model.assetDir).orEmpty()
            if (files.isEmpty()) {
                null
            } else {
                val versionFile = File(dir, ".model-version")
                val refresh = versionFile.takeIf { it.exists() }?.readText() != MODEL_CACHE_VERSION
                for (name in files) {
                    val out = File(dir, name)
                    if (refresh || !out.exists() || out.length() == 0L) {
                        // Komiho: atomic, same reason as the QNN contexts — several prewarm
                        // threads run through here and a half-written model file is served
                        // back on the next launch.
                        extractAsset(assets, "${model.assetDir}/$name", out)
                    }
                }
                if (refresh) versionFile.writeText(MODEL_CACHE_VERSION)
                dir.absolutePath
            }
        }
    } catch (e: Exception) {
        logcat(LogPriority.WARN, e) { "Waifu2x: failed to prepare model assets" }
        null
    }

    // JNI — see app/src/main/cpp/waifu2x_jni.cpp ---------------------------------------

    private external fun nativeInitW2xEx(
        modelDir: String,
        modelStem: String,
        scale: Int,
        precision: Int,
        fp16Arithmetic: Boolean,
        padding: Int,
    ): Boolean

    private external fun nativeProcess(bitmap: Bitmap, id: Int): Bitmap?

    /**
     * Komiho: 原生登记的「最近一次推理纯耗时」（ms，不含等锁）；-1 = 未知。
     *
     * 须**紧跟 [nativeProcess] 之后**读：原生在每次运行结束时写值，而下一个任务的写入要等它
     * 自己跑完（≥1 秒）才会发生，所以这里不会串到别人的数字。用途见 [Timing.totalWaitMs]。
     * 若 .so 里没有这个符号（例如本地 ABI 没更新）会抛 UnsatisfiedLinkError —— 调用处已兜住。
     */
    private external fun nativeGetLastInferenceMs(): Long

    /**
     * Komiho: forwards tile geometry to the running engine (`waifu2x_jni.cpp:606`).
     * Takes the engine lock, so call it only when the value actually changes.
     * `tileSleepMs` is the inter-tile cooling sleep; 0 = full speed.
     */
    private external fun nativeUpdatePerformanceConfig(tileSleepMs: Int, tileSize: Int)

    private external fun nativeDestroy()

    private external fun nativeAbortProcessing()

    private external fun nativeClearAbortProcessing()

    private external fun nativeGetProgress(): Long

    /**
     * Komiho: 原生日志环快照（见 [nativeLogs]），格式 `<epochMillis>|<level>|<tag>|<message>`。
     */
    private external fun nativeGetLogs(): String?

    /** Komiho: UI 占用标志（见 [setUiBusy]）。 */
    private external fun nativeSetUiBusy(busy: Boolean)

    /** Komiho: [id] 那次推理是否被抢占打断（见 [wasAborted]）。 */
    private external fun nativeWasAborted(id: Int): Boolean

    // Komiho: QNN/HTP — see app/src/main/cpp/waifu2x_jni.cpp -------------------------

    /** dlopens `libQnnHtp.so`; false when this device has no usable QNN runtime. */
    private external fun nativeIsQnnRuntimeAvailable(): Boolean

    /**
     * On-chip HTP architecture (75 / 79 / 81 …) read from the QNN platform info, or 0 when
     * this device has no usable HTP. This — not [nativeIsQnnRuntimeAvailable] — is what
     * separates a real Qualcomm NPU from "our own .so happened to load".
     */
    private external fun nativeGetQnnArchitecture(): Int

    /**
     * Loads a prebuilt context binary into the HTP engine.
     * Takes the engine lock; also exports `ADSP_LIBRARY_PATH` for the DSP-side Skel lookup.
     */
    private external fun nativeInitQnn(contextPath: String, nativeLibraryDir: String, padding: Int): Boolean

    /**
     * Komiho: HTP 功耗档（0 = 性能 / 1 = 平衡）。
     * 与 [nativeUpdatePerformanceConfig] 不同，这个真正作用于 QNN（见 qnn_backend.cpp 的
     * `configure_performance`）。未初始化时只记录，初始化后生效。
     */
    private external fun nativeSetQnnPowerMode(mode: Int)

    // NOTE: since 2026-09-19 the QNN arch set is **per model** ([UpscaleModelSpec.qnnArches],
    // from the plugin's `models.json`), not a host-wide constant — the host ships no
    // contexts at all. The per-device file is still resolved by [contextAssetFor].
    // Do NOT add a `companion object` here — `Waifu2x` is already a standalone `object`,
    // so a second one is a compile error: "Modifier 'companion' is not applicable inside
    // 'standalone object'".
}
