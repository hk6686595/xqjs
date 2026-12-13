package com.xq.assist.stats

import android.content.Context
import com.xq.assist.BuildConfig

/** SharedPreferences 适配 [KeyValueStore]。 */
class SharedPreferencesStore(context: Context) : KeyValueStore {
    private val prefs = context.applicationContext
        .getSharedPreferences(StatsStore.PREFS_NAME, Context.MODE_PRIVATE)

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}

/**
 * 云端统计的设置与同步状态（独立 prefs `xq_stats`，不混进引擎的 `xq_assist`）。
 *
 * 云端上报默认关闭；首次开启必须 [setConsent] 记录用户同意。命名空间/密钥优先用
 * 设置页覆盖值，否则回退到构建期 BuildConfig（由不入库的 local.properties 注入）。
 */
object StatsStore {
    const val PREFS_NAME = "xq_stats"

    private const val KEY_CLOUD_ENABLED = "cloud_enabled"
    private const val KEY_CONSENT = "consent_accepted"
    private const val KEY_CONSENT_TS = "consent_ts"
    private const val KEY_UPLOAD_LOGS = "upload_logs"
    private const val KEY_NAMESPACE = "mantle_namespace"
    private const val KEY_KEY = "mantle_key"
    private const val KEY_LAST_OK = "last_sync_ok_ts"
    private const val KEY_LAST_ERROR = "last_sync_error"
    private const val KEY_INSTALL_REPORTED = "install_reported"

    private fun sp(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun deviceId(context: Context): String =
        DeviceId.get(SharedPreferencesStore(context))

    // ---- 开关与同意 ----

    fun isCloudEnabled(context: Context): Boolean =
        sp(context).getBoolean(KEY_CLOUD_ENABLED, false)

    fun setCloudEnabled(context: Context, enabled: Boolean) {
        sp(context).edit().putBoolean(KEY_CLOUD_ENABLED, enabled).apply()
    }

    fun hasConsent(context: Context): Boolean =
        sp(context).getBoolean(KEY_CONSENT, false)

    /** 记录用户同意并（开启时）一并打开云端上报。 */
    fun setConsent(context: Context, enabled: Boolean) {
        sp(context).edit()
            .putBoolean(KEY_CONSENT, true)
            .putLong(KEY_CONSENT_TS, System.currentTimeMillis())
            .putBoolean(KEY_CLOUD_ENABLED, enabled)
            .apply()
    }

    fun isUploadLogs(context: Context): Boolean =
        sp(context).getBoolean(KEY_UPLOAD_LOGS, true)

    // ---- MantleDB 配置（覆盖值优先于 BuildConfig） ----

    fun namespaceOverride(context: Context): String? =
        sp(context).getString(KEY_NAMESPACE, null)?.takeIf { it.isNotBlank() }

    fun keyOverride(context: Context): String? =
        sp(context).getString(KEY_KEY, null)?.takeIf { it.isNotBlank() }

    fun setNamespaceOverride(context: Context, value: String?) {
        sp(context).edit().putString(KEY_NAMESPACE, value?.trim().orEmpty()).apply()
    }

    fun setKeyOverride(context: Context, value: String?) {
        sp(context).edit().putString(KEY_KEY, value?.trim().orEmpty()).apply()
    }

    fun effectiveNamespace(context: Context): String =
        namespaceOverride(context) ?: BuildConfig.MANTLE_NAMESPACE

    fun effectiveKey(context: Context): String =
        keyOverride(context) ?: BuildConfig.MANTLE_KEY

    // ---- 同步状态 ----

    fun lastSyncOkTs(context: Context): Long = sp(context).getLong(KEY_LAST_OK, 0L)

    fun setLastSyncOk(context: Context, ts: Long) {
        sp(context).edit().putLong(KEY_LAST_OK, ts).apply()
    }

    fun lastSyncError(context: Context): String? =
        sp(context).getString(KEY_LAST_ERROR, null)?.takeIf { it.isNotBlank() }

    fun setLastError(context: Context, error: String?) {
        sp(context).edit().putString(KEY_LAST_ERROR, error?.takeIf { it.isNotBlank() }).apply()
    }

    fun installReported(context: Context): Boolean =
        sp(context).getBoolean(KEY_INSTALL_REPORTED, false)

    fun setInstallReported(context: Context, reported: Boolean) {
        sp(context).edit().putBoolean(KEY_INSTALL_REPORTED, reported).apply()
    }
}
