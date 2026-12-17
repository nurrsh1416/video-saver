package com.vidsaver.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.media.ThumbnailUtils
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors

/** Экран со всем скачанным: открыть, сохранить в галерею, поделиться, удалить. */
class DownloadsActivity : Activity() {

    private sealed class Row {
        class Active(val task: Downloader.Task) : Row()
        class Saved(val file: File) : Row()
    }

    private val rows = ArrayList<Row>()
    private lateinit var adapter: RowAdapter
    private lateinit var empty: TextView
    private lateinit var totalText: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val thumbs = LruCache<String, Bitmap>(60)
    private val thumbPool = Executors.newSingleThreadExecutor()
    private var pendingGallery: File? = null

    private val listener: (Downloader.Task) -> Unit = { reload() }
    private val ticker = object : Runnable {
        override fun run() {
            if (Downloader.tasks.any { it.status == Downloader.Task.Status.RUNNING }) adapter.notifyDataSetChanged()
            handler.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#14141F"))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(16), dp(8))
            setBackgroundColor(Color.parseColor("#1E1E2E"))
        }
        val back = TextView(this).apply {
            text = "←"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(4), dp(16), dp(4))
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = "Мои загрузки"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        totalText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#9A9AB0"))
            gravity = Gravity.END
        }
        bar.addView(back)
        bar.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(totalText)
        root.addView(bar)

