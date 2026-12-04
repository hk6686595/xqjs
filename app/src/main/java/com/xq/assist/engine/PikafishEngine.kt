package com.xq.assist.engine

import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 通用 UCI 引擎客户端（皮卡鱼 / 佳佳 NewGG 共用）。
 *
 * 二进制以 `jniLibs/<abi>/lib<id>.so` 打包，运行时从
 * `applicationInfo.nativeLibraryDir` 启动（Android 10+ 只允许从这个目录 exec）。
 * 每次分析都发完整 FEN；引擎返回的着法还要过规则校验。
 *
 * 两个引擎的差异只在「是否需要 NNUE 权重」：
 * - 皮卡鱼：必须 setoption EvalFile 指向 .nnue，否则拒绝搜索；
 * - 佳佳：纯传统搜索，没有权重文件。
 * 所以 [nnue] 传 null 就跳过 EvalFile 与权重校验。
 */
class PikafishEngine(
    private val binary: File,
    private val nnue: File?,
    private val threads: Int = 2,
    private val hashMb: Int = 64,
    /** 引擎短名，仅用于日志/线程名，便于区分皮卡鱼与佳佳。 */
    private val tag: String = "pikafish",
) {

    companion object {
        private const val EXIT = "\u0000EXIT"
        private const val HANDSHAKE_TIMEOUT_MS = 15_000L
        private const val READY_TIMEOUT_MS = 30_000L
        private const val SEARCH_EXTRA_MS = 3_000L
    }

    data class SearchResult(
        val bestMove: String?,
        val scoreCp: Int?,
        val mateIn: Int?,
        val depth: Int?,
        val nodes: Long?,
        val elapsedMs: Double,
        val pv: String?,
    )

    private var process: Process? = null
    private var writer: OutputStreamWriter? = null
    private var reader: Thread? = null
    private val lines = LinkedBlockingQueue<String>()
    private val ioLock = Any()

    @Volatile
    private var generation = 0

    /** 每次启动/杀掉引擎都递增；旧 reader 不得再向新会话投递退出哨兵。 */
    @Volatile
    private var readerGeneration = 0

    var name: String? = null
        private set

    val isRunning: Boolean get() = process?.isAlive == true

    @Synchronized
    fun start() {
        if (isRunning) return
        require(binary.isFile) { "找不到引擎：${binary.absolutePath}" }
        if (nnue != null) {
            require(nnue.isFile && nnue.length() > 10_000_000) {
                "缺少 NNUE 权重（${nnue.absolutePath}），请先下载"
            }
        }

        val p = ProcessBuilder(binary.absolutePath)
            .directory(binary.parentFile)
            .redirectErrorStream(true)
            .start()
        process = p
        writer = OutputStreamWriter(p.outputStream, Charsets.UTF_8)
        lines.clear()

        val readerId = ++readerGeneration
        reader = Thread({
            try {
                BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        // 引擎已被新会话取代时，旧 reader 的输出一律丢弃。
                        if (readerId != readerGeneration) break
                        if (line.isNotBlank()) lines.put(line)
                    }
                }
            } catch (_: Throwable) {
                // 进程被结束时会抛，交给哨兵处理
            } finally {
                if (readerId == readerGeneration) lines.put(EXIT)
            }
        }, "$tag-reader").apply {
            isDaemon = true
            start()
        }

        try {
            handshake()
            // 引擎版本与权重路径必须留痕：出问题时第一个要确认的就是
            // 「进程起没起来」「权重读的是哪个文件」。
            Log.i(
                tag,
                "started name=$name binary=${binary.absolutePath} " +
                    "nnue=${nnue?.absolutePath ?: "(none)"}",
            )
        } catch (t: Throwable) {
            Log.w(tag, "handshake failed: ${t.message}", t)
            kill()
            throw t
        }
    }

    private fun handshake() {
        send("uci")
        while (true) {
            val line = nextLine(HANDSHAKE_TIMEOUT_MS)
            Uci.parseIdName(line)?.let { name = it }
            if (line.trim() == "uciok") break
        }

        setOption("Threads", threads)
        setOption("Hash", hashMb)
        // 只有带 NNUE 的引擎（皮卡鱼）才需要 EvalFile；佳佳没有这个选项，
        // 发了反而可能被拒。
        nnue?.let { setOption("EvalFile", it.absolutePath) }

        send("isready")
        while (true) {
            val line = nextLine(READY_TIMEOUT_MS)
            if (Uci.isMissingNetwork(line)) {
                throw IllegalStateException("引擎未加载权重：$line")
            }
            if (line.trim() == "readyok") return
        }
    }

    /**
     * 分析一个 FEN。
     *
     * @param onInfo 每条 info 回调（在调用线程上执行，界面需自行切线程）
     */
    fun analyse(
        fen: String,
        movetimeMs: Long,
        onInfo: ((Uci.Info) -> Unit)? = null,
    ): SearchResult {
        if (!isRunning) start()

        synchronized(ioLock) {
            generation++
            val gen = generation
            drain()

            Log.i(tag, "analyse fen=$fen movetime=$movetimeMs")
            send("position fen $fen")
            send("go movetime $movetimeMs")

            val started = System.nanoTime()
            val deadline = started + (movetimeMs + SEARCH_EXTRA_MS) * 1_000_000L
            var best: String? = null
            var latest: Uci.Info? = null
            // 引擎原始输出留痕：info 行每秒几十条，只记前 12 行足够判断
            // 「有没有在搜索」「是不是回了 bestmove (none)」。
            var loggedLines = 0

            while (true) {
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0) {
                    // 超时先尽量把引擎拉回空闲：发 stop 让它结束当前搜索。
                    // **不杀进程**——它多半只是算得慢，杀进程再重建会留下
                    // 一个仍在写输出的旧进程，导致新实例读到串行数据。
                    runCatching { send("stop") }
                    throw IllegalStateException("搜索超时")
                }
                if (gen != generation) {
                    throw IllegalStateException("搜索已被新请求取代")
                }

                val line = nextLine(remainingMs)
                if (loggedLines < 12) {
                    Log.i(tag, "engine> $line")
                    loggedLines++
                }
                if (Uci.isCriticalError(line)) {
                    // 局面非法（识别错子、缺将、双方被将…）只是**这一次**搜索
                    // 不做，不能杀进程。早期实现直接 kill()，于是下一手分析就
                    // 报「引擎进程已退出」，用户在下棋过程中会突然失去引擎。
                    // 这里发一次 stop 收尾、丢弃本次结果，进程留着继续用。
                    runCatching { send("stop") }
                    throw IllegalStateException("引擎拒绝该局面：$line")
                }
                if (Uci.isMissingNetwork(line)) {
                    // 权重缺失是**启动期**的永久性故障，进程也确实会自行退出，
                    // 这时杀进程是对的。
                    kill()
                    throw IllegalStateException("引擎未加载权重：$line")
                }
                if (line.startsWith("bestmove")) {
                    best = Uci.parseBestMove(line)
                    break
                }
                val info = Uci.parseInfo(line)
                if (info != null) {
                    if (info.scoreCp != null || info.mateIn != null) latest = info
                    onInfo?.invoke(info)
                }
            }

            val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
            Log.i(
                tag,
                "done bestmove=$best elapsed=${elapsedMs.toInt()}ms " +
                    "depth=${latest?.depth} pv=${latest?.pv}",
            )
            return SearchResult(
                bestMove = best,
                scoreCp = latest?.scoreCp,
                mateIn = latest?.mateIn,
                depth = latest?.depth,
                nodes = latest?.nodes,
                elapsedMs = elapsedMs,
                pv = latest?.pv,
            )
        }
    }

    fun stop() {
        generation++
        if (isRunning) {
            runCatching { send("stop") }
        }
    }

    @Synchronized
    fun close() {
        val p = process ?: return
        runCatching {
            if (p.isAlive) {
                send("quit")
                // 只等 500ms：这个函数在切引擎时会被调用，多等一秒没有收益，
                // 反而拖住调用方。等不到就 destroy()——引擎没有需要优雅退出的
                // 持久化状态，强杀是安全的。
                p.waitFor(500, TimeUnit.MILLISECONDS)
            }
        }
        kill()
    }

    @Synchronized
    fun kill() {
        readerGeneration++
        runCatching { process?.destroy() }
        process = null
        writer = null
        reader = null
        // 必须一起清空输出队列。
        //
        // 旧 reader 在进程死亡时会把哨兵 EXIT 塞进队列；如果这里不清，
        // 下一次 analyse 的 drain() 会立刻读到它并抛「引擎进程已退出」——
        // 尽管新进程刚刚启动。用户看到的就是「引擎刚重建又报退出」。
        lines.clear()
    }

    private fun send(command: String) {
        val w = writer ?: throw IllegalStateException("引擎未启动")
        w.write(command)
        w.write("\n")
        w.flush()
    }

    private fun setOption(name: String, value: Any) {
        send("setoption name $name value $value")
    }

    private fun nextLine(timeoutMs: Long): String {
        val line = lines.poll(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            ?: throw IllegalStateException("引擎 ${timeoutMs}ms 内无响应")
        if (line == EXIT) {
            // 放回哨兵，后续调用也能立刻感知进程结束
            lines.put(EXIT)
            throw IllegalStateException("引擎进程已退出")
        }
        return line
    }

    /**
     * 清掉上一次搜索的残留输出。
     *
     * **错误行不能一起丢**：皮卡鱼的权重加载失败是在 `readyok` 之后才打印的，
     * 那时 handshake 已经返回，这些行留在队列里。以前无条件丢弃，于是
     * analyse 只等到一个空 bestmove，界面显示「引擎未给出着法 / 0ms」，
     * 真正的失败原因（网络文件没加载）被彻底吞掉。
     */
    private fun drain() {
        while (true) {
            val line = lines.poll() ?: return
            if (line == EXIT) {
                lines.put(EXIT)
                throw IllegalStateException("引擎进程已退出")
            }
            if (Uci.isCriticalError(line)) {
                throw IllegalStateException("引擎拒绝该局面：$line")
            }
            if (Uci.isMissingNetwork(line)) {
                throw IllegalStateException("引擎未加载权重：$line")
            }
        }
    }
}
