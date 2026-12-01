import com.watchdl.core.ChapterDiskCache
import java.io.File
import java.nio.file.Files

fun main() {
    var count = 0
    fun ok(label: String, cond: Boolean) { check(cond) { label }; count++; println("通过 $label") }

    val root = Files.createTempDirectory("chdisk").toFile()
    try {
        val c = ChapterDiskCache(root, keepPerBook = 3)

        // 往返
        c.put("b1", "c1", "第一章 正文")
        ok("写入后可读回", c.get("b1", "c1") == "第一章 正文")
        ok("没写过的章返回空", c.get("b1", "c2") == null)

        // 空内容不落盘
        c.put("b1", "empty", "   ")
        ok("空正文不落盘", c.get("b1", "empty") == null)

        // 超长丢弃
        val tight = ChapterDiskCache(File(root, "tight"), keepPerBook = 3, maxChars = 10)
        tight.put("b", "long", "12345678901")
        ok("超字符上限丢弃", tight.get("b", "long") == null)
        tight.put("b", "ok", "1234567890")
        ok("等于上限保留", tight.get("b", "ok") == "1234567890")

        // 每本保留最近 3 章
        val ev = ChapterDiskCache(File(root, "evict"), keepPerBook = 3)
        for (i in 1..5) {
            ev.put("book", "ch$i", "正文$i")
            Thread.sleep(8)
        }
        ok("只保留最近三章", ev.get("book", "ch5") != null && ev.get("book", "ch4") != null &&
            ev.get("book", "ch3") != null && ev.get("book", "ch2") == null && ev.get("book", "ch1") == null)
        // 读过的章摸时间戳，重新排到前面
        ev.get("book", "ch3")
        Thread.sleep(8)
        ev.put("book", "ch6", "正文6")
        ok("读过的章不被新章挤掉", ev.get("book", "ch3") != null && ev.get("book", "ch4") == null)

        // 隔离：不同书互不影响
        val iso = ChapterDiskCache(File(root, "iso"), keepPerBook = 3)
        iso.put("A", "1", "甲书第一章")
        iso.put("B", "1", "乙书第一章")
        ok("不同书同章号不串", iso.get("A", "1") == "甲书第一章" && iso.get("B", "1") == "乙书第一章")

        // 危险字符的 itemId：不建子目录、不崩、能读回
        val weird = "../../etc/passwd?x=1 空格"
        iso.put("A", weird, "危险的章")
        ok("危险 itemId 能读回", iso.get("A", weird) == "危险的章")
        var nested = false
        File(root, "iso").listFiles()?.filter { it.isDirectory }?.forEach { bd ->
            if (bd.listFiles()?.any { it.isDirectory } == true) nested = true
        }
        ok("危险 itemId 不建出子目录", !nested)

        // 归一撞名防护：两个长前缀相同、仅末尾不同的 id 不撞名
        val nm = ChapterDiskCache(File(root, "names"), keepPerBook = 10)
        val xid = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaX"
        val yid = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaY"
        nm.put("A", xid, "X 章")
        nm.put("A", yid, "Y 章")
        ok("长前缀相同的 id 不撞名", nm.get("A", xid) == "X 章" && nm.get("A", yid) == "Y 章")

        // evict / clear
        iso.evict("A")
        ok("evict 清掉整本", iso.get("A", "1") == null && iso.get("B", "1") == "乙书第一章")
        iso.clear()
        ok("clear 清空全部", iso.get("B", "1") == null)

        // 写到一半的 .tmp 残留不算命中
        val tmpRoot = File(root, "tmpcase")
        tmpRoot.mkdirs()
        File(tmpRoot, "x.txt.tmp").writeText("半截")
        ok("tmp 残留不算命中", ChapterDiskCache(tmpRoot).get("x", "y") == null)

        ok("keepPerBook 必须为正", runCatching { ChapterDiskCache(root, keepPerBook = 0) }.isFailure)

        println("ChapterDiskCacheTest: $count checks passed")
    } finally {
        root.deleteRecursively()
    }
}
