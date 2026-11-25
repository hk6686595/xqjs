package com.xq.assist.engine

import android.content.Context

/**
 * 引擎单例：避免每次分析都重新加载 50MB 权重。
 *
 * 线程/Hash 变化时自动重建引擎；预热与崩溃重启也集中在这里。
 */
object EngineHolder {

    private data class Config(val threads: Int, val hashMb: Int)

    @Volatile
    private var engine: PikafishEngine? = null

    @Volatile
    private var config: Config? = null

    fun get(
        context: Context,
        settings: AnalysisSettings = SettingsStore.load(context),
    ): PikafishEngine {
        val desired = Config(
            threads = settings.effectiveThreads(),
            hashMb = settings.hashMb,
        )

        engine?.let { current ->
            if (config == desired) return current
        }

        synchronized(this) {
            val current = engine
            if (current != null && config == desired) return current
            current?.close()

            val created = PikafishEngine(
                binary = NnueAssets.engineBinary(context.applicationContext),
                nnue = NnueAssets.nnueFile(context.applicationContext),
                threads = desired.threads,
                hashMb = desired.hashMb,
            )
            engine = created
            config = desired
            return created
        }
    }

    /** 后台预热：启动进程并加载 NNUE，避免第一次点「分」等 1–3 秒。 */
    fun warmUp(context: Context, settings: AnalysisSettings = SettingsStore.load(context)) {
        val target = get(context, settings)
        if (!target.isRunning) target.start()
    }

    /** 引擎异常退出后重建。 */
    fun restart(
        context: Context,
        settings: AnalysisSettings = SettingsStore.load(context),
    ): PikafishEngine {
        synchronized(this) {
            engine?.close()
            engine = null
            config = null
        }
        return get(context, settings)
    }

    fun close() {
        synchronized(this) {
            engine?.close()
            engine = null
            config = null
        }
    }
}
