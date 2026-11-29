package ir.amirab.util

import java.io.File

object PathValidator {
    fun canWriteToThisPath(path: String): Boolean {
        return runCatching {
            var p: File? = File(path)
            while (p != null && !p.exists()) p = p.parentFile
            p?.canWrite() == true
        }.getOrElse { false }
    }

    fun isValidPath(path: String): Boolean {
        if (path.isEmpty()) return false
        return runCatching {
            File(path).canonicalFile
            true
        }.getOrElse { false }
    }
}
