package com.watchdl.core


/**
 * 榜单取数：番茄推荐榜、起点月票榜/畅销榜。
 *
 * 两个站都**不需要签名**，走网页端公开接口（不是 APP 签名链路）。
 * 详见笔记本页 `watchreader-discover-api`（2026-10-18 实测）。
 *
 * 榜单条目复用 [BookHit]：点进去走的是既有的「按书名多源搜索」，
 * 榜单本身不负责下载 —— 起点没有对应的 [BookSource]，番茄榜单的书也未必能直接取目录。
 */
object RankSource {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    private const val FQ_HOST = "https://fanqienovel.com"

    /** 番茄分类榜单次条数。实测 `limit=200` 服务端接受，再大没意义。 */
    private const val FQ_RANK_LIMIT = 200

    /** 起点榜单代号。2026-10-24 逐个实测，其余代号一律 404。 */
    val QIDIAN_BOARDS = RankConfig.QIDIAN_BOARDS

    /**
     * 按云端配置里的 [RankConfig.Rank] 取一页。
     *
     * 发现页的推荐流全部走这个入口，不直接调具体的站。
     */
    fun fetch(
        rank: RankConfig.Rank,
        gender: String,
        page: Int,
        /** 本批的绝对死线。三处必须共用同一个起点，否则 3 次重试各自计时。 */
        deadline: Long = System.currentTimeMillis() + PAGE_BUDGET_MS,
        /** 字体还原器，只有番茄分类榜用得上；其它榜忽略。 */
        decoder: CharsetFontDecoder? = null,
        filter: RankConfig.QidianFilter = RankConfig.QidianFilter(),
    ): List<BookHit> = when (rank.kind) {
        RankConfig.Kind.FANQIE -> fanqie(deadline)
        RankConfig.Kind.FANQIE_UPDATE -> fanqieUpdate(page, deadline)
        // 番茄分类 ID 男女频不通用，以榜单自身绑定的频道为准，不信调用方传的值。
        RankConfig.Kind.FANQIE_RANK -> fanqieRank(rank, deadline, decoder)
        RankConfig.Kind.QIDIAN -> {
            require(page == 1) { "起点后续分页尚未确认，不把周期尾段当页码" }
            qidian(rank, filter, deadline).books
        }
    }

    /**
     * 单个榜的取数预算。
     *
     * 原来是每个榜 3 次重试 × 20 秒超时 —— 一个站挂住能吃掉 45 秒（含退避），
     * 首发四条榜串行跑完要一分钟以上，界面只能一直空着。
     */
    const val PAGE_BUDGET_MS = 12_000L

    /** 番茄更新榜每页 20 条，服务端 `total` 固定 100，即 5 页。 */
    const val FQ_UPDATE_PAGE = 20

    // ── 番茄分类榜 ─────────────────────────────────────
    /**
     * 番茄分类榜：男频/女频 × 阅读榜 × 分类。
     *
     * **2026-11-30 更正**：旧注释说 `/api/rank/category/list` 要登录态、恒返空 ——
     * 错在参数不全。带齐 `app_id=2503&rank_list_type=3&rankMold=1&rank_version=<当前小时秒>`
     * 后单类可拿 200 条（offset 0/100/200 三段 bookId 无重叠，实测 208 条）。
     *
     * `rank_version` 必须是 `floor(now/3600)*3600`，传 0 或旧值服务端返空表。
     * 接口字段与页面 SSR 同名，所以两种取法共用 [rankBooks]。
     *
     * 接口不可用（字段改名、返空）时退回页面 SSR，只是条数回到 10。
     * 书名/作者含私用区字符，用 [CharsetFontDecoder] 还原。
     */
    fun fanqieRank(
        rank: RankConfig.Rank,
        deadline: Long = System.currentTimeMillis() + PAGE_BUDGET_MS,
        decoder: CharsetFontDecoder? = null,
    ): List<BookHit> {
        // 空表时 decode 是恒等变换，所以拿不到字符表也不会把书名抹掉，只是带私用区字符。
        val dec = decoder ?: EMPTY_DECODER
        val viaApi = runCatching { fanqieRankApi(rank, deadline, dec) }.getOrNull()
        if (!viaApi.isNullOrEmpty()) return viaApi
        return fanqieRankSsr(rank, deadline, dec)
    }

