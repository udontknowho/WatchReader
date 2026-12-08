package com.watchdl

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import com.watchdl.core.*
import com.watchdl.ui.book.showDetail
import com.watchdl.ui.handleTabSwipe
import com.watchdl.ui.download.*
import com.watchdl.ui.book.showSwap
import com.watchdl.ui.my.showMy
import com.watchdl.ui.my.showAbout
import com.watchdl.ui.my.showCache
import com.watchdl.ui.my.showFiles
import com.watchdl.ui.my.showLogs
import com.watchdl.ui.my.showReplace
import com.watchdl.ui.my.PAGE_MAIN
import com.watchdl.ui.my.showSettings
import com.watchdl.ui.reader.*
import com.watchdl.ui.search.*
import com.watchdl.ui.shelf.*
import com.watchdl.ui.source.*
import com.watchdl.ui.theme.Md3
import com.watchdl.ui.theme.Widgets
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** 表冠每格位移的可调区间（px）。设置页滑杆与读档夹取共用同一对数。 */
internal const val CROWN_STEP_MIN = 0f
internal const val CROWN_STEP_MAX = 10f

/**
 * 主界面。按 `ui/md3-final.html` 的定稿实现（189 × 248 dp）。
 *
 * 全程序化布局：项目走 kotlinc + aapt2 手工流水线，不用 XML 资源。
 * 每一屏的结构与设计稿一一对应。
 */
class MainActivity : Activity() {

    /**
     * 搜索用的源集合：番茄 + 本地导入的全部 legado 书源。
     *
     * 以前这里只有 [FanqieApp]，本地导入的 54 条书源只被统计数量、
     * **从未参与过搜索**（[SourceEngine] 全工程零调用）。
     * 现在改成多源聚合：只取前 [MAX_SOURCES] 个、并发 [CONCURRENCY]、
     * 总超时 15 秒、失败静默计数。
     *
     * 懒建：首次搜索时才读书源文件并注册设备（都要 IO/联网）。
     * **可作废**：启动同步云端书源后要重读（见 [rebuildSources]），
     * 所以不能写成 `by lazy` —— 那样云端更新完还拿旧列表，等于白拉。
     */
    private val multiLock = Any()
    @Volatile private var multiCache: MultiSource? = null
    // 快路径不取锁：池子建好后读它不该排队。取锁只为了「只建一次」。
    internal val multi: MultiSource get() = multiCache ?: synchronized(multiLock) {
        multiCache ?: buildMulti().also { multiCache = it }
    }

    private fun buildMulti(): MultiSource {
        // 搜索也必须铺底，不能依赖用户先打开本地书源页。
        extractAssets()
        DeviceRegister.init(File(filesDir, "fanqie"))
        val list = mutableListOf<MultiSource.NamedSource>()
        runCatching { list += MultiSource.NamedSource("番茄", FanqieApp(DeviceRegister.get())) }
        val dir = File(filesDir, "sources").apply { mkdirs() }
        // 读书源文件的规则收在 core/SourceRegistry：下载服务的补章池要读同一份清单，
        // 两处各写一份必然漂移 —— 屏幕上显示的源名和真正取数的源对不上。
        // 「按文件名排序（顺序即优先级）」「重名加 @host 后缀」「启用/移除名单」
        // 这三条都在那里，这里只管加番茄、截前 MAX_SOURCES、留全池。
        list += SourceRegistry.load(dir) { DevLog.log("WatchDL", it) }
        // 只搜前 MAX_SOURCES 个源。
        //
        // 以前把 80+ 个源全发出去，并发 5、总超时 15 秒 —— 排在后面的源根本
        // 轮不到就被超时取消，实测 81 个源里 59 个报「失败」，失败率 73%，
        // 而它们大多不是真的挂了，只是**没来得及跑**。
        //
        // 注意：被剔除的源**仍留在池子里**（下面 pickFor 要用），只是不参与搜索。
        // 否则从搜索结果里点进去时找不到源，只能退回番茄——那就会取不到目录。
        val pooled = list.drop(MAX_SOURCES)
        if (pooled.isNotEmpty()) {
            DevLog.log("WatchDL", "源共 ${list.size} 个，搜索用前 $MAX_SOURCES 个，其余 ${pooled.size} 个仅备用")
        }
        DevLog.log("WatchDL", "多源搜索就绪：${minOf(list.size, MAX_SOURCES)} 个源（并发 $CONCURRENCY）")
        return MultiSource(list.take(MAX_SOURCES), pool = list, concurrency = CONCURRENCY)
    }

    /** 兼容旧调用点：单源接口取第一个（番茄）。真正搜索走 [multi]。 */
    internal val source: BookSource by lazy {
        DeviceRegister.init(File(filesDir, "fanqie"))
        FanqieApp(DeviceRegister.get())
    }
    internal lateinit var root: LinearLayout
    internal lateinit var input: EditText

    private var screen: Screen = Screen.Shelf

    /** 书架打开书籍时的 Detail 仅作加载占位，不是可返回的详情页。 */
    internal var shelfBookLoading = false

    /**
     * 当前屏。搬出去的屏代码只读它，不写 —— 换屏一律走 [setScreen]。
     * 不能直接开放 `screen`：internal var 的 setter 与 [setScreen] 的 JVM 名撞车。
     */
    internal val curScreen: Screen get() = screen

    /**
     * 底栏当前栏位（0 书架 / 1 发现 / 2 我的），-1 表示当前屏不是三根屏。
     *
     * 三根屏各自搭屏时由 [com.watchdl.ui.attachTabs] 写入；横滑手势只在这个值为
     * 0..2 时生效，子页要让给子控件自己处理。
     */
    internal var tabActive = -1

    /** 当前屏是不是底栏的三个根屏（书架 / 发现目录 / 我的）。 */
    internal fun isRootTabScreen(): Boolean = when (val s = screen) {
        Screen.Shelf, Screen.My -> true
        is Screen.Discover -> s.stage == "sites"
        is Screen.Settings -> s.page == DOWNLOAD_PAGE
        else -> false
    }

    /**
     * 横滑切栏必须在派发层拦：三根屏的纵向列表会吃掉 MOVE，子控件上装监听拿不到。
     *
     * 拦到手势后返回 true，后续 MOVE / UP 不再往下发；子控件会停在上一次事件的状态，
     * 但松手要么换屏（整棵子树重建）要么弹回，下一次触摸是新的 DOWN，状态自己复位。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelReturnScroll?.invoke()
            pendingReturnPoint = null
        }
        val took = runCatching { handleTabSwipe(ev) }.getOrDefault(false)
        if (took) return true
        return super.dispatchTouchEvent(ev)
    }

    /** 切屏统一入口。换屏就意味着上一屏的后台任务全部作废。 */
    internal fun setScreen(next: Screen) {
        // 切屏后书架/作业/阅读记录都可能变了，身份缓存不能跨屏复用。
        knownBooksCache = null
        val leavingShelfLoading = shelfBookLoading
        // 加载标记要留给「真正离开占位详情页」的那一次 setScreen 消费。
        // 以前在这里无条件清零，而占位页转正文走的是同身份早退
        // （ Detail(request,null) → setScreen 同屏），早退前就把它清了，
        // 真正的 Reader 那一跳读到的 leavingShelfLoading 已是 false，
        // 于是多压一层 Detail 占位——从书架进正文后按返回落到空白页。
        // 现在只在目标不是占位详情时才清。
        if (!(shelfBookLoading && next is Screen.Detail)) shelfBookLoading = false
        if (screen is Screen.Reader && next != screen) {
            // 先保存旧视图，再解绑，防止删除记录后生命周期重新保存。
            saveReaderPosNow()
            readerBody?.let { body -> scrollSave?.let { body.removeCallbacks(it) } }
            readerBody = null
            scrollSave = null
            readerPos = null
            readerBookId = ""
            readerIndex = -1
        }
        if (next is Screen.Reader) saveReadingBook(next.info, next.src)
        // 离开进度屏就解绑刷新目标：广播接收器在 onResume~onPause 之间仍会到，
        // 旧 card 已随 removeAllViews 脱离窗口，继续 removeViewAt/addView 白跑，
        // 而且 getChildAt(2) 索引漂移会把 progressSub 换成非 TextView。
        if (next !is Screen.Progress) {
            progressNum = null; progressCard = null; progressSub = null; progressTotal = 0
        }
        if (next == Screen.Records && screen != Screen.Records && !replayingReturn) rememberReturn()
        if (next === screen || next == screen) return
        // 同一屏换内容（搜索结果边跑边上屏、目录重载）时**不能撤任务**：
        // 撤了就把正在跑的那轮搜索自己干掉。屏身份由 screenId 定义，
        // 只看类型 + 关键词，不看列表内容。
        if (screenId(next) == screenId(screen)) {
            screen = next
            return
        }
        cancelReturnScroll?.invoke()
        pendingReturnPoint = null
        val skipReaderPush = suppressReaderReturnPush
        suppressReaderReturnPush = false
        if (!replayingReturn && !leavingShelfLoading && !skipReaderPush && next is Screen.Reader &&
            screen !is Screen.Reader && screen !is Screen.ReaderSettings) rememberReturn()
        if (!replayingReturn && next is Screen.Progress && screen !is Screen.Progress) rememberReturn()
        // 书架阅读页的顶栏直接 showShelf，不经过 goBackToPrevious。
        val shelfReturn = if (next == Screen.Shelf && returnStack.lastOrNull()?.screen == next)
            returnStack.removeLast() else null
        cancelTasks()
        screen = next
        if (shelfReturn != null) root.post {
            if (screen == Screen.Shelf) restoreReturnScroll(shelfReturn)
        }
    }
    private var lastJob: BookJob? = null

    // ══════════════════ 后台任务的取消 ══════════════════
    //
    // 13 处 `thread {}` 原来全把 Thread 丢掉，无从取消：用户在搜索等的当口按返回，
    // 十几秒后结果回来照样 `showHits(...)` —— 页面自己跳回去，比崩溃还难理解；
    // 换源重试更狠，回调里递归调 loadToc，人走了还在把候选源一个个试完。
    //
    // 现在统一走 [bg]：任务登记在 [bgTasks]，屏一变就全部 cancel；
    // 回调走 [postAlive]，进主线程前再查一次「当初起它的那屏还是当前屏吗」。
    //
    // 两道关缺一不可：只 cancel 挡不住已经排进消息队列的那条；
    // 只查屏则线程还在空转（联网请求不会响应 interrupt，靠 Http 自身的超时收尾）。

    /** 起了还没结束的后台任务。切屏时全清。 */
    private val bgTasks = java.util.Collections.synchronizedSet(mutableSetOf<Thread>())

    /**
     * 起一个跟着当前屏走的后台任务。
     *
     * [owner] 是「谁的结果」：回调时拿它跟当前 [screen] 比，不是同一屏就丢弃。
     * 收一个 `(T) -> Unit` 而不是在内部调 `runOnUiThread`，是因为各个调用点
     * 要处理的返回值不一样（有的带游标，有的是 Result，有的只看异常）。
     */
    internal fun <T> bg(owner: Screen, body: () -> T, then: (Result<T>) -> Unit) {
        val ownerId = screenId(owner)
        val t = thread(start = true, isDaemon = true) {
            try {
                val r = runCatching(body)
                // 线程可能已经被切屏 cancel 掉：那就连回调都别排。
                if (Thread.currentThread().isInterrupted) return@thread
                postAlive(ownerId) { then(r) }
            } finally {
                // 自己摘掉，免得集合无限长，也免得再起一个守护线程去 join。
                bgTasks.remove(Thread.currentThread())
            }
        }
        bgTasks.add(t)
    }

    /**
     * 回主线程执行，**但只在当初起它的那屏仍是当前屏时才执行**。
     *
     * [ownerId] 用 [screenId] 算，只比业务身份（书名、书 id、榜类），
     * 不比数据 —— 否则「还没结果」的回调永远等不到自己的结果屏。
     */
    internal fun postAlive(ownerId: String, body: () -> Unit) {
        runOnUiThread {
            // S20：判据抽到 core 的 shouldDeliverCallback，测试调的是真实现。
            if (!shouldDeliverCallback(isGone(), ownerId, screenId(screen))) return@runOnUiThread
            body()
        }
    }

    /** 重载：调用方手里只有屏对象时用它，内部转成 [screenId]。 */
    internal fun postAlive(owner: Screen, body: () -> Unit) = postAlive(screenId(owner), body)

    /** Activity 已经不适合再碰界面了。 */
    private fun isGone(): Boolean = isFinishing || isDestroyed

    /** 切屏：把上一个屏起的所有任务停掉。由 [setScreen] 统一调。 */
    private fun cancelTasks() {
        synchronized(bgTasks) {
            bgTasks.forEach { runCatching { it.interrupt() } }
            bgTasks.clear()
        }
    }

    override fun onDestroy() {
        // onPause 之后可能直接被杀，这里再兜一次。
        saveReaderPosNow()
        cancelTasks()
        super.onDestroy()
    }

    /**
     * 进书详情页时手上带着的同名候选源。
     *
     * 详情页的「查看目录」要靠它走 [loadToc] 的逐源重试。
     * 不放进 [Screen.Detail] 是因为它是「怎么进来的」，不是「哪一屏」。
     */
    internal var detailCandidates: List<BookHit> = emptyList()

    /**
     * 上一屏，用于「原路返回」。
     *
     * 搜索结果 → 目录 → 下载，按返回应该一层层退回去，
     * 而不是一路跳回首页。
     *
     * 以前只有一个变量，只能记一层：搜索→目录→阅读→设置，从设置退到目录时
     * 就把记录用掉了，再按返回直接回首页，跳过搜索结果。现在是栈。
     */
    private val returnStack = ArrayDeque<ReturnPoint>()

    /** 记下当前屏，供返回时重放。只在向前跳转前调。 */
    internal fun rememberReturn() {
        // 同一屏不要重复压：重复调用会让返回要按两次才动。
        val body = (0 until root.childCount).map { root.getChildAt(it) }
            .filterIsInstance<ScrollView>().firstOrNull()
        val saved = if (screen is Screen.Discover)
            (screen as Screen.Discover).copy(scrollY = body?.scrollY ?: 0) else screen
        returnStack.remember(ReturnPoint(saved, body?.scrollY ?: 0, hitsWinStart, tocWinStart))
    }

    /** 替换净化等子页共用返回入口，恢复阅读快照而非跳到设置根页。 */
    internal fun returnToScreen() = goBackToPrevious()

    /** 回到进来的那一屏；没有记录就回首页。 */
    internal fun goBackToPrevious() {
        val point = returnStack.removeLastOrNull()
        if (point == null) { showShelf(); return }
        hitsWinStart = point.hitsWindow
        tocWinStart = point.tocWindow
        replayingReturn = true
        try { replay(point.screen) } finally { replayingReturn = false }
        restoreReturnScroll(point)
    }

