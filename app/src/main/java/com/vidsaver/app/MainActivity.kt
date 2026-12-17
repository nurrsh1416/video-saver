package com.vidsaver.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var address: EditText
    private lateinit var progress: ProgressBar
    private lateinit var fab: TextView
    private lateinit var dlButton: TextView
    private lateinit var fullscreen: FrameLayout
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private lateinit var chrome: WebChromeClient

    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newFixedThreadPool(3)

    /** Видео, найденные на текущей странице. Ключ — адрес файла. */
    private val found = LinkedHashMap<String, MediaItem>()
    /** Адреса качеств внутри уже найденных потоков — их не показываем отдельно. */
    private val variantUrls: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val askedKeys = HashSet<String>()
    @Volatile private var pageUrl: String = ""
    @Volatile private var pageTitle: String = ""
    @Volatile private var pageGen = 0
    private var dialogOpen = false

    private val prefs by lazy { getSharedPreferences("vs", Context.MODE_PRIVATE) }

    private val home = "https://www.google.com/"

    private val videoExt = setOf("mp4", "webm", "mkv", "mov", "m4v", "3gp", "flv", "avi")

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    // ---------------------------------------------------------------- экран

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(6), dp(6))
            setBackgroundColor(Color.parseColor("#1E1E2E"))
        }
        val back = barButton("←") { if (web.canGoBack()) web.goBack() }
        val homeBtn = barButton("⌂") { web.loadUrl(home) }
        address = EditText(this).apply {
            hint = "Поиск в Google или адрес сайта"
            setHintTextColor(Color.parseColor("#77778A"))
            setTextColor(Color.WHITE)
            textSize = 15f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
            background = rounded("#2A2A3C", 20)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnEditorActionListener { _, id, ev ->
                if (id == EditorInfo.IME_ACTION_GO || (ev != null && ev.keyCode == KeyEvent.KEYCODE_ENTER)) {
                    go(text.toString()); true
                } else false
            }
        }
        val reload = barButton("⟳") { web.reload() }
        dlButton = barButton("⬇") { startActivity(Intent(this, DownloadsActivity::class.java)) }
        bar.addView(back)
        bar.addView(homeBtn)
        bar.addView(address, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        bar.addView(reload)
        bar.addView(dlButton)
        column.addView(bar)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FF4D6D"))
        }
        column.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        web = WebView(this)
        column.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(column)

        fab = TextView(this).apply {
            text = "+"
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#FF4D6D"))
            }
            elevation = dp(6).toFloat()
            setOnClickListener { showPlusMenu() }
        }
        root.addView(fab, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(18), dp(24))
        })

        fullscreen = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        root.addView(fullscreen, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        setupWeb()
        Downloader.listeners.add(downloadListener)

        val start = intentUrl(intent)
        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        else web.loadUrl(start ?: home)
        updateFab()
    }

    private fun barButton(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 20f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        minWidth = dp(40)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        setOnClickListener { onClick() }
    }

    private fun rounded(color: String, radiusDp: Int) = GradientDrawable().apply {
        setColor(Color.parseColor(color))
        cornerRadius = dp(radiusDp).toFloat()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intentUrl(intent)?.let { web.loadUrl(it) }
    }

    private fun intentUrl(i: Intent?): String? {
        if (i == null) return null
        if (i.action == Intent.ACTION_VIEW) return i.dataString
        if (i.action == Intent.ACTION_SEND) {
            val t = i.getStringExtra(Intent.EXTRA_TEXT) ?: return null
            return Regex("https?://\\S+").find(t)?.value
        }
        return null
    }

    private fun go(input: String) {
        val t = input.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            !t.contains(' ') && t.contains('.') && !t.endsWith('.') -> "https://$t"
            else -> "https://www.google.com/search?q=" + URLEncoder.encode(t, "UTF-8")
        }
        web.loadUrl(url)
        address.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken, 0)
        web.requestFocus()
    }

    // ---------------------------------------------------------------- браузер

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWeb() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.mediaPlaybackRequiresUserGesture = true
        s.setSupportMultipleWindows(false)
        s.javaScriptCanOpenWindowsAutomatically = false
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        Net.userAgent = s.userAgentString
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.addJavascriptInterface(Bridge(), "VG")

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                val scheme = u.scheme ?: return false
                if (scheme == "http" || scheme == "https") return false
                try {
                    val i = if (scheme == "intent") Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, u)
                    startActivity(i)
                } catch (_: Exception) {}
                return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                newPage(url)
                if (!address.hasFocus()) address.setText(url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                pageUrl = url
                if (!address.hasFocus()) address.setText(url)
                view.evaluateJavascript(HOOK_JS, null)
                CookieManager.getInstance().flush()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                // сайты-одностраничники меняют адрес без перезагрузки
                if (url != pageUrl && pageUrl.isNotEmpty() && !isReload) {
                    val samePage = url.substringBefore('#') == pageUrl.substringBefore('#')
                    if (!samePage) newPage(url)
                }
                pageUrl = url
                if (!address.hasFocus()) address.setText(url)
                view.evaluateJavascript(HOOK_JS, null)
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (!request.isForMainFrame) onNetworkRequest(request.url.toString())
                return null
            }
        }

        chrome = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.progress = p
                progress.visibility = if (p >= 100) View.INVISIBLE else View.VISIBLE
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                pageTitle = title ?: ""
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                customView?.let { onHideCustomView() }
                customView = view
                customCallback = callback
                fullscreen.addView(view, FrameLayout.LayoutParams(-1, -1))
                fullscreen.visibility = View.VISIBLE
                fab.visibility = View.GONE
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            override fun onHideCustomView() {
                customView?.let { fullscreen.removeView(it) }
                customView = null
                fullscreen.visibility = View.GONE
                fab.visibility = View.VISIBLE
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                customCallback?.onCustomViewHidden()
                customCallback = null
            }
        }

        web.webChromeClient = chrome

        // сайт сам отдаёт файл на скачивание
        web.setDownloadListener { url, _, contentDisposition, mimetype, length ->
            val name = URLUtil.guessFileName(url, contentDisposition, mimetype)
            val isImg = mimetype?.startsWith("image/") == true
            val item = MediaItem(
                url, if (isImg) MediaItem.Kind.IMAGE else MediaItem.Kind.FILE,
                sizeBytes = length, pageUrl = pageUrl,
                title = name.substringBeforeLast('.'), height = guessHeight(url)
            )
            AlertDialog.Builder(this)
                .setTitle("Скачать файл?")
                .setMessage(name + if (length > 0) "\n" + formatSize(length) else "")
                .setPositiveButton("Скачать") { _, _ -> startDownload(item) }
                .setNegativeButton("Нет", null)
                .show()
        }

        // долгое нажатие на картинку — скачать фото
        web.setOnLongClickListener {
            val hit = web.hitTestResult
            when (hit.type) {
                WebView.HitTestResult.IMAGE_TYPE -> { hit.extra?.let { askImage(it) }; true }
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                    val msg = Handler(Looper.getMainLooper()) { m: Message ->
                        val src = m.data.getString("src") ?: m.data.getString("url")
                        if (!src.isNullOrBlank()) askImage(src)
                        true
                    }.obtainMessage()
                    web.requestImageRef(msg)
                    true
                }
                else -> false
            }
        }
    }

    private fun newPage(url: String) {
        synchronized(found) { found.clear() }
        variantUrls.clear()
        askedKeys.clear()
        pageGen++
        pageUrl = url
        pageTitle = ""
        updateFab()
    }

    // ---------------------------------------------------------------- поиск видео

    /** Каждый запрос страницы: ищем файлы видео и потоки. */
    private fun onNetworkRequest(url: String) {
        if (!url.startsWith("http")) return
        val low = url.lowercase()
        val ext = extOf(url)
        val isHls = ext == "m3u8" || low.contains(".m3u8")
        when {
            isHls -> {
                if (variantUrls.contains(url)) return
                val gen = pageGen
                val referer = pageUrl
                bg.execute { inspectHls(url, referer, gen) }
            }
            ext in videoExt || low.contains("mime=video") -> {
                addItem(MediaItem(url, MediaItem.Kind.FILE, height = guessHeight(url), pageUrl = pageUrl))
            }
        }
    }

    private fun inspectHls(url: String, referer: String, gen: Int) {
        val text = try { Net.readText(url, referer) } catch (_: Exception) { return }
        if (gen != pageGen) return
        if (Hls.isMaster(text)) {
            val variants = Hls.parseMaster(url, text)
            variantUrls.addAll(variants.map { it.url })
            main.post {
                synchronized(found) { variants.forEach { found.remove(it.url) } }
                variants.forEachIndexed { i, v ->
                    addItem(MediaItem(v.url, MediaItem.Kind.HLS, height = v.height,
                        label = if (v.height == 0) "Качество ${i + 1}" else "", pageUrl = referer))
                }
                if (variants.isEmpty()) addItem(MediaItem(url, MediaItem.Kind.HLS, label = "Поток", pageUrl = referer))
            }
        } else if (!variantUrls.contains(url) && text.contains("#EXTINF")) {
            main.post { addItem(MediaItem(url, MediaItem.Kind.HLS, height = guessHeight(url), label = "Поток", pageUrl = referer)) }
        }
    }

    private fun addItem(item: MediaItem) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { addItem(item) }; return }
        val key = item.url.substringBefore('#')
        val existing = synchronized(found) { found[key] }
        if (existing != null) {
            if (existing.height == 0 && item.height > 0) existing.height = item.height
            if (existing.label.isBlank() && item.label.isNotBlank()) existing.label = item.label
            return
        }
        synchronized(found) { found[key] = item }
        updateFab()
        if (item.kind == MediaItem.Kind.FILE && item.sizeBytes < 0) {
            bg.execute { item.sizeBytes = Net.contentLength(item.url, item.pageUrl) }
        }
    }

    private fun videoItems(): List<MediaItem> = synchronized(found) {
        found.values.filter { it.kind != MediaItem.Kind.IMAGE && it.sizeBytes !in 0L..150_000L }
    }.sortedWith(compareByDescending<MediaItem> { it.height }.thenByDescending { it.sizeBytes })

    private fun updateFab() {
        val n = videoItems().size
        fab.text = if (n > 0) "+$n" else "+"
        fab.textSize = if (n > 0) 22f else 30f
    }

    /** Вызывается из страницы через JavaScript. */
    inner class Bridge {
        @JavascriptInterface
        fun onFound(srcs: String, height: Int, title: String) {
            main.post { handleSources(srcs, height, title) }
        }

        @JavascriptInterface
        fun onPlay(srcs: String, height: Int, title: String) {
            main.post {
                handleSources(srcs, height, title)
                val key = srcs.lineSequence().firstOrNull { !it.startsWith("blob:") && it.isNotBlank() } ?: pageUrl
                if (askedKeys.add(key)) {
                    // ждём немного: поток видео часто начинает грузиться чуть позже
                    val gen = pageGen
                    main.postDelayed({ if (gen == pageGen) askOnPlay(key, title) }, 1500)
                }
            }
        }

        @JavascriptInterface
        fun onImages(json: String) {
            main.post { showImagePicker(json) }
        }
    }

    private fun handleSources(srcs: String, height: Int, title: String) {
        if (title.isNotBlank()) pageTitle = title
        val list = srcs.lines().filter { it.isNotBlank() }
        for ((idx, line) in list.withIndex()) {
            val url = line.substringBefore('|').trim()
            val label = line.substringAfter('|', "").trim()
            if (!url.startsWith("http")) continue
            val isHls = extOf(url) == "m3u8" || url.contains(".m3u8")
            if (isHls) {
                if (!variantUrls.contains(url)) { val g = pageGen; val r = pageUrl; bg.execute { inspectHls(url, r, g) } }
                continue
            }
            val h = guessHeight(label).takeIf { it > 0 } ?: guessHeight(url).takeIf { it > 0 } ?: if (idx == 0) height else 0
            addItem(MediaItem(url, MediaItem.Kind.FILE, label = label, height = h, pageUrl = pageUrl))
        }
    }

    // ---------------------------------------------------------------- вопросы «скачать?»

    private fun hostOf(url: String) = try { Uri.parse(url).host ?: "" } catch (_: Exception) { "" }

    private fun mutedHosts(): MutableSet<String> = HashSet(prefs.getStringSet("muted", emptySet()) ?: emptySet())

    private fun askOnPlay(key: String, title: String) {
        if (dialogOpen) return
        if (hostOf(pageUrl) in mutedHosts()) return
        val items = videoItems()
        if (items.isEmpty()) return
        val name = title.ifBlank { pageTitle }
        showQualityDialog(items, "Скачать это видео?", name, allowMute = true, playedKey = key)
    }

    private fun showPlusMenu() {
        val items = videoItems()
        val options = ArrayList<String>()
        if (items.isNotEmpty()) options.add("🎬 Видео на странице (${items.size})")
        options.add("📷 Фото на странице")
        options.add("🔗 Скачать по ссылке")
        options.add("⬇ Мои загрузки")
        val muted = hostOf(pageUrl) in mutedHosts()
        if (muted) options.add("🔔 Снова спрашивать на этом сайте")
        AlertDialog.Builder(this)
            .setTitle(if (items.isEmpty()) "Видео пока не найдено — включи его на странице" else "Что скачать?")
            .setItems(options.toTypedArray()) { _, which ->
                val o = options[which]
                when {
                    o.startsWith("🎬") -> showQualityDialog(items, "Выбери качество", pageTitle, allowMute = false, playedKey = null)
                    o.startsWith("📷") -> web.evaluateJavascript(IMAGES_JS, null)
                    o.startsWith("🔗") -> askLink()
                    o.startsWith("⬇") -> startActivity(Intent(this, DownloadsActivity::class.java))
                    o.startsWith("🔔") -> {
                        val s = mutedHosts(); s.remove(hostOf(pageUrl))
                        prefs.edit().putStringSet("muted", s).apply()
                        Toast.makeText(this, "Буду спрашивать снова", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun showQualityDialog(items: List<MediaItem>, header: String, name: String, allowMute: Boolean, playedKey: String?) {
        val sorted = if (playedKey != null) {
            val played = items.firstOrNull { it.url.substringBefore('#') == playedKey.substringBefore('#') }
            if (played != null && played.height == 0) listOf(played) + (items - played) else items
        } else items
        val labels = sorted.mapIndexed { i, it ->
            val best = if (i == 0) "★ " else ""
            best + it.describe()
        }.toTypedArray()
        dialogOpen = true
        val b = AlertDialog.Builder(this)
            .setTitle(if (name.isBlank()) header else "$header\n$name")
            .setItems(labels) { _, which -> startDownload(sorted[which].also { if (it.title.isBlank()) it.title = name.ifBlank { pageTitle } }) }
            .setNegativeButton("Не надо", null)
            .setOnDismissListener { dialogOpen = false }
        if (allowMute) {
            b.setNeutralButton("Не спрашивать тут") { _, _ ->
                val s = mutedHosts(); s.add(hostOf(pageUrl))
                prefs.edit().putStringSet("muted", s).apply()
                Toast.makeText(this, "На этом сайте больше не спрошу. Кнопка «+» всё равно работает.", Toast.LENGTH_LONG).show()
            }
        }
        b.show()
    }

    private fun askLink() {
        val input = EditText(this).apply { hint = "https://…/video.mp4" }
        AlertDialog.Builder(this)
            .setTitle("Прямая ссылка на видео или фото")
            .setView(input)
            .setPositiveButton("Скачать") { _, _ ->
                val url = input.text.toString().trim()
                if (!url.startsWith("http")) {
                    Toast.makeText(this, "Нужна ссылка, начинающаяся с http", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val ext = extOf(url)
                when {
                    ext == "m3u8" -> startDownload(MediaItem(url, MediaItem.Kind.HLS, pageUrl = url, title = "video"))
                    ext in setOf("jpg", "jpeg", "png", "webp", "gif") -> startDownload(MediaItem(url, MediaItem.Kind.IMAGE, pageUrl = url, title = "photo"))
                    ext in videoExt -> startDownload(MediaItem(url, MediaItem.Kind.FILE, pageUrl = url, title = "video", height = guessHeight(url)))
                    else -> {
                        // обычная страница — открываем её, видео найдётся само
                        web.loadUrl(url)
                        Toast.makeText(this, "Открываю страницу. Включи видео — я спрошу, скачать ли его.", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun askImage(src: String) {
        if (!src.startsWith("http")) {
            Toast.makeText(this, "Эту картинку нельзя скачать", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Скачать фото?")
            .setPositiveButton("Скачать") { _, _ ->
                startDownload(MediaItem(src, MediaItem.Kind.IMAGE, pageUrl = pageUrl, title = pageTitle.ifBlank { "photo" }))
            }
            .setNegativeButton("Нет", null)
            .show()
    }

    private fun showImagePicker(json: String) {
        val arr = try { JSONArray(json) } catch (_: Exception) { JSONArray() }
        if (arr.length() == 0) {
            Toast.makeText(this, "Больших фото на странице не нашлось", Toast.LENGTH_SHORT).show()
            return
        }
        val urls = ArrayList<String>()
        val labels = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            urls.add(o.getString("u"))
            labels.add("${o.optInt("w")}×${o.optInt("h")}  " + o.getString("u").substringBefore('?').substringAfterLast('/').take(40))
        }
        val checked = BooleanArray(urls.size) { true }
        AlertDialog.Builder(this)
            .setTitle("Фото на странице (${urls.size})")
            .setMultiChoiceItems(labels.toTypedArray(), checked) { _, i, c -> checked[i] = c }
            .setPositiveButton("Скачать отмеченные") { _, _ ->
                var n = 0
                urls.forEachIndexed { i, u ->
                    if (checked[i]) { Downloader.start(this, MediaItem(u, MediaItem.Kind.IMAGE, pageUrl = pageUrl, title = pageTitle.ifBlank { "photo" })); n++ }
                }
                Toast.makeText(this, "Скачиваю фото: $n", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun startDownload(item: MediaItem) {
        if (item.title.isBlank()) item.title = pageTitle
        Downloader.start(this, item)
        Toast.makeText(this, "Скачиваю… Смотри в «⬇ Загрузки»", Toast.LENGTH_SHORT).show()
    }

    private val downloadListener: (Downloader.Task) -> Unit = { t ->
        val running = Downloader.tasks.count { it.status == Downloader.Task.Status.RUNNING || it.status == Downloader.Task.Status.WAITING }
        dlButton.text = if (running > 0) "⬇$running" else "⬇"
        when (t.status) {
            Downloader.Task.Status.DONE -> Toast.makeText(this, "Скачано: ${t.file.name}", Toast.LENGTH_SHORT).show()
            Downloader.Task.Status.FAILED -> Toast.makeText(this, "Не скачалось: ${t.error}", Toast.LENGTH_LONG).show()
            else -> {}
        }
    }

    // ---------------------------------------------------------------- системное

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            customView != null -> chrome.onHideCustomView()
            web.canGoBack() -> web.goBack()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        Downloader.listeners.remove(downloadListener)
        web.destroy()
        super.onDestroy()
    }

    companion object {
        /** Следит за видео на странице: какие есть и когда их включают. */
        const val HOOK_JS = """
(function(){
  if (window.__vgHooked) { try{window.__vgScan();}catch(e){} return; }
  window.__vgHooked = true;
  function abs(u){ try{ return new URL(u, location.href).href; }catch(e){ return u||''; } }
  function info(v){
    var s=[];
    try{
      if (v.currentSrc) s.push(abs(v.currentSrc));
      if (v.src && v.src!==v.currentSrc) s.push(abs(v.src));
      var list=v.querySelectorAll('source');
      for (var i=0;i<list.length;i++){
        var x=list[i];
        var lb=x.getAttribute('label')||x.getAttribute('size')||x.getAttribute('res')||x.getAttribute('data-quality')||x.getAttribute('title')||'';
        if (x.src) s.push(abs(x.src)+'|'+lb);
      }
    }catch(e){}
    return s.join('\n');
  }
  function title(){ var t=document.querySelector('meta[property="og:title"]'); return (t&&t.content)||document.title||''; }
  document.addEventListener('play', function(e){
    var v=e.target;
    if (v && v.tagName==='VIDEO'){ try{ VG.onPlay(info(v), v.videoHeight||0, title()); }catch(err){} }
  }, true);
  window.__vgScan = function(){
    var vs=document.querySelectorAll('video');
    for (var i=0;i<vs.length;i++){ try{ VG.onFound(info(vs[i]), vs[i].videoHeight||0, title()); }catch(err){} }
    var og=document.querySelector('meta[property="og:video"],meta[property="og:video:url"],meta[property="og:video:secure_url"]');
    if (og && og.content){ try{ VG.onFound(abs(og.content), 0, title()); }catch(err){} }
  };
  window.__vgScan();
  setInterval(window.__vgScan, 3000);
})();
"""

        /** Собирает большие фото со страницы. */
        const val IMAGES_JS = """
(function(){
  var seen={}, out=[];
  var im=document.images;
  for (var i=0;i<im.length;i++){
    var x=im[i];
    var u=x.currentSrc||x.src;
    if (!u || u.indexOf('http')!==0 || seen[u]) continue;
    if ((x.naturalWidth||0) < 250 || (x.naturalHeight||0) < 250) continue;
    seen[u]=1; out.push({u:u, w:x.naturalWidth, h:x.naturalHeight});
  }
  out.sort(function(a,b){ return b.w*b.h - a.w*a.h; });
  VG.onImages(JSON.stringify(out.slice(0,60)));
})();
"""
    }
}
