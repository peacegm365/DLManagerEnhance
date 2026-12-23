package com.dlmanager.enhance.xposed

import io.github.libxposed.api.XposedInterface

/**
 * 种子「点击下载后一直显示添加任务中」的定位钩子。
 *
 * 反编译链路（126.07）：
 *   BtSubfileActivity.startDownload(View)  → 弹「任务添加中，请稍候...」提示
 *                                          → s() 收集选中子文件下标
 *                                          → asyncWork(BtSubfileActivity$b) → A0/m.c(url, dir, TorrentInfo, int[], long, int)
 *                                          → A0/m.i(...)  insert 一条 download_type=BT 的任务
 *                                          → A0/m.j(...)  写 bt_detail 子文件表
 *                                          → 发 BtEnqueueResult 事件 → 提示消失
 *
 * 该 Runnable 内部自己 catch 了异常（catch_0 → 提示不会消失），所以外部看不到堆栈。
 * 这里在 c/i/j 三个私有方法上加日志与异常捕获，把真实失败原因写进 dlmanager_enhance.log，
 * 不改任何行为（异常照原样抛出）。
 */
object BtEnqueueDiag {

    fun install(api: XposedInterface, cl: ClassLoader) {
        val mCls = runCatching { Class.forName("A0.m", false, cl) }.getOrNull() ?: run {
            Trace.log("bt diag: A0.m not found")
            return
        }
        val torrentInfo = runCatching {
            Class.forName("com.xunlei.downloadlib.parameter.TorrentInfo", false, cl)
        }.getOrNull()

        // c(String, File, TorrentInfo, int[], long, int) -> long
        if (torrentInfo != null) {
            val c = mCls.declaredMethods.firstOrNull {
                it.name == "c" && it.parameterTypes.size == 6 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == java.io.File::class.java &&
                    it.parameterTypes[2] == torrentInfo &&
                    it.parameterTypes[3] == IntArray::class.java
            }?.apply { isAccessible = true }
            if (c != null) {
                api.hook(c).intercept { chain ->
                    val dir = chain.getArg(1) as? java.io.File
                    val indices = chain.getArg(3) as? IntArray
                    Trace.log("bt enqueue c: dir=${dir?.absolutePath} indices=${indices?.joinToString()}")
                    try {
                        val r = chain.proceed()
                        Trace.log("bt enqueue c -> id=$r")
                        r
                    } catch (t: Throwable) {
                        Trace.log("bt enqueue c THROW", t)
                        throw t
                    }
                }
                Trace.log("bt diag: hooked A0.m.c")
            } else {
                Trace.log("bt diag: A0.m.c not resolved")
            }
        }

        // i / j：落库与子文件表写入
        for (name in listOf("i", "j")) {
            val m = mCls.declaredMethods.firstOrNull { it.name == name && it.returnType == Long::class.javaPrimitiveType }
                ?: mCls.declaredMethods.firstOrNull { it.name == name }
            if (m == null) {
                Trace.log("bt diag: A0.m.$name not resolved")
                continue
            }
            m.isAccessible = true
            api.hook(m).intercept { chain ->
                try {
                    val r = chain.proceed()
                    if (r is Long) Trace.log("bt enqueue $name -> $r")
                    r
                } catch (t: Throwable) {
                    Trace.log("bt enqueue $name THROW", t)
                    throw t
                }
            }
            Trace.log("bt diag: hooked A0.m.$name")
        }
    }
}