    /** 分类榜走接口，一次 [FQ_RANK_LIMIT] 条。 */
    private fun fanqieRankApi(
        rank: RankConfig.Rank,
        deadline: Long,
        dec: CharsetFontDecoder,
    ): List<BookHit> = retry(deadline) {
        val g = if (rank.gender == RankConfig.Gender.FEMALE) 0 else 1
        val rv = System.currentTimeMillis() / 3_600_000L * 3_600L
        val url = "$FQ_HOST/api/rank/category/list?app_id=2503&rank_list_type=3&rankMold=1" +
            "&offset=0&limit=$FQ_RANK_LIMIT&category_id=${rank.category}&gender=$g&rank_version=$rv"
        val body = Http.fetch(
            url, "GET", null, mapOf("Accept" to "application/json"),
            referer = "$FQ_HOST/", timeoutMs = left(deadline),
        ).body
        // 主字段缺失视为接口变更，抛错让 retry 重试，别当成「今天没书」。
        val ids = TinyJson.arrayFieldOrThrow(body, "data.book_list", "bookId")
            ?: error("番茄分类榜接口字段变了（缺 data.book_list）")
        rankBooks(
            ids = ids,
            names = TinyJson.arrayField(body, "data.book_list", "bookName"),
            authors = TinyJson.arrayField(body, "data.book_list", "author"),
            abstracts = TinyJson.arrayField(body, "data.book_list", "abstract"),
            covers = TinyJson.arrayField(body, "data.book_list", "thumbUri"),
            words = TinyJson.arrayField(body, "data.book_list", "wordNumber"),
            pos = TinyJson.arrayField(body, "data.book_list", "currentPos"),
            lastCh = TinyJson.arrayField(body, "data.book_list", "lastChapterTitle"),
            dec = dec,
        )
    }

    /**
     * 分类榜走页面 SSR，固定 10 条。**只在接口不可用时用**。
     *
     * 页面里是 `...,"loading":true},"rank":{...}`，rank 前一字符是逗号，
     * 不是合法 JSON 起点。补个 `{` 把它包成根对象，就能用嵌套路径了。
     * 必须桌面 UA，移动 UA 拿到的是 `serverRendered:false` 空壳。
     */
    private fun fanqieRankSsr(
        rank: RankConfig.Rank,
        deadline: Long,
        dec: CharsetFontDecoder,
    ): List<BookHit> = retry(deadline) {
        val g = if (rank.gender == RankConfig.Gender.FEMALE) 0 else 1
        val url = "$FQ_HOST/rank/${g}_${rank.rankType}_${rank.category}"
        val html = Http.fetchRaw(
            url, "GET", null, null, emptyMap(), UA, timeoutMs = left(deadline),
        ).let { String(it.bytes, Charsets.UTF_8) }

        val at = html.indexOf("\"rank\":{")
        require(at >= 0) { "榜单页没吐 SSR 数据（UA 不是桌面版？）" }
        val body = "{" + html.substring(at)

        fun field(k: String) = TinyJson.arrayField(body, "rank.book_list", k)
        rankBooks(
            ids = field("bookId"),
            names = field("bookName"),
            authors = field("author"),
            abstracts = field("abstract"),
            covers = field("thumbUri"),
            words = field("wordNumber"),
            pos = field("currentPos"),
            lastCh = field("lastChapterTitle"),
            dec = dec,
        )
    }

    /** 把并行取出的字段按位置拼成条目。两条取数路径共用，字段同名。 */
    private fun rankBooks(
        ids: List<String>,
        names: List<String>,
        authors: List<String>,
        abstracts: List<String>,
        covers: List<String>,
        words: List<String>,
        pos: List<String>,
        lastCh: List<String>,
        dec: CharsetFontDecoder,
    ): List<BookHit> = ids.mapIndexed { i, id ->
        val word = words.getOrNull(i).orEmpty().toIntOrNull()
        val p = pos.getOrNull(i).orEmpty()
        BookHit(
            bookId = id,
            name = dec.decode(names.getOrNull(i) ?: ""),
            author = dec.decode(authors.getOrNull(i) ?: ""),
            abstractText = dec.decode(abstracts.getOrNull(i) ?: ""),
            sourceName = "番茄",
            cover = covers.getOrNull(i).orEmpty(),
            extra = listOf(
                p.takeIf { it.isNotBlank() }?.let { "第${it}名" },
                word?.takeIf { it > 0 }?.let { "${it / 10_000}万字" },
                lastCh.getOrNull(i)?.takeIf { it.isNotBlank() }
                    ?.let { dec.decode(it) },
            ).filterNotNull().joinToString(" · "),
        )
    }.filter { it.name.isNotBlank() }

