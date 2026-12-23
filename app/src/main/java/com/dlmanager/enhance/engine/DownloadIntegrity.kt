package com.dlmanager.enhance.engine

import java.io.File
import java.net.URI
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** Integrity checks for ZIP archives before a download is reported as complete. */
internal object DownloadIntegrity {
    fun isZipDownload(fileName: String, url: String): Boolean {
        if (fileName.endsWith(".zip", ignoreCase = true)) return true
        val urlName = runCatching { URI(url).path.substringAfterLast('/') }.getOrNull().orEmpty()
        return urlName.endsWith(".zip", ignoreCase = true)
    }

    fun isCompleteZip(file: File): Boolean {
        if (!file.isFile || file.length() < 22L) return false
        return runCatching {
            ZipFile(file).use { archive ->
                val entries = archive.entries()
                val buffer = ByteArray(64 * 1024)
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val crc = CRC32()
                    var size = 0L
                    archive.getInputStream(entry).use { input ->
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            crc.update(buffer, 0, count)
                            size += count
                        }
                    }
                    if (entry.size >= 0L && size != entry.size) return false
                    if (entry.crc >= 0L && crc.value != entry.crc) return false
                }
                true
            }
        }.getOrDefault(false)
    }
}
