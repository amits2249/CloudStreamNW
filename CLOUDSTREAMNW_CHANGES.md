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

### 2026-12-11 — Unified Download Server Picker with Live Validation & File Size in MB

- **Unified Download Server Picker (`DownloadServerPickerDialog.kt`, `GeneratorPlayer.kt`, `ResultViewModel2.kt`):**
  - Replaced the legacy Result-page download mirror dialog and unified both the **Player episode drawer** long-press download icon and **main/Result page** movie & episode long-press download icons onto a single live-updating `DownloadServerPickerDialog`.
  - Streams downloadable servers in live, probes each server in parallel (bounded 6-way OkHttp pool, cleanly cancelled on close) to validate reachability and show file size strictly in **MB** directly on each server row (`✓ 1700 MB`, `✓ 842 MB` for direct files via `HEAD` + `Range: bytes=0-1023` fallback, `✓ ~610 MB` estimated for HLS/DASH playlists, parsed/verified badges for Torrent/Magnet links, and `✗ HTTP 404` / `✗ Timeout` / `✗ HTML page` for dead servers), auto-sorting live from largest MB at top to smallest below (with invalid servers pushed to the bottom), plus a per-file **Use 8T (8-Thread Download)** toggle (with automatic 1T fallback if a host doesn't support Range/parallel sockets), a live **Active Download control card** when that file is already downloading/paused/queued (showing downloaded MB / total MB, percentage progress bar, live download speed, ETA, **Pause / Resume**, **Restart** from byte 0 on the same server, and instant **Cancel**), and a one-tap **Recheck** button.

### 2026-12-11 — Player Sleep Mode (1-Hour Inactivity Warning, Auto-Pause & Screen Lock)

- **Player Sleep Mode (`PlayerSleepModeManager.kt`, `SleepModeDeviceAdminReceiver.kt`, `settings_player.xml`, `SettingsPlayer.kt`, `FullScreenPlayer.kt`, `MainActivity.kt`, `AndroidManifest.xml`):**
  - Added a **Sleep mode** switch under **Settings → Player** (`sleep_mode_key`, **ON by default**) plus an optional one-tap **Instant screen lock permission** preference (`DeviceAdminReceiver` with `force-lock` policy only).
  - Tracks continuous playback time without user interaction (`1 hour`, resetting immediately on any screen touch, swipe, button tap, or hardware key press, and pausing while video is paused).
  - After 1 hour of unattended playback, displays a full-screen 60-second countdown warning overlay (`"Are you still watching? Touch anywhere on the screen within 1 minute to keep playing"`). Tapping anywhere cancels and resets the 1-hour timer; if untouched for 60 seconds, playback pauses immediately, `FLAG_KEEP_SCREEN_ON` is cleared, and the device locks instantly via `DevicePolicyManager.lockNow()` (or dims and moves to background for system screen-off lock if Device Admin is not granted).

### 2026-12-10 — Player Episode Drawer Long-Press Download Server Picker

- **Long-Press Download Server Selector in Player Episode Drawer (`GeneratorPlayer.kt`):**
  - Long-pressing the download icon on any episode inside the player's episode overlay (`ACTION_DOWNLOAD_MIRROR`) now opens a live-updating server picker dialog (`showDownloadServerPickerFromPlayer`), instantly showing already-resolved online servers for the current episode or streaming downloadable servers live via `RepoLinkGenerator` (`LOADTYPE_INAPP_DOWNLOAD`, including HTTP/HLS/Torrent/Magnet) so you can choose the exact server to download from.

### 2026-12-10 — GLES 3.2 Compute MEMC + RIFE v4.6 Vulkan Neural AI Frame Generation, Full SVP Options & Android AFR

- **Two-Engine Zero-Copy Frame Generation Stack (`ui/player/framegen/`, `jniLibs/arm64-v8a/librife_vulkan.so`, `assets/rife/flownet.{param,bin}`, `CS3IPlayer.kt`, `FullScreenPlayer.kt`, `StatsForNerdsOverlay.kt`):**
  - Replaced legacy multi-shader modes with two focused, clean engines inside Media3's `GlShaderProgram`:
    1. **Compute MEMC (SVP-Style, `FrameGenComputeEngine.kt`):** 100% zero-copy OpenGL ES 3.2 Compute Shader pipeline with 16-tap anti-aliased pyramid, shared-memory global camera-pan (`pglobal`) + scene-change detector, coarse-to-fine 4×4 Walsh-Hadamard SATD block matching (`pzero`, `pglobal`, coarse `pnbour`, temporal `prev` predictor, optional half-step local refinement), per-level 3×3 vector median, occlusion/divergence/bad-area analysis, and all 6 SVP shaders (`1 - Fastest`, `2 - Sharp`, `11 - Simple Lite`, `13 - Standard`, `21 - Simple`, `23 - Complicated`).
    2. **RIFE v4.6 AI (Neural, `FrameGenRifeEngine.kt` + `librife_vulkan.so`):** Pre-trained MIT RIFE v4.6 (`IFNet` + `rife.Warp`) accelerated via **ncnn Vulkan FP16** on GPU, predicting bidirectional neural flow + learned Sigmoid occlusion mask at compact multiple-of-32 flow resolution (`256p–540p`) and zero-copy warping native full-resolution frames on GLES.
- **Complete SVP-Style Options & Adaptive Screen Refresh Rate (`FrameGenConfig.kt`, `FrameGenDialog.kt`, `FrameGenAfrHelper.kt`, `DataStoreHelper.kt`):**
  - Exposes all SVP Player controls: Target Rate (`To screen`, `×2`, `×2½`, `×3`, `×4`, `48 / 60 / 72 / 90 / 96 / 120 / 144 fps`), Automatic Options Selection (`Performance ↔ Quality` `-50..+50`, `Optimized for Animation`, `Artifacts Masking` `None..Strong`), Manual Rendering (`Interpolation mode`: `Adaptive` / `Uniform` / `1.5m`, `SVP Shader` or `RIFE AI Scale`, `Artifacts Masking`, `Scene Change`: `Blend` / `Repeat`), Manual Motion Vectors (`Precision`: `2px / 1px / 0.5px`, `Grid`: `32px..6px`, `Decrease grid step`, `Search radius`), and `Pre-FRC downscale` (`Disabled / To screen / 1080p / 720p`).
  - Added **Android AFR (`FrameGenAfrHelper.kt`)** using `WindowManager.LayoutParams.preferredDisplayModeId` and `setSustainedPerformanceMode(true)` to lock the display hardware refresh rate to match the interpolated target FPS and eliminate pulldown judder.
- **Top Post-FrameGen FPS Overlay (`fragment_player.xml`, `FullScreenPlayer.kt`, `CS3IPlayer.kt`):**
  - Toggleable compact `"FPS: 60"` readout at the top-right corner showing real-time post-FrameGen output FPS (or live native FPS when off).

### 2026-12-10 — Unlimited Mode Toggle in Stats for Nerds, Light Mode Recents Privacy & Multi-Thread Caching Hardening

- **Unlimited Mode Toggle Inside Stats for Nerds (`layout_stats_for_nerds.xml`, `StatsForNerdsOverlay.kt`, `CS3IPlayer.kt`):**
  - Added a direct **Unlimited Mode** switch inside the player's **Stats for Nerds** menu that toggles `DataStoreHelper.unlimitedMode` and seamlessly reloads the active stream at the exact current playback position.
- **Light Mode Recents Thumbnail Protection (`LightModeAutoCloseManager.kt`):**
  - Automatically applies `WindowManager.LayoutParams.FLAG_SECURE` and `setRecentsScreenshotEnabled(false)` (Android 13+) across all active Activities whenever Light Mode is active so the Recents overview hides/blanks the app thumbnail, and restores normal thumbnails immediately upon exiting Light Mode.

### 2026-12-09 — Persistent Auto Download Next Episode & Home Top Storage Pill

- **Persistent Auto Download Next Episode with Server Matching (`DataStoreHelper.kt`, `StatsForNerdsOverlay.kt`, `layout_stats_for_nerds.xml`, `FullScreenPlayer.kt`, `GeneratorPlayer.kt`, `DownloadObjects.kt`, `DownloadManager.kt`):**
  - Added a persisted **Auto Download Next Ep** toggle inside the player's **Stats for Nerds** panel (`DataStoreHelper.autoDownloadNextEpisode`, saved across episodes and restarts).
  - When enabled: if the current episode is fully cached (100%) and not yet in Downloads, it exports the current episode to Downloads first, then automatically queues the next episode.
  - Passes the active server's `source`, `name`, and `type` as preferred-server hints on `DownloadQueueItem` so `DownloadManager` prioritizes the same kind of server first on the next episode and seamlessly falls back to other servers if unavailable.
- **Home Top Storage Pill & Cleanup Dialog (`HomeStorageManager.kt`, `fragment_home_head.xml`, `HomeParentItemAdapterPreview.kt`, `HomeFragment.kt`):**
  - Added a compact top storage pill on the Home screen header showing live **Cache** and **Downloads** sizes with icons, refreshed automatically on Home resume.
  - Clicking the pill opens a **Storage & Cache** breakdown dialog (Video Cache, Torrent Cache, App Cache, Saved Downloads count/size/folder, and Device Free Space) with confirmation-gated **Clear Cache** and **Delete All Downloads** actions.

### 2026-12-09 — Direct Torrent Playback (No Warning Dialog) & Full Torrent/Magnet Download Support

- **Direct Torrent Playback (`CS3IPlayer.kt`, `Torrent.kt`):**
  - Removed the per-session torrent warning confirmation dialog (`play_torrent_button` / `torrent_info`) and preferred-media gate so clicking any torrent/magnet link starts streaming immediately.
- **Full Torrent & Magnet Downloading Everywhere (`IGenerator.kt`, `DownloadManager.kt`, `Torrent.kt`, `ResultFragmentPhone.kt`):**
  - Added `ExtractorLinkType.TORRENT` and `ExtractorLinkType.MAGNET` to `LOADTYPE_INAPP_DOWNLOAD` so all download entry points (Result movie/episode buttons, Batch Download, Download Mirror picker, Player Episode Drawer) support torrents.
  - Enabled download buttons on `ResultFragmentPhone` for torrent providers even when a plugin reports `hasDownloadSupport = false`.
  - Wired `DownloadManager.downloadSingleEpisode` to transform torrent/magnet links via the embedded `TorrServer` (`Torrent.transformLink`, now background-safe via `CloudStreamApp.context`), auto-detect the real container extension (`.mkv`, `.mp4`, etc.), download sequentially over a single long-timeout HTTP stream with byte-accurate resume on stalls, and safely release the torrent hash when done without interrupting active playback.

### 2026-12-09 — Auto Download Toggle, Hybrid Partial-Download Caching, Player Episode Downloads & Next-Episode Bar

- **Pinned Cached/Downloaded Servers + Background Resolution (`PlayerGeneratorViewModel.kt`, `ExtractorLinkGenerator.kt`, `SearchHelper.kt`, `CS3IPlayer.kt`):**
  - Fully downloaded episodes always play immediately from local disk (highest priority at the top of the Source menu, zero internet needed), even when launched from the online episode list or Home Continue Watching.
  - 100%-cached episodes in Unlimited Mode pin their `⚡ Cached` server right at the top for instant offline-capable playback while continuing to resolve all normal online servers & subtitles silently in the background.
- **Session-Only Auto Download Toggle + Backfill & Direct Cache-to-Downloads Export (`UnlimitedVideoCacheManager.kt`, `StatsForNerdsOverlay.kt`, `GeneratorPlayer.kt`, `layout_stats_for_nerds.xml`):**
  - Added a per-video **Auto Download** switch inside the **Stats for Nerds** menu that is never saved for the next video.
  - When toggled ON, after caching forward from the playhead, Unlimited Mode automatically backfills any uncached bytes/segments before the playhead until 100.0% is cached, then exports the complete file directly from `SimpleCache` into Downloads (zero re-downloading from the internet) and registers it in the Downloads tab.
- **Hybrid Partial-Download Playback & Completion (`UnlimitedVideoCacheManager.kt`):**
  - Opening an episode that has a partially downloaded progressive file automatically imports the already-downloaded prefix into `SimpleCache`, plays and caches only the remaining bytes in parallel, and automatically finishes writing the completed file to Downloads.
- **Removed Skip OP, Replaced with Next Episode + Player Episode Drawer Downloads (`GeneratorPlayer.kt`, `FullScreenPlayer.kt`, `player_custom_layout*.xml`):**
  - Permanently hid the **Skip OP** button across phone and TV layouts and display **Next Episode** whenever a next episode is available.
  - Enabled live download buttons on every episode row inside the player's side episode drawer (and fixed a drawer-close overlay state bug; tapping download on the currently playing 100%-cached episode exports it straight from disk).

### 2026-12-09 — Instant Start on First Resolved Server (Background Server Resolution)

- **Fast Start + Background Link Resolution (`GeneratorPlayer.kt`):** Playback now starts automatically as soon as the very first usable server resolves (without waiting for every remaining server or needing to tap "Skip loading"), while all other servers and subtitles continue resolving in the background. If the first server fails while other servers are still resolving, the player waits smoothly and automatically tries the next server as soon as it resolves (including higher-priority mirrors that finish resolving after playback began). Opening the Source menu while servers are still resolving also updates the server list live.

### 2026-12-09 — Instant Offline Cached Playback (Zero Link Loading)

- **Instant Offline Playback for 100%-Cached Episodes (`UnlimitedVideoCacheManager.kt`, `CS3IPlayer.kt`, `PlayerGeneratorViewModel.kt`, `GeneratorPlayer.kt`, `ExtractorLinkGenerator.kt`, `SearchHelper.kt`):**
  - When an episode/movie is 100% cached in Unlimited Mode, reopening it (from Home **Continue Watching** or from the episode list) skips link scraping, skips `ResultFragment` network requests, and plays directly from `SimpleCache` on disk in ~0.1s — even completely offline / in Airplane Mode.
  - Stable progressive cache keys match existing cached entries by episode + source + quality + normalized server/torrent name (ignoring volatile numbers like Torrentio seeder counts or expiring signed URL tokens), preventing re-downloads after restarts.
  - Includes a `"Load online sources"` option in the Source menu if the user wants to switch to a different online server while playing a cached episode.

### 2026-12-09 — Light Mode 15-Minute Auto-Close on Minimize or Screen Lock

- **Automatic Light Mode Timeout (`LightModeAutoCloseManager.kt`, `CloudStreamApp.kt`, `MainActivity.kt`, `DataStoreHelper.kt`, `GeneratorPlayer.kt`, `UnlimitedVideoCacheManager.kt`):** Automatically exits Light Mode silently back to the Default Account if Light Mode is left active while the app is minimized or the screen is locked for **15 minutes** (does not affect active viewing or normal accounts). Combines monotonic `SystemClock.elapsedRealtime()` (ticks through Doze/deep sleep), persisted wall-clock fallback (survives background process death), an active background timer, and `ACTION_SCREEN_OFF`/`ACTION_SCREEN_ON`/`ACTION_USER_PRESENT` + `ActivityLifecycleCallbacks` so that after 15 minutes away it immediately stops any active Light Mode prefetcher, releases ExoPlayer and cancels its media notification, resets the active account to Default Account without a toast, and pops the navigation backstack cleanly to Home before any Light Mode screen can render on return.

### 2026-12-09 — Direct Channel Deletion in Channel Selector

- **Inline Channel Delete Action (`HomeFragment.kt`, `sort_bottom_single_provider_choice.xml`):** Added a delete (trash) icon right next to each downloaded extension channel in the Home channel selector (`selectHomepage`). Tapping it shows a confirmation dialog (also warning if multiple channels share the same `.cs3` plugin file), deletes and unloads the plugin via `PluginManager.deletePlugin`, cleans up pinned entries, refreshes the selector list live, and switches Home cleanly if the active channel was deleted.

### 2026-12-09 — 8-Thread IDM Caching, Yellow Cache Bar, Stats for Nerds & Download MB Progress

- **8-Threaded 30-Second Window IDM Prefetcher (`UnlimitedVideoCacheManager.kt`, `CS3IPlayer.kt`, `RequestsHelper.kt`):** Upgraded Unlimited Mode caching to an 8-worker 30-second window scheduler that downloads 8 consecutive 30-second blocks in parallel forward from the playhead to the end of the video (stopping cleanly once the forward section is cached, and only caching earlier uncached sections forward if the user seeks back to them). Automatically falls back to 1 thread if a host rate-limits or rejects concurrent connections. Raised OkHttp `maxRequestsPerHost` to `16` (with a 16-connection pool), routed Unlimited Mode playback through OkHttp to avoid Cronet's 6-socket HTTP/1.1 cap, and replaced Cronet's single-threaded callback executor with a cached thread pool so all 8 streams execute truly in parallel.
- **Yellow Multi-Range IDM Cache Bar (`UnlimitedCacheBarView.kt`, `player_custom_layout*.xml`, `PlayerView.kt`):** Replaced the single white buffered indicator on the seekbar (when Unlimited Mode is ON) with a dedicated multi-range yellow cache bar placed directly underneath the seekbar, rendering every cached region and live active threads across the full timeline.
- **Slide-In "Stats for Nerds" Side Panel (`StatsForNerdsOverlay.kt`, `layout_stats_for_nerds.xml`, `FullScreenPlayer.kt`, `fragment_player*.xml`, `CS3IPlayer.kt`):** Added a **Stats for Nerds** button to the player menu that smoothly slides in a YouTube-desktop-style panel from the right showing a read-only selectable video URL box + Copy button, a **Pause / Resume** button to control Unlimited Mode background caching live, a **live Cache Threads slider (`1–48T`, selected count shown in front of the bar, remembered per-profile for the last played video alongside its cache and reset to `8T` for any new video, with live non-disruptive worker scaling, staggered ramp-up, graceful adaptive host step-down, and OkHttp `maxRequestsPerHost = 72`)**, live yellow cache bar, MB downloaded / total MB, live download speed, active threads, segments/chunks, disk cache usage, video container/codec format (`MKV`/`MP4`/`HEVC`/`AVC`/`AV1`), HDR & color metadata (`Dolby Vision`/`HDR10 (PQ)`/`HLG`/`SDR`, bit depth, `BT.2020`/`BT.709`, color range), resolution, FPS, dropped frames, RAM buffer health, and referer.
- **Multi-Threaded Downloading Setting & Live MB Download Progress (`DevicePreferenceStore.kt`, `SettingsGeneralScreen.kt`, `DownloadManager.kt`, `BaseFetchButton.kt`, `DownloadButton.kt`, `download_button_layout.xml`):** Added a **Multi-threaded downloading (8 threads)** toggle in General Settings (ON by default). Applies anytime for regular downloads (with or without Unlimited Mode) and during playback only when Unlimited Mode is enabled. Updated download buttons to display live `Downloaded MB / Total MB` progress.

### 2026-12-09 — Light Mode Private Partition & Hidden Always-On NSFW Extension Support

- **Always-On Hidden NSFW Extension Support (`MainActivity.kt`, `DevicePreferenceStore.kt`, `SettingsGeneralScreen.kt`, `SettingsProviders*.kt`, `SetupFragmentMedia.kt`):** Enabled `MainAPI.settingsForProvider.enableAdult` permanently in code and removed the `Enable NSFW on supported Extensions` toggle and NSFW preferred-media options from Settings UI.
- **Password-Gated Light Mode (`AccountScreen.kt`, `AccountViewModel2.kt`, `AccountSelectActivity2.kt`, `DataStoreHelper.kt`):** Clicking **Light Mode** opens an on-screen numberpad (0–9, backspace, and explicit **Enter** button, with no password-length hints). On first entry, the user creates and confirms their own numeric password, which is stored as a random-salted `PBKDF2WithHmacSHA256` hash in `DataStoreHelper.lightModePassHash`. Cold startup resets to the default account so Light Mode can never be re-entered without the password.
- **Strict Normal vs. Light Mode Isolation (`MainAPI.kt`, `DataStoreHelper.kt`, `AppContextUtils.kt`, `HomeFragment.kt`, `HomeViewModel.kt`, `SearchFragment.kt`, `ExtensionsViewModel2.kt`, `ExtensionsScreen.kt`, `PluginsViewModel.kt`, `SettingsFragmentScreen.kt`):**
  - Default and all user-created accounts show zero NSFW websites, zero NSFW extensions, and no NSFW filter chips.
  - Light Mode runs in its own isolated account partition (`keyIndex = -69`) showing exclusively NSFW websites, NSFW extensions, and NSFW search/home filters.
- **Full History & Bookmarks in Light Mode (`GeneratorPlayer.kt`, `DataStoreHelper.kt`):** Enabled saving playback progress, Continue Watching, watch history, search history, and bookmarks inside Light Mode's isolated partition, completely separate from normal accounts.

### 2026-12-09 — Unlimited Mode: Full-Video Disk Caching & Seek-Prioritized Prefetcher

- **Unlimited Video Cache (`UnlimitedVideoCacheManager.kt`, `CS3IPlayer.kt`, `SettingsPlayerScreen.kt`):** When **Unlimited Mode** is enabled, online VOD playback (HLS, DASH, and progressive MP4/MKV streams) runs through a dedicated uncapped disk `SimpleCache` (`cacheDir/exoplayer_unlimited`, `NoOpCacheEvictor`) shared with the background prefetcher:
  - **Per-Profile Last-Played Retention:** Automatically retains the last played video's cache independently for each profile (Default, Light Mode, custom accounts) across app restarts so reopening the same video skips re-downloading, while pruning previous videos on that profile when a new video starts.
  - **Clean Clear Cache Integration:** Stored strictly inside `context.cacheDir/exoplayer_unlimited` (including per-profile index files) with automatic external wipe detection, so clearing cache from Android App Settings or in-app Player Settings deletes all cached video data cleanly.
  - **Corrupt-Chunk Auto-Recovery:** If a cached chunk or HLS/DASH segment becomes corrupted on disk and triggers a parser, decoder, or cache I/O error at playback, automatically evicts the affected cached span(s) around the playhead (up to 2 attempts with widening window + header fallback) and seamlessly re-downloads fresh data from the upstream source, while discarding partial failed segment writes during prefetch.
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
