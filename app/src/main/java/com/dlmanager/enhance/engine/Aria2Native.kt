package com.dlmanager.enhance.engine

import android.content.Context
import android.util.Log
import com.dlmanager.enhance.xposed.ModuleRuntime
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Calling surface for the embedded upstream engine. No socket or child process. */
internal object Aria2Native {
    private var loaded = false
    private var attempted = false
    private var initialized = false
    val inUse: Boolean @Synchronized get() = loaded

    @Synchronized
    fun ensureReady(context: Context): Boolean {
        if (attempted) return initialized
        attempted = true
        return runCatching {
            val app = context.packageManager.getApplicationInfo(ModuleRuntime.MODULE_PKG, 0)
            val lib = File(app.nativeLibraryDir, "libdlmen_aria2.so")
            load(lib)
            val state = File(context.filesDir, "aria2-next").apply { mkdirs() }
            val trust = File(state, "android-ca.pem")
            val roots = listOf(File("/apex/com.android.conscrypt/cacerts"), File("/system/etc/security/cacerts"))
                .firstNotNullOfOrNull { it.listFiles()?.filter(File::isFile)?.takeIf(List<File>::isNotEmpty) }
                ?: error("Android system CA certificates unavailable")
            val temp = File(state, "android-ca.pem.tmp")
            temp.outputStream().buffered().use { out ->
                roots.sortedBy(File::getName).forEach { root -> root.inputStream().use { it.copyTo(out) }; out.write(10) }
            }
            check(temp.renameTo(trust)) { "Cannot publish Android CA bundle" }
            call("aria2.changeGlobalOption", JSONArray().put(JSONObject()
                .put("state-dir", state.absolutePath)
                .put("ca-certificate", trust.absolutePath)))
            val version = (call("aria2.getVersion") as JSONObject).getString("version")
            Log.i("DLM-Native", "provider ready: aria2-next $version")
            true
        }.onFailure { Log.e("DLM-Native", "provider initialization failed", it) }
            .getOrDefault(false).also { initialized = it }
    }

    @Synchronized
    fun load(library: File) {
        if (!loaded) {
            require(library.isAbsolute && library.isFile) { "Missing aria2-next JNI library" }
            System.load(library.path)
            loaded = true
        }
    }

    fun call(method: String, params: JSONArray = JSONArray()): Any {
        check(synchronized(this) { loaded }) { "aria2-next JNI library is not loaded" }
        val request = JSONObject().put("jsonrpc", "2.0").put("id", 1)
            .put("method", method).put("params", params)
        val response = JSONObject(dispatch(request.toString().encodeToByteArray()).decodeToString())
        response.optJSONObject("error")?.let {
            throw IllegalStateException(it.optString("message", "aria2-next request failed"))
        }
        return response.get("result")
    }

    private external fun dispatch(request: ByteArray): ByteArray
}
