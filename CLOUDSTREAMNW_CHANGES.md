# CloudStreamNW — Feature & Change Log

> [!CAUTION]
> **WARNING FOR FUTURE AGENTS:**
> Whenever you add **any new feature, capability, or fork-specific addition** to this repository, you **MUST** record it in this file (`CLOUDSTREAMNW_CHANGES.md`) before concluding your task.
>
> **Do NOT update this file for bug fixes.** Only log new features and intentional additions/changes.

---

## Fork Info

- **Repository:** https://github.com/amits2249/CloudStreamNW
- **Upstream:** https://github.com/recloudstream/cloudstream
- **Base Commit:** `4e4ab084` (`v4.9.1`, `versionCode=68`)

---

## Changes

### 2026-12-09 — Unlimited Mode: Full-Video Disk Caching & Seek-Prioritized Prefetcher

- **Unlimited Video Cache (`UnlimitedVideoCacheManager.kt`, `CS3IPlayer.kt`):** When **Unlimited Mode** is enabled, online VOD playback (HLS, DASH, and progressive MP4/MKV streams) runs through a dedicated disk `SimpleCache` (`cacheDir/exoplayer_unlimited`, up to 8 GB / 50% of free storage) shared with a background prefetcher:
  - Continuously downloads and caches the entire video to disk so seeking back and forth replays directly from cache without re-buffering.
  - Yields briefly while ExoPlayer is buffering after a seek so immediate playback gets full bandwidth.
  - Immediately cancels old prefetch work on every seek and prioritizes caching from the newest seek position forward to the end of the video.
  - Once `[playhead .. end]` is fully cached, automatically sweeps from the beginning forward to fill every remaining uncached gap until 100% of the video is cached on disk (skipping live/dynamic streams).

### 2026-12-09 — Account Selector: Light Mode Option & Unlimited Mode Toggle

- **Light Mode Option (`AccountScreen.kt`, `res/drawable-nodpi/light_mode_scenery.jpg`, `res/values/strings.xml`):** Added a **Light Mode** circular avatar option immediately after the **Add account** button in the account selector row, featuring an alpine lake sunrise scenery image (placeholder UI — no action wired yet).
- **Unlimited Mode Toggle (`AccountScreen.kt`, `AccountViewModel2.kt`, `AccountSelectActivity2.kt`, `DataStoreHelper.kt`):** Added an **Unlimited Mode** switch right beside the Edit icon in the account selector top bar. Its on/off state is persisted via `DataStoreHelper.unlimitedMode` (`data_store_helper/unlimited_mode`) so it is remembered across restarts.

### 2026-12-09 — Initial Fork Setup & Build Toolchain

- **JDK 21 Build Toolchain (`gradle/libs.versions.toml`):** Updated `jdkToolchain` from `17` to `21` so the project builds directly with Android Studio's bundled JDK 21 (JBR) while keeping `jvmTarget = "11"`.
- **Feature Change Log (`CLOUDSTREAMNW_CHANGES.md`):** Added this dedicated log to track all new features and additions in `CloudStreamNW` without conflicting with upstream files.
