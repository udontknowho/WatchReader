package com.watchdl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.watchdl.core.*
import com.watchdl.ui.theme.Md3
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 下载前台服务。
 *
 * 手表系统对后台进程很凶，Activity 一被切走就可能在几秒内被杀。下载这种要跑几分钟的活
 * 必须挂前台通知，否则用户锁个屏回来就发现断了。
 *
 * 一次只跑一个作业：手表上没有并发的收益，反而更容易触发风控。
 */
class DownloadService : Service() {

    companion object {
        /**
         * 番茄逐章间隔。实测单章约 500ms 网络耗时 + 350ms 间隔，
         * 降到 80ms 后固定开销几乎消失；再小就没意义了（网络本身占大头）。
         */
        private const val FANQIE_GAP_MS = 80L

        /**
         * 默认并发线程数。用户可在书源页改（存在 reader 偏好 lanes 里）。
         *
         * 3 是原来的番茄固定值，通用书源沿用它作为默认：单章请求延迟占大头，
         * 并发直接乘上去。各站限流强度不同，所以做成用户可选。
         */
        const val DEFAULT_LANES = 3

        /** 番茄的源名。补章要跳过本书源时靠它认出番茄。 */
        const val FANQIE = "番茄"

        /**
         * 正在下载的 bookId，没有则为 null。
         *
         * 界面靠它区分「后台正在跑」和「上次停了」——磁盘里的 state 读不出这个：
         * 作业跑着的时候 job.json 一直是 RUNNING，restore 会把 RUNNING 改判成 PAUSED，
         * 于是正在下载的书页会误报「上次下载已中断」。
         */
        @Volatile
        var runningBookId: String? = null

        /**
         * 正在取的那一章在目录里的下标，-1 表示没在取。
         *
         * 缓存管理页要靠它把章行的「下载中」和「待下载」区分开：只有真的在飞的那一行
         * 才画进度条与停止键。服务每次发请求前写一次，作业收尾与取消时清回 -1。
         */
        @Volatile
        var currentChapterIndex: Int = -1

        const val CHANNEL_ID = "watchdl_download"
        const val NOTIFY_ID = 1001
        const val ACTION_START = "com.watchdl.START"
        /**
         * 跑队列：不传书名，从 queue.json 取队头开跑（「全部开始」用）。
         *
         * 不复用 ACTION_START —— 单独开一本书时要清掉队列（用户点明只要这本），
         * 两个意图必需分开，否则「全部开始」排好的队会被自己的第一步清空。
         */
        const val ACTION_QUEUE = "com.watchdl.QUEUE"
        const val ACTION_CANCEL = "com.watchdl.CANCEL"
        const val EXTRA_BOOK_ID = "bookId"
        const val EXTRA_NAME = "name"
        const val EXTRA_AUTHOR = "author"
        const val EXTRA_CHAPTERS = "chapters"     // 旧协议："itemId\u0001title\u0001locked" 用 \n 连接
        const val EXTRA_FREE_ONLY = "freeOnly"

        /**
         * 只下指定的几章（逗号连接的目录下标）。
         *
         * 缓存管理页的「下载本章」用它 —— 单章重建走同一条服务，不另写一条下载链。
         */
        const val EXTRA_INDEXES = "indexes"

        /** 进度广播，Activity 在线时直接刷新界面。 */
        const val ACTION_PROGRESS = "com.watchdl.PROGRESS"
        const val EXTRA_DONE = "done"
        const val EXTRA_FAILED = "failed"
        const val EXTRA_TOTAL = "total"
        const val EXTRA_TITLE = "title"
        /** 非空表示本次是被熔断停下的，界面要把原因说出来（P0-3-a）。 */
        const val EXTRA_ABORT = "abort"
        /** 取消时是否连带把队列作废。默认**不作废** —— 见 [ACTION_CANCEL] 的说明。 */
        const val EXTRA_DROP_QUEUE = "dropQueue"
        const val EXTRA_FINISHED = "finished"

        fun start(
            ctx: Context,
            info: BookInfo,
            freeOnly: Boolean = true,
            indexes: List<Int>? = null,
        ) {
            // 章节不再走 Intent。整份目录 join 成字符串走 Binder，硬上限 1 MB：
            // 通用书源 itemId 是完整 URL（60–90 字符），6000 章就超限，
            // startForegroundService 在主线程抛 TransactionTooLargeException，
            // 表现为「点下载就闪退」。改成把目录落进 job.json，服务自己读。
            runCatching {
                Downloader.saveCatalog(JobStore(File(ctx.filesDir, "books")), info)
            }
            val i = Intent(ctx, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_BOOK_ID, info.bookId)
                putExtra(EXTRA_NAME, info.name)
                putExtra(EXTRA_AUTHOR, info.author)
                putExtra(EXTRA_FREE_ONLY, freeOnly)
                if (!indexes.isNullOrEmpty()) putExtra(EXTRA_INDEXES, indexes.joinToString(","))
            }
            ctx.startForegroundService(i)
        }

