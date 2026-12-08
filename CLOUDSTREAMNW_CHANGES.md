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

### 2026-12-09 — Account Selector: Light Mode Option & Unlimited Mode Toggle

- **Light Mode Option (`AccountScreen.kt`, `res/drawable-nodpi/light_mode_scenery.jpg`, `res/values/strings.xml`):** Added a **Light Mode** circular avatar option immediately after the **Add account** button in the account selector row, featuring an alpine lake sunrise scenery image (placeholder UI — no action wired yet).
- **Unlimited Mode Toggle (`AccountScreen.kt`, `AccountViewModel2.kt`, `AccountSelectActivity2.kt`, `DataStoreHelper.kt`):** Added an **Unlimited Mode** switch right beside the Edit icon in the account selector top bar. Its on/off state is persisted via `DataStoreHelper.unlimitedMode` (`data_store_helper/unlimited_mode`) so it is remembered across restarts.

### 2026-12-09 — Initial Fork Setup & Build Toolchain

- **JDK 21 Build Toolchain (`gradle/libs.versions.toml`):** Updated `jdkToolchain` from `17` to `21` so the project builds directly with Android Studio's bundled JDK 21 (JBR) while keeping `jvmTarget = "11"`.
- **Feature Change Log (`CLOUDSTREAMNW_CHANGES.md`):** Added this dedicated log to track all new features and additions in `CloudStreamNW` without conflicting with upstream files.