    /** 拿不到字符表时的空解码器（恒等变换）。 */
    private val EMPTY_DECODER = CharsetFontDecoder(emptyList())

    // ── 番茄推荐/更新 ──────────────────────────────────
    /**
     * 番茄推荐榜，固定 9 条、不可翻页。
     *
     * 按分类的 `/api/rank/category/list` 恒返回空（参数与官方 JS 一致也不出数据），
     * 所以只剩这一条流水可用。
     */
    fun fanqie(deadline: Long = System.currentTimeMillis() + PAGE_BUDGET_MS): List<BookHit> = retry(deadline) {
        val body = Http.fetch(
            "$FQ_HOST/api/rank/recommend/list", "GET", null,
            mapOf("Accept" to "application/json"), referer = "$FQ_HOST/",
            timeoutMs = left(deadline),
        ).body
        // S18：ids 是主字段。路径对不上说明接口改了，抛错让 retry 重试，
        // 别把它当成「今天没数据」。
        val ids = TinyJson.arrayFieldOrThrow(body, "data.list", "bookId")
            ?: error("番茄推荐接口字段变了（缺 data.list）")
        val names = TinyJson.arrayField(body, "data.list", "bookName")
        val authors = TinyJson.arrayField(body, "data.list", "author")
        val abstracts = TinyJson.arrayField(body, "data.list", "abstract")
        ids.mapIndexed { i, id ->
            BookHit(
                bookId = id,
                name = names.getOrNull(i) ?: "",
                author = authors.getOrNull(i) ?: "",
                abstractText = abstracts.getOrNull(i) ?: "",
                sourceName = "番茄",
            )
        }.filter { it.name.isNotBlank() }
    }

    /**
     * 番茄更新榜，实时变动，[page] 从 1 起，共 5 页。
     *
     * 与推荐榜的区别：这条**真会变化**，每次进来都是新书，所以它兼顾了「刷新」。
     * `gender` 与 `category_id` 服务端都不认，别白传。
     * 后几页会和前页有重叠（实时排序会漂），调用方自己去重。
     */
    fun fanqieUpdate(
        page: Int,
        deadline: Long = System.currentTimeMillis() + PAGE_BUDGET_MS,
    ): List<BookHit> = retry(deadline) {
        val offset = (page - 1).coerceAtLeast(0) * FQ_UPDATE_PAGE
        val body = Http.fetch(
            "$FQ_HOST/api/rank/recent/update/list?app_id=2503" +
                "&offset=$offset&limit=$FQ_UPDATE_PAGE",
            "GET", null,
            mapOf("Accept" to "application/json"), referer = "$FQ_HOST/",
            timeoutMs = left(deadline),
        ).body
        // S18：同上，主字段缺失视为接口变更。
        val ids = TinyJson.arrayFieldOrThrow(body, "data.data", "bookId")
            ?: error("番茄分类榜接口字段变了（缺 data.data）")
        val names = TinyJson.arrayField(body, "data.data", "bookName")
        val authors = TinyJson.arrayField(body, "data.data", "author")
        val cats = TinyJson.arrayField(body, "data.data", "category")
        ids.mapIndexed { i, id ->
            val cat = cats.getOrNull(i).orEmpty()
            val auth = authors.getOrNull(i).orEmpty()
            BookHit(
                bookId = id,
                name = names.getOrNull(i) ?: "",
                // 列表副标题拼的是作者，分类只能借道这里带出去（没有单独的分类字段）。
                author = listOf(auth, cat).filter { it.isNotBlank() }.joinToString(" · "),
                abstractText = cat,
                sourceName = "番茄",
            )
        }.filter { it.name.isNotBlank() }
    }

    // ── 起点 ──────────────────────────────────────────────
    private const val QIDIAN_UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36"

