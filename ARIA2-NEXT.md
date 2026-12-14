# aria2-next integration

## HTTP/HTTPS fallback

Without the native library, the module runs a reduced Kotlin port in the Xiaomi DownloadProvider process.
`Engine.kt` adapts the parallel HTTP/1.1 transport choice from aria2-next 3.1.3
`src/http/HttpTask.cc`. The transport is OkHttp, not libcurl or the
upstream C++ executable. Original source: https://github.com/AnInsomniacy/aria2-next

For direct HTTP(S), both schedulers balance the first batch of ranges using
the idea from [AB Download Manager's SplitToRange.kt](https://github.com/peacegm365/DLManagerEnhance/blob/56e5085/app/src/main/java/ir/amirab/downloader/utils/SplitToRange.kt).
They retain the configured minimum when choosing the initial part count.
With `dynamic-split` enabled, a free worker can split an active range after
pending ranges have been assigned. If the completed request provided at least
1.5 seconds of samples and was at least 1.5 times as fast, the scheduler
weights the split by the measured speed ratio, capped at 4:1.
Without a reliable sample the scheduler halves the largest eligible remainder.
Disabling this option leaves parallel startup and retries available.
Rebuild the JNI library with the matching option catalogue. The original
response may extend past the new ownership boundary, but only bytes still owned
by that worker are written. In the Kotlin fallback, the response is validated
against the original request, then final publication requires contiguous
complete parts. Pause, resume and progress use the existing provider bridge.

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
Hot reload reuses the original JNI owner when the native library bytes match
and all download handles have been released. Paused/completed native task mappings
are handed to the new module loader. Active handles defer reload; changing the
native library requires restarting the download service process.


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

## List imports and Rayburst defaults

The list preferences use the existing asynchronous input dialog. URL import is
available for additional trackers, excluded trackers, eD2k server addresses,
eD2k server-list files and Kad node files. Import dialogs prefill the sources
below, then remember the last successfully imported URL for each preference.
The source URLs are suggestions: opening settings does not fetch or activate them.

| Preference | Initial import URL |
| --- | --- |
| Additional trackers | https://trackerslist.com/best.txt |
| Excluded trackers | https://raw.githubusercontent.com/ngosang/trackerslist/master/blacklist.txt |
| eD2k server addresses / server-list file | https://upd.emule-security.org/server.met |
| Kad node file | https://upd.emule-security.org/nodes.dat |

These endpoints returned HTTP 200 during development on 2026-12-11 (UTC+8).
Tracker imports remove duplicates, blank lines and comments, including the
inline explanations in the exclusion source. WebTorrent trackers are skipped.
The eD2k address preference accepts either `server.met` or `HOST:PORT` lines;
file imports retain validated data in the download provider's private storage.
An invalid response does not replace the saved configuration. List preference
cards show address counts; other text previews are capped at 100 characters.
Module rows limit titles to two lines and summaries to three lines with ellipsis;
the editor retains the full value. A downloaded bootstrap file that cannot be
stored through the provider bridge reports a service/save error and asks for the
download service process to restart, rather than reporting a network failure.
Older module versions that reject native hot reload need that process restarted
once to load the new handoff implementation.

List requests use the configured `all-proxy`, `no-proxy` and User-Agent, with a
15-second deadline and bounded response bodies. HTTP proxy authentication is
supported; authenticated SOCKS proxies are rejected with a specific error.
A configured proxy failure is reported without retrying directly.

Following [Rayburst's engine configuration](https://github.com/AnInsomniacy/rayburst/blob/e0334ec/src-tauri/binaries/aria2.conf),
new native BT tasks default to `bt-first-last-piece-first=true`, and native
BT/eD2k tasks default to `detach-share-only=true`. Both are exposed as switches
in the BitTorrent settings. They prioritize file header/trailer pieces and
keep sharing tasks from consuming download concurrency slots. Existing user
choices take precedence. The engine already checkpoints resume state every
10 seconds; no extra checkpoint loop is needed.

The import design was checked against Rayburst's
[eD2k bootstrap handling](https://github.com/AnInsomniacy/rayburst/blob/e0334ec/src-tauri/src/commands/ed2k.rs)
and [list fetching](https://github.com/AnInsomniacy/rayburst/blob/e0334ec/src-tauri/src/services/engine_fetch.rs).
This Android integration keeps the existing OkHttp and provider bridge rather
than creating hidden native download tasks for small configuration lists.
es/engine_fetch.rs).
This Android integration keeps the existing OkHttp and provider bridge rather
than creating hidden native download tasks for small configuration lists.
