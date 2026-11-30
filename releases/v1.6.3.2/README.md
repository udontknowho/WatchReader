# 1.6.3.2 起点分类放开、番茄分类榜取满、冷启动去掉重复扫盘（code 63）

2026-11-30

三件事：发现页的起点分类原来只有两个榜能用，番茄分类榜每个分类只有 10 本，冷启动首帧前在主线程上重复扫盘。前两件是功能补齐，第三件是性能修复。

## 改了什么

### 起点：分类放开到全部男频九榜

| 文件 | 改动 |
| --- | --- |
| `core/RankConfig.kt` | `QIDIAN_CATEGORIES` 补 `QidianCategory(20076, "短篇")`，16 项（全站 + 15 类）。`qidianCategories()` 从「仅阅读榜、书友榜」放开到全部男频九榜。`BUILTIN_VERSION` 5→6，顶掉设备上的旧榜表缓存。 |
| `core/RankSource.kt` | `qidianUrl()` 的 `catid` 后缀放开到全部男频榜；书友榜仍多一段周期。 |

分类 ID 不是猜的。来源是 `https://m.qidian.com/category/` 的 SSR（`pageProps.pageData.info[]`），与九个榜页面里的 `filters[catId]` 逐项一致。`/rank/{board}/catid{id}/` 对阅读、月票、畅销、推荐四榜实测返回该分类的书。

女频分类页在 `m.qdmm.com`，该域被腾讯 WAF 全站拦（202 + `probe.js` 挑战页），拿不到 ID 表，所以女频仍只给「全站」。

### 番茄：分类榜改走接口，单类 200 条

| 文件 | 改动 |
| --- | --- |
| `core/RankSource.kt` | `fanqieRank` 拆成调度 + 接口 + 页面兜底三支。新增 `FQ_RANK_LIMIT = 200`。 |

旧注释说 `/api/rank/category/list` 要登录态、恒返空，是错的——错在参数不全。带齐 `app_id=2503&rank_list_type=3&rankMold=1&rank_version=<当前小时秒>` 后单类返 200 条。

`rank_version` 必须是 `floor(now/3600)*3600`，传 0 或旧小时服务端返空表。接口字段与页面 SSR 同名，两条取数路径共用一套拼装。接口不可用时退回页面 SSR，条数回到 10。

### 冷启动：去掉首帧前的重复扫盘

| 文件 | 改动 |
| --- | --- |
| `MainActivity.kt` | `migratedProgressTags` 由 `IdentityHashMap<BookInfo, String>` 改成 `HashSet<String>`，键用 `progressKey(info)`。新增 `knownBooksCache`，`knownReadingBooks()` 命中即返回，`setScreen()` 开头作废。 |
| `ui/shelf/ShelfScreen.kt` | `shelfRows()` 先算出 rows，再用 `rows.associateWith { readTime(...) }` 算一次，排序比较器查表。 |

原来的链路：书架排序比较器里调 `readTime(BookInfo(...))`，n log n 次比较 × 2 次；每次 `readerProgressTag` 都 new 一个 `BookInfo`，`IdentityHashMap` 身份永不命中；首次查询触发 `knownReadingBooks()`，它内部对每个下载作业调 `Downloader.restoreLight` 读文件。

50 本书 × 50 个作业 = 2500 次文件读，全压在首帧之前。现在整个书架渲染期间只算一次。

### 顺带：点书耗时埋点

`ui/reader/ReaderScreen.kt` 加 `Open` 日志：本地命中、走源各记总耗时，走源再把「源解析」与「正文」分开计时。手表连不了 adb，日志页是唯一出口。

## 怎么验证

1. 冷启动：进「我的 → 日志」，找 `Start 进程→首帧 Xms`，与改前对比。
2. 起点任意男频榜（不只阅读榜）→ 分类按钮 16 个，含「短篇」。
3. 番茄分类榜 → 条数约 200。
4. 起点女频榜 → 是否报「起点访问受限」。这是 WAF 是否也拦 App 的判据。

## 包信息

- 版本：1.6.3.2（code 63）
- 大小：1 910 392 字节
- md5：`15c98c1508c603f177731bb92f0f8cd3`
- 签名：正式签名（watchdl），V3，`CN=WatchDownloader`
- 最低版本：Android 11（API 30）
