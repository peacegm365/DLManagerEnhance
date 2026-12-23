package com.dlmanager.enhance.xposed

import io.github.libxposed.api.XposedInterface

/**
 * 修「BT 任务一直停在添加任务中」。
 *
 * 根因（日志实测）：provider 的 `DownloadProvider.checkInsertPermissions(ContentValues)`
 * 抛 `SecurityException: Invalid columns in request: torrent_file_infos_hash, download_type, torrent_file_count`。
 * 该方法的白名单（逐个 `ContentValues.remove`）里没有这三列，而 UI 侧 BT 入队
 * （`A0.m.i`）必须写这三列。两个宿主包版本不匹配时必然失败：本机 UI=126.07.02.806006、
 * provider=137.26.07.800040（后者白名单缺列）。provider 自己的 `insertItem` 是支持这三列的
 * （`copyString("torrent_file_infos_hash"…)` / `copyString("torrent_file_count"…)`），
 * 只是校验环节漏了它们。
 *
 * 做法：让原校验照跑，只有当违规列**全部**落在这三列之内时才放行；其他任何非法列仍然抛错。
 * 校验通过与否不影响真正入库的列（校验用的是方法内部的 ContentValues 副本），
 * 所以 BT 行仍会带上 torrent_file_infos_hash / torrent_file_count / download_type。
 */
object BtEnqueueFix {

    /** provider 校验漏掉的 BT 列 */
    private val BT_COLUMNS = setOf("torrent_file_infos_hash", "torrent_file_count", "download_type")

    /** bt_detail 子文件行特有的列，用它限定 is_public_api 放行只发生在 BT 入队链路 */
    private val BT_DETAIL_COLUMNS = setOf("torrent_file_name", "download_id", "torrent_file_infos_hash")

    fun install(api: XposedInterface, cl: ClassLoader) {
        val providerCls = runCatching {
            Class.forName("com.android.providers.downloads.provider.DownloadProvider", false, cl)
        }.getOrNull() ?: run {
            Trace.log("bt fix: DownloadProvider not found")
            return
        }
        val m = providerCls.declaredMethods.firstOrNull {
            it.name == "checkInsertPermissions" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == android.content.ContentValues::class.java
        }?.apply { isAccessible = true } ?: run {
            Trace.log("bt fix: checkInsertPermissions not found")
            return
        }

        api.hook(m).intercept { chain ->
            val values = chain.getArg(0) as? android.content.ContentValues
            try {
                chain.proceed()
            } catch (e: SecurityException) {
                when {
                    onlyBtColumnsRejected(e.message) -> {
                        Trace.log("bt fix: provider rejected only BT columns, allowed. msg=${e.message}")
                    }
                    // A0.m.j 写 bt_detail 子文件行时不带 is_public_api，provider 的公共校验
                    // 强制要求该列为 TRUE，于是抛 SecurityException（版本不匹配的另一处表现）。
                    // 只放行确实带 bt_detail 特征列的行，且校验用的是副本，不影响实际入库。
                    isBtDetailMissingPublicApi(e.message, values) -> {
                        Trace.log("bt fix: bt_detail row missing is_public_api, allowed. msg=${e.message}")
                    }
                    else -> throw e
                }
                // 校验用的是副本；放行后 insertItem 仍按自身逻辑写入这些列
                values?.let { v ->
                    Trace.log("bt fix: values still hold " +
                        BT_COLUMNS.filter { v.containsKey(it) }.joinToString())
                }
            }
            null
        }
        Trace.log("bt fix installed (${providerCls.name}.${m.name})")
    }

    /** 异常里列出的非法列是否全部属于 [BT_COLUMNS] */
    private fun onlyBtColumnsRejected(message: String?): Boolean {
        val part = message?.substringAfter("Invalid columns in request:", "")?.trim()
        if (part.isNullOrEmpty()) return false
        val cols = part.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return cols.isNotEmpty() && cols.all { it in BT_COLUMNS }
    }

    /** 只有「bt_detail 特征行 + is_public_api 缺失/非法」才放行，避免放宽普通下载插入的权限校验 */
    private fun isBtDetailMissingPublicApi(message: String?, values: android.content.ContentValues?): Boolean {
        if (message?.substringAfter("Invalid value for", "")?.trim()?.startsWith("is_public_api:") != true) return false
        val v = values ?: return false
        return BT_DETAIL_COLUMNS.any { v.containsKey(it) } && !v.containsKey("is_public_api")
    }
}