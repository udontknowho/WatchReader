package com.watchdl.core

import java.io.File

/**
 * 榜单配置云端化。
 *
 * **要解决的事**：发现页里「有哪些榜、走哪个接口、要不要分男频女频」原本写死在代码里，
 * 加一个榜、改一次接口地址都得重新发版。改成从云端拉一份 `ranks.json` 驱动。
 *
 * 与 [CloudSource] 的区别：那边拉的是整包书源库（覆盖式，有版本号），
 * 这边是**小配置**，出错代价低得多 —— 拉不到就用内置清单，不让发现页变成空白。
 *
 * 配置文件格式（放在仓库根，跟 manifest.json 同级）：
 * ```json
 * { "version": 3, "ranks": [
 *     { "key": "fqr:1141", "name": "西方奇幻", "kind": "fanqieRank", "category": 1141, "rankType": 2, "gendered": true },
 *     { "key": "fanqie",  "name": "番茄推荐", "kind": "fanqie" },
 *     { "key": "fqup",    "name": "番茄更新", "kind": "fanqieUpdate", "pages": 5 },
 *     { "key": "qd:yuepiaolist", "name": "起点月票", "kind": "qidian", "board": "yuepiaolist" }
 * ] }
 * ```
 *
 * `kind` 对应 [Kind]，是唯三能取数的实现。云端只能改**用哪个榜、叫什么名、翻几页**，
 * 不能塞进新的取数逻辑 —— 否则就是给了远程代码执行的口子。
 */
object RankConfig {

    /** 一个榜单条目。 */
    data class Rank(
        val key: String,
        val name: String,
        val kind: Kind,
        /** 站点。发现页用它分组，也用它判断是否需要男频/女频。 */
        val site: Site = Site.FANQIE,
        /** 起点榜的接口代号，`kind=qidian` 时必填。 */
        val board: String = "",
        /** 最多翻几页；0 表示不可翻页。番茄推荐是 0，番茄更新是 5。 */
        val pages: Int = 0,
        /** 是否分男频/女频。 */
        val gendered: Boolean = false,
        /** 番茄分类榜的分类 ID（如 1141 西方奇幻）。`kind=fanqieRank` 时必填。 */
        val category: Int = 0,
        /** 番茄分类榜的榜型：1=新书榜，2=阅读榜。 */
        val rankType: Int = 2,
        /** 这个榜属于哪个频道。`gendered=false` 时无意义。 */
        val gender: Gender = Gender.MALE,
    )

    /** 站点。 */
    enum class Site { FANQIE, QIDIAN }

    /** 频道。番茄分类 ID 在男女频之间不通用，必须各自锁定。 */
    enum class Gender { MALE, FEMALE }

    /** 取数实现。云端配置只能引用这四者之一。 */
    enum class Kind { FANQIE, FANQIE_UPDATE, QIDIAN, FANQIE_RANK }

    /**
     * 内置清单。
     *
     * **拉不到云端时用这个**，也是新装第一次进发现页的默认内容。
     *
     * 番茄保留 34 个阅读分类（男频 19 + 女频 18，其中科幻末世与游戏体育男女共用 ID）。
     * 起点男频九榜、女频八榜，首批之外的分页尚未确认。
     */
    /**
     * 番茄男频分类。顺序按番茄官网的展示顺序，改顺序等于改发现页里的排列。
     * 来源：`/api/config/list?config_key=serial_rank_category_list_common`。
     */
    val MALE_CATS = listOf(
        1141 to "西方奇幻", 1140 to "东方仙侠", 8 to "科幻末世", 261 to "都市日常",
        124 to "都市修真", 1014 to "都市高武", 273 to "历史古代", 27 to "战神赘婿",
        263 to "都市种田", 258 to "传统玄幻", 272 to "历史脑洞", 539 to "悬疑脑洞",
        262 to "都市脑洞", 257 to "玄幻脑洞", 751 to "悬疑灵异", 504 to "抗战谍战",
        746 to "游戏体育", 718 to "动漫衍生", 1016 to "男频衍生",
    )