    /** 只有已确认接口且带匿名会话的页面才允许继续加载。 */
    data class QidianPage(
        val books: List<BookHit>,
        val total: Int?,
        val isLast: Boolean?,
        val url: String,
        val canLoadMore: Boolean = false,
        val pageNum: Int = 1,
        val session: QidianSession? = null,
    )

    /** 匿名 Cookie 仅活在本次榜单快照中，不落盘，也不参与 toString。 */
    class QidianSession internal constructor(
        private val cookie: String,
        private val csrf: String,
        /** 分页接口名，如 `yuepiao` / `readIndex`。由首屏 `routeParams.pageType` 推导。 */
        private val api: String,
        private val params: Map<String, String>,
    ) {
        internal fun headers(referer: String) = mapOf("Cookie" to cookie,
            "Accept" to "application/json", "Referer" to referer)
        internal fun requestUrl(page: Int): String {
            fun enc(value: String) = java.net.URLEncoder.encode(value, "UTF-8")
            return "https://m.qidian.com/webcommon/rank/${api}list?" +
                (mapOf("gender" to "male", "pageNum" to page.toString()) + params +
                    ("_csrfToken" to csrf)).entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        }
        override fun toString() = "QidianSession(anonymous)"
    }
    class RankAccessException(message: String) : IllegalStateException(message)

    /** 只构造已确认的筛选路径。女频是独立站点，不是假造 gender 参数。 */
    fun qidianUrl(rank: RankConfig.Rank, filter: RankConfig.QidianFilter = RankConfig.QidianFilter()): String {
        RankConfig.validateQidianFilter(rank, filter)
        val host = if (rank.gender == RankConfig.Gender.FEMALE) "m.qdmm.com" else "m.qidian.com"
        val board = RankConfig.qidianBoard(rank.board)!!
        val suffix = when {
            // 书友榜多一段周期。其余男频榜只到 catid，实测对九个榜都有效。
            rank.gender == RankConfig.Gender.MALE && board == "newfans" ->
                "catid${filter.categoryId}/${filter.period.path}/"
            rank.gender == RankConfig.Gender.MALE -> "catid${filter.categoryId}/"
            else -> ""
        }
        return "https://$host/rank/$board/$suffix"
    }

    /** 首批页面建立独立匿名会话，不自动重试 WAF。 */
    fun qidian(
        rank: RankConfig.Rank,
        filter: RankConfig.QidianFilter = RankConfig.QidianFilter(),
        deadline: Long = System.currentTimeMillis() + PAGE_BUDGET_MS,
    ): QidianPage {
        val url = qidianUrl(rank, filter)
        val raw = qidianRequest(url,
            mapOf("Accept" to "text/html", "Referer" to url), deadline)
        return parseQidianPage(String(raw.bytes, Charsets.UTF_8), url,
            raw.headers["set-cookie"].orEmpty())
    }

