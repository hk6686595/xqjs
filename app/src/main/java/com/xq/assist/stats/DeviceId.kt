package com.xq.assist.stats

import java.util.UUID

/** 极简键值存储抽象：Android 端用 SharedPreferences，测试用内存 Map。 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

/** 设备标识来源；默认随机 UUID，测试可用 lambda 替换为固定值。 */
fun interface DeviceIdSource {
    fun newId(): String
}

class RandomUuidSource : DeviceIdSource {
    override fun newId(): String = UUID.randomUUID().toString()
}

/**
 * 匿名设备标识：首次启动生成随机 UUID 并持久化。
 *
 * 刻意不读 ANDROID_ID / 硬件序列号等持久硬件标识——那些属于更敏感的个人信息，
 * 恢复出厂或签名变更还会变。随机 UUID 已足够区分装机实例，且可由用户清数据重置。
 */
object DeviceId {
    const val KEY_DEVICE_ID = "device_id"

    // 不做进程内缓存：SharedPreferences 读取很轻，每次读 store 也便于测试隔离；
    // 持久化的 UUID 在进程重启后依然稳定。
    fun get(store: KeyValueStore, source: DeviceIdSource = RandomUuidSource()): String =
        synchronized(this) {
            val existing = store.getString(KEY_DEVICE_ID)?.takeIf { it.isNotBlank() }
            existing ?: source.newId().also { store.putString(KEY_DEVICE_ID, it) }
        }
}