    /** 重放一屏（不重新联网）。记录里的屏都自带重绘所需的数据。 */
    private fun replay(s: Screen?) {
        when (s) {
            is Screen.Hits -> showHits(s.keyword, s.all, offset = s.offset, batch = s.searchedSources, replay = true)
            is Screen.Toc -> showToc(s.info, s.src)
            is Screen.Reader -> showReader(s.info, s.index, s.text, s.src)
            is Screen.ReaderSettings -> showReaderSettings(s.info, s.index, s.text, s.src)
            is Screen.Market -> showMarket(s.page, s.hits)
            is Screen.Sources -> showSources()
            is Screen.Progress -> showProgress(s.info)
            is Screen.Discover -> showDiscoverSnapshot(s)
            is Screen.Settings -> if (s.page == DOWNLOAD_PAGE) showDownloads() else showSettings(s.page)
            is Screen.Marks -> showMarks(s.info)
            Screen.MarksAll -> showAllMarks()
            Screen.Records -> showRecords()
            Screen.Cache -> showCache()
            Screen.Files -> showFiles()
            Screen.Replace -> showReplace()
            Screen.Logs -> showLogs()
            Screen.About -> showAbout()
            is Screen.Swap -> showSwap(s.info, s.src)
            Screen.Shelf -> showShelf()
            Screen.My -> showSettingsRoot()
            is Screen.Detail -> { detailCandidates = s.candidates; showDetail(s.info, s.src) }
            else -> showShelf()
        }
    }
    /** 返回目录时保留原窗口，不能被阅读进度重新定位。 */
    private var replayingReturn = false
    private var cancelReturnScroll: (() -> Unit)? = null
    private var pendingReturnPoint: ReturnPoint? = null
    /** preview 已在清屏前手动记过返回点，setScreen 进 Reader 时不再补推（补推读到的是空 root，scrollY=0）。 */
    internal var suppressReaderReturnPush = false

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_SCROLL) {
            cancelReturnScroll?.invoke()
            pendingReturnPoint = null
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    /**
     * 监听实际布局而非只 post 一次：发现页等会先画加载占位，再异步填列表。
     * 用户触摸/转表冠后取消恢复，避免后来一次布局把用户拖回旧位置。
     * 离开此视图后移除监听，不持有已销毁页面。
     */
    private fun restoreReturnScroll(point: ReturnPoint) {
        cancelReturnScroll?.invoke()
        val body = (0 until root.childCount).map { root.getChildAt(it) }
            .filterIsInstance<ScrollView>().firstOrNull() ?: return
        val content = body.getChildAt(0) ?: return
        cancelReturnScroll = null
        pendingReturnPoint = point
        var active = true
        lateinit var layout: View.OnLayoutChangeListener
        val restore = Runnable {
            if (active && body.parent === root && screenId(screen) == screenId(point.screen)) {
                body.scrollTo(0, restoredScrollY(point.scrollY, content.height,
                    body.height - body.paddingTop - body.paddingBottom))
            }
        }
        fun stop() {
            if (!active) return
            active = false
            content.removeOnLayoutChangeListener(layout)
            body.removeCallbacks(restore)
            cancelReturnScroll = null
        }
        cancelReturnScroll = { stop() }
        layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> body.post(restore) }
        content.addOnLayoutChangeListener(layout)
        body.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                val pending = pendingReturnPoint
                stop()
                body.removeOnAttachStateChangeListener(this)
                // 同业务屏异步重建视图时，把未完成恢复转交给新列表。
                if (pending == point) root.post {
                    if (pendingReturnPoint == point && screenId(screen) == screenId(point.screen))
                        restoreReturnScroll(point)
                }
            }
        })
        body.post(restore)
    }

    private var progressDone = 0
    private var progressFailed = 0
    private var progressStartedAt = 0L
    // 续传时的起点章数。速度/剩余时间只能用增量算：拿总数除以本次耗时
    // 会算出「2190 章/分 · 约 37 秒」，实际要跑 5 分钟。
    private var progressBase = 0
    /** 熔断原因，bookId → 一句人能读懂的话。开下时清掉。 */
    private val abortHints = HashMap<String, String>()
    internal var readerSize = Md3.FS_READ
    internal var readerSpacing = 1.75f
    internal var readerBackground = Color.rgb(20, 18, 24)

    /** 当前阅读页的滚动视图与位置。onPause 时要靠它们落盘。 */
    internal var readerBody: android.widget.ScrollView? = null
    internal var readerBookId = ""
    internal var readerIndex = -1
    internal var readerOffset = 0
    internal var scrollSave: Runnable? = null

    /**
     * 当前阅读位置的取法：章号 + 章内偏移。
     *
     * 连续滚动把后面几章接在同一屏里，整屏 `scrollY` 不再是「这一章的位移」。
     * onPause 落盘与换章前保存都问它要位置，否则回到书里会落到别的章 ——
     * 显示第 3 章、实际停在第 5 章那种不一致。
     */
    internal var readerPos: (() -> Pair<Int, Int>?)? = null

    /**
     * 表冠灵敏度：每格位移（px）。表冠一格系统只给 1 个单位，必须放大才看得出。
     *
     * 默认每格 2 px，最大 10 px；旧存档在读取时统一夹取。
     */
    internal var crownStep = 2f

    /** 表冠跟手时长（ms）。越短越跟手，太短会抖。 */
    internal var crownGlide = 50

    /**
     * 主题只存 id。存档里的 id 认不出来时 [Palette.find] 兜底回默认色 ——
     * 删掉一套配色不该让应用起不来。
     */
    private fun loadThemePrefs() {
        val p = getSharedPreferences("reader", MODE_PRIVATE)
        val palette = Palette.find(p.getString("theme", null))
        applyAppTheme(palette)
        p.edit().putString("theme", palette.id).apply()
    }

    /**
     * 换主题。配色是 [Md3] 单例上的值，只影响之后新建的视图，
     * 所以存盘后必须重画当前屏，否则屏上还是旧色。
     *
     * [page] 是重画后要停在的子页。调用方不许在调完本函数后再补一次
     * `showSettings(...)`：那会把整屏建两遍（先首屏、再子页），按下芯片时肉眼可见一次闪跳。
     * 一次写入一次重画，切主题不允许分两步。
     */
    internal fun pickTheme(id: String, page: String = PAGE_MAIN) {
        // 明暗与配色族由调用方一次算进 id 里（[Palette.combine]），这里只写一次状态：
        // 单例换成目标配色，阅读背景跟着换，两者同一次存档提交。
        val palette = Palette.find(id)
        applyAppTheme(palette)
        readerBackground = Md3.surface
        getSharedPreferences("reader", MODE_PRIVATE).edit()
            .putString("theme", palette.id).putInt("bg", readerBackground).apply()
        // 只重画一次，且停在触发切换的那一页。滚动会回顶（主题行本来就在顶上）。
        showSettings(page)
    }

    /** 更新平台主题、窗口及常驻根布局；调用方随后重建当前页。 */
    private fun applyAppTheme(palette: Palette) {
        Md3.applyPalette(palette)
        // 几何随配色族变（米族换一套形状），所以必须排在 applyPalette 之后：
        // load() 靠 palette.id 反查族，顺序反了就永远选到默认族，而且不报错、不崩。
        // 本函数的每个调用点随后都会重建当前页，改完不会留下半新半旧的视图。
        Md3.load(this)
        val night = palette.dark
        val style = appThemeStyle(palette)
        // 重建 Theme 对象，避免从深色切浅色时残留父主题属性。
        theme.setTo(resources.newTheme().apply { applyStyle(style, true) })
        setTheme(style)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Md3.surface))
        window.statusBarColor = Md3.surface
        window.navigationBarColor = Md3.surface
        val status = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        val nav = if (Build.VERSION.SDK_INT >= 26) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0
        val flags = window.decorView.systemUiVisibility and (status or nav).inv()
        window.decorView.systemUiVisibility = flags or if (night) 0 else (status or nav)
        if (::root.isInitialized) root.setBackgroundColor(Md3.surface)
    }

    private fun appThemeStyle(palette: Palette): Int {
        // 深浅看 [Palette.dark]：深色配色不只「夜间」一套（还有米·夜）。
        val name = if (palette.dark) "AppTheme.Night" else "AppTheme.Day"
        return resources.getIdentifier(name, "style", packageName).also {
            check(it != 0) { "日夜主题资源缺失" }
        }
    }

    /** 阅读设置落盘。以前改完只活在内存里，杀进程就全丢。 */
    private fun loadReaderPrefs() {
        val p = getSharedPreferences("reader", MODE_PRIVATE)
        readerSize = p.getFloat("size", Md3.FS_READ)
        readerSpacing = p.getFloat("spacing", 1.75f)
        readerBackground = Md3.surface
        // 旧档包括原默认 12 px、8 px，统一夹回 0–10 px。
        // 1.6.3.3：默认从 8 px 降到 2 px。旧档里恰好等于旧默认 8 的视为没改过，
        // 一次性重置为 2；标记写过一次就不再动，用户之后自己改回 8 能保住。
        val step = p.getFloat("crownStep", 2f)
        val migrated = p.getBoolean("crownStepV2", false)
        crownStep = (if (!migrated && step == 8f) 2f else step)
            .coerceIn(CROWN_STEP_MIN, CROWN_STEP_MAX)
        if (!migrated) p.edit().putBoolean("crownStepV2", true).apply()
        crownGlide = p.getInt("crownGlide", 50).coerceIn(0, 200)
    }

    /**
     * 上次读到第几章（下标）。跟着最后一次阅读走，回看会退回去。
     * 0 表示没记录过（和「读到第一章」等价，不影响使用）。
     */
    internal fun readProgress(info: BookInfo): Int = readProgressTag(readerProgressTag(info))
    internal fun readTime(info: BookInfo): Long =
        getSharedPreferences("reader", MODE_PRIVATE).getLong("last_" + readerProgressTag(info), 0L)
    internal fun readOffset(info: BookInfo): Int =
        getSharedPreferences("reader", MODE_PRIVATE).getInt("off_" + readerProgressTag(info), 0)

    /**
     * 读到本章第几个**字符**。位置的真源就是它（像素只在同一排版下才有意义）。
     *
     * 缺 `offc_` 就返回 0 = 章首，不拿旧 `off_` 顶：旧值是像素，当字符用等于
     * 把「一进章就跳到底」原样保留。
     */
    internal fun readOffsetChars(info: BookInfo): Int =
        getSharedPreferences("reader", MODE_PRIVATE).getInt("offc_" + readerProgressTag(info), 0)

    internal fun saveProgress(info: BookInfo, index: Int, rememberBook: Boolean = true) {
        if (rememberBook) saveReadingBook(info, null)
        saveProgressFor(info, index)
    }
    /** 像素偏移。只为书签留着（书签存的是像素），阅读位置一律走 [saveOffsetChars]。 */
    internal fun saveOffset(info: BookInfo, index: Int, offset: Int, sync: Boolean = false) =
        saveOffset(readingId(info), index, offset, sync)

    /** 章内字符偏移落盘。口径与 [saveOffset] 一致：章号对不上就不写。 */
    internal fun saveOffsetChars(info: BookInfo, index: Int, chars: Int, sync: Boolean = false) =
        saveOffsetChars(readingId(info), index, chars, sync)

    internal fun readProgress(bookId: String): Int {
        val info = resolveReadingBook(bookId) ?: return 0
        return readProgressTag(readerProgressTag(info))
    }

    private fun readProgressTag(tag: String): Int {
        val prefs = getSharedPreferences("reader", MODE_PRIVATE)
        // S20：换算逻辑抽到 core 的 resolveStoredIndex，测试调的是真实现。
        val (fixed, writeBack) = resolveStoredIndex(
            raw = prefs.getInt("pos_$tag", -1),
            lastSeen = prefs.contains("last_$tag"),
            segBase = SEG_BASE,
        )
        // 没有 last_ 就是没见过新版代码。先把它标上，下次不再走这条路。
        if (writeBack) prefs.edit().putInt("pos_$tag", fixed).putLong("last_$tag", 0L).apply()
        return fixed
    }

    /** 原始存档章号。-1 = 没记录过，用来区分「没读过」和「读到第 0 章」。 */
    private fun readIndex(bookId: String): Int =
        getSharedPreferences("reader", MODE_PRIVATE).getInt("pos_" + readerProgressTag(bookId), -1)

    /** 最近一次把这本书翻开的时刻。0 = 没记录过。 */
    internal fun readTime(bookId: String): Long =
        getSharedPreferences("reader", MODE_PRIVATE).getLong("last_" + readerProgressTag(bookId), 0L)

    internal fun saveProgress(bookId: String, index: Int) {
        if (bookId.isBlank() || index < 0) return
        val info = resolveReadingBook(bookId) ?: return
        saveProgressFor(info, index)
    }

    private fun saveProgressFor(info: BookInfo, index: Int) {
        if (info.bookId.isBlank() || index < 0) return
        val prefs = getSharedPreferences("reader", MODE_PRIVATE)
        val tag = readerProgressTag(info)
        val prevIndex = prefs.getInt("oidx_$tag", -1)
        val at = System.currentTimeMillis()
        val e = prefs.edit().putInt("oidx_$tag", index)
            .putLong("last_$tag", at)
        // 无条件写：和 legado 一致，进度就是最后一次停下的地方，回看会退回去。
        // 旧值不先解包：搬运工作由 readProgress 负责，存进来的永远是纯章号。
        e.putInt("pos_$tag", index)
        // 换章时滚动偏移作废，否则沿用上一章的像素位置，进新章可能直接顶到底。
        if (prevIndex != index) e.putInt("off_$tag", 0).putInt("offc_$tag", 0)
        // apply 先更新内存；生命周期的偏移 commit 会同时刷新这些进度键。
        e.apply()
        val dir = filesDir
        historyWriter.execute {
            runCatching { ReadingHistory.record(dir, info, index, at) }
                .onFailure { DevLog.log("History", "阅读记录保存失败：${it.message}") }
        }
    }

    /** 新键只迁移一次；存在同前缀书籍时保留旧档且不猜归属。 */
    private fun readerProgressTag(bookId: String): String {
        val info = resolveReadingBook(bookId) ?: return progressKey("unresolved:$bookId")
        return readerProgressTag(info)
    }

    /**
     * [knownReadingBooks] 的一次性缓存。
     *
     * 不缓存时，书架上每本书首次查进度都重扫一遍书库、书架和全部下载作业，
     * 每个作业还要 `Downloader.restoreLight` 读一个文件。冷启动卡就卡在这里。
     * 切屏即作废（见 [setScreen]），不会把新收藏/新下载漏在外面。
     */
    private var knownBooksCache: List<BookInfo>? = null

    /**
     * 已处理过的进度键。
     *
     * 以前是 `IdentityHashMap<BookInfo, String>`：`readTime(BookInfo(...))` 每次都 new 一个实例，
     * 身份永不命中，缓存等于没写。书架上 50 本书、排序比较 n log n 次，就变成几十次
     * 重复的 `knownReadingBooks()`，每次又逐本 `Downloader.restoreLight` 读文件。
     * 键换成 [progressKey] 的字符串后，同地址同身份才能命中。
     */
    private val migratedProgressTags = HashSet<String>()

    private fun readerProgressTag(info: BookInfo): String {
        val tag = progressKey(info)
        if (tag in migratedProgressTags) return tag
        if (migratedProgressTags.size >= 64) migratedProgressTags.clear()
        migratedProgressTags.add(tag)
        val prefs = getSharedPreferences("reader", MODE_PRIVATE)
        if (prefs.getBoolean("migrated_$tag", false)) return tag
        val editor = prefs.edit().putBoolean("migrated_$tag", true)
        val known = knownReadingBooks()
        if (canMigrateReadingProgress(info, known)) {
            // v2 完整地址优先；更早的截断键还必须排除前缀碰撞。
            val oldTags = listOf(progressKey(info.bookId)) +
                if (canMigrateLegacyProgress(info.bookId, knownReadingBookIds())) listOf(info.bookId.take(64)) else emptyList()
            for (prefix in listOf("pos_", "oidx_", "off_", "last_")) {
                val old = oldTags.firstOrNull { prefs.contains(prefix + it) } ?: continue
                if (!prefs.contains(prefix + tag)) {
                    if (prefix == "last_") editor.putLong(prefix + tag, prefs.getLong(prefix + old, 0L))
                    else editor.putInt(prefix + tag, prefs.getInt(prefix + old, if (prefix == "off_") 0 else -1))
                }
            }
            // 成功归属后消费旧键，防止后来出现的同地址另一书再次继承。
            for (old in oldTags) for (prefix in listOf("pos_", "oidx_", "off_", "last_"))
                editor.remove(prefix + old)
        }
        editor.apply()
        return tag
    }

    internal fun knownReadingBookIds(): Set<String> = jobsStore().listBooks().toSet() +
        shelfStore().books().map { it.info.bookId } + readingBookStore().books().map { it.info.bookId } +
        ReadingHistory.list(filesDir).map { it.bookId }

    /** 阅读身份来源不依赖进度读取，避免迁移递归。 */
    internal fun knownReadingBooks(): List<BookInfo> {
        knownBooksCache?.let { return it }
        val current = when (val s = screen) {
            is Screen.Reader -> s.info
            is Screen.Toc -> s.info
            is Screen.Progress -> s.info
            is Screen.Detail -> s.info
            is Screen.ReaderSettings -> s.info
            is Screen.Marks -> s.info
            else -> null
        }
        val list = readingBookStore().books().map { it.info } + shelfStore().books().map { it.info } +
            jobsStore().listBooks().mapNotNull { id ->
                runCatching { Downloader.restoreLight(jobsStore(), id) }.getOrNull()?.let {
                    BookInfo(it.bookId, it.name, it.author, it.chapters)
                }
            } + listOfNotNull(current)
        knownBooksCache = list
        return list
    }

    /** 历史包袱：分节版本用过 `章号 * 1000 + 节号`，只用来识别并还原旧值。 */
    private val SEG_BASE = 1000

    /** 上次读到本章的第几个像素。换章时清零。 */
    internal fun readOffset(bookId: String): Int =
        getSharedPreferences("reader", MODE_PRIVATE).getInt("off_" + readerProgressTag(bookId), 0)

    /** 上次读到本章的**章内字符偏移**。换章时清零。 */
    internal fun readOffsetChars(bookId: String): Int =
        getSharedPreferences("reader", MODE_PRIVATE).getInt("offc_" + readerProgressTag(bookId), 0)

    internal fun saveOffsetChars(bookId: String, index: Int, chars: Int, sync: Boolean = false) {
        if (bookId.isBlank() || index < 0) return
        val info = resolveReadingBook(bookId) ?: return
        val prefs = getSharedPreferences("reader", MODE_PRIVATE)
        val tag = readerProgressTag(info)
        // 偏移只对当时那一章有意义。章号对不上就丢弃：字符偏移换一章就指向别的字。
        if (prefs.getInt("oidx_$tag", -1) != index) return
        prefs.edit().putInt("offc_$tag", chars.coerceAtLeast(0)).apply()
        if (sync) historyWriter.execute {
            runCatching { prefs.edit().commit() }
                .onFailure { DevLog.log("History", "阅读位置刷盘失败：${it.message}") }
        }
    }

    internal fun saveOffset(bookId: String, index: Int, offset: Int, sync: Boolean = false) {
        if (bookId.isBlank() || index < 0) return
        val info = resolveReadingBook(bookId) ?: return
        val prefs = getSharedPreferences("reader", MODE_PRIVATE)
        val tag = readerProgressTag(info)
        val kIndex = "oidx_$tag"
        // 偏移只对当时那一章有意义。章号对不上就丢弃，免得上一次读到第 3000 像素，
        // 换个更短的章一进去就顶到底。
        if (prefs.getInt(kIndex, -1) != index) return
        val e = prefs.edit().putInt("off_$tag", offset.coerceAtLeast(0))
        // apply 立即发布内存值；同步刷盘交串行后台，生命周期不等待 fsync。
        e.apply()
        if (sync) historyWriter.execute {
            runCatching { prefs.edit().commit() }
                .onFailure { DevLog.log("History", "阅读位置刷盘失败：${it.message}") }
        }
    }

    /** 立刻把当前阅读位置写盘。切后台、息屏、进程被杀前都走这里。 */
    private fun saveReaderPosNow() {
        val body = readerBody ?: return
        if (readerBookId.isBlank() || readerIndex < 0) return
        scrollSave?.let { body.removeCallbacks(it) }
        // 章号与偏移同一次取值：分开取会碰到「章号已换、偏移还是上一章」的错配。
        // 落盘的是**章内字符偏移**：像素在拼接区里会被 mainLimit 限幅成「读完」。
        val pos = readerPos?.invoke()
        val index = pos?.first ?: readerIndex
        // 翻开后原地滚动的会话不会触发 saveProgress，这里补一次写章号（先写 oidx_，
        // 否则下面的 saveOffset 会因为章号对不上而丢）。
        saveProgress(readerBookId, index)
        // 记住的是「屏幕上那行」的位置，不是上次防抖触发的旧值。
        saveOffsetChars(readerBookId, index, pos?.second ?: 0, sync = true)
    }

    internal fun saveReaderPrefs(size: Float, spacing: Float, bg: Int, themeId: String? = null) {
        readerSize = size
        readerSpacing = spacing
        // 阅读设置仍传旧日夜底色；排版滑杆传当前 surface，不应误切主题。
        // 主题段式条直传 id（[themeId]）：色表不只日夜两套，靠底色反推会丢米色。
        // 四个底色常量都要认：只写番茄那两档，米色夜里会被反推成 `night`。
        val palette = when {
            themeId != null -> Palette.find(themeId)
            bg == ReaderStyle.BG_FANQIE_DAY -> Palette.find("day")
            bg == ReaderStyle.BG_FANQIE_NIGHT -> Palette.find("night")
            bg == ReaderStyle.BG_MIUIX_DAY -> Palette.find("miuix")
            bg == ReaderStyle.BG_MIUIX_NIGHT -> Palette.find("miuixnight")
            else -> Md3.palette
        }
        applyAppTheme(palette)
        readerBackground = Md3.surface
        getSharedPreferences("reader", MODE_PRIVATE).edit()
            .putFloat("size", size).putFloat("spacing", spacing)
            .putString("theme", palette.id).putInt("bg", readerBackground).apply()
    }

    internal fun saveCrownPrefs() {
        getSharedPreferences("reader", MODE_PRIVATE).edit()
            .putFloat("crownStep", crownStep).putInt("crownGlide", crownGlide).apply()
    }

    /**
     * 下载并发线程数。默认 3，与番茄原来的固定值一致。
     *
     * legado 书源原来写死串行，实测 0.17 章/秒，一本 1600 章要近三小时；
     * 瓶颈是单章请求延迟，并发直接乘上去。各站限流强度差别很大，所以交给用户选。
     */
    internal fun lanes(): Int =
        getSharedPreferences("reader", MODE_PRIVATE).getInt("lanes", DownloadService.DEFAULT_LANES).coerceIn(1, 16)

    internal fun pickLanes() {
        val cur = lanes()
        val items = (1..16).map { n ->
            (if (n == cur) "$n 线程（当前）" else "$n 线程") to {
                getSharedPreferences("reader", MODE_PRIVATE).edit().putInt("lanes", n).apply()
                toast("下载线程：$n")
                showSources()
            }
        }
        Widgets.menuDialog(this, "下载线程数（下一批生效）", items).show()
    }
    private val exportLock = Any()

    override fun onCreate(savedInstanceState: Bundle?) {
        // super 前只选父主题，不创建或访问窗口及 decorView。
        val palette = Palette.find(getSharedPreferences("reader", MODE_PRIVATE).getString("theme", null))
        setTheme(appThemeStyle(palette))
        super.onCreate(savedInstanceState)
        // 版面表必须在建任何视图之前定下来：手写档和手机档的导航/页签高度不同。
        Md3.load(this)
        loadThemePrefs()
        loadReaderPrefs()
        DevLog.file = File(filesDir, "dev.log")
        BookmarkStore.file = File(filesDir, "bookmarks.json")
        ReplaceRuleStore.file = File(filesDir, "replace.json")
        // 冷启动慢这类问题，报上来时日志必须已经是记着的。让人先开开关再重启复现，
        // 等于把问题多制造一次。默认开；升级用户旧偏好里存着 false，用一次性标记强制开一次。
        val readerPrefs = getSharedPreferences("reader", MODE_PRIVATE)
        if (!readerPrefs.getBoolean("devlogDefaultOn", false)) {
            readerPrefs.edit().putBoolean("devlog", true).putBoolean("devlogDefaultOn", true).apply()
        }
        DevLog.setEnabled(readerPrefs.getBoolean("devlog", false))
        // 幂等；无论开关开没开都挂上（崩溃现场是开关来不及开的那类问题），
        // 关着时只多一行 logcat。
        DevLog.installCrashHandler()
        // 开关状态会随升级保留，而 watchFrames 只在 toggleDevLog 里挂 ——
        // 不在这里补一句，升级后掉帧日志永远不会生效。
        if (DevLog.enabled) watchFrames()
        root = Widgets.screenRoot(this)
        setContentView(root)
        // 启动本身与点书是两段账：先记「进程到 onCreate」与「进程到首帧」，
        // 否则用户说「慢」时分不清是启动慢还是点书慢。
        runCatching {
            val since = android.os.SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis()
            DevLog.log("Start", "进程→onCreate ${since}ms")
            root.post {
                val f = android.os.SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis()
                DevLog.log("Start", "进程→首帧 ${f}ms")
            }
        }
        runCatching { ensureShelfMigration() }
            .onFailure { toast("收藏迁移失败：${it.message}") }
        cleanDirtyJobs()
        ensureNotifyPermission()
        // S19：进程被回收后重建时回到原来那一屏，别让用户重搜书名。
        if (!restoreScreen(savedInstanceState)) showShelf()
        // 报告 P0-1：从下载通知点进来时落在进度屏，而不是首页。
        // 新建实例走 onCreate，已在前台则走 onNewIntent。
        openFromNotification(intent)
        syncSourcesOnStart()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        openFromNotification(intent)
    }

    /**
     * 「添加本地」选完文件回到这里。
     *
     * 只用 [onActivityResult]，不引 androidx 的 ActivityResultLauncher：
     * 项目走手工 kotlinc 流水线，加一个依赖就是改构建链。
     * 读完不许把字节留在内存里 —— 导入完成后全交给 [LocalImport] 落盘。
     */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_LOCAL_BOOK) return
        if (resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        importLocalBook(uri)
    }

    /**
     * 把一个 SAF 选中的文件导成书架里的一本书。
     *
     * 全程在后台线程：一本 10 MB 的 txt 分章加落盘要秒级，放主线程就是一次 ANR。
     * 文件名要从 ContentResolver 查 `OpenableColumns.DISPLAY_NAME`，不能拿
     * `uri.lastPathSegment` 当书名 —— 那串是 `document/1234`，书架上会显示成数字。
     */
    private fun importLocalBook(uri: android.net.Uri) {
        toast("正在导入…")
        // 不用 bg(Screen.Shelf, …)：切屏会 cancel 且 postAlive 丢弃回调，
        // 而导入是已经把文件写进书架的动作，回调丢了就成了「没回执、书架也不重画」。
        thread(start = true, isDaemon = true) {
          val res = runCatching {
            val name = localFileName(uri)
            // 先查大小再读：先整读后判上限，上限永远来不及生效。
            val declared = localFileSize(uri)
            // epub 的体积几乎全是图片和字体，正文只有几百 KB。按 txt 的 12MB 卡，
            // 一本 27MB 的正规 epub 会被直接拒掉。正文大小交给累计上限管。
            // 判据与 LocalImport.isEpub 同一份：SAF 常给出没扩展名的 `document`，
            // 也不能按大小猜（20MB 的 txt 会被当成 epub 放行）。读前 4 字节看 PK 头。
            val head = contentResolver.openInputStream(uri)?.use { ins ->
                val b = ByteArray(4)
                var n = 0
                while (n < 4) {
                    val r = ins.read(b, n, 4 - n)
                    if (r <= 0) break
                    n += r
                }
                if (n == 4) b else b.copyOf(n)
            } ?: ByteArray(0)
            val limit = if (LocalImport.isEpub(name, head)) LocalImport.MAX_EPUB_BYTES
                        else LocalImport.MAX_BYTES
            if (declared > limit) {
                throw IllegalArgumentException(
                    "文件太大（${(declared + 1048575) / 1048576}MB），上限 ${limit / 1024 / 1024}MB",
                )
            }
            // 先落到临时文件再导入：epub 要按需读条目（ZipFile 需要一个可随机访问的文件），
            // 而且整包读进 ByteArray 会让内存峰值随书线性涨 —— 27MB 的 epub 光这一步就 27MB。
            // 临时文件放 cacheDir，导完就删。
            val tmp = java.io.File(cacheDir, "import.tmp")
            try {
                contentResolver.openInputStream(uri)?.use { ins ->
                    // 有的 provider 不报 SIZE，边读边卡，最多多读 1 字节用来判超。
                    java.io.FileOutputStream(tmp).use { out ->
                        val chunk = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = ins.read(chunk)
                            if (n <= 0) break
                            total += n
                            if (total > limit) {
                                throw IllegalArgumentException("文件太大，上限 ${limit / 1024 / 1024}MB")
                            }
                            out.write(chunk, 0, n)
                        }
                    }
                } ?: throw IllegalStateException("读不到这个文件")
                // 名字不带扩展名（SAF 常给 `document`）时，按文件头补一个，别让分章走错路。
                val realName = if (name.substringAfterLast('.', "").isEmpty()) {
                    if (LocalImport.isEpub(name, head)) "$name.epub" else "$name.txt"
                } else name
                LocalImport.importInto(jobsStore(), realName, tmp)
            } finally {
                tmp.delete()
            }
          }
          runOnUiThread {
            // 失败分支不能再走到「已导入」那句：否则用户看到「文件太大」紧跟
            // 「已导入，回书架能看到」，去书架找不到，反手再导一遍。
            if (isGone()) return@runOnUiThread
            res.onSuccess {
                runCatching {
                    Downloader.restoreLight(jobsStore(), it.bookId)?.let { job ->
                        shelfStore().add(BookInfo(job.bookId, job.name, job.author, job.chapters), "本地")
                    }
                }.onFailure { e -> toast("收藏失败：${e.message}") }
                toast("已导入《${it.name}》（${it.format}）${it.chapters} 章")
                // 还在书架就重画；已经走开了只提示一句，回来刷新时能看到。
                if (screenId(screen) == screenId(Screen.Shelf)) showShelf(keepScroll = true)
                else toast("已导入，回书架能看到")
            }.onFailure { toast("导入失败：${it.message ?: "未知原因"}") }
          }
        }
    }

    /** 选择器给的文件字节数，查不到就返回 -1（交给边读边卡）。 */
    private fun localFileSize(uri: android.net.Uri): Long = runCatching {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L }
    }.getOrNull() ?: -1L

    /** 选择器给的文件名。查不到才退到 URI 末段。 */
    private fun localFileName(uri: android.net.Uri): String {
        runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)
                    if (!n.isNullOrBlank()) return n
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/').orEmpty()
    }

    /**
     * 下载通知带 `EXTRA_BOOK_ID` 点进来时，直接落到那本书的进度屏。
     *
     * 报告 P0-1：以前通知点了只回首页，而首页那本下载中的书没有实时进度，
     * 用户只能自己找目录、找「下载中」。
     *
     * 只在服务确实在跑这本时才跳：作业停了还跳进度屏，屏上是一个不动的数，
     * 比留在首页更让人以为卡死。
     */
    private fun openFromNotification(intent: Intent?) {
        val id = intent?.getStringExtra(DownloadService.EXTRA_BOOK_ID)
            ?.takeIf { it.isNotBlank() } ?: return
        if ((screen as? Screen.Progress)?.info?.bookId == id) return
        if (DownloadService.runningBookId != id) return
        val job = runCatching { Downloader.restoreLight(jobsStore(), id) }.getOrNull() ?: return
        progressDone = job.count(ChapterStatus.DONE)
        progressFailed = job.count(ChapterStatus.FAILED)
        progressStartedAt = System.currentTimeMillis()
        progressBase = progressDone
        showProgress(BookInfo(job.bookId, job.name, job.author, job.chapters))
    }

    /**
     * 申请通知权限（S13）。
     *
     * manifest 早就声明了 `POST_NOTIFICATIONS`，但代码里从来没有申请过：
     * Android 13+ 首启后通知栏是空的，而进度屏明确叫用户「进度看通知」。
     * 下载是前台服务，没有这个权限连前台通知都看不到。
     */
    private fun ensureNotifyPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        val p = android.Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        runCatching { requestPermissions(arrayOf(p), 4022) }
            .onFailure { DevLog.log("WatchDL", "通知权限申请失败：${it.message}") }
    }

    /**
     * 启动时静默同步云端书源。
     *
     * 以前只有书源页里点「云端更新」才会拉，于是云端改了库、用户不点就永远停在旧版：
     * 实测设备上 `.ver` 卡在 1（84 条那版），后面推到 v4（42 条）一条都没下去。
     *
     * 三个约束：
     * - **不阻塞**：丢到后台线程，拿不到就用本地已有的。
     * - **不打扰**：成功只在有变化时 toast 一句，失败完全静默（离线、镜像全挂是常态）。
     * - **不降级**：[CloudSource.update] 自带的版本比对会跳过旧版。
     */
    private fun syncSourcesOnStart() {
        thread {
            // 先把源池建好，再谈云端更新：点书路径要的是池子，不是最新版本的池子。
            // 顺序颠倒（先联网再建池）时，那段等待里点书就得到冷池上现建，
            // 34 个源文件解析外加设备注册，用户看到的就是「点进去等十几秒」。
            warmSources()
            val r = runCatching { CloudSource.update(sourcesDir()) }.getOrNull()
            if (r == null || !r.ok) {
                if (r != null) DevLog.log("WatchDL", "启动同步书源未更新：${r.message}")
                return@thread
            }
            // 库变了，multi 缓存的是旧列表 —— 作废重建成新的。
            // 重建必须留在这条后台线程：以前走 runOnUiThread，启动那几秒要解析
            // 34 个源文件、还可能联网注册设备，主线程被按住就是整屏卡死。
            warmSources(rebuild = true)
            runOnUiThread {
                // 不在书架就不弹：启动那几秒同步常落在「发现」屏上，一句 toast
                // 盖在空白列表上，看着就是「点进去没东西」的一部分。
                if (screen is Screen.Shelf) toast(r.message)
            }
        }
    }

    /**
     * 在后台线程把源池建好（[rebuild] 为真时按最新源库重建），返回耗时毫秒。
     *
     * [buildMulti] 里是 34 个源文件的解析加设备注册，摊在点击路径上用户就是
     * 「点了没反应」。启动时先建好，点书只查缓存。失败不抛：池子拿不到时
     * 调用方本来就有兜底（[resolveBookSource] 返回 null）。
     */
    internal fun warmSources(rebuild: Boolean = false): Long {
        val t0 = System.currentTimeMillis()
        val pool = runCatching {
            // 重建在**锁外**跑：建一次要解析 34 个源文件，占着锁等于把点书路径按住等它。
            // multiCache 是 @Volatile，读到的要么是旧的要么是新的，不会是半成品。
            if (rebuild) buildMulti().also { multiCache = it } else multi
        }.getOrNull()
        val cost = System.currentTimeMillis() - t0
        DevLog.log("WatchDL", "源池${if (rebuild) "重建" else "预热"} $cost ms（${pool?.allNamed()?.size ?: 0} 个源）")
        return cost
    }

    /** 把 multi 缓存作废并重读源目录。必须先重建才能拿到新库。 */
    internal fun rebuildSources(then: () -> Unit = {}) {
        // 重建串行化：书源页的启用/删除/导入与启动同步都会调这里，并且各自在
        // `thread { }` 里。两路并发 = 同一批文件解析两遍，还各自往 multiCache 赋值。
        // 锁只盖「建 + 换引用」这一段，不用 multiLock —— 那个锁是给读路径用的，
        // 占着它建库等于把点书路径按住等解析完。
        synchronized(rebuildLock) {
            multiCache = buildMulti()
        }
        then()
    }

    /** 源池重建锁，见 [rebuildSources]。 */
    private val rebuildLock = Any()

    // ══════════════════ 屏幕 ══════════════════

    /** 目录页一次渲染多少章（M8）。1600 章的书分 16 段，不再一次建 6400 个 View。 */
    private val TOC_WINDOW = 100

    /** 简介卡片默认行数，点一下展开全文。 */
    private val INTRO_LINES = 3

    /** 搜索结果一次只建这么多张卡（理由见 showHits 里的注释）。 */
    internal val HITS_WINDOW = 60

    /** 搜索结果当前窗口起点。换关键词时不重置就会停在越界位置。 */
    internal var hitsWinStart = 0
    internal var seenHits: MutableSet<String> = mutableSetOf()
    /** 目录页当前窗口的起始章下标。进目录时按上次读到的那章重置。 */
    private var tocWinStart = 0
    /** 目录过滤词。空串 = 不过滤。存在 Activity 而不是 Screen 里：它只是屏内状态。 */
    internal var tocQuery = ""
    /**
     * 目录是否倒序显示（legado 的「反转目录」）。
     *
     * 只改渲染顺序：章号、窗口下标、跳章仍按原序。不落盘 —— 我们没有目录级配置项，
     * 重进目录恢复正序，代价比新造一套存储小。
     */
    internal var tocReversed = false
    /**
     * 下一次进阅读页要补做的滚动。
     *
     * 书签记的是像素、正文搜索给的是字符偏移，两者都要等正文布局完成才能定位，
     * 所以统一成一个「拿到 ScrollView 后干什么」的回调，在 `showReader` 的 post 里消费一次。
     */
    internal var pendingJump: ((android.widget.ScrollView) -> Unit)? = null

    /** 匹配度打分，越小越靠前。 */


    /**
     * 换一批时把已经看过的条目从新结果里剔掉。
     *
     * 不同批的源会命中同一本书，不去掉的话换一批只能看到“又一张重复的书”。
     * 用书名+作者而不是 bookId —— 同书不同站的 id 完全不一样。
     */


    /** ③ 目录 + 下载。 */
    internal fun showToc(info: BookInfo, src: BookSource? =
        (screen as? Screen.Toc)?.takeIf { it.info == info }?.src
            ?: (screen as? Screen.Reader)?.takeIf { it.info == info }?.src
            ?: sourceForBook(info)) {
        // 到这一步说明是「目录 → 阅读」这条路，返回落点回到目录。
        // 源跟着屏幕走：预览/下载要从同一个源取正文，否则多源下会串源。
        val useSrc = src
        saveReadingBook(info, useSrc)
        // M8：从别的屏进来时把窗口挪回上次读到的那章附近。
        // 翻页时调用方会自己设好 tocWinStart 再进来，这里只在换书或从别处进来时重置。
        val entering = (screen as? Screen.Toc)?.info != info
        if (entering && !replayingReturn) {
            // 倒序时同一个章号在显示顺序里的位置是镜像的，不能直接拿章号当滑动位置。
            tocWinStart = (tocPos(info, readProgress(info)) - TOC_WINDOW / 2).coerceAtLeast(0)
        }
        val shelf = shelfStore()
        historyWriter.execute {
            runCatching { if (shelf.contains(info)) shelf.add(info) }
                .onFailure { DevLog.log("Shelf", "更新收藏目录失败：${it.message}") }
        }
        setScreen(Screen.Toc(info, useSrc))
        // 换源成功后回到原来那一章：loadToc → showToc 两步都拿不到章号，只能靠标题找回。
        val wantTitle = ReaderUi.swapReturnTitle
        if (wantTitle.isNotBlank()) {
            ReaderUi.swapReturnTitle = ""
            val at = ReaderStyle.chapterIndex(info.chapters.map { it.title }, wantTitle)
            if (at >= 0 && !info.chapters[at].locked) {
                // 钉住换源前那一屏：showReader 里 pinned 分支会按 restoreKey/restoreAt 落位。
                // 只写章号的话回来是章首，读到一半的人得自己再滑回去。
                ReaderUi.restoreKey = "${readingId(info)}#$at"
                // 换源前那一屏的**字符**偏移：同一章在另一个源里文字略有出入，
                // 字符偏移仍指得着大致位置，像素换完源就完全没意义。
                ReaderUi.restoreAt = -1
                ReaderUi.restoreChars = ReaderUi.swapReturnAt
                preview(info, at, src = useSrc); return
            }
            toast("没找到原章节，从目录挑一章")
        }
        root.removeAllViews()
        root.addView(Widgets.topBar(this, info.name, onBack = { goBackToPrevious() },
            trailing = listOf(
                "search" to { askTocQuery(info, useSrc) },
                "more" to { showTocMenu(info, useSrc) },
            ),
            // legado 目录顶栏副标题就是「当前章 / 总章数」，一眼知道读到哪。
            subtitle = if (info.chapters.isEmpty()) "还没有章节"
                       else "${readProgress(info) + 1} / ${info.chapters.size}"))

        val body = Widgets.scrollBody(this, crownStep, crownGlide)
        val col = Widgets.contentColumn(body)
        col.addView(Widgets.button(this,
            if (shelfStore().contains(info)) "移出书架" else "放入书架", "tonal") {
            toggleTocShelf(info, useSrc)
        })

        // 空目录：legado 用 EmptyMessage 收在这一屏，但手表上别处进不来 ——
        // 只画一句「目录是空的」等于把人锁死，所以下面接一枚「更新目录」。
        if (info.chapters.isEmpty()) {
            col.addView(Widgets.emptyState(this, "list", "目录是空的"))
            col.addView(Widgets.button(this, "更新目录", "tonal") { refreshTocHere(info, useSrc) })
            root.addView(body)
            return
        }

        val free = info.chapters.count { !it.locked }
        // 只读 job.json：目录屏要的只是「哪章 DONE / FAILED」，persist 每章都写过了。
        // restore 会把整本 chapters.jsonl 读进来逐行解析、还要剥 HTML 数字数 —— 本地那本
        // 6191 章的书是 50MB，主线程上就是几秒的冻结。legado 的目录屏同样只查元数据
        // （本地书直接标 DownloadState.LOCAL），从不在这里读正文。
        val job = matchingBookJob(info)
        val done = job?.count(ChapterStatus.DONE) ?: 0
        val failed = job?.count(ChapterStatus.FAILED) ?: 0

        // 简介卡片。默认只显 3 行，点一下展开 —— 手表屏幕就那么大，
        // 一整段简介会把目录挤到一屏之外。
        // 兜底的 abstractText 常是「...」这类占位，只判非空会画出一张只有省略号的卡片。
        // 有效字符不足 10 个就当没有简介，整张卡片不画。
        if (info.intro.trim().let { it.isNotBlank() && it.count { c -> c.isLetterOrDigit() } >= 10 }) {
            val ic = Widgets.card(this)
            val tv = Md3.text(this, info.intro, Md3.FS_SM, Md3.onSurfaceVariant)
            tv.maxLines = INTRO_LINES
            tv.ellipsize = android.text.TextUtils.TruncateAt.END
            tv.setOnClickListener {
                val expanded = tv.maxLines != Int.MAX_VALUE
                tv.maxLines = if (expanded) Int.MAX_VALUE else INTRO_LINES
                tv.ellipsize = if (expanded) null else android.text.TextUtils.TruncateAt.END
                tv.contentDescription = if (expanded) "书籍简介，点击收起" else "书籍简介，点击展开"
            }
            tv.contentDescription = "书籍简介，点击展开"
            ic.addView(tv)
            col.addView(ic)
        }

        // 进度卡片
        val card = Widgets.card(this)
        val tocMeta = listOf(info.author, "${info.chapters.size} 章", "免费 $free")
            .filter { it.isNotBlank() }.joinToString(" · ")
        card.addView(Md3.text(this, tocMeta, Md3.FS_SM, Md3.onSurfaceVariant))
        // 目录被超时或翻页预算截断时，进度卡必须先说破：否则「下完了」的书少几十章，
        // 用户只会当成下载漏了（legado 同样把 truncated 报在目录页）。
        if (info.truncated) {
            card.addView(Md3.text(this, "目录不完整，只取到 ${info.chapters.size} 章",
                Md3.FS_SM, Md3.error))
        }
        card.addView(Widgets.progressBar(this, if (info.total() > 0) done.toFloat() / info.total() else 0f))
        card.addView(Md3.text(this, "已下载 $done 章 · 失败 $failed 章", Md3.FS_SM, Md3.onSurfaceVariant))
        // 上次读到哪一章。不记的话，读完关掉 App 再进来只能从第一章重新找 ——
        // 五百章的书这是最痛的一件事。
        val lastRead = readProgress(info)
        if (lastRead > 0 && lastRead < info.chapters.size && !info.chapters[lastRead].locked) {
            val jump = Widgets.button(this, "继续读：第 ${lastRead + 1} 章", "tonal") {
                preview(info, lastRead, src = useSrc)
            }
            card.addView(jump, Md3.lpDp(this, null, Md3.BTN).apply {
                topMargin = Md3.dp(this@MainActivity, Md3.GAP / 2)
            })
        }
        val finished = job?.isFinished == true
        // 差几章没下完也算完成态（P2-5）：1645/1650 的书，用户最想做的是导出，
        // 不该因为 5 章失败就把导出从主按钮挪到右边的 ⤓。finished 仍按「零失败」原义保留。
        val nearlyDone = !finished && job != null && job.total > 0 && done * 10 >= job.total * 9
        // 后台是否正在跑这本书。磁盘上的 state 靠不住：作业跑着的时候 job.json 一直是
        // RUNNING，restore 会把 RUNNING 改判成 PAUSED，于是下载中的页面误报「已中断」。
        val running = DownloadService.runningBookId == info.bookId
        // 熔断停下的书（P0-3-a）：状态仍是 PAUSED，光看 state 分不出是「系统杀了后台」
        // 还是「源坏了，自己停了」。所以熔断原因优先显示，下次开下时清掉。
        val abortHint = abortHints[info.bookId]
        val hint: String? = when {
            abortHint != null -> abortHint
            finished || running -> null
            job?.state == JobState.CANCELLED -> "上次下载已取消。点「继续下载」接着跑。"
            job?.state == JobState.PAUSED -> "上次下载已中断（系统回收了后台）。点「继续下载」接着跑。"
            else -> null
        }
        hint?.let { card.addView(Md3.text(this, it, Md3.FS_SM, Md3.error)) }
        val row = Md3.row(this).apply { setPadding(0, Md3.dp(this@MainActivity, 7), 0, 0) }
        // 完成态不再给一个点了只弹 toast 的填充按钮：整屏最显眼的控件必须有动作。
        val go = Widgets.button(this, when {
            finished || nearlyDone -> "导出 TXT"
            running -> "下载中…"
            done > 0 -> "继续下载"
            else -> "下载免费章"
        }, "filled") {
            when {
                finished || nearlyDone -> exportTxt(info)
                running -> toast("正在下载，进度看通知")
                else -> startDownload(info)
            }
        }
        row.addView(go, LinearLayout.LayoutParams(0, Md3.dp(this, Md3.BTN), 1f))
        // 差几章的书把导出提到主按钮后，右边这个按钮不能再是导出的复制品 ——
        // 否则那几章失败的永远没地方重试。它改成「续下」入口。
        val exp = Md3.squareButton(this, if (nearlyDone) "refresh" else "download", "tonal") {
            if (nearlyDone) startDownload(info) else exportTxt(info)
        }
        exp.contentDescription = if (nearlyDone) "继续下载" else "导出 TXT"
        row.addView(exp, LinearLayout.LayoutParams(Md3.dp(this, Md3.BTN), Md3.dp(this, Md3.BTN)).apply {
            leftMargin = Md3.dp(this@MainActivity, Md3.GAP)
        })
        card.addView(row)
        col.addView(card)

        col.addView(Widgets.sectionLabel(this, "章节"))
        // M8：以前一次性给全部章节建 View，1600 章约 6400 个，直接 ANR。
        // 现在只渲染一个以 [tocWinStart] 为起点的窗口，两端给「往前/往后」按钮，
        // 点了换窗口重绘整个列表 —— 不做增量插入，索引不会错。
        val winStart = tocWinStart.coerceIn(0, (info.chapters.size - 1).coerceAtLeast(0))
        // 显示顺序：legado 的「反转目录」只换渲染顺序，章号、窗口下标、跳章仍按原序。
        // 倒序时窗口从末尾算，所以基准位置也倒过来。
        val filterHits = if (tocQuery.isBlank()) null
                         else ReaderFind.titles(info.chapters.map { it.title }, tocQuery)
        // 过滤时不走窗口：命中数已被 ReaderFind 截住，直接给前 TOC_WINDOW 条。
        // 过滤态下不提供「前后还有 N 章」—— 那是窗口概念，和搜索结果是两回事。
        val seq: List<Int> = when {
            filterHits != null -> if (tocReversed) filterHits.reversed() else filterHits
            tocReversed -> info.chapters.indices.reversed().toList()
            else -> info.chapters.indices.toList()
        }
        val base = (if (filterHits != null) 0 else winStart)
            .coerceIn(0, (seq.size - 1).coerceAtLeast(0))
        val shown = seq.subList(base, (base + TOC_WINDOW).coerceAtMost(seq.size))
        if (filterHits != null) {
            val head = Md3.row(this)
            head.addView(Md3.ellipsize(Md3.text(this, "命中 ${seq.size} 章 · “$tocQuery”",
                Md3.FS_SM, Md3.onSurfaceVariant)),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            head.addView(Md3.text(this, "清空", Md3.FS_SM, Md3.primary, bold = true).apply {
                isClickable = true
                setPadding(Md3.dp(this@MainActivity, 8), 0, Md3.dp(this@MainActivity, 4), 0)
                contentDescription = "清空目录过滤"
                setOnClickListener { tocQuery = ""; showToc(info, useSrc) }
            })
            col.addView(head)
        }
        if (filterHits == null && base > 0) {
            col.addView(Widgets.button(this, "↑ 上面还有 $base 章", "text") {
                tocWinStart = (base - TOC_WINDOW).coerceAtLeast(0)
                showToc(info, useSrc)
            })
        }
        // 过滤头与上一窗口按钮均在章节之前，锚点必须在两者之后取。
        val listAnchor = col.childCount
        for (i in shown) {
            val ch = info.chapters[i]
            val st = job?.statuses?.get(i)
            val (mark, color) = when {
                ch.locked -> "锁" to Md3.onSurfaceVariant
                st == ChapterStatus.DONE -> "✓" to Md3.ok
                st == ChapterStatus.FAILED -> "✗" to Md3.error
                else -> null to Md3.onSurfaceVariant
            }
            val item = Widgets.chapterItem(this, i + 1, ch.title, mark, color,
                highlight = i == lastRead) {
                if (ch.locked) toast("这是付费章，取不到正文") else preview(info, i, src = useSrc)
            }
            // 长按 = 单章动作菜单（legado 是长按进多选，这里压成一页，理由见 showChapterMenu）。
            item.setOnLongClickListener {
                showChapterMenu(info, useSrc, i, st == ChapterStatus.DONE)
                true
            }
            col.addView(item)
        }
        if (filterHits != null) {
            if (shown.isEmpty()) {
                col.addView(Widgets.emptyState(this, "search", "没找到含“$tocQuery”的章节"))
            }
        } else {
            val rest = seq.size - base - shown.size
            if (rest > 0) {
                col.addView(Widgets.button(this, "↓ 下面还有 $rest 章", "text") {
                    tocWinStart = base + shown.size
                    showToc(info, useSrc)
                })
            }
        }
        // 直接滚到上次读到的那章：五百章的书手动滑到第 300 章是不可能的事。
        val jumpAt = shown.indexOf(lastRead)
        if (jumpAt >= 0 && !replayingReturn) {
            val target = col.getChildAt(listAnchor + jumpAt)
            body.post { target?.let { body.smoothScrollTo(0, it.top) } }
        }
        root.addView(body)
    }

    /** ④ 下载中。 */
    /**
     * 进度屏。**已经在这一屏时不重建**（M8）。
     *
     * 以前每次进来都 `removeAllViews()` 全套重建，还在这里读 `job.json`
     * 和整个 `chapters.jsonl`。进度广播每章发两次，一本 3000 章的书
     * 就是每秒数次整屏重建 + 数 MB 读盘，手表上直接掉帧。
     * 现在只在换书或首次进入时重建，之后走 [refreshProgressLive] 只改文字。
     */
    internal fun showProgress(info: BookInfo) {
        val same = (screen as? Screen.Progress)?.info == info &&
            progressNum != null
        setScreen(Screen.Progress(info))
        if (same) { refreshProgressLive(); return }
        progressNum = null
        // 一次读到位：这个屏一次只用得上两份统计（总数/失败章），
        // 以前同本书在这里连读两次 job.json（第二次专门取失败章）。
        val snapshot = Downloader.restoreLight(jobsStore(), info.bookId)
        progressDone = snapshot?.count(ChapterStatus.DONE) ?: 0
        progressFailed = snapshot?.count(ChapterStatus.FAILED) ?: 0
        root.removeAllViews()
        root.addView(Widgets.topBar(this, "任务详情", onBack = { goBackToPrevious() }))

        val body = Widgets.scrollBody(this, crownStep, crownGlide)
        val col = Widgets.contentColumn(body)

        val total = info.chapters.size
        val card = Widgets.card(this, padDp = 10)
        val num = Md3.text(this, "$progressDone", Md3.FS_XL, Md3.onSurface, bold = true)
        num.text = android.text.SpannableStringBuilder("$progressDone").apply {
            append("  / $total")
        }
        card.addView(num)
        card.addView(Widgets.progressBar(this, if (total > 0) progressDone.toFloat() / total else 0f, 5))
        val elapsed = if (progressStartedAt > 0) ((System.currentTimeMillis() - progressStartedAt) / 1000).coerceAtLeast(1) else 0
        val delta = (progressDone - progressBase).coerceAtLeast(0)
        val speed = if (elapsed > 0 && delta > 0) " · ${delta * 60 / elapsed} 章/分" else ""
        val remain = if (delta > 0 && total > progressDone) " · 约 ${(total - progressDone) * elapsed / delta} 秒" else ""
        card.addView(Md3.text(this, "已下载 $progressDone 章，失败 $progressFailed 章$speed$remain", Md3.FS_SM, Md3.onSurfaceVariant))
        // shortcut: 进度屏首次进入时在主线程完整读一次，用来列出失败章。
        // 按章数线性增长：167 章实测 10.6 ms，3000 章约 190 ms（超一帧）。
        // 真要治得把失败章列表挪进后台线程或单独存文件，等有 3000 章的真实抱怨再说。
        if (snapshot?.failedIndexes?.isNotEmpty() == true) {
            card.addView(Md3.text(this, "失败：" + snapshot.failedIndexes.take(5).joinToString { snapshot.chapters[it].title }, Md3.FS_SM, Md3.error))
        }
        col.addView(card)

        val row = Md3.row(this)
        val cancel = Widgets.button(this, "取消", "filled") {
            DownloadService.cancel(this)
            toast("已请求取消")
        }
        row.addView(cancel, LinearLayout.LayoutParams(0, Md3.dp(this, Md3.BTN), 1f))
        val back = Widgets.button(this, "回到目录", "text") { showToc(info) }
        row.addView(back, LinearLayout.LayoutParams(0, Md3.dp(this, Md3.BTN), 1f))
        col.addView(row)

        col.addView(Md3.text(this, "下载在前台服务里跑，锁屏不会断", Md3.FS_SM, Md3.onSurfaceVariant))
        root.addView(body)

        // M8：留下三个要随进度变的 View，广播时只改它们。
        progressNum = num
        progressCard = card
        progressSub = card.getChildAt(2) as? android.widget.TextView
        progressTotal = total
    }

    /** 进度屏的三处可变 View。为 null 表示进度屏没在显示。 */
    private var progressNum: android.widget.TextView? = null
    private var progressCard: LinearLayout? = null
    private var progressSub: android.widget.TextView? = null
    private var progressTotal = 0

    /**
     * 只刷新进度文字与进度条，不重建视图（M8）。
     *
     * 不读盘：`Downloader.restore` 留给「这次下载结束」那一次，
     * 每章两次的刷新里读整个 chapters.jsonl 是卡顿的主因。
     */
    private fun refreshProgressLive() {
        val num = progressNum ?: return
        val card = progressCard ?: return
        val sub = progressSub ?: return
        val total = progressTotal
        num.text = android.text.SpannableStringBuilder("$progressDone").apply {
            append("  / $total")
        }
        // 进度条是两条带权重的 View，改比例得重建 —— 只有这一个控件，代价可忽略。
        card.removeViewAt(1)
        card.addView(Widgets.progressBar(this, if (total > 0) progressDone.toFloat() / total else 0f, 5), 1)
        progressSub = card.getChildAt(2) as? android.widget.TextView
        val elapsed = if (progressStartedAt > 0)
            ((System.currentTimeMillis() - progressStartedAt) / 1000).coerceAtLeast(1) else 0
        val delta = (progressDone - progressBase).coerceAtLeast(0)
        val speed = if (elapsed > 0 && delta > 0) " · ${delta * 60 / elapsed} 章/分" else ""
        val remain = if (delta > 0 && total > progressDone)
            " · 约 ${(total - progressDone) * elapsed / delta} 秒" else ""
        sub.text = "已下载 $progressDone 章，失败 $progressFailed 章$speed$remain"
    }

    // 发现榜单的缓存状态。屏代码在 ui/source/SourceScreen.kt，状态留在这里
    // —— 扩展属性不能有初始化器，搬到那边就没法直接持有。

    /**
     * 当前可用的榜单。云端配置拉一次就缓存到内存，不每次翻页都去请求。
     *
     * 拉不到云端时用内置清单，所以发现页永远不会因此打不开。
     */
    internal var rankCache: List<RankConfig.Rank>? = null

    /** 成员入口统一接管旧 source 扩展入口，页面实现在 search/SearchScreen.kt。 */
    internal fun showDiscover(rankKey: String = "") = showDiscoverPage(rankKey)

    /**
     * 云端刷新**成功过**就不再重复问镜像。
     *
     * 不能在发起前置位：`bg` 的任务会随切屏被 [cancelTasks] interrupt，
     * 那时 `then` 根本不执行。若发起前就置真，用户点开发现页、立刻返回，
     * 本次进程就再也不会刷新云端配置了 —— 内置表里的榜会一直用到重启。
     */
    internal var rankRefreshed = false

    /** 已有一个刷新任务在跑。**发起时置真、回调里清假**，与 [rankRefreshed] 分工不同。 */
    internal var rankRefreshing = false



    // ══════════════════ 动作 ══════════════════




    /**
     * 发现页的点击入口。
     *
     * 番茄榜的书带着真实 `bookId`，且[FanqieApp]能用它直接拉目录，
     * 所以**不搜全量源**：搜索会在 32 条 legado 源里再跑一遍，十几秒起步，
     * 而且搜出来的第一本未必是榜上这本。需求就是要番茄的书走番茄源。
     *
     * 起点榜没有对应的[BookSource]，仍走多源搜索。
     */
    internal fun openDiscoverHit(hit: BookHit) {
        rememberReturn()
        if (hit.sourceName != "番茄" || hit.bookId.isBlank()) {
            doSearch(hit.name)
            return
        }
        loadToc(hit.name, hit.author, listOf(hit))
    }


    /**
     * 依次尝试同名书的多个源，取到非空目录就用。
     *
     * 单个源经常取不到目录（站点改版、要登录、规则失效），而搜索命中的
     * 同名书往往有十几个源可选。以前只试一个，试不中就报「目录失败」
     * 退回首页 —— 用户看到的就是「这本书打不开」，实际只要换个源就行。
     *
     * 这与手表外的 e2e 逻辑一致（e2e 会逐个试到能用为止）。
     */
    internal fun loadToc(name: String, author: String, candidates: List<BookHit>, tried: Int = 0,
                         swappingFrom: BookInfo? = null, failures: List<String> = emptyList(),
                         readAfterLoad: Boolean = false) {
        val valid = sameBookCandidates(BookInfo("", name, author, emptyList()), candidates)
        val hit = valid.getOrNull(tried)
        if (hit == null) {
            showTocFailed(name, valid, failures, swappingFrom, readAfterLoad)
            return
        }
        root.removeAllViews()
        root.addView(Widgets.topBar(this, name, onBack = { goBackToPrevious() }))
        val body = Widgets.scrollBody(this, crownStep, crownGlide)
        val hint = if (tried == 0) "正在取目录…" else "换源重试（${tried + 1}/${candidates.size}）…"
        (Widgets.contentColumn(body)).addView(Widgets.emptyState(this, "⏳", hint))
        root.addView(body)

        // screen 要跟着走：此时 bookId 还不确知，用书名做身份。
        // 不设的话仍停在搜索结果屏，屏守卫会把这个回调全丢掉，
        // 用户看到的就是永远停在「正在取目录…」。
        setScreen(Screen.Toc(BookInfo("", name, author, emptyList())))

        val owner: Screen = Screen.Toc(BookInfo("", name, author, emptyList()))
        bg(owner, {
            val src = multi.pickFor(hit) ?: error("原书源不可用：${hit.sourceName}")
            val tocAt = System.currentTimeMillis()
            val got = src.toc(hit.bookId, hit.name, hit.author).let { t ->
                // 简介：书源自己的 ruleBookInfo.intro 优先；它为空时用手上已有的摘要
                // （搜索/榜单带回来的 abstractText），不再发一次请求。
                if (t.intro.isNotBlank()) t else t.copy(intro = hit.abstractText.trim())
            }
            require(got.chapters.isNotEmpty()) { "目录为空" }
            require(sameBook(name, author, got.name.ifBlank { hit.name }, got.author.ifBlank { hit.author })) {
                "目录书名或作者不匹配"
            }
            DevLog.log("WatchDL", "目录「${hit.sourceName}」${got.chapters.size} 章 ${System.currentTimeMillis() - tocAt}ms")
            // 目录非空但正文规则已坏的书源很常见（实测 m.rulianshi.la 每章只回 21 字）。
            // 以前直接进目录页，用户下完 320 章才发现全书空白。
            // 这里先试一章正文，不合格就换下一个源。
            if (got.chapters.isNotEmpty()) {
                // 试前 3 章：有些书第一章是「作者的话」之类短章节，只看一章会误判整条源。
                val probes = got.chapters.filter { !it.locked }.take(3)
                // 探测异常以前被 runCatching 吃掉、`?: 0` 折成 0 字，日志只写「正文只有 0 字」
                // ——真实原因（签名错、接口改、资源包缺失）一点都看不到。
                var probeErr: Throwable? = null
                val best = probes.maxOfOrNull { ch ->
                    runCatching { src.content(ch.itemId, hit.bookId) }
                        .onFailure { probeErr = it }
                        .getOrNull()
                        ?.let { Downloader.bodyChars(it) } ?: 0
                } ?: 0
                if (best < Downloader.MIN_BODY_CHARS) {
                    val why = probeErr?.let { "（探测异常：${it.javaClass.simpleName}: ${it.message}）" } ?: ""
                    DevLog.log("WatchDL", "源「${hit.sourceName}」正文只有 $best 字，换源$why")
                    error(if (probes.isEmpty()) "目录没有可验证的免费正文" else
                        "正文验证失败：最多 $best 字$why")
                }
            }
            src to got
        }) { res ->
            val pair = res.getOrNull()
            if (pair != null && pair.second.chapters.isNotEmpty()) {
                if (tried > 0) toast("已换到 ${hit.sourceName}")
                // N6：目录被预算/超时截断时必须说一声。不说的话用户以为
                // 目录就这么长，下载完标 DONE，书悄悄少几十章。
                if (pair.second.truncated) {
                    toast("目录可能不完整（${pair.second.chapters.size} 章），可稍后重试")
                }
                // SourceEngine.toc 固定返回空 name/author（书源规则里没有稳定书名），
                // 不回填的话作业名、通知标题、导出文件名全变成「未命名」。
                val full = pair.second.copy(name = pair.second.name.ifBlank { hit.name },
                    author = pair.second.author.ifBlank { hit.author })
                val oldFavorite = shelfStore().find(swappingFrom ?: BookInfo(hit.bookId, name, author, emptyList()))
                val old = swappingFrom ?: oldFavorite?.info
                if (old != null && old.bookId != full.bookId) {
                    val (index, matched) = swappedChapterIndex(old, full, readProgress(old))
                    val offset = if (matched) readOffsetChars(old) else 0
                    val saved = runCatching {
                        oldFavorite?.let { shelfStore().replaceSource(it.shelfId, full, hit.sourceName, valid) }
                    }
                    if (saved.isFailure) {
                        showTocFailed(name, valid, failures + "收藏保存失败：${saved.exceptionOrNull()?.message}", swappingFrom, readAfterLoad)
                        return@bg
                    }
                    saveProgress(full, index)
                    saveOffsetChars(full, index, offset, sync = true)
                    if (!matched) {
                        ReaderUi.swapReturnTitle = ""
                        ReaderUi.swapReturnAt = 0
                        toast("未匹配原章节，已保留到第 ${index + 1} 章，需确认位置")
                    }
                }
                runCatching {
                    if (shelfStore().find(full) != null) shelfStore().add(full, hit.sourceName, valid)
                }.onFailure { toast("收藏更新失败：${it.message}") }
                detailCandidates = valid
                if (readAfterLoad) {
                    preview(full, readProgress(full).coerceIn(0, full.chapters.lastIndex), src = pair.first)
                } else showToc(full, pair.first)
            } else {
                val reason = "${hit.sourceName}：${res.exceptionOrNull()?.message ?: "目录为空"}"
                loadToc(name, author, valid, tried + 1, swappingFrom, failures + reason, readAfterLoad)
            }
        }
    }

    /**
     * 所有源都试完了仍拿不到目录。
     *
     * 不能直接跳回首页（用户会以为点错了），也不能只弹个 toast
     * （一闪就没了，不知道发生了什么）。停在这一页把情况说清楚，
     * 返回键自己会回到搜索结果。
     */
    private fun showTocFailed(name: String, candidates: List<BookHit>, failures: List<String> = emptyList(),
                              swappingFrom: BookInfo? = null, readAfterLoad: Boolean = false) {
        // 换源全失败：把「回原章」的残值清掉，否则下一次正常进目录会被它劫持。
        ReaderUi.swapReturnTitle = ""
        ReaderUi.swapReturnAt = 0
        val count = candidates.size
        root.removeAllViews()
        root.addView(Widgets.topBar(this, name, onBack = { goBackToPrevious() }))
        val body = Widgets.scrollBody(this, crownStep, crownGlide)
        val col = Widgets.contentColumn(body)
        val msg = if (count <= 1)
            "「$name」取不到目录\n这条源可能需要登录或已失效"
        else
            "「$name」取不到目录\n试了 $count 个源都不行，可能是站点都改了"
        col.addView(Widgets.emptyState(this, "warning", msg))
        if (failures.isNotEmpty()) col.addView(Md3.text(this, failures.takeLast(5).joinToString("\n"),
            Md3.FS_SM, Md3.error))
        col.addView(Widgets.button(this, "换源重试", "filled") {
            if (candidates.isNotEmpty()) loadToc(name, candidates.first().author, candidates,
                swappingFrom = swappingFrom, readAfterLoad = readAfterLoad) else toast("没有可重试的源")
        }, Md3.lpDp(this, null, Md3.BTN).apply { topMargin = Md3.dp(this@MainActivity, Md3.GAP) })
        col.addView(Widgets.button(this, "返回搜索", "text", topMarginPx = Md3.dp(this, Md3.GAP)) {
            goBackToPrevious()
        })
        root.addView(body)
    }

    internal fun readingBookStore(): ReadingBookStore = ReadingBookStore(File(filesDir, "reading-books.json"))

    /** 所有历史入口共用，只接受目标地址的目录，不能套用换源后的其他地址。 */
    internal fun resolveReadingBook(bookId: String, identity: String? = null): BookInfo? {
        // 高频滚动保存直接命中当前页，不逐次扫描全部作业。
        val current = when (val s = screen) {
            is Screen.Reader -> s.info
            is Screen.Toc -> s.info
            is Screen.ReaderSettings -> s.info
            else -> null
        }
        if (identity == null && current != null && readingId(current) == bookId) return current
        if (identity == null) readingBookStore().find(bookId)?.info?.let {
            if (readingId(it) == bookId) return it
        }
        val choices = knownReadingBooks()
        val exact = choices.filter { readingId(it) == bookId }
        if (identity == null && exact.isNotEmpty())
            return exact.firstOrNull { it.chapters.isNotEmpty() } ?: exact.first()
        return resolveReadingIdentity(bookId, identity, choices)
    }

    private fun readingSourceName(info: BookInfo, src: BookSource?): String {
        if (LocalImport.isLocal(info.bookId)) return "本地"
        val named = if (src == null) null else runCatching {
            multi.allNamed().firstOrNull { it.source === src }?.name
        }.getOrNull()
        return named ?: readingBookStore().find(info)?.sourceName?.takeIf { it.isNotBlank() }
            ?: shelfStore().find(info)?.takeIf { it.info.bookId == info.bookId }?.sourceName.orEmpty()
    }

    /** 目录仅在展示目录或正文时落盘，滚动仅保存位置。 */
    private fun saveReadingBook(info: BookInfo, src: BookSource?) {
        if (info.bookId.isBlank() || info.chapters.isEmpty()) return
        // 只捕获 UI 所属状态，不在主线程建 multi、读收藏或序列化整本目录。
        val named = multiCache?.allNamed()?.firstOrNull { it.source === src }?.name.orEmpty()
        val snapshot = info.copy(chapters = info.chapters.toList())
        val store = readingBookStore()
        val shelf = shelfStore()
        historyWriter.execute {
            runCatching {
                val sourceName = if (LocalImport.isLocal(snapshot.bookId)) "本地" else named.ifBlank {
                    store.find(snapshot)?.sourceName?.takeIf { it.isNotBlank() }
                        ?: shelf.find(snapshot)?.takeIf { it.info.bookId == snapshot.bookId }?.sourceName.orEmpty()
                }
                store.save(snapshot, sourceName)
            }.onFailure { DevLog.log("History", "阅读目录快照保存失败：${it.message}") }
        }
    }

    private fun toggleTocShelf(info: BookInfo, src: BookSource?) {
        runCatching {
            val store = shelfStore()
            if (store.contains(info)) { store.remove(info); "已移出书架" }
            else { store.add(info, readingSourceName(info, src), detailCandidates); "已放入书架" }
        }.onSuccess { toast(it); showToc(info, src) }
            .onFailure { toast("书架操作失败：${it.message}") }
    }

    /** 从作业反查书籍，恢复目录之后打开。 */
    internal fun openBook(bookId: String, name: String, author: String) {
        // 书架/最近下载进来的，返回时回到首页（对应 rememberReturn=null 的默认行为）。
        rememberReturn()
        // 同上：进目录只需要章节表与状态，restoreLight 只读 job.json。
        val target = BookInfo(bookId, name, author, emptyList())
        val job = matchingBookJob(target)
        if (job != null) {
            val info = target.copy(name = job.name.ifBlank { name }, author = job.author.ifBlank { author },
                chapters = job.chapters)
            showToc(info, sourceForBook(info))
            return
        }

        setScreen(Screen.Toc(BookInfo(bookId, name, author, emptyList())))
        root.removeAllViews()
        root.addView(Widgets.topBar(this, name, onBack = { goBackToPrevious() }))
        val body = Widgets.scrollBody(this, crownStep, crownGlide)
        (Widgets.contentColumn(body)).addView(Widgets.emptyState(this, "⏳", "正在取目录…"))
        root.addView(body)

        val owner: Screen = Screen.Toc(BookInfo(bookId, name, author, emptyList()))
        val resolved = sourceForBook(target)
        if (resolved == null) { toast("原书源不可用，请从详情换源"); goBackToPrevious(); return }
        // 屏身份只含书名+作者，不含书源。换源后同名不同源的两次取目录身份相同，
        // 慢源先发后到能把新源的目录盖掉。所以守卫拿**源名**一起比 —— 用引用比不行：
        // 书源列表重建后同一个源是新实例，会把合法回调也能丢掉。
        fun srcName(s: BookSource?): String =
            s?.let { one -> multi.allNamed().firstOrNull { it.source === one }?.name }.orEmpty()
        val ownerId = screenId(owner)
        val ownerSrc = srcName(resolved)
        bg(owner, { resolved.toc(bookId, name, author) }) { res ->
            // 取目录要 3–15 秒。用户等不及按返回之后，晚到的结果不能把人从书架
            // 硬拽回目录屏，失败分支更不能替用户多弹一层返回栈。
            if (screenId(screen) != ownerId) return@bg
            // 同名书换了源：当前屏已属于另一个源，旧回调直接丢弃。
            if (srcName(sourceForBook(target)) != ownerSrc) return@bg
            res.onSuccess { showToc(it, resolved) }
                .onFailure { toast("目录失败：${it.message}"); showShelf() }
        }
    }


    internal fun startDownload(info: BookInfo) {
        // 本地书的正文已经在盘上，下载服务只会拿 local:xxx 去发请求。
        if (LocalImport.isLocal(info.bookId)) { toast("本地书不用下载，正文就在本机"); return }
        // S14：以前用内存里的 `downloading` 标志，唯一复位点在 [progressReceiver] 里，
        // 而接收器只在 onResume~onPause 之间注册。点下载 → 退回目录 → 按 Home（注销接收器）
        // → 服务被杀 → 回 App，标志还是 true，点「继续下载」直接 return，
        // 界面停在「下载中 0 章」再不动，只能杀进程。
        // 现在只看服务端的真实状态，进程被回收也不会残留。
        val running = DownloadService.runningBookId
        if (running != null) {
            // 已经在下**另一本**：排进队列，等当前这本下完自动接着跑。
            // 以前这里直接 toast 拒绝，用户的判词是「点一本就加到下载列表里不行吗」。
            // 队列本身早就有（DownloadQueue + finishJob 收尾取队头），只是入口没往里放。
            // 不能把这本书的进度屏顶出来 —— 那会显示别的书的章数。
            if (running != info.bookId) {
                // 目录必须先落盘：队列里下一本的章表是从 job.json 读的（见 DownloadService.finishJob）。
                // 只存了身份而目录不在盘上，轮到它时会被当成「目录丢了的作业」直接跳过。
                if (info.chapters.isEmpty()) {
                    toast("这本书还没取到目录，先去书页取一次")
                    return
                }
                val saved = runCatching { Downloader.saveCatalog(jobsStore(), info) }.isSuccess
                // saveCatalog 已存在时早退：job.json 在盘上但 chapters 可能为空（以前下过一半的残骸）。
                // 那时入队等于白排 —— 轮到时 restore().chapters 为空，条目被 pop 掉即消失，还无声。
                val ok = saved && (Downloader.restore(jobsStore(), info.bookId)?.chapters?.isNotEmpty() == true)
                if (!ok) {
                    toast("目录保存失败，没能加入队列")
                    return
                }
                val q = DownloadService.queueOf(filesDir)
                val already = q.items().any { it.bookId == info.bookId }
                val n = q.enqueue(listOf(QueueItem(info.bookId, info.name, info.author)))
                toast(
                    if (already) "已在下载队列里（共 $n 本等待）"
                    else "已加入下载队列（共 $n 本等待），当前这本下完接着下"
                )
                // 不能在这里 showDownloads()：调用方（详情页）已经 rememberReturn() 压过栈，
                // 强行切屏后按返回会走 showShelf()，那本压着的详情永远没人消费，
                // 之后任何 goBackToPrevious() 都会跳到不相干的详情页。
                //
                // 写入只检查 runningBookId 不够：从读到它非 null 到这里落盘之间，
                // 作业可能已经收尾并 pop 到空，那样这本就永远没人取。所以再复核一次，
                // 发现已经没有作业在跑就主动叫醒服务。
                if (DownloadService.runningBookId == null) DownloadService.startQueue(this)
                return
            }
            showProgress(info)
            return
        }
        // M8：主线程只读 job.json。restore 会解析整个 chapters.jsonl。
        abortHints.remove(info.bookId)
        progressDone = Downloader.restoreLight(jobsStore(), info.bookId)?.count(ChapterStatus.DONE) ?: 0
        progressFailed = 0
        progressStartedAt = System.currentTimeMillis()
        progressBase = progressDone
        showProgress(info)
        DownloadService.start(this, info, freeOnly = true)
    }

    /**
     * 目录页 ⋮。项目顺序照 legado 的目录菜单：先排序与刷新，再定位与跳转，最后书签/导出。
     *
     * 六项在 248 dp 上一屏放不下（46 dp 一行，加标题与关闭已经过界），
     * 所以走整屏长菜单 —— 与书源、书架、搜索的 ⋮ 同一套骨架。
     */
    private fun showTocMenu(info: BookInfo, src: BookSource?) {
        val marks = BookmarkStore.forBook(info.bookId).size
        val lastRead = readProgress(info)
        Widgets.longMenuDialog(this, "目录", listOf(
            (if (tocReversed) "取消倒序" else "目录倒序") to {
                tocReversed = !tocReversed
                // 换序后把窗口重新对准正在读的章：否则同一个位置换成镜像后是另一章。
                tocWinStart = (tocPos(info, readProgress(info)) - TOC_WINDOW / 2)
                    .coerceAtLeast(0)
                showToc(info, src)
            },
            (if (shelfStore().contains(info)) "移出书架" else "放入书架") to { toggleTocShelf(info, src) },
            "更新目录" to { refreshTocHere(info, src) },
            "回到第 ${lastRead + 1} 章" to {
                tocWinStart = (tocPos(info, lastRead) - TOC_WINDOW / 2).coerceAtLeast(0)
                showToc(info, src)
            },
            "跳到第几章" to { showJumpDialog(info, src) },
            "书签（$marks）" to { showMarks(info) },
            "导出 TXT" to { exportTxt(info) },
        )).show()
    }

    /** 章号 → 当前显示顺序里的位置（倒序时镜像）。窗口与「回到当前章」都靠它换算。 */
    private fun tocPos(info: BookInfo, index: Int): Int =
        if (tocReversed) info.chapters.size - 1 - index else index

    /**
     * 目录行长按：单章菜单。
     *
     * legado 长按是进多选，再批量下载或加书签。248 dp 高的屏放不下选择底栏（需要 48 dp），
     * 而服务端下载本来就只吃一串下标（见 [DownloadService.start] 的 indexes），
     * 所以把「多选」压成一页：单章与「从这章起」两种粒度已覆盖多选要干的事。
     */
    private fun showChapterMenu(info: BookInfo, src: BookSource?, index: Int, done: Boolean) {
        val ch = info.chapters.getOrNull(index) ?: return
        if (ch.locked) { toast("第 ${index + 1} 章是付费章，取不到正文"); return }
        val items = mutableListOf<Pair<CharSequence, () -> Unit>>()
        if (!done) items.add("下载这一章" to { downloadTocFrom(info, index, fromHere = false) })
        items.add("从这一章起下载" to { downloadTocFrom(info, index, fromHere = true) })
        Widgets.menuDialog(this, "第 ${index + 1} 章", items).show()
    }

    /**
     * 只交下标，不拼章节表：目录已落在 job.json 里，服务自己会读。
     * 这样单章下载也不会撞 Binder 的 1 MB 限（同缓存页的补一章）。
     */
    private fun downloadTocFrom(info: BookInfo, index: Int, fromHere: Boolean) {
        // 本地书没有源：现在就拦，否则 runJob 里 resolveSource 会退到番茄并 persist，
        // 拿本地书的名字去联网重写 job.json。
        if (LocalImport.isLocal(info.bookId)) {
            toast("本地书不联网，正文已从文件导入"); return
        }
        val running = DownloadService.runningBookId
        if (running != null && running != info.bookId) {
            toast("正在下载另一本，等它下完再试"); return
        }
        val idx = if (fromHere) (index until info.chapters.size).toList() else listOf(index)
        DownloadService.start(this, info, freeOnly = true, indexes = idx)
        toast(if (fromHere) "从第 ${index + 1} 章起交后台下载" else "第 ${index + 1} 章交后台下载")
    }

    /** 目录原地更新：取回新目录后重画这一屏，停在目录页（对应 legado 的「更新目录」）。 */
    private fun refreshTocHere(info: BookInfo, src: BookSource?) {
        // 本地书的目录就是导入时那个文件的章节表，没有远程版本可拉。
        if (LocalImport.isLocal(info.bookId)) { toast("本地书的目录来自文件，不能更新"); return }
        val useSrc = src ?: sourceForBook(info)
        if (useSrc == null) { toast("原书源不可用，可阅读已缓存章节"); return }
        toast("正在更新目录…")
        bg(Screen.Toc(info, src), { useSrc.toc(info.bookId, info.name, info.author) }) { res ->
            res.onSuccess { got ->
                if (got.chapters.isEmpty()) {
                    toast("目录是空的，这条源可能失效了")
                    return@onSuccess
                }
                toast("目录已更新：${got.chapters.size} 章")
                showToc(info.copy(
                    chapters = got.chapters,
                    truncated = got.truncated,
                    intro = got.intro.ifBlank { info.intro },
                ), useSrc)
            }.onFailure { toast("目录失败：${it.message}") }
        }
    }

    /**
     * 跳章：滑杆选大范围，下面的数字框填精确章号，两者互相跟随。
     *
     * 189 dp 屏上目录一次只画 [TOC_WINDOW] 章，五百章的书想读到第 300 章
     * 得点十几次「后面还有 N 章」。legado 的目录菜单也带跳章。
     */
    private fun showJumpDialog(info: BookInfo, src: BookSource?) {
        val total = info.chapters.size
        if (total <= 0) { toast("这本书还没有章节"); return }
        val start = (readProgress(info) + 1).coerceIn(1, total)

        // 不再外套一层 12dp padding：md3Dialog 已给 16dp，这里只要一块干净的列。
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // 章名跟着选中的章号一起显示：只看数字选章等于闭眼跳。
        val title = Md3.ellipsize(Md3.text(this, "", Md3.FS_SM, Md3.onSurfaceVariant))
        fun paintTitle(n: Int) {
            val t = info.chapters.getOrNull(n - 1)?.title.orEmpty()
            title.text = if (t.isBlank()) "第 $n 章" else "第 $n 章 · $t"
        }

        var pick = start
        // 两个控件互相写，不设守卫会来回触发、滑杆跳字。
        var syncing = false

        val num = EditText(this).apply {
            hint = "1 ~ $total"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            setText("$start")
            setSelection(text.length)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, Md3.FS_MD)
            setTextColor(Md3.onSurface)
            setHintTextColor(Md3.onSurfaceVariant)
            background = Md3.bg(Md3.surfaceContainerHighest, Md3.R_GRID.toFloat())
            setPadding(Md3.dp(this@MainActivity, 10), 0,
                       Md3.dp(this@MainActivity, 10), 0)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }

        val slider = Widgets.sliderRow(this, "拖动选章", 1f, total.toFloat(), start.toFloat(),
            steps = (total - 1).coerceAtLeast(1),
            fmt = { v -> "第 ${v.toInt()} 章" }) { v ->
            pick = v.toInt().coerceIn(1, total)
            paintTitle(pick)
            if (!syncing) {
                syncing = true
                num.setText("$pick")
                num.setSelection(num.text.length)
                syncing = false
            }
        }
        box.addView(slider)
        box.addView(num, Md3.lpDp(this, null, Md3.BTN))
        box.addView(title, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = Md3.dp(this@MainActivity, Md3.GAP / 2) })

        // 滑杆行的子项：0 = 标签行，1 = SeekBar。这里只借它同步位置。
        val bar = slider.getChildAt(1) as? android.widget.SeekBar
        num.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (syncing) return
                val v = s?.toString()?.toIntOrNull() ?: return
                if (v < 1 || v > total) return
                pick = v
                paintTitle(v)
                syncing = true
                bar?.progress = (v - 1) * 100
                syncing = false
            }
        })
        paintTitle(start)

        fun go() {
            val idx = (num.text.toString().toIntOrNull() ?: pick).coerceIn(1, total) - 1
            // 先把目录窗口挪到目标章附近：从阅读页返回时直接落在这一页。
            tocWinStart = (tocPos(info, idx) - TOC_WINDOW / 2).coerceAtLeast(0)
            val ch = info.chapters[idx]
            if (ch.locked) { toast("第 ${idx + 1} 章是付费章，取不到正文"); showToc(info, src) }
            else preview(info, idx, src = src)
        }
        // md3Dialog 的确认键先关窗再回调，跳转不能自己再 dismiss 一次；
        // 键盘上的「完成」不经过按钮，那里手动关。
        val dialog = Widgets.md3Dialog(this, "跳到第几章", content = box,
            confirm = "跳过去", dismiss = "取消", onConfirm = { go() })
        num.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                dialog.dismiss(); go(); true
            } else false
        }

        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
    }

    internal fun devLogOn() = getSharedPreferences("reader", MODE_PRIVATE).getBoolean("devlog", false)

    internal fun devLogHint(): String {
        val f = File(filesDir, "dev.log")
        val kb = if (f.exists()) (f.length() / 1024).coerceAtLeast(0) else 0
        return if (devLogOn()) "已开启 · 落盘 ${kb} KB · 只记本 App" else "关闭：仅打 logcat，不存不写盘"
    }

    internal fun toggleDevLog() {
        val on = !devLogOn()
        getSharedPreferences("reader", MODE_PRIVATE).edit().putBoolean("devlog", on).apply()
        DevLog.file = File(filesDir, "dev.log")
        DevLog.setEnabled(on)
        if (on) watchFrames()     // 只在开着时挂：关着不能给每一帧加一个回调
        // 开关在两处（设置页、日志页）都能点，只重画发起那一屏，
        // 否则从日志页点一下会被抛到设置页。
        if (curScreen is Screen.Logs) showLogs() else showSettings()
    }

    @Volatile private var frameWatcherOn = false

    /**
     * 掉帧监听：相邻两帧间隔超 200ms 记一行，带当前屏名。
     *
     * 手表上「点了一下没反应」大多是主线程被卡，而卡在哪里只能靠这个量。
     * 开关关掉后不再续挂（否则每帧一个回调，本身就是负担）。
     */
    private fun watchFrames() {
        if (frameWatcherOn) return
        frameWatcherOn = true
        val choreographer = android.view.Choreographer.getInstance()
        choreographer.postFrameCallback(object : android.view.Choreographer.FrameCallback {
            private var last = 0L
            override fun doFrame(frameTimeNanos: Long) {
                if (!DevLog.enabled) { frameWatcherOn = false; return }
                val prev = last
                last = frameTimeNanos
                if (prev != 0L) {
                    val ms = (frameTimeNanos - prev) / 1_000_000
                    if (ms > 200) DevLog.log("UI", "掉帧 ${ms}ms（$screenName）")
                }
                choreographer.postFrameCallback(this)
            }
        })
    }

    /** 崩溃/掉帧日志里用的屏名：只记枚举名，不把书名之类用户内容写进去。 */
    private val screenName: String get() = runCatching { screen.javaClass.simpleName }.getOrDefault("?")

    /**
     * 写一份快照到公共「文档」目录，再走系统分享递出去。
     * 不用 FileProvider：本工程没有 androidx，而 file:// 从 targetSdk 24 起已被封。
     */
    internal fun exportDevLog() {
        if (!ensureLegacyStorage()) {
            toast("需要存储权限才能导出")
            return
        }
        val stamp = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())
        val out = File(filesDir, "dev-$stamp.log")
        // 导文件而不是导 ring：ring 只有 3000 条，前面的上下文早被挤掉了。
        val body = DevLog.exportText()
        val lines = body.lines().count { it.isNotBlank() }
        runCatching {
            out.writeText(devLogHeader(lines) + "\n" + body)
        }.onFailure { toast("写日志失败：${it.message}"); return }
        val published = publishToDocuments(out)
        if (published == null) {
            toast("已写入 ${out.name}，但无法存到文档")
            return
        }
        toast("已存到文档/$published")
    }

    /**
     * 导出文件头：版本、机型、内存、存储、网络、时间。
     *
     * 以前导出的文件只有日志行，靠它完全无法判断「是手表内存不足被杀」
     * 还是「站点慢」——这些环境量必须先写清。
     */
    private fun devLogHeader(lines: Int): String {
        val vi = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
        val mem = android.app.ActivityManager.MemoryInfo()
        runCatching { getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(mem) }
        val st = android.os.StatFs(filesDir.absolutePath)
        val net = runCatching {
            getSystemService(android.net.ConnectivityManager::class.java)
                ?.activeNetworkInfo?.typeName ?: "无"
        }.getOrDefault("未知（无权限）")
        return listOf(
            "WatchReader ${vi?.versionName ?: "?"} (code ${vi?.longVersionCode ?: 0})",
            "机型 ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            "可用内存 ${mem.availMem / 1024 / 1024}MB / ${mem.totalMem / 1024 / 1024}MB",
            "可用存储 ${st.availableBytes / 1024 / 1024}MB / ${st.totalBytes / 1024 / 1024}MB",
            "网络 $net · 导出 ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())} · $lines 行",
        ).joinToString("\n")
    }

    /** 版本号从 PackageManager 读，避免在代码里再写一份与 build.sh 不同步的常量。 */
    internal fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    }.getOrDefault("")

    internal fun showJobMenu(job: BookJob) {
        Widgets.menuDialog(this, job.name.ifBlank { "未命名 · ${job.total} 章" }, listOf(
            "重命名" to { renameJob(job) },
            "导出 TXT" to { exportTxt(BookInfo(job.bookId, job.name, job.author, job.chapters)) },
            "删除" to { confirmDeleteJob(job) },
        )).show()
    }

    private fun renameJob(job: BookJob) {
        // 空名校验必须「先校验后关窗」，md3Dialog 的确认键却是先关再回调。
        // 两条路里选了重开：复用同一个 EditText 会撞 "already has a parent"，
        // 复用同一个对话框又要和 dismiss 抢时序；重开一个新对话框最稳。
        // 待改的名字存在 last 里，重开时带回去，用户不用重输。
        var last = job.name
        fun open() {
            val box = EditText(this).apply {
                setSingleLine()
                hint = "输入书名"
                setText(last)
                selectAll()
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, Md3.FS_MD)
                setHintTextColor(Md3.onSurfaceVariant)
                setTextColor(Md3.onSurface)
                background = Md3.bg(Md3.surfaceContainerHighest, Md3.R_GRID.toFloat())
                setPadding(Md3.dp(this@MainActivity, 10), 0, Md3.dp(this@MainActivity, 10), 0)
                // 不再套一层带 padding 的 LinearLayout：md3Dialog 已给 16dp。
                minimumHeight = Md3.dp(this@MainActivity, Md3.BTN + 4)
            }
            Widgets.md3Dialog(this, "重命名", content = box,
                confirm = "保存", dismiss = "取消",
                onConfirm = {
                    val name = box.text.toString().trim()
                    if (name.isEmpty()) {
                        toast("书名不能为空")
                        last = ""
                        open()
                    } else {
                        val raw = jobsStore().readJob(job.bookId)
                        if (raw != null) {
                            val json = raw.replace(
                                Regex("(\\\"name\\\"\\s*:\\s*)\\\"[^\\\"]*\\\""),
                                "$1${Downloader.quote(name)}")
                            jobsStore().writeJob(job.bookId, json)
                            showShelf()
                        }
                    }
                }).show()
        }
        open()
    }

    private fun confirmDeleteJob(job: BookJob) {
        val label = job.name.ifBlank {
            "未命名 · ${job.total} 章"
        }
        Widgets.md3Dialog(this, "删除下载",
            body = "将删除“$label”的全部正文",
            confirm = "删除",
            onConfirm = {
                purgeBookCache(listOf(job.bookId)) { gone ->
                    if (gone > 0) {
                        toast("已删除")
                        showShelf()
                    } else toast("删除失败：目录仍被占用")
                }
            }).show()
    }

    /**
     * 整本删除的公用实现：取消服务 → 踢出队列 → 等收工 → 落墓碑。
     *
     * 书架多选删除、书架行菜单删除、缓存页删除共用这一段。抽出来是因为
     * 复制粘贴出来的第二份漏过一步就出事：报告 P0-2 记录的就是「直接删目录」
     * 那一版 —— 后台线程还在跑，每章落盘一次就把目录连同 job.json 建回来，书「诈尸」。
     *
     * 三件事的顺序不能换：先 `cancel` 停住正在写的那章，再把队列里那条剔除
     * （不剔会在轮它当队头时又下一遭），最后等 `runningBookId` 真的放手才落墓碑。
     * 等满 3 秒也不放手也不要紧 —— 墓碑会让之后所有落盘都落空。
     *
     * @param bookIds 要删的 bookId，可多本
     * @param onDone 回到主线程回调，参数是真正删掉了几本
     */
    internal fun purgeBookCache(bookIds: List<String>, onDone: (Int) -> Unit) {
        val ids = bookIds.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) {
            onDone(0)
            return
        }
        if (ids.contains(DownloadService.runningBookId)) DownloadService.cancel(this)
        val queue = DownloadService.queueOf(filesDir)
        for (id in ids) queue.remove(id)
        thread {
            var gone = 0
            for (id in ids) {
                var waited = 0
                while (DownloadService.runningBookId == id && waited < 3000) {
                    Thread.sleep(50)
                    waited += 50
                }
                if (runCatching { jobsStore().markDeleted(id) }.getOrDefault(false)) gone++
            }
            val n = gone
            runOnUiThread { onDone(n) }
        }
    }

    /**
     * 把导出文件放到系统「文档」目录。
     *
     * targetSdk 34 上不能直接用 File 写 /sdcard/Documents（分区存储），
     * 走 MediaStore 插入 relative_path=Documents/ —— 这一步不需要任何权限。
     * 返回最终文件名，失败返回 null。
     */
    private fun publishToDocuments(src: File): String? {
        val uri = android.provider.MediaStore.Files.getContentUri("external")
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, src.name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                android.os.Environment.DIRECTORY_DOCUMENTS)
        }
        return try {
            // MediaStore 对同名 DISPLAY_NAME 会自动加「(1)」，连点两次导出就在文档里
            // 堆两份 1 MB 副本。所以先查同名条目，有就覆盖写，没有才新建。
            val relPath = android.os.Environment.DIRECTORY_DOCUMENTS + "/"
            val old = contentResolver.query(
                uri, arrayOf(android.provider.MediaStore.MediaColumns._ID),
                "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH}=? AND " +
                    "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(relPath, src.name), null,
            )?.use { c ->
                if (c.moveToFirst()) android.content.ContentUris.withAppendedId(uri, c.getLong(0)) else null
            }
            val target = old ?: contentResolver.insert(uri, values) ?: return null
            // "wt"：截断后重写，否则覆盖短内容时旧文件尾巴会留下来。
            val ok = contentResolver.openOutputStream(target, "wt")?.use { out ->
                src.inputStream().use { it.copyTo(out) }
                true
            } ?: false
            if (ok) src.name else null
        } catch (e: Exception) {
            DevLog.log("WatchDL", "写入 Documents 失败：${e.message}")
            null
        }
    }

    /** Android 9 及以下写公开目录要权限；10+ 走 MediaStore，不需要。 */
    private fun ensureLegacyStorage(): Boolean {
        if (Build.VERSION.SDK_INT > 28) return true
        val granted = checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 4021)
        }
        return granted
    }

    /** 导出前的存储权限闸门。缓存页的单本与批量导出共用，文案只有这一处。 */
    internal fun ensureExportStorage(): Boolean {
        if (ensureLegacyStorage()) return true
        toast("需要存储权限才能导出")
        return false
    }

    /**
     * 一次导出的结果。给缓存页用：成功几章、落到哪里、错在哪。
     */
    internal class ExportResult(
        val chapters: Int = 0,
        /** 落点，如「文档/书名 - 作者.txt」或应用目录下的文件名；失败为空串。 */
        val landed: String = "",
        val inDocuments: Boolean = false,
        val error: String? = null,
    )

    /**
     * 同步导出：组文件名、按目录顺序导出正文、复制到「文档」。
     *
     * 目录页 ⋮、阅读页 ⋮、进度屏三处走 [exportTxt]（起线程再调这里），行为不变；
     * 缓存页的单本与批量导出直接调这里，好在批里循环与中途取消。
     * 调用方负责先过 [ensureExportStorage]。
     */
    internal fun exportOneSync(info: BookInfo): ExportResult {
        return try {
            val dir = exportDir().apply { mkdirs() }
            val safe = info.name.replace(Regex("[^\\w\\u4e00-\\u9fa5]"), "_").trim('_')
                .take(40).ifEmpty { "未命名_${info.bookId.hashCode().toUInt().toString(16)}" }
            // 文件名固定为「书名 - 作者.txt」，**不带时间戳**：
            // 带戳的话同一本反复导出会堆出很多副本，同名也认不出是同一本。
            val author = info.author.replace(Regex("[^\\w\\u4e00-\\u9fa5]"), "_").trim('_').take(30)
            val base = if (author.isBlank()) safe else "$safe - $author"
            var out = File(dir, "$base.txt")
            val header = listOf(info.name.ifBlank { "未命名" }, info.author)
                .filter { it.isNotBlank() }.joinToString("\n").ifBlank { null }
            val n = synchronized(exportLock) {
                // 选文件名也必须在锁里：在锁外选，连点两下会起两条线程、选中同一个名字，
                // 后一条把前一条覆盖掉，(2)(3) 去重完全失效。
                var k = 2
                while (out.exists() && k < 1000) { out = File(dir, "$base ($k).txt"); k++ }
                out.createNewFile()
                // 传目录顺序，否则导出文件按并发落盘顺序排，章节会乱。
                Downloader.exportText(
                    jobsStore(), info.bookId, out, header,
                    order = info.chapters.map { it.itemId },
                )
            }
            // 先落私有目录（exportText 要随机写），再复制到系统「文档」。
            val moved = if (n > 0) publishToDocuments(out) else null
            if (moved != null) out.delete()
            when {
                n == 0 -> { out.delete(); ExportResult(error = "还没下到内容，先下载") }
                moved != null -> ExportResult(n, "文档/$moved", inDocuments = true)
                else -> ExportResult(n, out.name)
            }
        } catch (e: Exception) {
            ExportResult(error = "导出失败：${e.message}")
        }
    }

    /** 单本导出的一句话回执。缓存页补「未下的不导」时传 total。 */
    internal fun exportMessage(r: ExportResult, total: Int = 0): String {
        r.error?.let { return it }
        val base = if (r.inDocuments) "已导出 ${r.chapters} 章到 ${r.landed}"
        else "已导出 ${r.chapters} 章（应用目录）：${r.landed}"
        return if (total > r.chapters) "$base · 共 $total 章，未下的不导" else base
    }

    internal fun exportTxt(info: BookInfo) {
        if (!ensureExportStorage()) return
        thread {
            val r = exportOneSync(info)
            runOnUiThread { toast(exportMessage(r)) }
        }
    }

    // ══════════════════ 服务回调 ══════════════════

    private val progressReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            intent ?: return
            // 进度广播只是刷新界面。
            // 这里抛的任何异常都会把整个进程搞崩（Receiver 在 Activity 主线程），
            // 用户看到的就是「下载时闪退」，而实际上只是刷新失败。宁可只丢一次刷新。
            runCatching {
                progressDone = intent.getIntExtra(DownloadService.EXTRA_DONE, progressDone)
                progressFailed = intent.getIntExtra(DownloadService.EXTRA_FAILED, progressFailed)
                if (progressStartedAt == 0L) progressStartedAt = System.currentTimeMillis()
                val finished = intent.getBooleanExtra(DownloadService.EXTRA_FINISHED, false)
                val info = (screen as? Screen.Progress)?.info
                // 熔断原因跟着广播回来（P0-3-a）。熔断时服务会发 finished=true，
                // 界面回到目录页——原因要写在那边，进度屏已经没了。
                val abort = intent.getStringExtra(DownloadService.EXTRA_ABORT)
                if (abort != null && info != null) abortHints[info.bookId] = abort
                if (finished) {
                    toast(abort ?: "下载结束：成功 $progressDone，失败 $progressFailed")
                    // 结束时书架上的进度数字要变成最终值。
                    if (info != null) showToc(info)
                    else if (screen is Screen.Shelf) showShelf()
                    else if (isDownloadsScreen()) showDownloads(keepScroll = true)
                } else if (info != null) {
                    showProgress(info)
                } else if (isDownloadsScreen()) showDownloads(keepScroll = true)
            }.onFailure { e ->
                DevLog.log("WatchDL", "进度刷新失败（已忽略）：${e.message}")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val f = IntentFilter(DownloadService.ACTION_PROGRESS)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(progressReceiver, f, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(progressReceiver, f)
    }

    override fun onPause() {
        super.onPause()
        runCatching { unregisterReceiver(progressReceiver) }
        // 退到后台、切走、被杀之前，先把读到哪存下来。
        saveReaderPosNow()
    }

    /**
     * 记住当前屏，进程被系统回收后能回来（S19）。
     *
     * `configChanges` 挡得住旋转，挡不住内存回收：读到第 300 章，切出去十分钟被杀，
     * 回来落在首页，要重新搜书名进目录才轮得到「继续读」。
     *
     * 只存 bookId 不存 [BookInfo]：目录动辄几千章，
     * N9 量过 6000 章就是 1 MB，超过 Binder 的 1 MB 上限会直接崩。
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        when (val s = screen) {
            is Screen.Reader -> {
                outState.putString("screen", "reader")
                outState.putString("bookId", s.info.bookId)
                outState.putString("readingId", readingId(s.info))
                outState.putInt("index", s.index)
            }
            is Screen.Toc -> {
                outState.putString("screen", "toc")
                outState.putString("bookId", s.info.bookId)
                outState.putString("readingId", readingId(s.info))
            }
            is Screen.Progress -> {
                outState.putString("screen", "progress")
                outState.putString("bookId", s.info.bookId)
                outState.putString("readingId", readingId(s.info))
            }
            else -> {}
        }
    }

    /**
     * 重建被回收前的屏。目录从 `job.json` 读回，读不到就退到书库首页。
     *
     * 返回 true 表示已恢复，[onCreate] 不再走 `showShelf`。
     */
    private fun restoreScreen(state: Bundle?): Boolean {
        val kind = state?.getString("screen") ?: return false
        val bookId = state.getString("bookId")?.takeIf { it.isNotBlank() } ?: return false
        // M8：恢复走轻量读法。这是 onCreate 主线程，完整读法要解析整个
        // chapters.jsonl（真实数据 1.5 MB / 167 章，实测 12 ms；3000 章会到百毫秒级），
        // 正好是这次要消掉的卡顿。章节表本身完整，恢复阅读够用。
        val info = resolveReadingBook(bookId, state.getString("readingId")) ?: return false
        if (info.chapters.isEmpty()) return false
        when (kind) {
            "reader" -> {
                val idx = state.getInt("index", readProgress(info)).coerceIn(0, info.chapters.lastIndex)
                preview(info, idx, src = sourceForBook(info))
            }
            "toc" -> showToc(info, sourceForBook(info))
            "progress" -> {
                // S19 × S14：只有服务真在跑这本书才回进度屏。
                // 进程被回收时服务也一起没了，硬跳回去会停在「下载中」永远不动 ——
                // 比落回目录更糟，用户会以为卡死。落回目录还能点「继续下载」。
                if (DownloadService.runningBookId != info.bookId) return false
                showProgress(info)
            }
            else -> return false
        }
        return true
    }

    @Deprecated("手表没有返回手势，按返回键回上一层")
    /**
     * 配色、字体缩放这些配置变了要重画：manifest 里 configChanges 拦下了系统重建。
     * 屏宽也可能变了（分屏、外接屏），所以先重选版面表再重画。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        Md3.load(this)
        applyAppTheme(Md3.palette)
        when (val s = screen) {
            is Screen.Toc -> showToc(s.info, s.src)
            is Screen.Reader -> showReader(s.info, s.index, s.text, s.src)
            is Screen.ReaderSettings -> showReaderSettings(s.info, s.index, s.text, s.src)
            // 传 null 会丢掉批次信息，「换一批源」按钮就没了；
            // 但 Result 需要真实统计，屏上只记了批次大小，
            // 所以改用 batch 参数直接传。
            is Screen.Hits -> showHits(s.keyword, s.all, offset = s.offset,
                batch = s.searchedSources)
            is Screen.Market -> showMarket(s.page, s.hits)
            is Screen.Sources -> showSources()
            is Screen.Progress -> showProgress(s.info)
            is Screen.Settings -> if (s.page == DOWNLOAD_PAGE) showDownloads() else showSettings(s.page)
            // 配置变更只重绘快照，不刷新。
            is Screen.Discover -> showDiscoverSnapshot(s.copy(scrollY =
                Widgets.firstScroll(root)?.scrollY ?: s.scrollY))
            Screen.Shelf -> showShelf()
            is Screen.Marks -> showMarks(s.info)
            Screen.MarksAll -> showAllMarks()
            Screen.Records -> showRecords()
            Screen.Cache -> showCache()
            Screen.Files -> showFiles()
            Screen.Replace -> showReplace()
            Screen.Logs -> showLogs()
            Screen.About -> showAbout()
            is Screen.Swap -> showSwap(s.info, s.src)
            Screen.My -> showSettingsRoot()
            is Screen.Detail -> { detailCandidates = s.candidates; showDetail(s.info, s.src) }
        }
    }

    override fun onBackPressed() {
        // 正文还在取（preview 已清空 root，但屏还是旧屏，比如书架）：
        // 这时按返回不能按旧屏处理（书架会直接退出应用），
        // 而是作废在飞的取正文回调，退回原来的屏。
        if (screen !is Screen.Reader && ReaderUi.pendingToken != null) {
            ReaderUi.pageToken++
            ReaderUi.pendingToken = null
            goBackToPrevious()
            return
        }
        when (val s = screen) {
            // 书架是根栏：在这一栏按返回才退出应用。
            Screen.Shelf -> super.onBackPressed()
            // 另外两栏按返回回书架栏，不退出 —— 手势返回在手表上很容易误触。
            // 榜的内容页先退回榜单目录，不一步跳到底栏。
            is Screen.Discover -> backFromDiscover(s)
            Screen.My -> showShelf()
            is Screen.Toc -> goBackToPrevious()
            is Screen.Hits -> goBackToPrevious()
            // 菜单是浮层不是新的一屏：展开时先收菜单，收起时再回目录。
            is Screen.Reader -> if (!ReaderMenu.consumeBack()) returnFromReader(s.info)
            // 设置页是一屏，不是浮层：返回直接回阅读页（设置已即时生效，不必再确认）。
            is Screen.ReaderSettings -> showReader(s.info, s.index, s.text, s.src)
            is Screen.Sources -> goBackToPrevious()
            is Screen.Market -> showSources()
            is Screen.Progress -> goBackToPrevious()
            is Screen.Settings -> if (s.page == DOWNLOAD_PAGE) showShelf() else goBackToPrevious()
            is Screen.Marks -> showToc(s.info)
            Screen.MarksAll -> showSettingsRoot()
            Screen.Records -> goBackToPrevious()
            Screen.Cache -> showSettingsRoot()
            Screen.Files -> showSettingsRoot()
            Screen.Replace -> returnToScreen()
            Screen.Logs -> showSettingsRoot()
            Screen.About -> showSettingsRoot()
            is Screen.Swap -> goBackToPrevious()
            is Screen.Detail -> goBackToPrevious()
        }
    }

    /** 正文出口共用真实进入栈；翻章不会覆盖这个落点。 */
    internal fun returnFromReader(info: BookInfo) {
        val previous = returnStack.lastOrNull()?.screen
        if (previous != null && previous !is Screen.Reader) goBackToPrevious()
        else showToc(info)
    }

    // ══════════════════ 存储 ══════════════════

    /**
     * 清掉作业目录里的脏东西。只在启动时跑一次。
     *
     * 修 3 之前 bookId 直接当目录名，留下了 `https:` 这种不合法名字和一批
     * 空目录。新代码不会再产生，但旧设备上还躺着，清掉免得用户看着目录一团乱。
     *
     * 普通作业只删空目录，保留摘要目录和 job.json.tmp 等恢复窗口。
     */
    private fun cleanDirtyJobs() {
        thread {
            runCatching {
                val dir = jobsDir()
                var removed = 0
                var transient = 0
                dir.listFiles()?.forEach { f ->
                    if (!f.isDirectory) return@forEach
                    // 导入暂存目录 / 换名时的旧目录：永远不进书架，但会一直占着磁盘。
                    // 只在启动时清 —— 这个进程里不可能有正在跑的导入，删了就真是孤儿。
                    if (com.watchdl.core.JobStore.isTransientDirName(f.name)) {
                        if (f.deleteRecursively()) transient++
                        return@forEach
                    }
                    // 新目录名是身份摘要，不能把目录名再次当 bookId 做 safeDirName。
                    // 列举失败不算空；delete 只删空目录，避免检查后新增文件被递归删除。
                    if (f.listFiles()?.isEmpty() == true && f.delete()) removed++
                }
                if (removed > 0) DevLog.log("WatchDL", "清掉 $removed 个脏作业目录")
                // 导入写到一半被杀就留一个暂存目录，不报一声用户根本不知道多了一份占用。
                if (transient > 0) DevLog.log("WatchDL", "清掉 $transient 个导入残留目录")
            }
        }
    }

    internal fun jobsDir(): File = File(filesDir, "books").apply { mkdirs() }

    /**
     * 最近读过的几章正文。冷启动与进程被杀后的兵家必争之地。
     *
     * 不放进 jobsDir：那里每个子目录都会被当成一个下载作业。
     */
    internal val chapterDisk: ChapterDiskCache by lazy {
        ChapterDiskCache(File(filesDir, "read-cache"))
    }

    /** 导出目录。**不能放进 jobsDir** —— 它会被当成一个下载作业。 */
    internal fun exportDir(): File = File(filesDir, "export").apply { mkdirs() }
    internal fun jobsStore(): JobStore = JobStore(jobsDir())

    /** 首次运行时把 assets 里的字符表与书源复制到私有目录。 */
    /**
     * 首次运行时把 assets 里的字符表与书源复制到私有目录。
     *
     * 两个必须做对的地方（都踩过）：
     *
     * 1. **文件大小为 0 也算「没解压」** —— 复制到一半被杀会留下空文件，
     *    只看 `exists()` 会永远不再重试，书源列表就变成 0 条。
     * 2. **失败要重试、不能静默** —— 以前包在 `runCatching` 里，
     *    解压失败时界面只是安静地显示 0 条，看不出原因。
     */
    internal fun extractAssets() = synchronized(assetExtractLock) {
        copyAsset("charset.json", File(filesDir, "charset.json"))
        val srcDir = File(filesDir, "sources").apply { mkdirs() }
        val names = runCatching { assets.list("sources")?.toList() }.getOrNull().orEmpty()
        for (n in names) {
            if (!n.endsWith(".json")) continue
            val dest = File(srcDir, n)
            // 云端管的那个文件**只在缺失时铺底**。
            // 否则会跟 [CloudSource] 打架：云端己拉到 v5（43 条），一进书源页
            // 就被包里那份 v4（42 条）按“长度不同”盖回去，永远停在内置版本。
            if (n == CloudSource.FILE_NAME && dest.isFile && dest.length() > 0L) continue
            copyAsset("sources/$n", dest)
        }
    }

    /** 复制单个 asset。失败重试一次。 */
    private fun copyAsset(assetPath: String, dest: File) {
        // 已存在且非空就跳过 —— 但升级 APK 时要能换新源库，否则装了新版
        // 源还是旧的。用 asset 的未压缩长度做版本判据：长度不同就是新内容。
        // （书源库是整包替换，长度几乎不可能碰巧相同；比算 md5 便宜。）
        if (dest.isFile && dest.length() > 0L) {
            // 注意：不能用 openFd() —— aapt2 把 asset 压成了 DEFLATED，
            // 对压缩资源 openFd 会抛 FileNotFoundException，拿不到长度。
            // open().available() 对压缩资源也返回解压后的全文长度。
            val assetLen = runCatching {
                assets.open(assetPath).use { it.available().toLong() }
            }.getOrNull()
            if (assetLen == null || assetLen == dest.length()) return
            DevLog.log("WatchDL", "更新 $assetPath：${dest.length()} → $assetLen 字节")
        }
        repeat(2) { attempt ->
            val ok = runCatching {
                // 独立暂存文件不与其他写入方共用 .tmp；失败只清暂存，不删除有效目标。
                val tmp = File.createTempFile(dest.name + ".asset-", ".tmp", dest.parentFile)
                try {
                    assets.open(assetPath).use { i ->
                        tmp.outputStream().use { o -> i.copyTo(o) }
                    }
                    if (tmp.length() == 0L) error("复制出的文件为空")
                    if (!tmp.renameTo(dest)) error("改名失败，保留原文件")
                } finally {
                    tmp.delete()
                }
                true
            }.getOrElse { false }
            if (ok && dest.isFile && dest.length() > 0L) return
            if (attempt == 0) DevLog.log("WatchDL", "解压 $assetPath 失败，重试")
        }
        DevLog.log("WatchDL", "解压 $assetPath 最终失败；书源列表可能为空")
    }


    internal fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** 是否 debug 包。内部路径、诊断信息只给开发者看（P1-4）。 */
    internal fun isDebugBuild(): Boolean =
        (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private companion object {
        /** 跨 Activity 实例串行铺底，检查目标与复制必须处于同一次锁内。 */
        val assetExtractLock = Any()

        /** 不随页面取消，跨 Activity 实例保持记录顺序。 */
        val historyWriter = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "reading-history").apply { isDaemon = true }
        }

        /** 一次搜索最多跑几个源。源太多时后面的根本轮不到，只会被超时记成失败。 */
        const val MAX_SOURCES = 15

        /** 同时打开的请求数。源限到 15 后可以开大，两轮内跑完。 */
        const val CONCURRENCY = 10
    }
}

/** 目录总章数。 */
private fun BookInfo.total(): Int = chapters.size