    private fun qidianRequest(url: String, headers: Map<String, String>, deadline: Long): Http.Raw {
        val remaining = (deadline - System.currentTimeMillis()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        require(remaining > 0) { "起点榜请求预算已用完" }
        val raw = try {
            Http.fetchRaw(url, headers = headers, userAgent = QIDIAN_UA,
                timeoutMs = remaining, totalTimeoutMs = remaining, probe = false)
        } catch (e: Exception) {
            // URL 含匿名 CSRF 参数，异常原因不得回显到界面或崩溃日志。
            throw RankAccessException("起点请求失败，请稍后重试或刷新榜单")
        }
        if (raw.code !in 200..299) throw RankAccessException("起点访问受限（HTTP ${raw.code}），请稍后重试")
        return raw
    }

    /** 上一页成功之后才产生下一页；失败不消耗页码，重试沿用原会话。 */
    fun qidianNext(previous: QidianPage,
        deadline: Long = System.currentTimeMillis() + PAGE_BUDGET_MS): QidianPage {
        require(previous.canLoadMore) { "该起点榜没有已确认的后续分页" }
        val session = previous.session ?: error("起点分页会话已失效，请刷新榜单")
        val page = previous.pageNum + 1
        val raw = qidianRequest(session.requestUrl(page), session.headers(previous.url), deadline)
        return parseQidianResponse(String(raw.bytes, Charsets.UTF_8), previous)
    }

    fun parseQidianResponse(body: String, previous: QidianPage): QidianPage {
        require(previous.canLoadMore && previous.session != null) { "起点分页缺有效会话" }
        if (TinyJson.path(body, "code") != "0")
            throw RankAccessException("起点分页未返回成功结果，请重试或刷新榜单")
        val data = TinyJson.field(body, "data") ?: error("起点分页缺 data")
        val page = previous.pageNum + 1
        require(TinyJson.path(data, "pageNum")?.toIntOrNull() == page) { "起点分页页码不符" }
        require(TinyJson.path(data, "gender") == "male") { "起点分页频道不符" }
        require(qidianIsLast(data) != null) { "起点分页缺 isLast" }
        val result = parseQidianData(data, previous.url, page, previous.session)
        require(result.books.isEmpty() || result.books.any { book -> previous.books.none { it.bookId == book.bookId } }) {
            "起点分页重复返回上一页，请刷新榜单"
        }
        return result
    }

    /** 保留旧调用接口，但不继续伪造第 2 页及以后。 */
    fun qidian(board: String, gender: String, page: Int,
        deadline: Long = System.currentTimeMillis() + PAGE_BUDGET_MS): List<BookHit> {
        require(page == 1) { "起点后续分页尚未确认" }
        require(gender == "male" || gender == "female") { "未知起点频道" }
        val rank = RankConfig.Rank("qd:$board", "起点", RankConfig.Kind.QIDIAN,
            site = RankConfig.Site.QIDIAN, board = board,
            gender = if (gender == "female") RankConfig.Gender.FEMALE else RankConfig.Gender.MALE)
        return qidian(rank, deadline = deadline).books
    }

    /** 按每条记录作用域取字段，缺作者不会导致后续书目字段错位。 */
    fun parseQidianPage(html: String, url: String = "", setCookie: String = ""): QidianPage {
        // 正常页面也含 x-waf-captcha-referer 通用脚本，不能仅凭 captcha 字样拦截。
        val json = Regex("<script\\b[^>]*\\bid=[\"']vite-plugin-ssr_pageContext[\"'][^>]*>([\\s\\S]*?)</script>")
            .find(html)?.groupValues?.get(1)
            ?: throw RankAccessException(
                if (Regex("WAF拦截|访问受限|访问验证|安全验证|captcha", RegexOption.IGNORE_CASE)
                        .containsMatchIn(html)) "起点访问受限，请稍后重试或切换网络"
                else "起点页面未返回榜单数据，可能访问受限或页面结构变更")
        val context = TinyJson.field(json, "pageContext") ?: error("起点页面缺 pageContext")
        val props = TinyJson.field(context, "pageProps") ?: error("起点页面缺 pageProps")
        val data = TinyJson.field(props, "pageData") ?: error("起点页面缺 pageData")
        val page = TinyJson.path(data, "pageNum")?.toIntOrNull() ?: 1
        val session = qidianSession(context, data, url, setCookie)
        return parseQidianData(data, url, page, session)
    }

    private fun qidianSession(context: String, data: String, url: String, setCookie: String): QidianSession? {
        // 2026-12-01 实测：九个男频榜共用 `/webcommon/rank/{api}list` 分页接口，
        // 接口名 = 首屏 `routeParams.pageType`（readindex 例外，接口拼作 readIndex）。
        // 每页 20 条，`isLast=0` 时持续可翻；catId / yearmonth / rankPeriod 原样回传即可。
        // 女频 m.qdmm.com 全站被 WAF 拦（202 + probe.js），拿不到 pageContext，自然进不来。
        if (!url.startsWith("https://m.qidian.com/rank/")) return null
        if (TinyJson.path(context, "routeParams.gender") != "male") return null
        if (TinyJson.path(data, "gender") != "male") return null
        if (TinyJson.path(data, "pageNum") != "1") return null
        val pageType = TinyJson.path(context, "routeParams.pageType").orEmpty()
        // 白名单：接口名是从页面类型拼出来的，不校验就能拼出任意路径。
        if (pageType !in QIDIAN_PAGE_TYPES) return null
        val api = if (pageType == "readindex") "readIndex" else pageType
        val cookies = Regex("(?:^|,\\s*)([A-Za-z0-9_!#$%&'*+.^`|~-]+)=([^;,\\r\\n]*)")
            .findAll(setCookie).associate { it.groupValues[1] to it.groupValues[2] }
        val csrf = cookies["_csrfToken"]?.takeIf { it.isNotBlank() } ?: return null
        val filters = TinyJson.field(data, "filters") ?: return null
        val selected = linkedMapOf<String, String>()
        for (filter in TinyJson.objectItems(filters)) {
            val key = TinyJson.path(filter, "key") ?: return null
            if (key !in QIDIAN_FILTER_KEYS || key in selected) return null
            val index = TinyJson.path(filter, "selectedIndex")?.toIntOrNull() ?: return null
            val items = TinyJson.field(filter, "items") ?: return null
            val item = TinyJson.objectItems(items).getOrNull(index) ?: return null
            selected[key] = TinyJson.path(item, "value") ?: return null
        }
        if (selected.isEmpty()) return null
        return QidianSession(cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }, csrf, api, selected)
    }

