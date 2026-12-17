package com.vidsaver.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Найденный на странице файл: видео, поток или фото. */
data class MediaItem(
    val url: String,
    val kind: Kind,
    var label: String = "",
    var height: Int = 0,
    var sizeBytes: Long = -1,
    val pageUrl: String = "",
    var title: String = ""
) {
    enum class Kind { FILE, HLS, IMAGE }

    fun describe(): String {
        val q = when {
            height > 0 -> "${height}p"
            label.isNotBlank() -> label
            else -> "Видео"
        }
        val type = when (kind) {
            Kind.HLS -> "поток"
            Kind.IMAGE -> "фото"
            Kind.FILE -> extOf(url).ifBlank { "файл" }
        }
        val size = if (sizeBytes > 0) " · " + formatSize(sizeBytes) else ""
        return "$q  ($type$size)"
    }
}

/** Общие заголовки, чтобы сайт видел запрос как от того же браузера. */
object Net {
    @Volatile var userAgent: String = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"

    fun open(url: String, referer: String?, method: String = "GET", range: String? = null): HttpURLConnection {
        var current = url
        repeat(6) {
            val c = URL(current).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20000
            c.readTimeout = 30000
            c.requestMethod = method
            c.setRequestProperty("User-Agent", userAgent)
            c.setRequestProperty("Accept", "*/*")
            if (!referer.isNullOrBlank()) {
                c.setRequestProperty("Referer", referer)
                try {
                    val r = URL(referer)
                    c.setRequestProperty("Origin", r.protocol + "://" + r.host)
                } catch (_: Exception) {}
            }
            if (range != null) c.setRequestProperty("Range", range)
            try {
                val cookie = CookieManager.getInstance().getCookie(current)
                if (!cookie.isNullOrBlank()) c.setRequestProperty("Cookie", cookie)
            } catch (_: Exception) {}
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw Exception("Переадресация без адреса")
                current = URL(URL(current), loc).toString()
            } else {
                return c
            }
        }
        throw Exception("Слишком много переадресаций")
    }

    fun readText(url: String, referer: String?): String {
        val c = open(url, referer)
        try {
            if (c.responseCode >= 400) throw Exception("Ошибка сервера ${c.responseCode}")
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            c.disconnect()
        }
    }

    fun readBytes(url: String, referer: String?): ByteArray {
        val c = open(url, referer)
        try {
            if (c.responseCode >= 400) throw Exception("Ошибка сервера ${c.responseCode}")
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    /** Размер файла без скачивания. -1 если неизвестен. */
    fun contentLength(url: String, referer: String?): Long {
        return try {
            val c = open(url, referer, "GET", "bytes=0-0")
            try {
                val range = c.getHeaderField("Content-Range")
                if (range != null && range.contains("/")) {
                    range.substringAfterLast("/").trim().toLongOrNull() ?: -1
                } else {
                    c.contentLengthLong
                }
            } finally {
                c.disconnect()
            }
        } catch (_: Exception) {
            -1
        }
    }
}

fun extOf(url: String): String {
    val path = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
    val dot = path.lastIndexOf('.')
    return if (dot >= 0 && dot < path.length - 1) path.substring(dot + 1).lowercase().take(5) else ""
}

fun formatSize(b: Long): String = when {
    b >= 1024L * 1024 * 1024 -> String.format("%.2f ГБ", b / 1024.0 / 1024 / 1024)
    b >= 1024L * 1024 -> String.format("%.1f МБ", b / 1024.0 / 1024)
    b >= 1024 -> String.format("%d КБ", b / 1024)
    else -> "$b Б"
}

fun guessHeight(text: String): Int {
    val m = Regex("(?i)(?:^|[^0-9])(2160|1440|1080|720|540|480|360|240|144)p?(?:[^0-9]|$)").find(text)
    if (m != null) return m.groupValues[1].toInt()
    if (text.contains("4k", true)) return 2160
    return 0
}

/** Разбор потоков HLS (.m3u8): список качеств и список кусочков видео. */
object Hls {

    data class Variant(val url: String, val height: Int, val bandwidth: Long)

    data class Key(val method: String, val uri: String?, val iv: ByteArray?)

    data class Segment(val url: String, val key: Key?, val sequence: Long, val byteRange: String?)

    data class MediaPlaylist(val segments: List<Segment>, val initUrl: String?, val initRange: String?, val isFmp4: Boolean)

    fun isMaster(text: String) = text.contains("#EXT-X-STREAM-INF")

    fun resolve(base: String, ref: String): String = URL(URL(base), ref.trim()).toString()

    fun attrs(line: String): Map<String, String> {
        val out = HashMap<String, String>()
        val body = line.substringAfter(':', "")
        val re = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")
        for (m in re.findAll(body)) {
            out[m.groupValues[1]] = m.groupValues[2].trim('"')
        }
        return out
    }

    fun parseMaster(base: String, text: String): List<Variant> {
        val lines = text.lines().map { it.trim() }
        val list = ArrayList<Variant>()
        var i = 0
        while (i < lines.size) {
            val l = lines[i]
            if (l.startsWith("#EXT-X-STREAM-INF")) {
                val a = attrs(l)
                var j = i + 1
                while (j < lines.size && (lines[j].isEmpty() || lines[j].startsWith("#"))) j++
                if (j < lines.size) {
                    val res = a["RESOLUTION"]
                    val h = res?.substringAfter('x', "")?.toIntOrNull() ?: 0
                    val bw = a["BANDWIDTH"]?.toLongOrNull() ?: 0
                    list.add(Variant(resolve(base, lines[j]), h, bw))
                }
                i = j + 1
            } else i++
        }
        return list.distinctBy { it.url }.sortedWith(compareByDescending<Variant> { it.height }.thenByDescending { it.bandwidth })
    }

    fun parseMedia(base: String, text: String): MediaPlaylist {
        val lines = text.lines().map { it.trim() }
        val segs = ArrayList<Segment>()
        var key: Key? = null
        var seq = 0L
        var initUrl: String? = null
        var initRange: String? = null
        var pendingRange: String? = null
        var lastRangeEnd = 0L
        var isFmp4 = false
        for (l in lines) {
            when {
                l.startsWith("#EXT-X-MEDIA-SEQUENCE") -> seq = l.substringAfter(':').trim().toLongOrNull() ?: 0
                l.startsWith("#EXT-X-KEY") -> {
                    val a = attrs(l)
                    val method = a["METHOD"] ?: "NONE"
                    key = if (method == "NONE") null else Key(
                        method,
                        a["URI"]?.let { resolve(base, it) },
                        a["IV"]?.let { hexToBytes(it) }
                    )
                }
                l.startsWith("#EXT-X-MAP") -> {
                    val a = attrs(l)
                    a["URI"]?.let { initUrl = resolve(base, it) }
                    a["BYTERANGE"]?.let { initRange = toHttpRange(it, 0L).first }
                    isFmp4 = true
                }
                l.startsWith("#EXT-X-BYTERANGE") -> {
                    val r = toHttpRange(l.substringAfter(':').trim(), lastRangeEnd)
                    pendingRange = r.first
                    lastRangeEnd = r.second
                }
                l.isEmpty() || l.startsWith("#") -> {}
                else -> {
                    val u = resolve(base, l)
                    if (extOf(u) == "m4s" || extOf(u) == "mp4") isFmp4 = true
                    segs.add(Segment(u, key, seq, pendingRange))
                    pendingRange = null
                    seq++
                }
            }
        }
        return MediaPlaylist(segs, initUrl, initRange, isFmp4)
    }

    /** "длина@смещение" из плейлиста → "bytes=a-b" и конец диапазона. */
    private fun toHttpRange(spec: String, prevEnd: Long): Pair<String, Long> {
        val len = spec.substringBefore('@').trim().toLong()
        val start = if (spec.contains('@')) spec.substringAfter('@').trim().toLong() else prevEnd
        val end = start + len
        return "bytes=$start-${end - 1}" to end
    }

    fun hexToBytes(h: String): ByteArray {
        var s = h.removePrefix("0x").removePrefix("0X")
        if (s.length % 2 == 1) s = "0$s"
        val out = ByteArray(s.length / 2)
        for (i in out.indices) out[i] = s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }
}

/** Скачивает файлы и потоки в папку приложения. */
object Downloader {

    class Task(
        val id: Int,
        val item: MediaItem,
        @Volatile var file: File
    ) {
        @Volatile var done: Long = 0
        @Volatile var total: Long = -1
        @Volatile var status: Status = Status.WAITING
        @Volatile var error: String? = null
        @Volatile var cancelled = false

        enum class Status { WAITING, RUNNING, DONE, FAILED, CANCELLED }

        fun progressText(): String = when (status) {
            Status.WAITING -> "В очереди…"
            Status.RUNNING -> if (total > 0) {
                val p = (done * 100 / total).coerceIn(0, 100)
                if (item.kind == MediaItem.Kind.HLS) "Скачивается… $p% (${formatSize(fileSizeNow())})"
                else "Скачивается… $p% (${formatSize(done)} из ${formatSize(total)})"
            } else "Скачивается… ${formatSize(fileSizeNow())}"
            Status.DONE -> "Готово · ${formatSize(file.length())}"
            Status.FAILED -> "Ошибка: ${error ?: "неизвестно"}"
            Status.CANCELLED -> "Отменено"
        }

        private fun fileSizeNow(): Long = if (file.exists()) file.length() else done
    }

    private val ids = AtomicInteger(1)
    private val pool = Executors.newFixedThreadPool(2)
    private val segPool = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())

    val tasks = CopyOnWriteArrayList<Task>()
    val listeners = CopyOnWriteArrayList<(Task) -> Unit>()

    fun folder(ctx: Context): File {
        val dir = ctx.getExternalFilesDir("Saved") ?: File(ctx.filesDir, "Saved")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun isActive(file: File) = tasks.any {
        it.file.absolutePath == file.absolutePath &&
            (it.status == Task.Status.RUNNING || it.status == Task.Status.WAITING)
    }

    fun start(ctx: Context, item: MediaItem): Task {
        val ext = when (item.kind) {
            MediaItem.Kind.HLS -> "mp4"
            MediaItem.Kind.IMAGE -> extOf(item.url).takeIf { it in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif") } ?: "jpg"
            MediaItem.Kind.FILE -> extOf(item.url).takeIf { it in setOf("mp4", "webm", "mkv", "mov", "m4v", "3gp", "avi", "flv", "mp3", "m4a") } ?: "mp4"
        }
        var base = cleanName(item.title).ifBlank { if (item.kind == MediaItem.Kind.IMAGE) "photo" else "video" }
        if (item.height > 0) base += "_${item.height}p"
        val dir = folder(ctx)
        var f = File(dir, "$base.$ext")
        var n = 2
        while (f.exists()) { f = File(dir, "${base}_$n.$ext"); n++ }
        f.createNewFile()

        val task = Task(ids.getAndIncrement(), item, f)
        tasks.add(0, task)
        notifyChange(task)
        pool.execute {
            task.status = Task.Status.RUNNING
            notifyChange(task)
            try {
                if (item.kind == MediaItem.Kind.HLS) downloadHls(task) else downloadFile(task)
                if (task.cancelled) {
                    task.status = Task.Status.CANCELLED
                    task.file.delete()
                } else {
                    task.status = Task.Status.DONE
                }
            } catch (e: Exception) {
                task.error = e.message ?: e.javaClass.simpleName
                task.status = if (task.cancelled) Task.Status.CANCELLED else Task.Status.FAILED
                task.file.delete()
            }
            notifyChange(task)
        }
        return task
    }

    fun cancel(task: Task) { task.cancelled = true }

    private fun notifyChange(t: Task) {
        main.post { listeners.forEach { it(t) } }
    }

    private fun downloadFile(task: Task) {
        val c = Net.open(task.item.url, task.item.pageUrl)
        try {
            if (c.responseCode >= 400) throw Exception("сервер ответил ${c.responseCode}")
            task.total = c.contentLengthLong
            c.inputStream.use { input ->
                FileOutputStream(task.file).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var last = 0L
                    while (true) {
                        if (task.cancelled) return
                        val r = input.read(buf)
                        if (r < 0) break
                        out.write(buf, 0, r)
                        task.done += r
                        val now = System.currentTimeMillis()
                        if (now - last > 500) { last = now; notifyChange(task) }
                    }
                }
            }
        } finally {
            c.disconnect()
        }
    }

    private fun downloadHls(task: Task) {
        val referer = task.item.pageUrl
        var url = task.item.url
        var text = Net.readText(url, referer)
        if (Hls.isMaster(text)) {
            val best = Hls.parseMaster(url, text).firstOrNull() ?: throw Exception("пустой поток")
            url = best.url
            text = Net.readText(url, referer)
        }
        val pl = Hls.parseMedia(url, text)
        if (pl.segments.isEmpty()) throw Exception("в потоке нет частей")
        if (text.contains("#EXT-X-KEY") && pl.segments.any { it.key != null && it.key.method != "AES-128" }) {
            throw Exception("видео защищено (DRM), скачать нельзя")
        }

        // обычный поток (.ts) сохраняем как .ts, чтобы плееры его открыли
        if (!pl.isFmp4) {
            val dir = task.file.parentFile!!
            val base = task.file.nameWithoutExtension
            task.file.delete()
            var ts = File(dir, "$base.ts")
            var n = 2
            while (ts.exists()) { ts = File(dir, "${base}_$n.ts"); n++ }
            task.file = ts
        }
        val out = task.file
        val realTask = task

        val keys = HashMap<String, ByteArray>()
        realTask.total = pl.segments.size.toLong()
        FileOutputStream(out).use { fos ->
            pl.initUrl?.let { init ->
                val c = Net.open(init, referer, range = pl.initRange)
                try { fos.write(c.inputStream.use { it.readBytes() }) } finally { c.disconnect() }
            }
            val window = 6
            var i = 0
            while (i < pl.segments.size) {
                if (task.cancelled) return
                val batch = pl.segments.subList(i, minOf(i + window, pl.segments.size))
                val futures: List<Future<ByteArray>> = batch.map { seg ->
                    segPool.submit<ByteArray> { fetchSegment(seg, referer, keys) }
                }
                for (f in futures) {
                    fos.write(f.get())
                    realTask.done++
                }
                i += batch.size
                notifyChange(realTask)
            }
        }
    }

    private fun fetchSegment(seg: Hls.Segment, referer: String, keys: HashMap<String, ByteArray>): ByteArray {
        var lastErr: Exception? = null
        repeat(3) {
            try {
                val c = Net.open(seg.url, referer, range = seg.byteRange)
                val data = try {
                    if (c.responseCode >= 400) throw Exception("часть видео: ошибка ${c.responseCode}")
                    c.inputStream.use { it.readBytes() }
                } finally { c.disconnect() }
                val k = seg.key ?: return data
                val keyUri = k.uri ?: throw Exception("нет ключа")
                val keyBytes = synchronized(keys) { keys[keyUri] } ?: Net.readBytes(keyUri, referer).also {
                    synchronized(keys) { keys[keyUri] = it }
                }
                val iv = k.iv ?: ByteArray(16).also { b ->
                    var s = seg.sequence
                    for (x in 15 downTo 8) { b[x] = (s and 0xFF).toByte(); s = s shr 8 }
                }
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
                return cipher.doFinal(data)
            } catch (e: Exception) {
                lastErr = e
                Thread.sleep(800)
            }
        }
        throw lastErr ?: Exception("часть видео не скачалась")
    }

    private fun cleanName(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(60)
}

/** Отдаёт скачанные файлы другим приложениям (плеер, галерея, «Поделиться»). */
class FilesProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.vidsaver.app.files"
        fun uriFor(file: File): Uri = Uri.parse("content://$AUTHORITY/" + Uri.encode(file.name))

        fun mimeOf(name: String): String {
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext == "ts") return "video/mp2t"
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }

    private fun fileOf(uri: Uri): File {
        val ctx: Context = context ?: throw IllegalStateException()
        val name = uri.lastPathSegment ?: throw SecurityException()
        val f = File(Downloader.folder(ctx), name)
        if (f.parentFile?.canonicalPath != Downloader.folder(ctx).canonicalPath) throw SecurityException()
        return f
    }

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(fileOf(uri), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun getType(uri: Uri): String = mimeOf(uri.lastPathSegment ?: "")

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = fileOf(uri)
        val c = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        c.addRow(arrayOf<Any>(f.name, f.length()))
        return c
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
