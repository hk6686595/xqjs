package com.xq.assist.engine

import android.content.Context

/**
 * 引擎单例：按用户选中的引擎返回对应实现，并复用实例。
 *
 * - 皮卡鱼：避免每次分析都重新加载 48MB 权重；
 * - 象眼：JNI 全局状态本来就只有一份，进程内天然复用。
 *
 * 切换引擎或线程/Hash 变化时自动重建。
 */
object EngineHolder {

    private data class Config(
        val kind: EngineKind,
        val threads: Int,
        val hashMb: Int,
    )

    @Volatile
    private var engine: AnalysisEngine? = null

    @Volatile
    private var config: Config? = null

    /** 当前生效的引擎；未创建时返回 null。 */
    val current: AnalysisEngine? get() = engine

    fun get(
        context: Context,
        settings: AnalysisSettings = SettingsStore.load(context),
    ): AnalysisEngine {
        val desired = Config(
            kind = settings.engineKind,
            threads = settings.effectiveThreads(),
            hashMb = settings.hashMb,
        )

        engine?.let { current ->
            if (config == desired) return current
        }

        synchronized(this) {
            val existing = engine
            if (existing != null && config == desired) return existing
            existing?.close()

            val created = create(context.applicationContext, settings, desired)
            engine = created
            config = desired
            return created
        }
    }

    private fun create(
        app: Context,
        settings: AnalysisSettings,
        desired: Config,
    ): AnalysisEngine = when (desired.kind) {
        EngineKind.PIKAFISH -> PikafishAdapter(
            PikafishEngine(
                binary = NnueAssets.engineBinary(app),
                nnue = NnueAssets.nnueFile(app),
                threads = desired.threads,
                hashMb = desired.hashMb,
                tag = "pikafish",
            ),
        )

        EngineKind.ELEEYE -> EleeyeAdapter()
    }

    /** 后台预热：启动进程并加载权重，避免第一次点「分」等 1–3 秒。 */
    fun warmUp(context: Context, settings: AnalysisSettings = SettingsStore.load(context)) {
        val target = get(context, settings)
        if (!target.isReady()) runCatching { target.warmUp() }
    }

    /** 引擎异常退出后重建。 */
    fun restart(
        context: Context,
        settings: AnalysisSettings = SettingsStore.load(context),
    ): AnalysisEngine {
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