        /**
         * 停当前这本，队列（如果还有等待的书）保留。
         * 通知栏上的「取消」走这个：用户在通知上点取消，指的总不是队的全部。
         */
        fun cancel(ctx: Context) {
            ctx.startService(Intent(ctx, DownloadService::class.java).apply { action = ACTION_CANCEL })
        }

        /**
         * 停整队：当前这本停掉，等待里的也一并作废。
         * 用户点「全部停止」才用这个，别拿它当普通暂停。
         */
        fun cancelAll(ctx: Context) {
            ctx.startService(
                Intent(ctx, DownloadService::class.java).apply {
                    action = ACTION_CANCEL
                    putExtra(EXTRA_DROP_QUEUE, true)
                }
            )
        }

        /** 队列文件。服务与缓存页两边都用这一个名字。 */
        fun queueOf(filesDir: File): DownloadQueue = DownloadQueue(File(filesDir, "queue.json"))

        /** 叫醒服务去跑队列头。队列为空时服务会自己收尾退出。 */
        fun startQueue(ctx: Context) {
            ctx.startForegroundService(
                Intent(ctx, DownloadService::class.java).apply { action = ACTION_QUEUE }
            )
        }
    }

    private val cancelFlag = AtomicBoolean(false)
    private val worker = AtomicReference<Thread?>(null)
    /** 当前作业的 bookId。取消时要在 stopSelf 之前就把状态落盘成 CANCELLED。 */
    private val currentBookId = AtomicReference<String?>(null)

    /**
     * 抢下载槽位的锁。
     *
     * 以前「槽位空着」到 `launch()` 之间没有任何等待：onStartCommand 在主线程串行，
     * 天然独占。把读目录挪进后台线程之后，两路同时到达就会各起一条下载线程，
     * 同一本书被两个 Downloader 同时写。判断与启动必须合成一步。
     */
    private val slotLock = Any()

    /**
     * 用后台线程读当前作业进度，再更新通知。
     *
     * 主线程调 [Downloader.restore] 会把整本 chapters.jsonl 读一遍：
     * 3000 章的书是数 MB 加逐章正则，实测能到秒级。通知上的几个数字不值得
     * 让「再点一次下载」卡这么久 —— 先挂占位通知（顺带满足 startForeground
     * 的 5 秒限制），数字算完再补。
     */
    private fun publishRunningProgress(bookId: String?, title: String) {
        if (bookId == null) {
            notify(buildNotification(title, 0, 0, 0, true))
            return
        }
        Thread {
            val existing = runCatching {
                Downloader.restore(JobStore(File(filesDir, "books")), bookId)
            }.getOrNull()
            // 算完时作业可能已经收尾或换了另一本，别拿过期的数字盖掉新通知。
            if (worker.get() == null || currentBookId.get() != bookId) return@Thread
            notify(buildNotification(
                title,
                existing?.count(ChapterStatus.DONE) ?: 0,
                existing?.count(ChapterStatus.FAILED) ?: 0,
                existing?.total ?: 0,
                true,
            ))
        }.apply { isDaemon = true }.start()
    }

    /** 停前台并退出服务，回主线程做（两条路径共用）。 */
    private fun stopForegroundAndSelf() {
        android.os.Handler(mainLooper).post {
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf()
        }
    }

    /** 用户选的并发线程数。作业开始时读一次，改设置不影响正在跑的作业。 */
    private fun lanes(): Int =
        getSharedPreferences("reader", MODE_PRIVATE).getInt("lanes", DEFAULT_LANES).coerceIn(1, 16)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelFlag.set(true)
                // 先把状态落盘再中断：请求已在飞时，线程要过几秒才走到落盘那一步，
                // 这段时间里界面读到 RUNNING，会把用户取消当成崩溃中断。
                currentBookId.get()?.let { id ->
                    runCatching {
                        JobStore(File(filesDir, "books")).writeState(id, JobState.CANCELLED)
                    }
                }
                worker.get()?.interrupt()
                // 取消默认**不**动队列。以前这里无条件 clear()：用户排了五本书，
                // 在下载页点一下「暂停下载」五本就全没了，而且无声。
                // 缓存页的 pauseCacheBook / deleteCacheBook 早用「先存 rest 再回填」绕开了，
                // 下载页与通知栏没绕——队列从空变成常用之后就掩盖不住了。
                // 现在只有明确要「停整队」的调用方（cancelAll）才作废队列。
                if (intent.getBooleanExtra(EXTRA_DROP_QUEUE, false)) {
                    runCatching { queueOf(filesDir).clear() }
                }
                // S14：没有工作线程时直接退出，但两个「正在跑哪本」的状态要一起清，
                // 否则界面读 runningBookId 会一直以为后台还在跑，
                // 「继续下载」按钮点了永远走不到真正启动。
                if (worker.get() == null) {
                    runningBookId = null
                    currentBookId.set(null)
                    currentChapterIndex = -1
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_QUEUE -> {
                createChannel()
                // startForegroundService 必须在 5 秒内见到 startForeground，
                // 所以先挂个通知再判有没有活。
                startForeground(NOTIFY_ID, buildNotification("准备下载", 0, 0, 0, true))
                if (synchronized(slotLock) { worker.get() != null }) {
                    // 进度数字后台算，见 publishRunningProgress。
                    publishRunningProgress(currentBookId.get(), "下载任务尚未结束")
                    return START_NOT_STICKY
                }
                val next = queueOf(filesDir).pop() ?: run {
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelf()
                    return START_NOT_STICKY
                }
                // 队头目录的读盘（restore 整本 jsonl）挪进后台：这段以前占着主线程，
                // 「全部开始」点下去要等上千米宽的一本书读完目录才有反应。
                Thread {
                    val chapters = runCatching {
                        Downloader.restore(JobStore(File(filesDir, "books")), next.bookId)?.chapters
                    }.getOrNull() ?: emptyList()
                    if (chapters.isEmpty()) {
                        // 目录丢了的作业排在队头会把整队卡住，直接跳过，剩下的留给下一次收尾继续。
                        notify(buildNotification("跳过《${next.name}》：目录不在了", 0, 0, 0, false))
                        // 与 finishJob 同一个理由：这段读盘期间用户可能已经点了单本下载，
                        // worker 被占上时停服会连带 interrupt 掉新作业。
                        if (!synchronized(slotLock) { worker.get() != null }) stopForegroundAndSelf()
                        return@Thread
                    }
                    synchronized(slotLock) {
                        // 读完目录时槽位可能已被别的路径占了：把这本排回队尾，不能凭空丢掉。
                        if (worker.get() != null) {
                            runCatching { queueOf(filesDir).enqueue(listOf(next)) }
                            notify(buildNotification("下载任务尚未结束", 0, 0, 0, true))
                        } else {
                            notify(buildNotification("准备下载：${next.name}", 0, 0, 0, true))
                            launch(BookInfo(next.bookId, next.name, next.author, chapters), true, null)
                        }
                    }
                }.apply { isDaemon = true }.start()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val bookId = intent.getStringExtra(EXTRA_BOOK_ID) ?: run { stopSelf(); return START_NOT_STICKY }
                // 槽位判断与启动在同一把锁里：不然 ACTION_QUEUE 的后台线程
                // 可能刚好在这中间抢到槽位，两条线程同时跑同一本书。
                synchronized(slotLock) {
                    if (worker.get() == null) {
                        createChannel()
                        startForeground(NOTIFY_ID, buildNotification("准备下载", 0, 0, 0, true))
                        // 单本启动是用户点明「只要这本」：把上一轮的队列作废，
                        // 否则这本下完会接着跑一堆用户已经不记得排过的书。
                        runCatching { queueOf(filesDir).clear() }
                        val info = parseInfo(intent)
                        val freeOnly = intent.getBooleanExtra(EXTRA_FREE_ONLY, true)
                        // 指定章节（单章重建）。解析失败就当没传，退回整本/免费章的旧行为。
                        val explicit = intent.getStringExtra(EXTRA_INDEXES)
                            ?.split(',')
                            ?.mapNotNull { it.trim().toIntOrNull() }
                            ?.filter { it >= 0 }
                            ?.takeIf { it.isNotEmpty() }
                        launch(info, freeOnly, explicit)
                        return START_NOT_STICKY
                    }
                }
                // 工作线程收尾前不释放槽位，主线程不等待 join。
                createChannel()
                // N10：以前这里固定打 0/0，正在下的书进度条被抹成零，
                // 看着像卡住或重新开始了。现在读当前作业的真实进度，但读盘在后台。
                // 如果是**另一本书**，就明说，不让用户以为点了没反应。
                val running = currentBookId.get()
                val title = when (running) {
                    null -> "下载任务尚未结束"
                    bookId -> "下载任务尚未结束"
                    else -> "正在下载另一本，请稍候"
                }
                startForeground(NOTIFY_ID, buildNotification(title, 0, 0, 0, true))
                publishRunningProgress(running, title)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    /**
     * 按书链接找出能从哪个源下载。
     *
     * 多源后一本书可能来自任意一条 legado 书源。书链接（[BookInfo.bookId]）
     * 就是那本书在该站的 URL，逐个源比对 `rule.host` 与链接前缀即可定位。
     * 对不上（或本来就是番茄）就退回番茄 —— 与以前行为一致。
     */
    private fun resolveNamed(bookId: String): Pair<String, BookSource> {
        if (bookId.isBlank()) return FANQIE to fanqieSource()
        val dir = File(filesDir, "sources").apply { mkdirs() }
        for (f in SourceRegistry.sourceFiles(dir)) {
            val rules = runCatching {
                val text = f.readText()
                if (text.contains("bookSourceName")) LegadoImport.importAll(text).mapNotNull { it.rule }
                else emptyList()
            }.getOrElse { emptyList() }
            for (rule in rules) {
                val host = rule.host.trimEnd('/')
                // 链接以该源的主机开头，就认为这本书属于这个源。
                if (host.isNotBlank() && bookId.startsWith(host, ignoreCase = true)) {
                    return MultiSource.tidyName(rule.name) to LegadoSource.of(rule)
                }
            }
        }
        return FANQIE to fanqieSource()
    }

    private fun fanqieSource(): BookSource {
        DeviceRegister.init(File(filesDir, "fanqie"))
        return FanqieApp(DeviceRegister.get())
    }

    private fun parseInfo(intent: Intent): BookInfo {
        val bookId = intent.getStringExtra(EXTRA_BOOK_ID) ?: ""
        val name = intent.getStringExtra(EXTRA_NAME) ?: bookId
        val author = intent.getStringExtra(EXTRA_AUTHOR) ?: ""
        val fromIntent = (intent.getStringExtra(EXTRA_CHAPTERS) ?: "")
            .lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val p = line.split('\u0001')
                if (p.size < 3) null
                else ChapterRef(p[0], p[1], p[2] == "true")
            }
            .toList()
        // 章节不在这里读。runJob 一开始就 Downloader.restore 一次，那才是权威版本；
        // 主线程再读一遍等于把整本 jsonl 加逐章正则在 UI 线程做两次（3000 章秒级卡顿）。
        // 旧协议传来的 extra 仍然优先（单章重建这类调用就靠它）。
        return BookInfo(bookId, name, author, fromIntent)
    }

    /**
     * 起一条下载线程。onStartCommand 与队列收尾都用它，两边行为必需一致：
     * 三个「正在跑哪本」的状态一起设，收尾统一走 [finishJob]。
     */
    private fun launch(info: BookInfo, freeOnly: Boolean, explicit: List<Int>?) {
        cancelFlag.set(false)
        val t = Thread {
            val owner = Thread.currentThread()
            try {
                runJob(info, freeOnly, explicit)
            } catch (e: Exception) {
                runCatching { notify(buildNotification("下载中断：${e.message}", 0, 0, 0, false)) }
            } finally {
                android.os.Handler(mainLooper).post { finishJob(owner) }
            }
        }.apply { isDaemon = false }
        worker.set(t)
        currentBookId.set(info.bookId)
        runningBookId = info.bookId
        t.start()
    }

    /**
     * 作业收尾：清状态，队列还有下一本就接着跑，否则停服。
     *
     * 主线程上跑（线程自己的 finally 里 post 过来），所以这里可以建界面要用的通知。
     * 队列里的书目录直接从 job.json 读：入队时挑的都是下载过的书，目录早在盘上。
     */
    private fun finishJob(owner: Thread) {
        if (!worker.compareAndSet(owner, null)) return
        runningBookId = null
        currentBookId.set(null)
        currentChapterIndex = -1
        val store = JobStore(File(filesDir, "books"))
        // 队列里下一本的目录要读整本 jsonl，不能占着主线程挑。
        // 先把前台通知换成「准备下一本」：否则服务在这段空档里没有 ongoing 通知，
        // 系统可以把服务直接收掉，队列就停在这一本后面永远不动。
        createChannel()
        startForeground(NOTIFY_ID, buildNotification("准备下一本…", 0, 0, 0, true))
        Thread {
            var picked: QueueItem? = null
            var chapters: List<ChapterRef> = emptyList()
            while (!cancelFlag.get()) {
                val cand = queueOf(filesDir).pop() ?: break
                val chs = runCatching { Downloader.restore(store, cand.bookId)?.chapters }
                    .getOrNull() ?: emptyList()
                if (chs.isEmpty()) continue  // 目录丢了的作业跳过，别把整队卡住
                picked = cand
                chapters = chs
                break
            }
            val item = picked
            if (item == null || cancelFlag.get()) {
                // 队列空了不等于该停服：从 `finishJob` 置 worker=null 到这里，
                // 有一段空档。用户正好在这期间点了单本下载，ACTION_START 会拿到
                // slotLock、看到 worker==null，于是 launch 了一本新作业。
                // 这里若无条件 stopSelf，onDestroy 会把 cancelFlag 置真并 interrupt，
                // 新作业刚开跑就被当成「取消」掐死 —— 用户看到「准备下载」然后什么都没发生。
                // 所以要让位：worker 非 null 说明槽位已被占，什么都不停。
                val busy = synchronized(slotLock) { worker.get() != null }
                if (!busy) stopForegroundAndSelf()
                return@Thread
            }
            android.os.Handler(mainLooper).post {
                if (cancelFlag.get()) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelf()
                    return@post
                }
                synchronized(slotLock) {
                    // 空档里用户点了单本下载：这本排回队尾，不让它凭空消失。
                    if (worker.get() != null) {
                        runCatching { queueOf(filesDir).enqueue(listOf(item)) }
                        // 排回队里就没人接着跑了：新作业跑完还是会进 finishJob，
                        // 那条路会再 pop 一次，所以这里不必额外唤醒。
                        // 但通知必须改成「未结束」，否则前台通知停在「准备下一本…」。
                        notify(buildNotification("下载任务尚未结束", 0, 0, 0, true))
                    } else {
                        startForeground(NOTIFY_ID, buildNotification("准备下载：${item.name}", 0, 0, 0, true))
                        launch(BookInfo(item.bookId, item.name, item.author, chapters), true, null)
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * 跑一本次下载。
     *
     * [explicit] 非空时只下这几章（缓存页的「下载本章」）。它优先于 [freeOnly]：
     * 用户点明要哪一章，就不该再拿「免费章」这个规则把它筛掉。
     */
    private fun runJob(info: BookInfo, freeOnly: Boolean, explicit: List<Int>? = null) {
        val store = JobStore(File(filesDir, "books"))
        val startedAt = System.currentTimeMillis()
        val (sourceName, source) = resolveNamed(info.bookId)

        val existing = Downloader.restore(store, info.bookId)
        val job = if (existing == null || existing.chapters.isEmpty()) {
            // 旧库章节为空时用新目录：否则会拿到一个 0 章的作业，
            // 下载直接「完成」，用户看不到任何反应。
            val base = BookJob(info.bookId, info.name, info.author, info.chapters)
            if (existing == null) base else base.withStatuses(existing.statuses)
        } else if (existing.name.isBlank() || existing.author.isBlank()) {
            // 旧版本可能已经落了空元数据，新的目录信息应补回作业快照。
            BookJob(info.bookId, info.name.ifBlank { existing.name }, info.author.ifBlank { existing.author }, existing.chapters)
                .withStatuses(existing.statuses)
        } else existing

        // N10：onChapter 是从多个下载线程调进来的（Downloader 起 lanes 条线程），
        // 以前是普通 Int 自增，计数会丢。用原子变量。
        val done = java.util.concurrent.atomic.AtomicInteger(job.count(ChapterStatus.DONE))
        val failed = java.util.concurrent.atomic.AtomicInteger(job.count(ChapterStatus.FAILED))
        val total = job.total
        fun publish(title: String, finished: Boolean = false, current: Int = -1, abort: String? = null) {
            val d = done.get()
            val f = failed.get()
            notify(buildNotification(title, d, f, total, !finished, current))
            sendBroadcast(Intent(ACTION_PROGRESS).apply {
                setPackage(packageName)
                putExtra(EXTRA_DONE, d)
                putExtra(EXTRA_FAILED, f)
                putExtra(EXTRA_TOTAL, total)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_FINISHED, finished)
                abort?.let { putExtra(EXTRA_ABORT, it) }
            })
        }

        try {
            val lanesNow = lanes()
            DevLog.log("DL", "开始：${info.name.ifBlank { "未命名" }} ${job.chapters.size} 章，并发 $lanesNow，间隔 ${if (source is FanqieApp) FANQIE_GAP_MS else Backoff.GAP_MS}ms")
            // 补章池：**懒建**。建池要读一遍书源目录（几十个 JSON），
            // 而没有失败章的时候这笔开销一次都用不上。
            // 这里的并发只影响补章那一次全源搜索，与下载并发无关。
            val fallbackPool by lazy {
                val dir = File(filesDir, "sources").apply { mkdirs() }
                val named = SourceRegistry.load(dir) { DevLog.log("WatchDL", it) }
                val pool = listOf(MultiSource.NamedSource(FANQIE, fanqieSource())) + named
                ChapterFallback(
                    multi = MultiSource(pool, concurrency = 4),
                    bookName = job.name,
                    author = job.author,
                    skipSourceName = sourceName,
                    log = { com.watchdl.core.DevLog.log("DL", it) },
                    isCancelled = { cancelFlag.get() },
                )
            }
            val dl = Downloader(
                store = store,
                fetchChapter = { ch -> source.content(ch.itemId, info.bookId) },
                log = { com.watchdl.core.DevLog.log("DL", it) },
                sleep = { Thread.sleep(it) },
                // 番茄是自家公开接口，350ms 的通用间隔对它保守过头。
                // 第三方书源保持默认值，免得把人打急。
                gapMs = if (source is FanqieApp) FANQIE_GAP_MS else Backoff.GAP_MS,
                // 并发同理：以前只对番茄开 3 个，通用书源串行（0.17 章/秒，一本两小时）。
                // 现在统一读用户选项，默认 3。
                concurrency = lanesNow,
                // 取消要走到落盘那一步：Downloader 自己把最终状态写成 CANCELLED。
                isCancelled = { cancelFlag.get() },
                // 本书源拿不到的章，去别的源取同名章补上（懒建，只在真失败时触发）。
                fallback = { ch -> fallbackPool.fetch(ch.title) },
            )
            dl.onChapter = { _, status, title ->
                when (status) {
                    ChapterStatus.DONE -> done.incrementAndGet()
                    ChapterStatus.FAILED -> failed.incrementAndGet()
                    else -> {}
                }
                if (!cancelFlag.get()) publish(title)
            }
            // 发请求之前就报一声：遇到慢源时界面才有东西可变，
            // 否则从上一章结束到下一章结束之间通知完全静止，看着就是卡死。
            dl.onChapterStart = { i, title ->
                currentChapterIndex = i
                if (!cancelFlag.get()) publish("正在下载：${title.take(24)}", current = i)
            }
            val targets = explicit
                ?: if (freeOnly) job.chapters.indices.filter { !job.chapters[it].locked }
                   else job.chapters.indices.toList()
            val r = dl.run(job, targets)
            DevLog.log("DL", "结束：${info.name.ifBlank { "未命名" }} 成功 ${r.success} 失败 ${r.failed}" +
                "，全书 ${r.doneTotal}/${r.total}，用时 ${(System.currentTimeMillis() - startedAt) / 1000}s")
            // N3：本次只下 5 章时，说「成功 5」会让人以为全书只有 5 章。
            // 分成两句：全书进度 + 本次增量。
            val head = "已下载 ${r.doneTotal}/${r.total}" +
                if (r.lockedTotal > 0) "（${r.lockedTotal} 章需登录）" else ""
            val msg = when {
                r.failTotal > 0 -> "$head，失败 ${r.failTotal} 章"
                r.success == 0 -> "$head，无新增"
                else -> "$head，本次 +${r.success}"
            }
            // N10：取消时 dl.run() 是正常返回，以前无条件报「下载完成」，
            // finally 再补一句「已取消」，界面先看到完成再看到取消。
            // 熔断（P0-3-a）不是完成：把原因原样带给界面，否则用户只看到「结束」
            // 却不知道为什么停在 40 章。
            if (!cancelFlag.get()) publish(r.abortReason ?: msg, finished = true, abort = r.abortReason)
        } catch (e: Exception) {
            publish("下载中断：${e.message}", finished = true)
        } finally {
            if (cancelFlag.get()) publish("已取消", finished = true)
        }
    }

    override fun onDestroy() {
        cancelFlag.set(true)
        worker.get()?.interrupt()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "下载", NotificationManager.IMPORTANCE_LOW).apply {
                description = "小说下载进度"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(
        title: String,
        done: Int,
        failed: Int,
        total: Int,
        ongoing: Boolean,
        current: Int = -1,
    ): Notification {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID)
                else @Suppress("DEPRECATION") Notification.Builder(this)
        // 正在下载时进度条取「已完成 + 正在处理的这一章」，
        // 否则一章跑两分钟时进度条一直不动，跟卡死没区别。
        val pos = if (current >= 0) minOf(done + 1, total) else done
        val text = if (ongoing) "$done/$total" + (if (failed > 0) "，失败 $failed" else "") else ""
        b.setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(ongoing)
            // S13：以前没设点击意图，有通知权限时点了也没反应，
            // 而界面明确叫用户「进度看通知」。
            .setContentIntent(openAppIntent())
            .setAutoCancel(!ongoing)
        if (ongoing && total > 0) {
            b.setProgress(total, pos.coerceIn(0, total), false)
        }
        // 报告 P0-1：通知上没有取消入口，用户想停只能进 App 找进度屏。
        if (ongoing) {
            b.addAction(
                Notification.Action.Builder(null, "取消", cancelIntent()).build()
            )
        }
        return b.build()
    }

    /** 通知上的「取消」直连服务，不必先开界面。 */
    private fun cancelIntent(): android.app.PendingIntent {
        val i = android.content.Intent(this, DownloadService::class.java).apply {
            action = ACTION_CANCEL
        }
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        else android.app.PendingIntent.FLAG_UPDATE_CURRENT
        return android.app.PendingIntent.getService(this, 1, i, flag)
    }

    /** 点通知回到 App 的进度屏。 */
    private fun openAppIntent(): android.app.PendingIntent {
        val i = android.content.Intent(this, com.watchdl.MainActivity::class.java).apply {
            action = android.content.Intent.ACTION_MAIN
            addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            flags = android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
            // 服务可能在下另一本书时被点到，带上 bookId 让界面知道往哪跳。
            currentBookId.get()?.let { putExtra(EXTRA_BOOK_ID, it) }
        }
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        else android.app.PendingIntent.FLAG_UPDATE_CURRENT
        return android.app.PendingIntent.getActivity(this, 0, i, flag)
    }

    private fun notify(n: Notification) {
        getSystemService(NotificationManager::class.java).notify(NOTIFY_ID, n)
    }
}
