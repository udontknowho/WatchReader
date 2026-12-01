# 1.6.3.3 表冠默认 2px、下一章不再跳两章、起点榜可翻到 200 条、最近三章落盘（code 64，已发布）

2026-12-01

四条装机反馈一次修完。前两条是确定性缺陷，后两条是新能力：起点榜原来封顶 20 条，现在走接口翻页；最近读过的几章落到本地，冷启动和进程被杀后不用重新联网。

## 改了什么

### 1. 表冠默认 8px → 2px

| 文件 | 改动 |
| --- | --- |
| `MainActivity.kt` | `crownStep` 默认值改 2f；`loadReaderPrefs` 读取默认改 2f，并加一次性迁移：旧档里恰好等于旧默认 8 的视为没改过，重置为 2，写 `crownStepV2` 标记。标记写过一次就不再动，用户之后自己改回 8 能保住。 |

`CROWN_STEP_MIN = 0f` 无需下调；`CrownMotion.delta` 的 `step.coerceAtMost(10f)` 上界未动。

### 2. 底栏「下一章」一下跳两章

| 文件 | 改动 |
| --- | --- |
| `ui/reader/ReaderScreen.kt` | 底栏「下一章」回调 `nextChapter(info, vpChapter() + 1)` 改成 `nextChapter(info, vpChapter())`。 |

根因是双加：调用点加一次、`nextChapter` 内部第一行 `val next = index + 1` 又加一次。视口在第 N 章时点一下就到 N+2。「上一章」本来没这问题（`prevChapter` 内部是 `index - 1`），`toNext()` / `toPrevious()` 也逐个核对过，无双加。

### 3. 起点榜只出 20 条 → 可翻页，一屏自动 60 条

| 文件 | 改动 |
| --- | --- |
| `core/RankSource.kt` | `QidianSession` 增加 `api` 字段，`requestUrl` 从写死 `yuepiaolist` 改成按 `api` 拼 `/webcommon/rank/{api}list`。`qidianSession` 从「只认男频月票榜 + 全站默认筛选」放开到九个男频榜，接口名取首屏 `routeParams.pageType`（`readindex` 拼作 `readIndex`），`filters` 里的 `catId` / `yearmonth` / `rankPeriod` 全部原样回传。加页面类型白名单与频道/页码校验。 |
| `ui/search/SearchScreen.kt` | 新增 `QIDIAN_PAGES_PER_LOAD = 3`。首屏与「加载更多」都一次拉三页（60 条），后续页失败只收掉 `canLoadMore`，不影响已拿到的结果。 |

接口不是猜的。实测九个男频榜的 SSR 都带 `filters[catId]`，分页接口走 `/webcommon/rank/{pageType}list?gender=male&pageNum=N&catId=..&_csrfToken=..`，每页固定 20 条、`isLast=0` 持续可翻。带分类与周期（书友/推荐榜 `rankPeriod`、月票榜 `yearmonth`）都验证过返回正确子集。女频 `m.qdmm.com` 被腾讯 WAF 全站拦，仍只给全站，不建会话。

### 4. 最近三章落盘，退出不丢、冷启动不用再联网

| 文件 | 改动 |
| --- | --- |
| `core/ChapterDiskCache.kt`（新） | 每本书保留最近 3 章正文（按写入时刻淘汰），写临时文件再改名防写一半，文件名安全化 + 哈希防撞名，支持 evict / clear。 |
| `MainActivity.kt` | 新增 `chapterDisk`，落在 `filesDir/read-cache`，不进 `books`（那里每个子目录会被当下载作业）。 |
| `ui/reader/ReaderScreen.kt` | `readChapterText` 联网前先查磁盘缓存，取到正文后写盘；`readLocalChapter`（冷启动先走的捷径）从「只认已下载作业」放开到「在线书也查磁盘缓存」，命中即打「本地命中 Xms」直接上屏。 |

存的是已纯文本化、未应用替换规则的正文，与内存缓存同口径。冷启动点书慢在 `sourceForBook`（解包 + 解析 80 多个书源 JSON + DeviceRegister，十秒级），前三章落在盘上时那条链路一次都用不上。

## 验证

```
bash build.sh test    → EXIT=0
  RankFilterTest      58 项（含「阅读榜同样可翻页」「畅销榜接口名直取」「书友榜翻页带上周期」）
  ChapterDiskCacheTest 15 项（落盘/淘汰/撞名/危险字符/tmp 残留/evict/clear）
  CrownMotionTest / ReaderPagingTest / TocBudgetTest 全过
bash build.sh         → EXIT=0，产出 build/WatchDownloader-1.6.3.3-release.apk
```

装机：

```
su -c "pm install -r build/WatchDownloader-1.6.3.3-release.apk"
```

## 包信息

- 文件：`WatchDownloader-1.6.3.3-release.apk`，1,910,392 字节
- md5：`63b6c751f07483234b3bf7bd9a5e4829`
- 签名：V3，`CN=WatchDownloader`（`apksigner verify --min-sdk-version 30` 通过）

## 已知边界

- 起点翻页依赖匿名 `_csrfToken` 会话，起点改接口名或加签名会失效；失效时退回首批 20 条，不会崩。
- 「最近三章」只缓存正文，不缓存目录。位置（章号 + 章内字符偏移）仍走 `saveProgress` 每 400ms 落盘，进程被系统直接杀掉最多丢 0.4 秒的位置。
- 磁盘缓存不分源：换源后同一 `bookId`/`itemId` 若拿到不同正文，缓存会在下一次联网读时被覆盖（缓存优先，需联网才刷新）。
