# Breeze Android

Native Kotlin/Compose browser using Android System WebView (Chromium) for web pages. The current signed download is the direct-release beta, not a Google Play release.

## Current scope

- Search or open any web address. Google is the default; users can choose DuckDuckGo, Bing, or Brave in Settings.
- Dark and light themes, configurable glass surfaces, wallpapers, tab wall, and local settings.
- Android Keystore encrypted app records and a separate device-authenticated local password vault.
- Chromium page protection, site dialogs and file inputs, find and desktop-site controls, and SAF downloads.
- Optional Breeze accounts use Supabase Auth. Bookmarks, tabs, history, and reminders each have a separate opt-in sync control; all start off. The encrypted password vault remains local. FCM is used only for opted-in reminder delivery, with Analytics disabled.

## Build

Requires JDK 17, SDK platform 37.1, build tools 36, and the checked-in Gradle wrapper. Target SDK is 36. Packaging currently targets arm64 devices.

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@17 \
ANDROID_HOME=/opt/homebrew/share/android-sdk \
./gradlew :app:assembleDebug
```

Account-enabled builds read the existing Supabase public anon key from `SUPABASE_ANON_KEY` or an ignored root `.supabase-anon-key` file. No assistant runtime or Worker token ships in the app. Use [RELEASE.md](RELEASE.md) for the signed APK and website handoff.

Install with `adb -s DEVICE install -r app/build/outputs/apk/debug/app-debug.apk`. The development package is `com.froydinger.breeze.dev`, separate from a future production package.

## Evidence and limits

Historical checks for earlier betas are listed in [BUILD-STATUS.md](BUILD-STATUS.md). They are not verification of the current build.

The browser currently enables Android's app-associated Web Authentication support; support for passkeys on arbitrary websites still requires Google's separate browser approval. The local password vault uses encrypted device storage and system authentication. The temporary encrypted JSON app store must become transactional indexed storage before large-history scaling or sync.

## Files

- `app/src/main/java/com/froydinger/breeze/BrowserState.kt`: local browsing and session state.
- `ui/`: shared optical surfaces, library, settings, and password vault.
- `data/`: encrypted records and separate auth-bound vault.
- `deferred/desktop/`: future Swift sync wire format; excluded from desktop build.
- [`RELEASE.md`](RELEASE.md): release steps and the website/Worker handoff.
- [`cloud/MOBILE-RESPONSES.md`](cloud/MOBILE-RESPONSES.md): the mobile route and protocol contract copied into this repo for app-side context; the Worker implementation remains in `breezebrowser-live`.
- `qa/`: emulator captures, test records, and bounded visual/performance reviews.
- `design-assets/`: app iconography and visual resources.