    /** 已确认可翻页的男频榜（对应 `routeParams.pageType`）。 */
    private val QIDIAN_PAGE_TYPES = setOf(
        "yuepiao", "hotsales", "readindex", "newfans", "rec",
        "update", "sign", "newbook", "newauthor",
    )

    /** 首屏 `filters` 里出现过的筛选维度，全部原样回传。 */
    private val QIDIAN_FILTER_KEYS = setOf("catId", "yearmonth", "rankPeriod")

    private fun qidianIsLast(data: String): Boolean? = when (TinyJson.path(data, "isLast")) {
        "1", "true" -> true; "0", "false" -> false; else -> null
    }

    private fun parseQidianData(data: String, url: String, page: Int, session: QidianSession?): QidianPage {
        val records = TinyJson.field(data, "records") ?: error("起点页面缺 records，不作为空榜处理")
        require(records.trimStart().startsWith("[") && records.trimEnd().endsWith("]")) { "起点 records 格式错误" }
        val items = TinyJson.objectItems(records)
        require(records.trim() == "[]" || items.isNotEmpty()) { "起点 records 不是记录数组" }
        val books = items.map { record ->
            val id = TinyJson.path(record, "bid")?.takeIf { it.isNotBlank() }
                ?: error("起点榜记录缺 bid")
            val name = TinyJson.path(record, "bName")?.takeIf { it.isNotBlank() }
                ?: error("起点榜记录缺 bName")
            BookHit(bookId = id, name = name, author = TinyJson.path(record, "bAuth").orEmpty(),
                abstractText = TinyJson.path(record, "desc").orEmpty(), sourceName = "起点",
                extra = listOfNotNull(TinyJson.path(record, "cat"), TinyJson.path(record, "cnt"),
                    TinyJson.path(record, "rankCnt")).filter { it.isNotBlank() }.joinToString(" · "))
        }
        val isLast = qidianIsLast(data)
        return QidianPage(books, TinyJson.path(data, "total")?.toIntOrNull(), isLast, url,
            canLoadMore = session != null && isLast == false && books.isNotEmpty(),
            pageNum = page, session = session)
    }

    // ── 小工具 ────────────────────────────────────────────
    /**
     * 两个站都会偶发软失败：HTTP 200 但正文不是 JSON（或字段缺失）。
     * 番茄的目录接口也有同样的毛病，重试就过了。token 过期时清掉重取。
     */
    /**
     * 带死线重试。**预算用完就不再试** —— 否则退避和重试会把整批拖成分钟级。
     */
    private fun retry(
        deadline: Long,
        times: Int = 3,
        block: () -> List<BookHit>,
    ): List<BookHit> {
        var last: Exception? = null
        for (i in 0 until times) {
            if (left(deadline) < 500) break
            try {
                val r = block()
                if (r.isNotEmpty()) return r
            } catch (e: Exception) {
                last = e
            }
            val wait = minOf(600L * (i + 1), (left(deadline) - 500).coerceAtLeast(0).toLong())
            if (i < times - 1 && wait > 0) Thread.sleep(wait)
        }
        if (last != null) throw last
        return emptyList()
    }

    /** 死线剩下的毫秒数，给 [Http.fetch] 当超时。至少给 1 秒，别传 0 下去。 */
    private fun left(deadline: Long): Int =
        (deadline - System.currentTimeMillis()).coerceAtLeast(1_000L).toInt()

}