    /**
     * 番茄女频分类，共 18 类，与官网同一份接口对齐。
     * 早先只抄了 10 类，少了快穿、豪门总裁、青春甜宠等八类，发现页里直接看不到。
     */
    val FEMALE_CATS = listOf(
        1139 to "古风世情", 8 to "科幻末世", 746 to "游戏体育", 1015 to "女频衍生",
        248 to "玄幻言情", 23 to "种田", 79 to "年代", 267 to "现言脑洞",
        246 to "宫斗宅斗", 539 to "悬疑脑洞", 253 to "古言脑洞", 24 to "快穿",
        749 to "青春甜宠", 745 to "星光璀璨", 747 to "女频悬疑", 750 to "职场婚恋",
        748 to "豪门总裁", 1017 to "民国言情",
    )

    /**
     * 男频九榜。尾段是筛选值，不是页码。
     *
     * 依据是起点自己的 `rankDetail.js`（`const P={...}`），不是页面导航猜出来的：
     * 签约 / 新书 / 新人三个榜在该配置里标着 `only:"male"`，女频站没有。
     */
    val QIDIAN_BOARDS = listOf(
        "yuepiao" to "月票榜", "hotsales" to "畅销榜", "readindex" to "阅读榜",
        "newfans" to "书友榜", "rec" to "推荐榜", "update" to "更新榜",
        "sign" to "签约榜", "newbook" to "新书榜", "newauthor" to "新人榜",
    )

    /**
     * 女频八榜：与男频共有的六个，加上只给女频的收藏榜与免费榜。
     *
     * 以前按男频九榜照抄给女频，多出来的三个男频专属榜点进去是空页。
     */
    val QIDIAN_FEMALE_BOARDS = listOf(
        "yuepiao" to "月票榜", "hotsales" to "畅销榜", "readindex" to "阅读榜",
        "newfans" to "书友榜", "rec" to "推荐榜", "update" to "更新榜",
        "collect" to "收藏榜", "free" to "免费榜",
    )

    /** 兼容旧接口代号。`collectlist` 旧库里没有对应页面，按新榜名归一到收藏榜。 */
    fun qidianBoard(board: String): String? {
        val canonical = when (board) {
            "yuepiaolist" -> "yuepiao"
            "hotsaleslist" -> "hotsales"
            "newbooklist" -> "newbook"
            "updatelist" -> "update"
            "collectlist" -> "collect"
            else -> board
        }
        return canonical.takeIf { key ->
            QIDIAN_BOARDS.any { it.first == key } || QIDIAN_FEMALE_BOARDS.any { it.first == key }
        }
    }

    /** 该榜是否只属于某一个频道。云端下发不区分频道时按男女各建一条。 */
    fun qidianBoardGender(board: String): Gender? = when (board) {
        "sign", "newbook", "newauthor" -> Gender.MALE
        "collect", "free" -> Gender.FEMALE
        else -> null
    }

    data class QidianCategory(val id: Int, val name: String)
    enum class QidianPeriod(val path: String, val label: String) {
        WEEK("3", "周榜"), MONTH("2", "月榜")
    }
    /** 界面保存筛选和滚动位置，换榜时重新创建默认筛选。 */
    data class QidianFilter(
        val categoryId: Int = -1,
        val period: QidianPeriod = QidianPeriod.WEEK,
    )
    /**
     * 男频分类。ID 不是显示顺序。
     *
     * 来源：`https://m.qidian.com/category/` 的 SSR（`pageProps.pageData.info[]`），
     * 与九榜页面里的 `filters[catId]` 逐项对齐，不是猜的。
     *
     * 2026-11-30 实测：九个男频榜的 `filters` **全部**带这 15 项，且
     * `/rank/{board}/catid{id}/` 对 readindex / yuepiao / hotsales / rec 都返回该分类的书。
     * 旧版只对 readindex / newfans 开放，是过度保守。
     *
     * 女频分类在 `m.qdmm.com`，该域被腾讯 WAF 全站拦（202 + probe.js），拿不到 ID 表，
     * 所以女频仍只给「全站」。
     */
    val QIDIAN_CATEGORIES = listOf(
        QidianCategory(-1, "全站"), QidianCategory(21, "玄幻"), QidianCategory(1, "奇幻"),
        QidianCategory(2, "武侠"), QidianCategory(22, "仙侠"), QidianCategory(4, "都市"),
        QidianCategory(15, "现实"), QidianCategory(6, "军事"), QidianCategory(5, "历史"),
        QidianCategory(7, "游戏"), QidianCategory(8, "体育"), QidianCategory(9, "科幻"),
        QidianCategory(10, "悬疑灵异"), QidianCategory(20109, "诸天无限"), QidianCategory(12, "轻小说"),
        QidianCategory(20076, "短篇"),
    )
    fun qidianCategories(rank: Rank): List<QidianCategory> =
        if (rank.kind == Kind.QIDIAN && rank.gender == Gender.MALE) QIDIAN_CATEGORIES
        else listOf(QIDIAN_CATEGORIES.first())

