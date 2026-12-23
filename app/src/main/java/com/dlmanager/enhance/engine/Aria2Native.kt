package com.dlmanager.enhance.engine

import android.content.Context
import android.util.Log
import com.dlmanager.enhance.xposed.ModuleRuntime
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.InvocationTargetException
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Calling surface for the embedded upstream engine. No socket or child process. */
internal object Aria2Native {
    private var loaded = false
    private var attempted = false
    private var initialized = false
    private var libraryHash: String? = null
    private var dispatchMethod: Method? = null
    private var dispatchOwner: Any? = null
    val inUse: Boolean @Synchronized get() = loaded

    private fun hash(library: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        library.inputStream().use { input ->
            val buffer = ByteArray(32768)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Keep the original JNI owner alive; ART cannot load one library into two loaders. */
    @Synchronized
    fun saveForReload(library: File): Array<Any>? {
        if (!loaded) return null
        check(hash(library) == libraryHash) { "原生库已变化，需要重启下载服务进程" }
        val method = dispatchMethod ?: javaClass.getDeclaredMethod("dispatch", ByteArray::class.java)
            .apply { isAccessible = true }
        return arrayOf(requireNotNull(libraryHash), method, dispatchOwner ?: this, initialized, attempted)
    }

    @Synchronized
    fun restoreAfterReload(state: Array<*>) {
        check(!loaded) { "Native engine already loaded" }
        libraryHash = state[0] as String
        dispatchMethod = state[1] as Method
        dispatchOwner = state[2]
        initialized = state[3] as Boolean
        attempted = state[4] as Boolean
        loaded = true
    }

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
            val fingerprint = hash(library)
            System.load(library.path)
            libraryHash = fingerprint
            loaded = true
        }
    }

    fun call(method: String, params: JSONArray = JSONArray()): Any {
        check(synchronized(this) { loaded }) { "aria2-next JNI library is not loaded" }
        val request = JSONObject().put("jsonrpc", "2.0").put("id", 1)
            .put("method", method).put("params", params)
        val bytes = request.toString().encodeToByteArray()
        val output = synchronized(this) {
            val method = dispatchMethod
            if (method == null) dispatch(bytes) else try {
                method.invoke(dispatchOwner, bytes) as ByteArray
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }
        val response = JSONObject(output.decodeToString())
        response.optJSONObject("error")?.let {
            throw IllegalStateException(it.optString("message", "aria2-next request failed"))
        }
        return response.get("result")
    }

    private external fun dispatch(request: ByteArray): ByteArray
}
