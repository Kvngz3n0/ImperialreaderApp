# Imperial Reader for Android

Imperial Reader is an Android reader for manga, manhwa, comics, EPUBs, and web novels, with support for anime and other media. It combines online sources and book catalogs with a local library, downloads, reading history, and backups.

The [V18 APK on the V9 release](https://github.com/Kvngz3n0/ImperialreaderApp/releases/tag/V9) has version code 28. This branch builds on V18 source with version code 29 and supports Android 8.0 / API 26 and later. That source includes theme settings in backup/restore, a persistent retryable download queue, HLS subtitle sidecars, and refreshed MangaHot, MangaTown, ManhwaHub, Wattpad, and E-Hentai handling. Updates require the same signing certificate; do not uninstall without first backing up app data.

This maintenance branch prepares V18.2 (version code 38), not yet released. It preserves the V18 package ID and signing workflow and includes the sharing, migration, library-layout, and reader fixes described below. Device verification is still required.

The V19 MegaPlay WebVTT subtitle discovery and sidecar download changes are also backported for Anikoto and AnimePahe. Available captions can be selected with the native player subtitle control; AnimePahe's online WebView player has separate controls. Existing downloads without sidecars must be deleted and downloaded again; playback and provider availability still need device verification.

## Current features

### Browse and search

- Browse aggregated **Latest**, **Novels**, **Media**, and **Adult** feeds. Search in Browse stays in the current section and respects the configured search concurrency. Pull down to refresh; additional pages and retries load automatically.
- Manage reading and media sources and open the **Novel catalogue** from Browse's three-dot menu. Add custom WordPress-based sites and enable or disable sources.
- Search the library and available sources with Global Search. Results load progressively, can be retried after temporary source failures, and can be filtered or grouped by title/source.
- Browse built-in EPUB, PDF, and web-novel catalogs in **Browse → Novels**. Catalogs without a latest feed use popular listings. Imperial Reader does not install or execute Mihon/Keiyoushi APK extensions.
- The Adult Browse tab, sources, and applicable ratings are hidden by default until enabled in Settings with age confirmation. Hiding the tab does not remove Adult library entries or downloads.
- Mixed-content providers without per-entry ratings cannot be reliably separated: MangaDex can show adult-rated results in Latest when 18+ is enabled.
- Entry counts and source failure details are hidden by default; enable **Show number of entries fetched** in Settings to show them. Detected Cloudflare challenges are shown regardless.
- Third-party catalogs can change or require an in-app WebView challenge. Availability is not guaranteed. QiManga is integrated but its live API could not be verified because it returned HTTP 403.

### Library and migration

- Organize entries with categories, filters, sorting, unread/bookmark/download badges, and chapter status/progress.
- Source-provided publication statuses distinguish **Ongoing**, **Completed**, **Hiatus**, and **Axed**.
- Select multiple entries to change categories, remove entries, or review and run compatible bulk migrations. Manga, web novels, and catalog-backed book entries use separate migration/import paths.
- Mass migration suggests only unambiguous high-confidence title matches; review possible matches manually. Chapter review fetches independent sources concurrently, reuses recent lists for two minutes, and leaves duplicate or uncertain chapter matches unmatched. Retries skip entries already migrated in the current screen.
- Manga migrations match chapters and transfer read/bookmark/progress/history without creating duplicate destinations or chapters. Replacing a manga entry verifies the transfer before removing the original and lets you keep or delete its downloads; interrupted cleanup can be retried.
- Library layout can be switched between grid and list. Optional per-category refresh affects only a manually refreshed category; scheduled and Updates-screen refreshes still cover the full library.
- Sharing supports metadata QR/manual codes, portable packages, and authenticated encrypted device transfers. Device transfers can use the current Wi-Fi or create a temporary hotspot; interrupted migrations and detected duplicate entries are surfaced for recovery.
- Refresh chapter lists or update the library for newly published chapters.

### Readers and downloads

- Read comics in left-to-right, right-to-left, or vertical/webtoon modes. The image reader supports double-tap zoom, page seeking, chapter navigation, reader progress, and optional screen-edge or volume-key controls.
- WEBTOON audio is played when an episode provides a supported audio URL; episodes without audio continue as image chapters.
- Direct MP4 pages use native playback controls. Chapter downloads preserve MP4 files as video instead of renaming them as images.
- Web-based anime players provide a Reload control and filter known advertising hosts and popups; this is not a guarantee against every ad. Available MegaPlay caption tracks are included in supported offline downloads.
- Pawchive video pages report platform-detected missing video tracks and offer a retry action. Actual stream and decoder compatibility still requires device playback verification.
- Download chapters for offline reading. The queue supports pause/resume and exposes progress in **More**.
- Read EPUBs with section navigation, saved progress, a contents list, adjustable text size, light/dark/sepia themes, and text-to-speech. Web-novel chapters can be packaged as EPUBs.
- Read local PDFs with saved page progress.

### Local files and backups

- Scan `local/<Title>/` folders containing image chapters, CBZ/ZIP/CBR/RAR archives, PDF, EPUB, PSD, PSB, and CLIP files.
- PSD/PSB and CLIP pages and covers use available embedded previews or supported image decoding. CBR/RAR archives from RAR 2 through RAR5 are supported.
- Choose a storage folder for local files and downloads. Refresh the local scan after editing files outside the app.
- Export and restore JSON backups containing library and reading data. Restore merges with the current library and reports progress in an Android notification.
- Create automatic backups and configure their schedule in **More** and **Settings**.

### Appearance and settings

- Choose Imperial, Ocean, Forest, Rose, AMOLED Black, or Android device colors, and set the app to follow the system, light, or dark appearance.
- Manage Library categories under **More → Settings → Library**; configure cascading animations and library transitions in Settings.
- Configure reader defaults, app lock, library and cover refresh, download and search concurrency, automatic app-update checks, adult source visibility, and cache/cookie management.
- Themes use Material color roles across app screens. Cover artwork and reader pages are not tinted; EPUB and PDF reading appearance remains independently controlled.

## Getting started

1. Install the APK from the [GitHub Releases](https://github.com/Kvngz3n0/ImperialreaderApp/releases) page.
2. Open **Browse** to find a source or book catalog. Add titles to the Library to track reading and updates.
3. Optionally choose **More → Storage folder** and **More → Scan local library** to add files from device storage.
4. Open **More → Settings** to customize reading, appearance, and refresh behavior.

Temporary-hotspot transfers should be tested on two physical Android 10+ devices. Test a transfer with both devices on different networks and with the sender offline, grant/deny nearby-device (Android 13+) or location (Android 10–12) permission, accept/decline the receiver's Wi-Fi join prompt, verify transfer integrity, and confirm the receiver's previous network is restored after success and cancellation. The receiver may temporarily lose internet while joined to the sender's local-only hotspot; Android 8–9 receivers can use same-Wi-Fi transfers only.

## Build from source

Requirements: JDK 17, Gradle 8.2, Android SDK platform 34, and Android build tools 34.0.0.

```sh
cd android/ImperialReader
gradle :app:testDebugUnitTest :app:assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. A local debug APK may use a different key and cannot necessarily update V18. The repository-level workflow `.github/workflows/build-imperialreader-apk.yml` is manually dispatched on this maintenance branch, signs the release variant using the V18 secrets, and verifies its certificate. Local release signing requires `ANDROID_V18_KEYSTORE_PATH`, `ANDROID_V18_KEYSTORE_PASSWORD`, `ANDROID_V18_KEY_ALIAS`, and `ANDROID_V18_KEY_PASSWORD`. Never commit or print these values.

Once a signed build is verified and approved for release, publish it as `ImperialReader-V18-latest.apk` on the V9 release for V18.1's updater. Older V18 installations may select a V19 asset instead and reject its different signing key; a verified V18-signed update can be installed manually without uninstalling.

For V19 key recovery, encrypted backups and manual signed-release builds, see [SIGNING.md](SIGNING.md). The V19 signing workflow requires V19 source and does not sign this V18.1 branch.

## Notes

- Source websites and public APIs can change, become unavailable, or apply access restrictions. Imperial Reader does not bypass those restrictions.
- Use sources and download features only for content you are authorized to access.
- The project does not include generated build output, dependency caches, local SDK configuration, or signing keys in its source archive.