    fun qidianPeriods(rank: Rank): List<QidianPeriod> =
        if (rank.kind == Kind.QIDIAN && rank.gender == Gender.MALE &&
            qidianBoard(rank.board) == "newfans") QidianPeriod.values().toList()
        else emptyList()

    fun select(ranks: List<Rank>, site: Site, gender: Gender): List<Rank> =
        ranks.filter { it.site == site && (!it.gendered || it.gender == gender) }

    fun validateQidianFilter(rank: Rank, filter: QidianFilter) {
        require(rank.kind == Kind.QIDIAN && qidianBoard(rank.board) != null) { "未知起点榜单" }
        require(qidianCategories(rank).any { it.id == filter.categoryId }) { "该榜尚未确认此分类筛选" }
        require(filter.period == QidianPeriod.WEEK || filter.period in qidianPeriods(rank)) {
            "该榜尚未确认月榜筛选"
        }
    }

    val BUILTIN = buildList {
        fun fq(cat: Int, name: String, gender: Gender, type: Int) {
            val suffix = if (type == 1) "新书" else "阅读"
            val gk = if (gender == Gender.FEMALE) "f" else "m"
            add(Rank("fqr:$gk:${type}_$cat", "$name · $suffix", Kind.FANQIE_RANK,
                category = cat, rankType = type, gendered = true, gender = gender,
                site = Site.FANQIE))
        }
        // 只出「阅读」榜（type=2）。番茄的「新书」榜（type=1）全是刚发几章的新书，
        // 点进去多数取不到正文 —— 用户要求去掉。要恢复就把它加回这两个数组。
        for ((cat, name) in MALE_CATS) fq(cat, name, Gender.MALE, 2)
        for ((cat, name) in FEMALE_CATS) fq(cat, name, Gender.FEMALE, 2)
        // 官网男女入口分别使用 m.qidian.com、m.qdmm.com，榜表也各是各的：
        // 男频九榜、女频八榜（多收藏与免费，少签约/新书/新人）。
        for ((board, name) in QIDIAN_BOARDS) {
            add(Rank("qd:$board", "起点$name", Kind.QIDIAN, board = board, pages = 0,
                gendered = true, site = Site.QIDIAN))
        }
        for ((board, name) in QIDIAN_FEMALE_BOARDS) {
            add(Rank("qd:female:$board", "起点女频$name", Kind.QIDIAN, board = board, pages = 0,
                gendered = true, gender = Gender.FEMALE, site = Site.QIDIAN))
        }
    }

    /** 各 kind 的缺省页数，与内置清单一致。 */
    fun defaultPages(kind: Kind): Int = when (kind) {
        Kind.QIDIAN -> 0        // 尚未确认后续分页协议，只取真实首批
        Kind.FANQIE_UPDATE -> 5
        else -> 0               // 番茄推荐/分类榜不可翻页
    }

    const val FILE_NAME = "ranks.json"

    /**
     * 内置表对应的版本号。缓存和云端配置低于它一律当作过期，不采用。
     *
     * 实测过的问题：设备上留着一份 v1 缓存（4 条，番茄分类榜一条都没有），
     * 它非空，于是 `local()` 永远读它、内置表永远出不来，用户看到的就是
     * 「分类榜没了」。云端 v2 又因为 jsdelivr 节点滞后一直没拉下来。
     * 加内置 19+7 个分类榜、改过一次内容就要把这个数往上加。
     *
     * v4：起点改为官网九榜与真实页面筛选。v3 的旧五榜缓存不可覆盖新清单。
     * v5：番茄女频补齐到 18 类；起点女频改八榜（加收藏/免费，去签约/新书/新人）。
     * v4 的设备缓存里女频还是男频榜表，必须被内置表顶掉。
     * v6：起点男频分类放开到全部九榜并补「短篇」；番茄分类榜改走接口取 200 条。
     */
    const val BUILTIN_VERSION = 6

