package ir.amirab.util.osfileutil

import java.io.File

/**
 * 文件操作接口（原 ABDM shared:utils 的 expect/actual 已扁平化，不再做平台分派）。
 */
interface FileUtils {
    fun openFile(file: File): Boolean
    fun openFileWith(file: File): Boolean
    fun openFolderOfFile(file: File): Boolean
    fun openFolder(folder: File): Boolean
    fun canWriteInThisFolder(folder: String): Boolean
    fun isRemovableStorage(path: String): Boolean
    open val isOpenFileSupported: Boolean get() = true
    open val isOpenFileWithSupported: Boolean get() = true
    open val isOpenFolderSupported: Boolean get() = true
}