package com.xq.assist.stats

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** 一次 MantleDB 请求的结果。 */
sealed class MantleResult {
    data class Ok(val body: String?) : MantleResult()
    data class Failure(
        val error: SyncError,
        val code: Int?,
        val message: String?,
    ) : MantleResult()
}

/**
 * MantleDB 纯 HTTP 客户端（无官方 SDK）。
 *
 * 写入口统一用 POST 全量覆盖（`POST /v2/:ns/<path>`）而不是 PATCH：
 * 设备档案与日志 recent 数组每次都构造完整对象，覆盖语义等价，且避开
 * 部分 HttpURLConnection 实现对 PATCH 方法的限制。计数用 increment 端点。
 * claim 后的命名空间写操作带 `X-Mantle-Key`。
 */
object MantleDbClient {
    private const val CONNECT_MS = 15_000
    private const val READ_MS = 30_000

    /** 覆盖写一个 entry：POST /v2/:ns/:path（path 可含斜杠，如 devices/<id>）。 */
    fun writeEntry(
        namespace: String,
        path: String,
        payload: Map<String, Any?>,
        key: String,
    ): MantleResult = request(
        method = "POST",
        urlStr = "${MantleModels.BASE_URL}/${namespace.trim('/')}/${path.trim('/')}",
        payload = payload,
        key = key,
    )

    /** 原子计数：POST /v2/increment/:ns/:entryPath，body {key,by}。 */
    fun increment(
        namespace: String,
        entryPath: String,
        payload: Map<String, Any?>,
        key: String,
    ): MantleResult = request(
        method = "POST",
        urlStr = "${MantleModels.BASE_URL}/increment/${namespace.trim('/')}/${entryPath.trim('/')}",
        payload = payload,
        key = key,
    )

    private fun request(
        method: String,
        urlStr: String,
        payload: Map<String, Any?>,
        key: String,
    ): MantleResult {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_MS
                readTimeout = READ_MS
                instanceFollowRedirects = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "xq-assist")
                if (key.isNotBlank()) setRequestProperty("X-Mantle-Key", key)
                doOutput = true
            }

            val body = JSONObject(payload).toString()
            conn.outputStream.use { out ->
                out.write(body.toByteArray(Charsets.UTF_8))
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = try {
                stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            } catch (_: Throwable) {
                null
            }

            return if (code in 200..299) {
                MantleResult.Ok(resp)
            } else {
                MantleResult.Failure(
                    MantleModels.classify(code, ioFailure = false),
                    code,
                    resp?.take(300),
                )
            }
        } catch (t: Throwable) {
            return MantleResult.Failure(
                MantleModels.classify(httpCode = null, ioFailure = true),
                null,
                t.message ?: t.javaClass.simpleName,
            )
        } finally {
            conn?.disconnect()
        }
    }
}
