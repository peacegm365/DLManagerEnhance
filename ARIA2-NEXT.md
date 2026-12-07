# aria2-next integration

## HTTP/HTTPS fallback

Without the native library, the module runs a reduced Kotlin port in the Xiaomi DownloadProvider process.
`Engine.kt` adapts the parallel HTTP/1.1 transport choice from aria2-next 3.1.3
`src/http/HttpTask.cc` and the longest-remaining-time tail split from
`src/http/SegmentPlanner.cc`. The transport is OkHttp, not libcurl or the
upstream C++ executable. Original source: https://github.com/AnInsomniacy/aria2-next

Workers take non-overlapping ranges. When a worker finishes and a remaining
range is large enough to split, it takes over that tail. The original response
may extend past the new ownership boundary, but only bytes still owned by that
worker are written. The response is validated against the original request,
then final publication requires contiguous complete parts. Pause, resume and
progress use the existing provider bridge.

This fallback omits duplicate endgame racing, mirror selection, CLI/RPC and
other protocols. A plain APK build without `aria2JniLibs` only ships the fallback.

Upstream-derived scheduling code: copyright (C) 2026 aria2-next contributors,
GPL-2.0-or-later. See [COPYING.aria2-next](COPYING.aria2-next).

## Native integration

`app/src/main/cpp` builds `aria2_core` and its vendored protocol libraries into
`libdlmen_aria2.so`. JNI calls upstream handlers on the engine's control thread
without a CLI process or RPC listener. The Xiaomi bridge has routes for HTTP,
SFTP, HLS/DASH, torrent, magnet metadata and ED2K tasks when the native engine
initializes. HTTP(S) Metalink 4 downloads appear as a single Xiaomi task:
the task stays active until its child downloads finish, and the details panel
lists the child files. Pause, resume, retry, limit and cancel act on the group.
The host row retains the manifest as its file; children are not independent
Xiaomi rows, and removing the manifest does not trash their finished files.
For eD2k links without explicit sources, configure eD2k servers or a trusted
Kad `nodes.dat` in the module's network settings.
Without the library, HTTP stays on Kotlin and Xiaomi keeps its original protocol handlers.
A provider that has loaded this library requires a process restart for module
updates; it rejects hot reload rather than leave an old engine running.


From an external build directory, use the local patched aria2-next source
and an Android NDK (Linux x86-64 tooling), with Bash, CMake, Ninja, GNU Make
and Perl on `PATH`:

```sh
bash tools/build-aria2-jni.sh /path/to/aria2-next-3.1.3 /external/build/aria2 /path/to/ndk
```

The script builds for `arm64-v8a` and checks that its output is a shared library
with the expected JNI symbol, not a PIE executable. Package it using:

```sh
./gradlew :app:assembleRelease -Paria2JniLibs=/external/build/aria2/jniLibs
```

With `javac`, `d8`, `adb` and `python3` on `PATH`, the Android smoke test loads
that library in ART, checks its version, and verifies both an HTTP download and
a `.torrent` download from a local web seed against the source SHA-256:

```sh
bash tools/aria2-jni-smoke/run.sh /external/build/aria2/jni/libdlmen_aria2.so \
  "$ANDROID_HOME/platforms/android-37.0/android.jar" /external/build/aria2-smoke
```

This test does not exercise Xiaomi's task hooks, magnet metadata discovery or
peer-to-peer transfer.