    /**
     * 取配置的候选地址。与 [CloudSource.MIRRORS] 同一套 —— 镜像顺序只维护一处。
     */
    val MIRRORS: List<String> get() = CloudSource.MIRRORS

    /**
     * 只用本地数据取榜单：磁盘上的上次缓存，没有就内置表。**不联网。**
     *
     * 给主线程用。[load] 最坏要串行问 4 个镜像（总预算 20 秒），
     * 放在主线程里就是点「发现榜单」直接冻住十几秒。
     * 发现页先用这份立刻出画面，云端配置交给后台线程刷。
     */
    fun local(dir: File): List<Rank> =
        // 过期缓存不算数。缓存非空不等于缓存有用 —— 见 [BUILTIN_VERSION]。
        readCachedVersioned(dir)?.takeIf { it.first >= BUILTIN_VERSION }?.second ?: BUILTIN

    /**
     * 拉云端配置并落地。
     *
     * 任何一步失败都**不动本地文件**，退回上次缓存或内置清单 —— 发现页不能因为
     * 一个配置拉不到就打不开。
     *
     * @param dir 缓存目录（`filesDir/sources`）
     * @return (要用的榜单列表, 给人看的一句话)
     */
    fun load(
        dir: File,
        base: String = "",
        timeoutMs: Int = 12_000,
        budgetMs: Int = 20_000,
    ): Pair<List<Rank>, String> {
        // N8：以前 bestMirror 串行问 4 个镜像，且 deadline 在它之后才算，
        // 4 个域名都挂住时 4×8 秒 + 后续 45 秒 ≈ 77 秒，与宣称的预算不符。
        // 现在预算从进入 load 就开始计。
        val deadline = System.currentTimeMillis() + budgetMs
        // 过期缓存当作没有，理由同 [BUILTIN_VERSION]：缺榜的旧配置比内置表还差。
        val cachedPair = readCachedVersioned(dir)?.takeIf { it.first >= BUILTIN_VERSION }
        val cached = cachedPair?.second
        val cachedVersion = cachedPair?.first ?: (BUILTIN_VERSION - 1)
        // 传了 base 就只试它（自检用），否则走镜像列表。
        val bases = if (base.isNotBlank()) listOf(base.trimEnd('/')) else MIRRORS

        // 四个镜像串行，每个都卡满超时就是一分半。给整轮封一个总预算：
        // 实测本机 jsdelivr 域名 DNS 会直接挂住（netd 408），不封顶的话
        // 榜单页会长时间停在「正在拉取推荐…」，看着就是卡死。
        var best: Triple<Int, List<Rank>, String>? = null
        for (b in bases) {
            val left = (deadline - System.currentTimeMillis()).toInt()
            if (left < 1_000) break
            val text = runCatching {
                Http.fetch("$b/$FILE_NAME", "GET", null, emptyMap(), null, minOf(timeoutMs, left)).body
            }.getOrNull()
            if (text.isNullOrBlank()) continue

            val parsed = runCatching { parseVersioned(text) }.getOrNull()
            if (parsed == null || parsed.second.isEmpty()) continue
            // 镜像上还挂着的旧版配置也不接，否则会把内置表顶掉。
            if (parsed.first < BUILTIN_VERSION) continue
            // N8：取**最高版本**，不是第一个能解析的。
            // 设备缓存是 v4，先命中滞后的 gcore 节点（v2）就写回 v2，
            // 榜单列表会在两次进入之间抖动。
            if (best == null || parsed.first > best!!.first) {
                best = Triple(parsed.first, parsed.second, text)
            }
            // 版本号已经够高就不必再问后面的镜像。
        }

        val got = best
        if (got != null && got.first > cachedVersion) {
            // 解析成功才落盘，避免把坏配置缓存下来。
            // N8：先写 .tmp 再改名。以前直接 writeText，进程被杀留半个 JSON，
            // 下次启动解析失败 → 静默退回内置榜单。
            runCatching {
                dir.mkdirs()
                val tmp = File(dir, "$FILE_NAME.tmp")
                tmp.writeText(got.third, Charsets.UTF_8)
                if (!tmp.renameTo(File(dir, FILE_NAME))) {
                    tmp.copyTo(File(dir, FILE_NAME), overwrite = true)
                    tmp.delete()
                }
            }
            return got.second to "榜单已更新（${got.second.size} 个，v${got.first}）"
        }
        if (got != null) {
            // 云端的版本不比缓存新：继续用缓存，不覆盖。
            return got.second to "榜单已是最新（v${cachedVersion}）"
        }

        return (cached ?: BUILTIN) to
            if (cached != null) "云端取不到，用上次的榜单" else "云端取不到，用内置榜单"
    }



