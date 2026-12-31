# MihonSY Changelog

> MihonSY is a fork of [TachiyomiSY](https://github.com/jobobby04/TachiyomiSY).
> Versioning is managed independently (restarted from 1.0.0). The update checker is
> removed — do not confuse it with the official TachiyomiSY.

[中文](./CHANGELOG.md) | [English](./CHANGELOG.en.md)

## v1.5.0 (MihonSY)

### New

- **MediaTek LiteRT NPU enhancement**: MTK devices gain a LiteRT / NeuroPilot backend. Selecting a model pre-compiles it up front with visible compile status and caches the result for reuse; falls back to GPU when unavailable.
- **Reader status bar**: the old "Show page number" option becomes a status bar with selectable page number / battery / time items, custom item order and position (bottom-left / center / bottom-right).
- **Archive folder jump**: CBZ / ZIP chapters with subfolders gain "Folders / Chapters" tabs in the chapter dialog so you can jump straight to a folder.

### Improvements

- **QNN runtime upgraded to 2.52.0**: includes V85 HTP kernels, and unlocks Dimensity 9500 (MT6993) NPU with TurboBoost scheduling.
- **LiteRT / QNN scheduling aligned**: LiteRT runs single-flight with visible-page priority and cancels stale prefetches, so fast paging no longer flashes black frames. Compiled models are highlighted, cached switches are silent, and rapid model switches are queued.
- **In-app diagnostic logging**: DiagLog and process-exit diagnostics plus native log forwarding make NPU compilation and inference timings visible in exported logs.

### Fixes

- **Webtoon side padding race**: side padding is initialized from preferences instead of starting at 0 and jumping after layout.
- **Over-eager spread auto-zoom**: spread aspect range narrowed to 1.4–1.55 so 16:9 / 16:10 single-page landscapes are no longer zoomed and cropped.
- **CPU resampling status badge**: timing is recorded for CPU resampling modes, so the badge no longer stays "skipped" and pages are not recomputed repeatedly.
- **Upstream fixes**: syncs mihon / SY fixes for tracking, backups, downloads and extension installs, hardens page-preview compatibility, and adds a clear error when a chapter CBZ cannot be created.

## v1.4.0 (MihonSY)

### New

- **Image brightness / contrast / gamma controls**: the reader filter now offers brightness, contrast, gamma and custom screen-brightness sliders.
- **QNN power modes**: NPU image enhancement gains selectable QNN power modes (Performance / Balanced).

### Improvements

- **ZIP central-directory index**: CBZ / ZIP chapters are indexed via their central directory for faster open and page jumping.
- **Backup compatibility**: default protobuf fields are now written, so restores keep all settings when moving between SY and Mihon.
- **Page-preview caching**: previews use a stable cache key — E-Hentai / nhentai thumbnails no longer expire or overwrite each other because of temporary URLs.

### Fixes

- **Cross-chapter split pages**: pager insert pages are scoped to their chapter, no more wrong pages across chapters.
- **Crash from delayed taps after closing webtoon**: a late single-tap callback no longer triggers layout on a detached view.
- **Missing chapter when scanlator filter is active**: the current chapter falls back instead of crashing when filtered out.
- **Page slider jitter**: the slider no longer jumps when the page-number width changes.
- **MangaDex login**: login and logout requests now carry the rewritten User-Agent.
- **Network log redaction**: Authorization / Auth headers are masked in debug logs.
- **Download ownership for same-named sources**: when a placeholder and an installed source share a name, downloaded chapters are no longer reported as missing or re-downloaded.

## v1.3.0 (MihonSY)

### New

- **Page-turn animation for paged mode**: paged reading now offers "Slide / Cover / Page-flip" transitions.
- **Paper reading backgrounds**: new "Parchment / Kraft" reading backgrounds.
- **Page number position**: choose bottom-left / center / bottom-right; the edge positions automatically
  clear the rounded screen corners.
- **Double-tap zoom toggle for paged mode**: turning it off makes taps more responsive; zoom with two fingers.

### Improvements

- **Byte-path decoding**: size probing and full-image decoding no longer hand Java streams to the system
  decoder, avoiding the Android 17 SIGSEGV some devices hit when opening tall pages.
- **Tighter auto-zoom**: only true double-page spreads (aspect ratio 1.3–1.8) auto-zoom; 2:1 illustrations
  are no longer stretched to fill the screen height.
- **Double-page pairing and resume position**: pairing is computed from the current page; rotating or
  switching reading mode no longer lands one page off, and no longer jumps back to an old page.
- **Enhancement queue reworked**: fast paging in paged mode no longer leaves pages without enhancement.
- **Firebase telemetry and GMS dependencies removed**: startup no longer loads Google services.

### Fixes

- **Empty-category crash, lost extension replacement, legacy DB column names** — all fixed.
- **Startup sync**: multi-process races resolved; newly added categories now refresh.

## v1.2.0 (MihonSY)

### New

- **Multi-device sync redesigned (WebDAV)**: rebuilt around WebDAV — library, reading
  history, bookmarks and settings sync in real time, for a consistent reading experience
  across devices.
- **Bookmarks**: new bottom "Bookmarks" tab that gathers page bookmarks from every title
  and can jump straight to them.
- **Deep crop edge**: improved crop algorithm — the crop can now cut through watermarks and
  page numbers.

### Improvements & Fixes

- **Added NPU models Real-CUGAN Pro / SE** — install the updated model pack to use them.
- **Improved AI-enhancement scheduling, Vulkan inference and progress-bar dragging performance.**
- **Reading history now shows progress** — pages read / total pages.
- **Auto-webtoon sticks per title**: once detected, following chapters no longer flip back
  one by one.
- **Continue reading follows reading history** instead of chapter list order.
- **Chapter cache self-heals**: a missing cache file is downloaded again, and the retry that
  did nothing was fixed.
- **Fixed a crash and a blocked restore** caused by the notification builder being shared
  across threads.

## v1.1.0 (MihonSY)

### New

- **AI upscaling**: image enhancement now includes AI upscaling (GPU / NPU).
  Base implementation ported from
  [mihon_img_upscale](https://github.com/HaoweiLi97/mihon_img_upscale).
- **Reader preload settings**: page-based and webtoon modes can now set how many
  pages / screens to preload.
- **Webtoon mode**: added an ease-out animation.

### Improvements & Fixes

- **Webtoon tap handling**: taps now trigger instantly — snappier and more
  responsive.
- **CBZ reading optimized**: downloaded chapters are now read on demand instead
  of mapping the whole archive into memory, and the global read lock is gone —
  smoother when enhancement and page loading run concurrently, lower memory
  usage.
- **Enhanced badge**: the enhancement status indicator now shows the backend
  actually used and its timing per page.

## v1.0.7 (MihonSY)

### Improvements & Changes

- **Image enhancement reworked — done in milliseconds, no more black screen.**
- **Removed the Spline36 algorithm (poor results).**

## v1.0.6 (MihonSY)

### New

- **Two new enhancement algorithms**: Catmull-Rom and Spline36 (selectable
  alongside Lanczos3, all supporting 1.5x / 2x / 2.5x / 3x). Catmull-Rom is
  sharper, Spline36 reconstructs more detail — pick by preference.

## v1.0.5 (MihonSY)

### Improvements & Fixes

- **Downloaded chapters can be enhanced too**: enabling image enhancement no
  longer crashes the reader on downloaded CBZ chapters — they now enhance
  normally.

## v1.0.4 (MihonSY)

### Improvements & Fixes

- **Image enhancement rework**: enhancement now works in every reading mode
  (paged, webtoon, long-strip); when enhancement is off, the original
  full-resolution direct decode is restored, so quality and performance are
  unaffected.
- **Lanczos3 much faster**: decode at view size + separable convolution
  (~12x faster); a new **2.5x** scale preset (1.5x / 2x / 2.5x / 3x).
- **New enhancement status display**: a new independent toggle "Show enhancement
  status" (off by default) under Image enhancement; when enabled, a bottom-left
  overlay shows the elapsed enhancement time (OK when done) for performance
  observation.
- **Webtoon tap-scroll distance fixed on tablets**: the scroll distance now uses
  the actual visible reader height instead of the physical screen height — on
  tablets a "one screen" tap scrolled only ~1/3 before; now it scrolls a full
  screen (all presets: half / 3/4 / full).

## v1.0.3 (MihonSY)

### Improvements & Fixes

- **Webtoon tap-scroll tuning**: the "full screen" preset now scrolls one screen
  height minus a 23dp peek margin — each tap scrolls a complete screen with a
  sliver of the next page visible at the bottom; the "half" and "3/4 screen"
  presets are unchanged.
- **Removed** the 1.0.2 "snap-to-page-boundary" behavior (it made the scroll
  distance drift from the setting; rolled back).

## v1.0.2 (MihonSY)

> Based on TachiyomiSY 1.13.2 upstream source (self-developed update, not an upstream sync).

### Improvements & Fixes

- **Webtoon tap-scroll snaps to page boundary**: after the tap-scroll animation ends
  (or an instant jump), the view auto-aligns to the nearest page top (advancing to the
  next page if past the halfway point) — scrolling always settles on a whole page, with
  a feel closer to ComicScreen. Tap-scroll distance (half / 3/4 / full screen) and
  animation duration settings are unchanged.
- **Onboarding cleanup**: the "Send crash reports" and "Share analytics" toggles are
  hidden from the welcome screen (code kept, UI commented out).

### Changes

- Release pipeline: APK assets renamed to `mihonsy-x.y.z-abi.apk`; release notes now
  automatically include both Chinese and English changelog sections.

## v1.0.1 (MihonSY)

> Based on TachiyomiSY 1.13.2 upstream source.

### New Features

1. **Webtoon feature pack**
   - **Tap-to-scroll settings**: tap scroll distance — half screen / 3/4 screen / full
     screen (3 options); scroll animation — constant-speed animation (linear
     interpolation), adjustable duration (0–1000ms, default 250ms), 0ms = instant jump.
   - **Auto-webtoon detection**: keeps the original tag-based detection (tags containing
     webtoon / long strip, etc.); new aspect-ratio detection inspects the first 5 pages —
     if any is a long strip (height/width > 2.5) the reader switches to webtoon mode
     automatically, including chapters that open with a horizontal cover followed by
     tall strips.
   - **Original-resolution display**: webtoon mode gains an "Original resolution" toggle
     that renders images at 1:1 original pixels without scaling; in paging mode you can
     pick "Original size" in the zoom type.

2. **Komga progress sync changed to per-book marking**
   - Progress no longer uses the cumulative endpoint (which marked chapters 1–N as read);
     it now PATCHes the **actually read chapter** per book
     (`PATCH /api/v1/books/{id}/read-progress`), so other chapters are unaffected.

3. **Image enhancement (lightweight, no heavy models)**
   - Built-in **Anime4K** (GPU shader, Fast / High / Ultra) and **Lanczos3** (classic
     resampling) algorithms, tuned for webtoon/manga line art; does not include heavy
     models such as waifu2x / Real-CUGAN / Real-ESRGAN — fast to load, low memory usage.

4. **Download compatibility (卓易通 / HarmonyOS)**
   - For file systems that do not support SAF `renameDocument` (e.g. the HarmonyOS 卓易通
     compatibility layer), downloads now fall back to "copy to target + delete temp file",
     so they no longer stick at `.tmp` and fail.
   - Code ported from [zsyou/mihon-harmony](https://github.com/zsyou/mihon-harmony).

### Improvements & Fixes

- **Tap-scroll animation optimization**: replaced the previous `smoothScrollBy` path with
  a constant-speed linear animation — scrolling is smoother with no jank; a new tap cancels
  the running animation, so rapid taps never fight.
