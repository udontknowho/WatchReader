package com.watchdl.core

import java.io.File

/**
 * 最近读过的几章正文落盘。
 *
 * 为什么要它：在线读的书正文只活在内存里（[ChapterTextCache]），进程一被杀就得重新联网。
 * 冷启动点书慢在 `sourceForBook` —— 解包资源包、解析 80 多个书源 JSON、同步等一次
 * DeviceRegister，手表上是十秒级。而读者要的往往只是刚才没读完的那一章。
 *
 * 只保留每本书最近 [keepPerBook] 章（按写入时刻，新的留、旧的删），
 * 空间上限就是「看过的书数 × 3 章」，不会随阅读时长无限涨。
 *
 * 存的是**已纯文本化、未应用替换规则**的正文，与 [ChapterTextCache] 同一口径：
 * 规则可能随用户改动而变，落盘的必须是原始文字，读回时再过一遍 [ReplaceRuleStore]。
 */
class ChapterDiskCache(
    private val root: File,
    private val keepPerBook: Int = 3,
    /** 单章字符上限。超过就丢弃，避免异常膨胀的正文把目录撑爆。 */
    private val maxChars: Int = 512 * 1024,
) {
    init { require(keepPerBook > 0) }

    private fun bookDir(bookId: String): File = File(root, safeName(bookId))

    private fun fileOf(bookId: String, itemId: String): File =
        File(bookDir(bookId), safeName(itemId) + ".txt")

    /** 命中返回正文；文件不在、读失败、内容为空都当没有。 */
    fun get(bookId: String, itemId: String): String? {
        val f = fileOf(bookId, itemId)
        if (!f.isFile) return null
        val text = runCatching { f.readText() }.getOrNull() ?: return null
        if (text.isBlank()) {
            // 空文件只可能是写到一半被杀，留着也永远不会命中。
            runCatching { f.delete() }
            return null
        }
        // 摸一下时间戳：淘汰按写入时刻排序，读过的章该往后排。
        runCatching { f.setLastModified(System.currentTimeMillis()) }
        return text
    }

    fun put(bookId: String, itemId: String, text: String) {
        if (text.isBlank() || text.length > maxChars) return
        runCatching {
            val dir = bookDir(bookId).apply { mkdirs() }
            val f = fileOf(bookId, itemId)
            // 先写临时文件再改名：被杀在写一半时，不会留下一个看起来有效的坏章节。
            val tmp = File(dir, f.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
            trim(dir)
        }
    }

    /** 每本书只留最近 [keepPerBook] 章。 */
    private fun trim(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") } ?: return
        if (files.size <= keepPerBook) return
        files.sortedByDescending { it.lastModified() }.drop(keepPerBook)
            .forEach { runCatching { it.delete() } }
    }

    /** 整本删掉（换源、删除书籍时调）。 */
    fun evict(bookId: String) {
        runCatching { bookDir(bookId).deleteRecursively() }
    }

    /** 清空所有缓存，给「清除缓存」用。 */
    fun clear() {
        runCatching { root.deleteRecursively() }
    }

    /**
     * 文件名安全化。
     *
     * 章节 itemId 里带 `/`、`?`、空格都见过，直接当文件名会建出子目录或失败。
     * 保留字母数字与 `-_`，其余换 `_`；再拼上原串的哈希，防止不同 id 归一后撞名。
     */
    private fun safeName(raw: String): String {
        val sb = StringBuilder(raw.length.coerceAtMost(48))
        for (c in raw) {
            if (sb.length >= 48) break
            sb.append(if (c.isLetterOrDigit() || c == '-' || c == '_') c else '_')
        }
        val h = raw.hashCode().toUInt().toString(16)
        return if (sb.isEmpty()) h else "${sb}_$h"
    }
}