    /** 上次成功拉到的配置；没有就返回 null。 */
    private fun readCachedVersioned(dir: File): Pair<Int, List<Rank>>? {
        val f = File(dir, FILE_NAME)
        if (!f.isFile) return null
        return runCatching { parseVersioned(f.readText()) }.getOrNull()
            ?.takeIf { it.second.isNotEmpty() }
    }

    /**
     * 解析并带上版本号。[parse] 是它的无版本版。
     *
     * 版本号缺省按 0 处理：老配置没写 version 时，任何带版本号的云端配置
     * 都算「更新」，不会把已有缓存锁死。
     */
    fun parseVersioned(text: String): Pair<Int, List<Rank>> {
        val v = Regex("\"version\"\\s*:\\s*(\\d+)").find(text)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        return v to parse(text)
    }

    /**
     * 解析配置。**任何一条不合法就跳过该条**，不让整份配置作废 ——
     * 云端手写 JSON 难免有一两条写错，代价应该只是少一个榜。
     */
    fun parse(text: String): List<Rank> {
        val out = mutableListOf<Rank>()
        for (obj in TinyJson.objects(text, "ranks")) {
            val key = TinyJson.path(obj, "key")?.takeIf { it.isNotBlank() } ?: continue
            val kindStr = TinyJson.path(obj, "kind")?.takeIf { it.isNotBlank() } ?: continue
            val kind = when (kindStr) {
                "fanqie" -> Kind.FANQIE
                // 「番茄更新」（fanqieUpdate）已从产品中移除，用户要求不要。
                // 枚举值保留：已落到设备上的旧 ranks.json 里还有它，
                // 删除枚举会让那整份配置解析失败，连带丢掉别的榜。
                "fanqieUpdate" -> continue
                "fanqieRank" -> Kind.FANQIE_RANK
                "qidian" -> Kind.QIDIAN
                else -> continue          // 未知 kind 一律拒绝，不给远程加新逻辑的口子
            }
            val rawBoard = TinyJson.path(obj, "board").orEmpty()
            val board = if (kind == Kind.QIDIAN) qidianBoard(rawBoard) ?: continue else rawBoard
            val category = TinyJson.path(obj, "category")?.toDoubleOrNull()?.toInt() ?: 0
            if (kind == Kind.FANQIE_RANK && category == 0) continue
            // 番茄「新书」榜（rankType=1）已从产品中移除，云端配置下发也要挡掉，
            // 否则下发的 26 条新书榜会把它们加回来。
            if (kind == Kind.FANQIE_RANK &&
                TinyJson.path(obj, "rankType")?.toDoubleOrNull()?.toInt() == 1) continue
            out.add(
                Rank(
                    key = key,
                    name = TinyJson.path(obj, "name")?.takeIf { it.isNotBlank() } ?: key,
                    kind = kind,
                    site = if (kind == Kind.QIDIAN) Site.QIDIAN else Site.FANQIE,
                    board = board,
                    // 页数封顶：云端写个 10000 会让人一直翻下去，也等于放大抓取。
                    // S18：以前缺省 0，而调用方对非起点榜强制 pages=1，
                    // 于是照文档示例写「番茄更新 pages:5」的配置也只出 20 条。
                    // 起点强制单批，云端 pages 不能绕过尚未证实的分页边界。
                    pages = if (kind == Kind.QIDIAN) 0 else (TinyJson.path(obj, "pages")?.toDoubleOrNull()?.toInt()
                        ?: defaultPages(kind)).coerceIn(0, 10),
                    gendered = TinyJson.path(obj, "gendered") == "true",
                    category = category,
                    rankType = (TinyJson.path(obj, "rankType")?.toDoubleOrNull()?.toInt() ?: 2)
                        .takeIf { it == 1 || it == 2 } ?: 2,
                    gender = if (TinyJson.path(obj, "gender") == "female") Gender.FEMALE
                             else Gender.MALE,
                )
            )
        }
        return out
    }
}
