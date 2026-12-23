package com.dlmanager.enhance.engine

import android.net.Uri
import java.io.File

/** 文件名解析与校验（不依赖外部库，等价于原 AB 引擎用到的工具）。 */
object Names {
    const val APK_MIME = "application/vnd.android.package-archive"

    fun isApkFile(name: String?): Boolean = name?.endsWith(".apk", ignoreCase = true) == true

    private val generated = Regex("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}(?:_\\d+)?$")
    private val illegal = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    private const val MAX = 200

    /** 显然是自动生成的 UUID 名（需要按 URL / Content-Disposition 还原） */
    fun isGenerated(name: String): Boolean = generated.matches(File(name).name)

    fun isValid(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && name == File(name).name &&
            name.length <= MAX && name.none { it in illegal } && name.none { it.code < 0x20 }

    fun sanitize(raw: String?, fallback: String): String {
        val base = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return fallback
        val cleaned = buildString {
            for (c in base) append(if (c in illegal || c.code < 0x20) '_' else c)
        }.trim().trimStart('.').take(MAX)
        return cleaned.ifBlank { fallback }
    }

    /** 优先从 Content-Disposition 取，其次从 URL 取 */
    fun fromContentDisposition(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val star = Regex("(?i)filename\\*\\s*=\\s*([^;]+)").find(header)?.groupValues?.get(1)?.trim()
        if (star != null) {
            val part = star.substringAfter("''", star).trim('"', ' ')
            val decoded = runCatching { Uri.decode(part) }.getOrNull()
            if (!decoded.isNullOrBlank()) return decoded
        }
        val plain = Regex("(?i)filename\\s*=\\s*(\"([^\"]*)\"|[^;]+)").find(header)
        val value = plain?.groupValues?.let { if (it[2].isNotBlank()) it[2] else it[1] }?.trim()?.trim('"', ' ')
        if (!value.isNullOrBlank()) {
            return runCatching { Uri.decode(value) }.getOrNull() ?: value
        }
        return null
    }

    fun fromUrl(url: String): String? = runCatching {
        val uri = Uri.parse(url)
        val inline = uri.getQueryParameter("response-content-disposition")
            ?: uri.getQueryParameter("rscd")
        val fromQuery = fromContentDisposition(inline)
        val last = uri.lastPathSegment?.substringAfterLast('/')
        val candidate = fromQuery?.takeIf { it.isNotBlank() } ?: last
        candidate?.takeIf { it.isNotBlank() && isValid(it) && !isGenerated(it) }
    }.getOrNull()
}