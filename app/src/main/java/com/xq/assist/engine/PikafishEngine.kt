package com.xq.assist.engine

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
 *
 * ## 三把锁的分工（不要合并成一把）
 *
 * - [searchLock]：串行化 [analyse]。一次只能有一个搜索在跑。
 * - [lifecycleLock]：保护 process/writer/reader 这几个字段本身。
 * - [writeLock]：只保护「写一条完整命令」这个动作。
 *
 * 为什么必须分开：取消分析时要能从**另一个线程**发 `stop`，而那时
 * analyse 正持有 [searchLock]。若三处共用一把锁，点取消会直接死锁。
 * 同理，[close] 也不能被 analyse 持有的锁挡住，否则界面在关闭悬浮层时
 * 会一直等到搜索自然结束。
 *
 * [send] 单独加锁是为了让 `go movetime 1000` 与 `stop` 不会交错成
 * `go movetime 1000stop` 这种畸形指令（write 不是原子操作）。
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

        /**
         * 取消/超时后等待引擎吐出那条 `bestmove` 的上限。
         *
         * 引擎收到 `stop` 后**必然**还会输出一次 `bestmove`。不把它消费掉，
         * 下一次 `analyse` 的读循环就会把这条属于上一局的着法当成本局结果——
         * 用户「点取消 → 立刻再点分」时就会拿到上一步的着法。
         */
        private const val STALE_FLUSH_MS = 1_000L

        /** 关闭时要等引擎自己退出的时间；超时就强杀。 */
        private const val QUIT_GRACE_MS = 300L
        private const val KILL_GRACE_MS = 300L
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

    private val searchLock = Any()
    private val lifecycleLock = Any()
    private val writeLock = Any()

    @Volatile
    private var generation = 0

    /** 每次启动/杀掉引擎都递增；旧 reader 不得再向新会话投递退出哨兵。 */
    @Volatile
    private var readerGeneration = 0

    var name: String? = null
        private set

    val isRunning: Boolean get() = process?.isAlive == true

    fun start() {
        synchronized(lifecycleLock) {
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
            } catch (t: Throwable) {
                kill()
                throw t
            }
        }
    }

    private fun handshake() {
        // 整体截止时间，而不是「每行一个超时」：引擎若一直吐无关行却永远
        // 不给 uciok，逐行重置超时会让这个循环永远不结束，并一直占着锁。
        val deadlineMs = System.currentTimeMillis() + READY_TIMEOUT_MS

        send("uci")
        while (true) {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0) throw IllegalStateException("引擎 ${READY_TIMEOUT_MS}ms 内未完成握手")
            val line = nextLine(minOf(remaining, HANDSHAKE_TIMEOUT_MS))
            Uci.parseIdName(line)?.let { name = it }
            if (Uci.isCriticalError(line)) {
                throw IllegalStateException("引擎启动失败：$line")
            }
            if (line.trim() == "uciok") break
        }

        setOption("Threads", threads)
        setOption("Hash", hashMb)
        // 只有带 NNUE 的引擎（皮卡鱼）才需要 EvalFile；佳佳没有这个选项，
        // 发了反而可能被拒。
        nnue?.let { setOption("EvalFile", it.absolutePath) }

        send("isready")
        while (true) {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0) throw IllegalStateException("引擎 ${READY_TIMEOUT_MS}ms 内未就绪")
            val line = nextLine(remaining)
            if (Uci.isMissingNetwork(line)) {
                throw IllegalStateException("引擎未加载权重：$line")
            }
            // 权重损坏时引擎打印 CRITICAL ERROR 后不再回应 readyok，
            // 不在这里拦就得白等到超时，且丢失真实原因。
            if (Uci.isCriticalError(line)) {
                throw IllegalStateException("引擎启动失败：$line")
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

        synchronized(searchLock) {
            val gen: Int
            synchronized(lifecycleLock) {
                generation++
                gen = generation
                drain()
                send("position fen $fen")
                send("go movetime $movetimeMs")
            }

            val started = System.nanoTime()
            val deadline = started + (movetimeMs + SEARCH_EXTRA_MS) * 1_000_000L
            var best: String? = null
            var latest: Uci.Info? = null

            try {
                while (true) {
                    val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0) {
                        throw IllegalStateException("搜索超时")
                    }
                    // 被新请求取代（视为取消）。不在这里直接改 generation。
                    if (gen != generation) {
                        throw IllegalStateException("搜索已被新请求取代")
                    }

                    val line = nextLine(remainingMs)
                    if (Uci.isCriticalError(line)) {
                        throw IllegalStateException("引擎拒绝该局面：$line")
                    }
                    if (Uci.isMissingNetwork(line)) {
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
            } catch (t: Throwable) {
                // 中止（超时/取消/引擎报错）后引擎还会吐一条 bestmove。
                // 必须在这里消费掉，否则下一次 analyse 会把它当成本局结果。
                runCatching { send("stop") }
                discardUntilBestMove(STALE_FLUSH_MS)
                throw t
            }

            val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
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

    /** 请求停止当前搜索。可以从任意线程调用（通常是取消分析时）。 */
    fun stop() {
        generation++
        if (isRunning) {
            runCatching { send("stop") }
        }
    }

    /**
     * 关闭引擎。不持有 [searchLock]，所以能立刻打断正在进行的搜索
     * （正在等待的下一次 `nextLine` 会收到 EXIT 哨兵并立即抛错）。
     */
    fun close() {
        val p = synchronized(lifecycleLock) { process } ?: return
        runCatching {
            if (p.isAlive) {
                send("quit")
                p.waitFor(QUIT_GRACE_MS, TimeUnit.MILLISECONDS)
            }
        }
        kill()
    }

    /**
     * 强制杀掉进程。
     *
     * 两个要点：
     * 1. 用 `destroyForcibly`，引擎若忽略 SIGTERM 不会留下孤儿进程——
     *    否则这里把 `process` 置 null 之后就再也没有句柄能杀它了。
     * 2. 主动投递 EXIT 哨兵。不能只靠 reader 线程的 finally：那里会检查
     *    `readerId != readerGeneration`，而本方法会递增 readerGeneration，
     *    于是等待方永远收不到哨兵，只能卡满整个超时。
     */
    private fun kill() {
        synchronized(lifecycleLock) {
            val p = process
            process = null
            writer = null
            reader = null
            readerGeneration++
            if (p != null) {
                runCatching { p.destroyForcibly() }
                runCatching { p.waitFor(KILL_GRACE_MS, TimeUnit.MILLISECONDS) }
            }
            lines.clear()
            lines.put(EXIT)
        }
    }

    private fun send(command: String) {
        synchronized(writeLock) {
            val w = writer ?: throw IllegalStateException("引擎未启动")
            w.write(command)
            w.write("\n")
            w.flush()
        }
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
     * 丢弃到下一个 `bestmove` 为止。
     *
     * 用于中止路径：引擎收到 `stop` 后仍会输出一次 `bestmove`，那条属于
     * 已经作废的搜索，必须从流里清掉，绝不能留给下一次分析。
     */
    private fun discardUntilBestMove(timeoutMs: Long) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val remaining = (deadline - System.nanoTime()) / 1_000_000L
            if (remaining <= 0) return
            val line = try {
                nextLine(remaining)
            } catch (_: Throwable) {
                return
            }
            if (line.startsWith("bestmove")) return
        }
    }

    private fun drain() {
        while (true) {
            val line = lines.poll() ?: return
            if (line == EXIT) {
                lines.put(EXIT)
                return
            }
        }
    }
}
