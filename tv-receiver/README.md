# Lossless Caster for Android TV

The TV side of Lossless Caster. Licensed under the GNU GPL v3 because it includes
[org.jellyfin.media3:media3-ffmpeg-decoder](https://github.com/jellyfin/jellyfin-androidx-media) 1.9.0+1.
It also uses AndroidX Media3 1.9.0 (Apache 2.0).
Styled subtitles are drawn by [ass-media and ass-kt](https://github.com/peerless2012/libass-android) 0.5.1, which contain libass (ISC).
To build, `deps/tools/android-all.jar` is org.robolectric:android-all:15-robolectric-12650502.

`app/` is a plain Android module: `src`, `res` and `AndroidManifest.xml`. `app/build.sh` shows how the
released APK was built on Linux. It expects:

- the libraries fetched by `deps/build.gradle` (tasks `get_app`, `get_tools`, `get_aapt`) in `deps/`
- the FFmpeg decoder AAR above, plus guava, failureaccess and kotlin-stdlib JARs, in `deps/app/`
- the Debian/Ubuntu packages `apksigner zipalign android-framework-res libandroid-23-java`

The first build creates its own signing key, `key.jks`. Keep it private. Android only accepts updates signed
with the same key as the installed app.
