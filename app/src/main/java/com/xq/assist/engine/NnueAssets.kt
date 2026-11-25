package com.xq.assist.engine

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 引擎二进制与 NNUE 权重的落位规则。
 *
 * - 二进制：`jniLibs/<abi>/libpikafish.so`，安装后位于 `nativeLibraryDir`。
 *   Android 10+ 只允许从这个目录 exec。
 * - 权重：50MB，不打进 APK；首次使用下载到应用外部目录（无需存储权限）。
 */
object NnueAssets {

    const val NNUE_NAME = "pikafish.nnue"
    private const val MIN_BYTES = 10_000_000L

    private val URLS = listOf(
        "https://github.com/official-pikafish/Networks/releases/download/master-net/pikafish.nnue",
        "https://ghfast.top/https://github.com/official-pikafish/Networks/releases/download/master-net/pikafish.nnue",
        "https://gh-proxy.com/https://github.com/official-pikafish/Networks/releases/download/master-net/pikafish.nnue",
    )

    fun engineBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libpikafish.so")

    fun nnueFile(context: Context): File {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(dir, NNUE_NAME)
    }

    fun isReady(context: Context): Boolean {
        val f = nnueFile(context)
        return f.isFile && f.length() > MIN_BYTES
    }

    /**
     * 下载权重（依次尝试官方与镜像），返回落地文件。
     *
     * @param onProgress 已下载字节 / 总字节（总长未知时为 -1）
     */
    fun download(context: Context, onProgress: ((Long, Long) -> Unit)? = null): File {
        val target = nnueFile(context)
        target.parentFile?.mkdirs()
        var lastError: String? = null

        for (url in URLS) {
            val tmp = File(target.parentFile, "$NNUE_NAME.part")
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "xq-assist")
                }
                if (conn.responseCode !in 200..299) {
                    lastError = "${conn.responseCode} $url"
                    conn.disconnect()
                    continue
                }
                val total = conn.contentLengthLong
                var done = 0L
                conn.inputStream.use { input ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            done += n
                            onProgress?.invoke(done, total)
                        }
                    }
                }
                conn.disconnect()

                if (tmp.length() <= MIN_BYTES) {
                    lastError = "下载不完整（${tmp.length()} 字节）"
                    tmp.delete()
                    continue
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                return target
            } catch (t: Throwable) {
                lastError = "${t.message} @ $url"
                tmp.delete()
            }
        }
        throw IllegalStateException("权重下载失败：$lastError")
    }
}
