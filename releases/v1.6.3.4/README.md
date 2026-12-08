# 1.6.3.4 点书即排队、下载队列不再丢书、暂停不清队（code 65，已发布）

2026-12-08

下载入口从「另一本在跑就拒绝」改成「排进队列，下完接着下」。同时修掉四项队列缺陷，其中两项会让用户排好的书凭空消失。内置书源同步更新为实测可用的 150 条。

## 改了什么

### 1. 下载入口不再拒绝，改为排队

| 文件 | 问题 | 修法 |
| --- | --- | --- |
| `MainActivity.kt` | 另一本正在下载时点下载，直接 toast 拒绝 | 先把目录落盘，再 `enqueue` 进队列，提示「共 N 本等待」 |
| `ui/book/DetailScreen.kt` | 按钮恒为「下载免费章」，点了才知是排队 | 另一本在跑时改显「加入队列」，副标题「另一本下载中，这本排在其后」 |
| `ui/my/CacheScreen.kt` | 单章补下的拒绝文案含糊 | 改成「另一本正在下载，单章补下要等它下完」 |

队列本身早已存在（`DownloadQueue` + `finishJob` 收尾取队头），缺的只是各入口不往里放。

**目录必须先落盘**：队列只存书的身份，轮到时章节表从 `job.json` 读。只入队不落盘，会被当成「目录丢了的作业」跳过。

### 2. 队列加锁，杜绝静默丢书

| 文件 | 问题 | 修法 |
| --- | --- | --- |
| `core/DownloadQueue.kt` | `items() → 改 → save()` 三步无锁，主线程入队、服务 `pop`、缓存页回填三个写方互相覆盖 | 全部读-改-写收进一把进程级静态锁 |

后写者胜的后果：`pop` 读到 `[B]` 存 `[]`，主线程读到 `[B]` 存 `[B,C]` —— C 凭空消失，而用户已收到「已加入队列」。

压测证据：60 轮 × 6 线程并发入队 + 1 线程 pop，**加锁后丢 0 条，加锁前丢 261 条**。

### 3. 收尾线程不再掐死新作业

| 文件 | 问题 | 修法 |
| --- | --- | --- |
| `DownloadService.kt` | 作业收尾先置 `worker=null` 再起线程 pop。空档期用户点单本下载 → `launch(B)`，随后 pop 到空 → `stopSelf()` → `onDestroy` 里 `cancelFlag.set(true)` + `interrupt()`，B 刚开跑就被掐死 | 停服前在 `slotLock` 内复核 `worker`，非 null 就让位 |

同一处错误在 `ACTION_QUEUE` 的「目录不在」分支也存在，一并修掉。

### 4. 暂停不再清空队列

| 文件 | 问题 | 修法 |
| --- | --- | --- |
| `DownloadService.kt` | `ACTION_CANCEL` 无条件 `queueOf().clear()` | 新增 `EXTRA_DROP_QUEUE`，只有 `cancelAll()` 才作废队列 |
| `ui/download/DownloadScreen.kt` | 「暂停下载」→ 清空全部等待 | 改用保留队列的 `cancel`，提示「已请求暂停，队列保留」 |
| `ui/my/CacheScreen.kt` | 「全部停止」语义正确 | 改用 `cancelAll`，明确停整队 |

队列从空变成常用之后，这个清空的杀伤面才显出来：排了五本书，点一下暂停全没了。

### 5. 入队后不切屏、不假成功

| 文件 | 问题 | 修法 |
| --- | --- | --- |
| `MainActivity.kt` | 入队后 `showDownloads()` 强行切屏。详情页调用前已 `rememberReturn()` 压栈，切屏后按返回走 `showShelf()`，那本详情永远没人消费 | 只弹 toast，不切屏 |
| `MainActivity.kt` | 从读到 `runningBookId` 非 null 到落盘之间作业可能已收尾，这本永远没人取 | 入队后复核，为 null 就 `startQueue` 唤醒 |
| `MainActivity.kt` | `saveCatalog` 对已存在的 `job.json` 早退，chapters 为空时入队等于白排 | 入队前 `restore()` 复核目录非空，否则提示失败并不入队 |

### 6. 内置书源 150 条

10 月 10 号与 11 月 26 号两个离线包的 887 条去重后真联网筛选，保留搜索有命中的源。已单独提交（`ececccc`）。

## 怎么验证

- 详情页在某本下载中点另一本 → 应提示「已加入下载队列（共 1 本等待）」，当前这本下完自动接着下
- 按钮文案应为「加入队列」而非「下载免费章」
- 入队后按返回 → 应回到刚才那本书的详情页，不是书架
- 排三本后点「暂停下载」→ 队列应保留，下载页仍显示三本「等待中」
- 缓存页点「全部停止」→ 队列才清空

## 包信息

| 项 | 值 |
| --- | --- |
| 文件 | `WatchDownloader-1.6.3.4-release.apk` |
| 大小 | 2,041,562 字节 |
| md5 | `54176467d512cd331e3d787a41f2332a` |
| 版本 | versionCode 65 / versionName 1.6.3.4 |
| 签名 | V3，`CN=WatchDownloader, OU=Personal, O=WatchDownloader, C=CN` |
