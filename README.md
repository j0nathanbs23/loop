# Loop

Loop plays one video link full-screen, on repeat, until you close it. It takes
links from TikTok, YouTube (including Shorts), Instagram and Facebook.

- No login. No account. No cookies.
- No ads and no feed.
- The clip is fetched locally and loops until you press back.

## How you use it

Two ways to hand Loop a link:

1. **Share** a link from any app and pick **Loop**. This is the reliable path.
2. **Open a link** that Android sends to Loop. Android 12 and later needs you to
   allow this once: Settings > Apps > Loop > Open by default > Add link, then
   tick the sites you want.

Wrapper and short links work: `vm.tiktok.com`, `vt.tiktok.com`, `youtu.be`,
`fb.watch`, `fb.me`, `l.instagram.com`, `l.facebook.com`.

While a clip loads, the screen shows a progress line like
`fetching the file… 45%`. The **Save** button in the bottom-right corner copies
the current clip to `Movies/Loop` in the gallery.

## Requirements

- Android 13 (API 33) or newer.
- An `arm64-v8a` phone (for example Samsung Galaxy S20 FE). Other CPU types are
  left out on purpose: the fetch engine ships native code and one CPU type keeps
  the APK smaller.

## How it works

Loop is a small Kotlin app with Jetpack Compose for the UI and Media3
(ExoPlayer) for playback. It does not parse video sites itself. It uses
[yt-dlp](https://github.com/yt-dlp/yt-dlp) through the
[youtubedl-android](https://github.com/JunkFood02/youtubedl-android) library,
which bundles Python and yt-dlp inside the APK.

1. `IncomingLink` reads the shared or opened link, unwraps redirects and short
   links, and finds the site and the video id.
2. `Resolver` asks yt-dlp for the video info, then downloads the file. YouTube
   has no single file with both video and audio, so yt-dlp merges them and
   sorts the choice toward 720p. Other sites get a pre-merged MP4, with a
   merged fallback.
3. `MainActivity` plays the local file in a full-screen loop.

All fetching is local: the app downloads the clip to its cache folder and plays
that file. Each new link cancels a download that is still running and removes
what was left of it.

## Build

You need JDK 17, the Android SDK with platform 35 and build-tools, and
[Gradle 8.9](https://gradle.org/releases/).

The Gradle wrapper is not in this repository because its launcher jar is a
binary file. Install Gradle 8.9, or make the wrapper once with
`gradle wrapper --gradle-version 8.9` if you want `./gradlew`.

```sh
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
export PATH="$JAVA_HOME/bin:$PATH"

gradle :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. It is signed
with the debug key, so it installs on your own phone but not from a store.

Run the Java tests (they need no phone and no network):

```sh
gradle :app:testDebugUnitTest
```

## Project layout

```
app/src/main/java/dev/tikplayer/IncomingLink.kt   reads links, unwraps wrappers
app/src/main/java/dev/tikplayer/Resolver.kt       asks yt-dlp, downloads, picks the file
app/src/main/java/dev/tikplayer/MainActivity.kt   UI, playback loop, save, log
app/src/test/java/dev/tikplayer/                 JVM tests for links and resolver choices
app/src/main/AndroidManifest.xml                  link filters and permissions
```

## Limits

- **No login means no cookies.** Instagram and Facebook often show a video only
  to a logged-in visitor. Loop will fail to fetch those and shows the reason in
  its log.
- **YouTube may ask for a sign-in.** When YouTube treats the phone's network as
  suspicious, it returns "Sign in to confirm you're not a bot" and nothing plays.
- **APKs and the Gradle wrapper jar are not in this repository.** Each build is
  kept beside the source on the machine that made it, not here.