        empty = TextView(this).apply {
            text = "Пока ничего не скачано.\n\nОткрой сайт, включи видео — приложение спросит, скачать ли его."
            textSize = 16f
            setTextColor(Color.parseColor("#9A9AB0"))
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(64), dp(32), dp(32))
        }
        root.addView(empty)

        val list = ListView(this).apply {
            divider = null
            setOnItemClickListener { _, _, pos, _ -> onRowClick(rows[pos]) }
        }
        adapter = RowAdapter()
        list.adapter = adapter
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        Downloader.listeners.add(listener)
        reload()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        Downloader.listeners.remove(listener)
        handler.removeCallbacks(ticker)
    }

    private fun reload() {
        rows.clear()
        val activePaths = HashSet<String>()
        for (t in Downloader.tasks) {
            if (t.status != Downloader.Task.Status.DONE && t.status != Downloader.Task.Status.CANCELLED) {
                rows.add(Row.Active(t))
                activePaths.add(t.file.absolutePath)
            }
        }
        val files = Downloader.folder(this).listFiles()?.filter { it.isFile && it.absolutePath !in activePaths && it.length() > 0 }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        files.forEach { rows.add(Row.Saved(it)) }
        val total = files.sumOf { it.length() }
        totalText.text = if (files.isEmpty()) "" else "${files.size} шт · ${formatSize(total)}"
        empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun onRowClick(row: Row) {
        when (row) {
            is Row.Active -> {
                val t = row.task
                if (t.status == Downloader.Task.Status.FAILED) {
                    AlertDialog.Builder(this)
                        .setTitle("Не скачалось")
                        .setMessage(t.error ?: "")
                        .setPositiveButton("Повторить") { _, _ ->
                            Downloader.tasks.remove(t); Downloader.start(this, t.item); reload()
                        }
                        .setNegativeButton("Убрать") { _, _ -> Downloader.tasks.remove(t); reload() }
                        .show()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("Остановить загрузку?")
                        .setPositiveButton("Остановить") { _, _ -> Downloader.cancel(t) }
                        .setNegativeButton("Нет", null)
                        .show()
                }
            }
            is Row.Saved -> {
                val f = row.file
                AlertDialog.Builder(this)
                    .setTitle(f.name)
                    .setItems(arrayOf("▶ Открыть", "🖼 Сохранить в галерею", "↗ Поделиться", "✎ Переименовать", "🗑 Удалить")) { _, which ->
                        when (which) {
                            0 -> openFile(f)
                            1 -> saveToGallery(f)
                            2 -> share(f)
                            3 -> rename(f)
                            4 -> confirmDelete(f)
                        }
                    }
                    .show()
            }
        }
    }

    private fun openFile(f: File) {
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(FilesProvider.uriFor(f), FilesProvider.mimeOf(f.name))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { startActivity(i) } catch (e: Exception) {
            Toast.makeText(this, "Нет приложения, чтобы открыть этот файл", Toast.LENGTH_LONG).show()
        }
    }

    private fun share(f: File) {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = FilesProvider.mimeOf(f.name)
            putExtra(Intent.EXTRA_STREAM, FilesProvider.uriFor(f))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(i, "Поделиться"))
    }

    private fun rename(f: File) {
        val input = android.widget.EditText(this).apply {
            setText(f.nameWithoutExtension)
            setSelectAllOnFocus(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Новое имя")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val name = input.text.toString().replace(Regex("[\\\\/:*?\"<>|]"), " ").trim()
                if (name.isNotEmpty()) {
                    val nf = File(f.parentFile, name + "." + f.extension)
                    if (nf.exists()) Toast.makeText(this, "Такое имя уже есть", Toast.LENGTH_SHORT).show()
                    else f.renameTo(nf)
                    reload()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun confirmDelete(f: File) {
        AlertDialog.Builder(this)
            .setTitle("Удалить?")
            .setMessage(f.name + "\n\nФайл удалится из приложения насовсем.")
            .setPositiveButton("Удалить") { _, _ -> f.delete(); thumbs.remove(f.absolutePath); reload() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun isImage(f: File) = FilesProvider.mimeOf(f.name).startsWith("image/")

    private fun saveToGallery(f: File) {
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingGallery = f
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 7)
            return
        }
        Toast.makeText(this, "Сохраняю в галерею…", Toast.LENGTH_SHORT).show()
        Thread {
            val ok = try { copyToGallery(f); true } catch (e: Exception) { false }
            runOnUiThread {
                Toast.makeText(this, if (ok) "Сохранено в галерею (папка VideoSaver)" else "Не удалось сохранить", Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val f = pendingGallery
        pendingGallery = null
        if (requestCode == 7 && f != null && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) saveToGallery(f)
    }

    private fun copyToGallery(f: File) {
        val image = isImage(f)
        val mime = FilesProvider.mimeOf(f.name)
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, (if (image) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES) + "/VideoSaver")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = if (image) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = contentResolver.insert(collection, values) ?: throw Exception("insert")
            contentResolver.openOutputStream(uri)!!.use { out -> FileInputStream(f).use { it.copyTo(out, 256 * 1024) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(if (image) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES), "VideoSaver")
            dir.mkdirs()
            val dst = File(dir, f.name)
            f.copyTo(dst, overwrite = true)
            MediaScannerConnection.scanFile(this, arrayOf(dst.absolutePath), arrayOf(mime), null)
        }
    }

    private fun loadThumb(f: File, view: ImageView) {
        val key = f.absolutePath
        view.tag = key
        val cached = thumbs.get(key)
        if (cached != null) { view.setImageBitmap(cached); return }
        view.setImageBitmap(null)
        thumbPool.execute {
            val bmp: Bitmap? = try {
                if (isImage(f)) {
                    val o = BitmapFactory.Options().apply { inSampleSize = 8 }
                    BitmapFactory.decodeFile(key, o)
                } else {
                    @Suppress("DEPRECATION")
                    ThumbnailUtils.createVideoThumbnail(key, MediaStore.Video.Thumbnails.MINI_KIND)
                }
            } catch (_: Throwable) { null }
            if (bmp != null) {
                thumbs.put(key, bmp)
                runOnUiThread { if (view.tag == key) view.setImageBitmap(bmp) }
            }
        }
    }

    private inner class RowAdapter : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(p: Int) = rows[p]
        override fun getItemId(p: Int) = p.toLong()

        override fun getView(p: Int, convert: View?, parent: ViewGroup?): View {
            val holder = (convert?.tag as? Holder) ?: Holder()
            val row = rows[p]
            when (row) {
                is Row.Active -> {
                    holder.name.text = row.task.file.name
                    holder.info.text = row.task.progressText()
                    holder.info.setTextColor(
                        if (row.task.status == Downloader.Task.Status.FAILED) Color.parseColor("#FF6B6B") else Color.parseColor("#FF4D6D")
                    )
                    holder.thumb.tag = null
                    holder.thumb.setImageBitmap(null)
                    holder.badge.text = if (row.task.status == Downloader.Task.Status.FAILED) "!" else "⬇"
                }
                is Row.Saved -> {
                    holder.name.text = row.file.name
                    val d = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                        .format(java.util.Date(row.file.lastModified()))
                    holder.info.text = "${formatSize(row.file.length())} · $d"
                    holder.info.setTextColor(Color.parseColor("#9A9AB0"))
                    holder.badge.text = if (isImage(row.file)) "" else "▶"
                    loadThumb(row.file, holder.thumb)
                }
            }
            return holder.root
        }
    }

    private inner class Holder {
        val root = LinearLayout(this@DownloadsActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val frame = android.widget.FrameLayout(this@DownloadsActivity).apply {
            setBackgroundColor(Color.parseColor("#2A2A3C"))
        }
        val thumb = ImageView(this@DownloadsActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val badge = TextView(this@DownloadsActivity).apply {
            setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
        }
        val name = TextView(this@DownloadsActivity).apply {
            setTextColor(Color.WHITE); textSize = 15f; maxLines = 2
        }
        val info = TextView(this@DownloadsActivity).apply { textSize = 12f }

        init {
            frame.addView(thumb, android.widget.FrameLayout.LayoutParams(-1, -1))
            frame.addView(badge, android.widget.FrameLayout.LayoutParams(-1, -1))
            root.addView(frame, LinearLayout.LayoutParams(dp(96), dp(60)))
            val col = LinearLayout(this@DownloadsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
            }
            col.addView(name)
            col.addView(info)
            root.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            root.tag = this
        }
    }
}
