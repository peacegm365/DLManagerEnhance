package com.dlmanager.enhance.abdm

import android.net.Uri
import ir.amirab.downloader.connection.response.headers.extractFileNameFromContentDisposition
import ir.amirab.util.FileNameValidator
import java.io.File

/** Recover only clearly generated UUID names; leave user-selected names intact. */
object DownloadName {
    private val generated = Regex("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}(?:_\\d+)?$")
    fun isGenerated(name: String) = generated.matches(File(name).name)
    fun fromUrl(url: String): String? = runCatching {
        val uri = Uri.parse(url)
        val value = uri.getQueryParameter("response-content-disposition") ?: uri.getQueryParameter("rscd")
        val name = value?.let { extractFileNameFromContentDisposition(it) }
        name?.takeIf { it == File(it).name && FileNameValidator.isValidFileName(it) && !isGenerated(it) }
    }.getOrNull()
}
