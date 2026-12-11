package com.ytremote.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Обёртка над страницей пульта с компа + нативные штуки:
 * несколько компов, поиск в сети, качелька громкости, вибрация, сервис для шторки и виджета.
 */
/** Сколько ждём ответа компа, прежде чем показать «Не могу достучаться». */
private const val LOAD_TIMEOUT_MS = 12000L

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var overlay: LinearLayout
    private lateinit var statusTitle: TextView
    private lateinit var statusText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var buttons: LinearLayout

    private var pendingShare: String? = null
    private var pendingOpen: String? = null   // путь со ссылки на пульт (QR-код): "/?pin=1234"
    private var inFlightShare: String? = null
    private var loadFailed = false
    private var searching = false
    private var autoSearchTried = false
    private var pageReady = false

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Разрешили уведомления — перезапустим сервис, чтобы плеер появился в шторке.
        if (pageReady) {
            RemoteService.stop(this)
            RemoteService.start(this)
        }
    }

    private val server: String? get() = Servers.current(this)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLog.init(this)
        clearWebViewGpuCache()
        buildUi()
        // Сервер могли обновить — страница пульта всегда берётся заново, без старого кеша.
        webView.clearCache(true)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (overlay.visibility != View.VISIBLE && webView.canGoBack()) webView.goBack() else finish()
            }
        })

        // Если приложение подняли из «недавних» или пересоздали — старую ссылку второй раз не шлём.
        val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (savedInstanceState == null && !fromHistory) {
            pendingOpen = extractOpen(intent)
            if (pendingOpen == null) pendingShare = extractShared(intent)
        }

        showStatus("Подключаюсь к ПК…", Servers.currentPc(this)?.name ?: "", busy = true)
        connect()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val open = extractOpen(intent)
        if (open != null) {
            pendingOpen = open
            if (pageReady) {
                RemoteService.stop(this)
                pageReady = false
            }
            showStatus("Подключаюсь к ПК…", Servers.currentPc(this)?.name ?: "", busy = true)
            connect(forceReload = true)
            return
        }
        val shared = extractShared(intent) ?: return
        pendingShare = shared
        connect()
    }

    override fun onResume() {
        super.onResume()
        if (pageReady) RemoteService.start(this)
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ качелька громкости → громкость компа

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (pageReady && overlay.visibility != View.VISIBLE &&
            (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val delta = if (code == KeyEvent.KEYCODE_VOLUME_UP) 4 else -4
                Thread { Servers.volume(this, delta = delta) }.start()
                webView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
            return true  // громкость самого телефона не трогаем
        }
        return super.dispatchKeyEvent(event)
    }

    // ------------------------------------------------------------------ загрузка страницы

    private fun connect(forceReload: Boolean = false) {
        val base = server
        if (base == null) {
            startSearch()
            return
        }
        val open = pendingOpen
        if (open != null) {
            pendingOpen = null
            webView.loadUrl(base + open)
            armLoadTimeout()
            return
        }
        val share = pendingShare
        if (share != null) {
            pendingShare = null
            inFlightShare = share
            webView.loadUrl("$base/?url=" + Uri.encode(share))
            armLoadTimeout()
        } else if (forceReload || loadFailed || webView.url?.startsWith(base) != true) {
            webView.loadUrl(base)
            armLoadTimeout()
        }
    }

    // Комп не ответил за 12 секунд (сменился адрес, брандмауэр молча режет подключения) —
    // не висим с белым экраном, а считаем, что не достучались: дальше поиск компа в сети.
    private val loadTimeout = Runnable {
        webView.stopLoading()
        loadFailed = true
        onPageFailed()
    }

    private fun armLoadTimeout() {
        webView.removeCallbacks(loadTimeout)
        webView.postDelayed(loadTimeout, LOAD_TIMEOUT_MS)
    }

    private fun disarmLoadTimeout() {
        webView.removeCallbacks(loadTimeout)
    }

    /**
     * Кеш видеокарты движка страниц (WebView). Если он испортится, пульт работает, но рисуется
     * белым экраном, и помогает только «Очистить данные». Удаляем его при каждом запуске
     * (до создания WebView) — движок спокойно соберёт заново, вход и настройки не трогаются.
     */
    private fun clearWebViewGpuCache() {
        try {
            val base = java.io.File(applicationInfo.dataDir, "app_webview")
            listOf("Default/GPUCache", "GPUCache", "Default/ShaderCache", "ShaderCache", "Default/GrShaderCache", "GrShaderCache")
                .forEach { java.io.File(base, it).deleteRecursively() }
        } catch (e: Exception) {
        }
    }

    private fun onPageOk() {
        if (searching) return
        inFlightShare = null
        autoSearchTried = false
        hideStatus()
        if (!pageReady) {
            pageReady = true
            askPermissionsOnce()
            RemoteService.start(this)
        }
    }

    private fun onPageFailed() {
        inFlightShare?.let { pendingShare = it }
        inFlightShare = null
        if (!autoSearchTried) {
            autoSearchTried = true
            startSearch()
        } else {
            showStatus(
                "Не могу достучаться до ПК",
                "Проверь, что на компе запущен пульт (значок в трее), а телефон в том же Wi-Fi. " +
                    "Если комп перезагружали — в Windows у сети должен быть тип «Частная»." +
                    (Servers.currentPc(this)?.let { "\n\n${it.name}: ${it.url.removePrefix("http://")}" } ?: ""),
                busy = false
            )
        }
    }

    private fun askPermissionsOnce() {
        val prefs = getSharedPreferences("pult", MODE_PRIVATE)
        if (prefs.getBoolean("asked_permissions", false)) return
        prefs.edit().putBoolean("asked_permissions", true).apply()
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Уведомления")
            .setMessage("Разреши уведомления — тогда музыкой на компе можно управлять из шторки и с экрана блокировки.")
            .setPositiveButton("Ок") { _, _ -> permissionLauncher.launch(missing.toTypedArray()) }
            .setNegativeButton("Не надо", null)
            .show()
    }

    // ------------------------------------------------------------------ поиск компов

    private var searchDialog: AlertDialog? = null
    private var searchCancelled = false

    /** Пульт открыт и виден (не закрыт заглушкой «Ищу…» / «Не могу достучаться»). */
    private fun pageVisible() = pageReady && !loadFailed && overlay.visibility != View.VISIBLE

    /**
     * Поиск компов в сети.
     * Если пульт уже открыт — ищем в маленьком окошке поверх него, страницу не закрываем.
     * «Отмена» в любой момент возвращает туда, где был, и поиск сам заново не начинается.
     */
    private fun startSearch(showPicker: Boolean = false) {
        if (searching) return
        searching = true
        searchCancelled = false
        if (pageVisible()) {
            searchDialog = AlertDialog.Builder(this)
                .setTitle("Ищу компы в сети…")
                .setMessage("Пара секунд")
                .setNegativeButton("Отмена") { _, _ -> searchCancelled = true }
                .setOnCancelListener { searchCancelled = true }
                .show()
        } else {
            showStatus("Ищу ПК в сети…", "Пара секунд", busy = true)
        }
        val preferred = server
        Thread {
            val alive = if (preferred != null && !showPicker) Servers.ping(preferred) else null
            val found = if (alive != null) listOf(alive) else Servers.discover()
            runOnUiThread {
                searching = false
                searchDialog?.dismiss()
                searchDialog = null
                if (isFinishing || isDestroyed) return@runOnUiThread
                for (pc in found) Servers.add(this, pc)
                if (searchCancelled) {
                    restoreAfterSearch()
                    return@runOnUiThread
                }
                when {
                    found.isEmpty() && pageVisible() ->
                        Toast.makeText(this, "Компов с пультом в этой сети не нашлось", Toast.LENGTH_LONG).show()
                    found.isEmpty() -> showNotFound()
                    found.size == 1 && !showPicker -> selectPc(found[0])
                    else -> pickPc(found)
                }
            }
        }.start()
    }

    private fun showNotFound() {
        showStatus(
            "ПК не найден",
            "Запусти пульт на компе и проверь, что телефон в том же Wi-Fi.\n" +
                "Если Windows спрашивала про брандмауэр — нужно разрешить доступ для частных сетей.",
            busy = false
        )
    }

    /** После «Отмены»: пульт был открыт — просто остаёмся в нём, иначе — экран с кнопками (без крутилки). */
    private fun restoreAfterSearch() {
        if (pageVisible()) return
        if (pageReady && !loadFailed) {
            hideStatus()
            return
        }
        showStatus(
            if (server == null) "ПК не выбран" else "Не подключено",
            "Выбери комп из списка, найди его в сети или введи адрес вручную.",
            busy = false
        )
    }

    private fun selectPc(pc: Pc) {
        // Тот же комп и пульт уже открыт — ничего не перезагружаем.
        if (pc.url == server && pageVisible()) return
        val changed = pc.url != server
        Servers.setCurrent(this, pc.url)
        if (changed && pageReady) {
            RemoteService.stop(this)
            pageReady = false
        }
        showStatus("Подключаюсь к ПК…", pc.name, busy = true)
        connect(forceReload = true)
    }

    private fun pickPc(candidates: List<Pc>? = null) {
        val all = (candidates ?: emptyList()) + Servers.list(this)
        val pcs = all.distinctBy { it.url }
        val current = server
        val labels = pcs.map { pc ->
            (if (pc.url == current) "✓ " else "") + pc.name + "  (" + pc.url.removePrefix("http://") + ")"
        }.toMutableList()
        labels.add("🔎 Найти компы в сети")
        labels.add("✏️ Ввести адрес вручную")
        AlertDialog.Builder(this)
            .setTitle("Выбери ПК")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < pcs.size -> selectPc(pcs[which])
                    which == pcs.size -> startSearch(showPicker = true)
                    else -> askAddress()
                }
            }
            .setNegativeButton("Отмена") { _, _ -> restoreAfterSearch() }
            .setOnCancelListener { restoreAfterSearch() }
            .show()
    }

    private fun askAddress() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = "192.168.1.65:5000"
            setText(server?.removePrefix("http://") ?: "")
            setSingleLine()
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Адрес ПК")
            .setMessage("Его видно в окне start_console.bat или в трее")
            .setView(box)
            .setPositiveButton("Подключить") { _, _ ->
                val url = normalizeServer(input.text.toString())
                if (url == null) {
                    Toast.makeText(this, "Не похоже на адрес", Toast.LENGTH_SHORT).show()
                } else {
                    Servers.add(this, Pc(url, "ПК"))
                    autoSearchTried = true
                    selectPc(Pc(url, "ПК"))
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun normalizeServer(raw: String): String? {
        var s = raw.trim().removePrefix("http://").removePrefix("https://").substringBefore('/')
        if (s.isEmpty()) return null
        if (!s.contains(':')) s = "$s:${Servers.DEFAULT_PORT}"
        val uri = Uri.parse("http://$s")
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = if (uri.port > 0) uri.port else Servers.DEFAULT_PORT
        return "http://$host:$port"
    }

    // ------------------------------------------------------------------ «Поделиться»

    /**
     * Открыли ссылку на пульт: QR-код камерой (http://192.168.…:5000/?pin=…) или кнопка
     * «Открыть в приложении» на странице в браузере (pkpult://…). Этот комп становится текущим.
     * Возвращает путь, который открыть на нём, или null, если это не такая ссылка.
     */
    private fun extractOpen(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val data = intent.data ?: return null
        if (data.scheme != "http" && data.scheme != "pkpult") return null
        val host = data.host ?: return null
        val port = if (data.port > 0) data.port else 5000
        val base = "http://$host:$port"
        if (Servers.list(this).none { it.url == base }) Servers.add(this, Pc(base, host))
        Servers.setCurrent(this, base)
        val query = data.encodedQuery
        return if (query.isNullOrEmpty()) "/" else "/?$query"
    }

    private fun extractShared(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND || intent.type?.startsWith("text/") != true) return null
        val raw = intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            ?: return null
        val found = Regex("""https?://\S+""").find(raw)?.value
        if (found == null) {
            Toast.makeText(this, "В том, чем поделились, нет ссылки", Toast.LENGTH_SHORT).show()
            return null
        }
        return found.trimEnd('.', ',', ')', ']', '>', '»')
    }

    // ------------------------------------------------------------------ мост для страницы

    inner class Bridge {
        @JavascriptInterface
        fun haptic(kind: String?) {
            runOnUiThread {
                webView.performHapticFeedback(
                    if (kind == "long") HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.KEYBOARD_TAP
                )
            }
        }

        @JavascriptInterface
        fun switchPc() {
            runOnUiThread { pickPc() }
        }

        @JavascriptInterface
        fun copy(text: String?) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("link", text ?: ""))
            }
        }

        @JavascriptInterface
        fun saveToken(token: String?) {
            val base = server ?: return
            if (!token.isNullOrBlank()) Servers.saveToken(this@MainActivity, base, token)
            runOnUiThread { RemoteService.start(this@MainActivity) }
        }

        // ---- тест-сборка (в обычной сборке ничего не делают)
        @JavascriptInterface
        fun debugInfo(): String = if (DebugLog.enabled) DebugLog.snapshot(this@MainActivity).toString() else ""

        @JavascriptInterface
        fun debugLog(text: String?) {
            if (DebugLog.enabled && !text.isNullOrBlank()) DebugLog.write(this@MainActivity, text)
        }

        @JavascriptInterface
        fun shareLog() {
            if (!DebugLog.enabled) return
            DebugLog.write(this@MainActivity, "SHARE " + DebugLog.snapshot(this@MainActivity))
            val text = DebugLog.tail(this@MainActivity)
            runOnUiThread {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "ПК Пульт TEST — лог")
                    .putExtra(Intent.EXTRA_TEXT, text)
                startActivity(Intent.createChooser(send, "Отправить лог"))
            }
        }

        @JavascriptInterface
        fun iconPack(): String = IconPacks.current(this@MainActivity)

        @JavascriptInterface
        fun setIconPack(id: String) {
            runOnUiThread {
                if (IconPacks.apply(this@MainActivity, id)) {
                    // значок в шторке — из нового пака
                    if (pageReady) {
                        RemoteService.stop(this@MainActivity)
                        RemoteService.start(this@MainActivity)
                    }
                } else {
                    Toast.makeText(this@MainActivity, "Не получилось сменить иконку", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun deviceName(): String = (Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL).trim()
    }

    // ------------------------------------------------------------------ интерфейс

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun buildUi() {
        val bg = Color.parseColor("#0E0E0E")
        window.statusBarColor = bg
        window.navigationBarColor = bg

        webView = WebView(this).apply {
            setBackgroundColor(bg)
            webChromeClient = WebChromeClient()
            isHapticFeedbackEnabled = true
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                mediaPlaybackRequiresUserGesture = true
            }
            addJavascriptInterface(Bridge(), "PultApp")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val base = server ?: return false
                    val target = request.url
                    if (target.host == Uri.parse(base).host) return false
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, target))
                    } catch (e: Exception) {
                    }
                    return true
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    loadFailed = false
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame && !loadFailed) {
                        disarmLoadTimeout()
                        loadFailed = true
                        onPageFailed()
                    }
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    if (request.isForMainFrame && response.statusCode >= 400 && !loadFailed) {
                        disarmLoadTimeout()
                        loadFailed = true
                        onPageFailed()
                    }
                }

                // Движок страницы упал (например, телефону не хватило памяти) — без этого был бы белый экран.
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    DebugLog.write(this@MainActivity, "RENDER_GONE crash=" + detail.didCrash())
                    recreate()
                    return true
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (loadFailed || url == null || url.startsWith("about:")) return
                    DebugLog.count("page_load")
                    disarmLoadTimeout()
                    // Проверяем, что открылся именно пульт: по старому адресу мог ответить чужой сервер
                    // (после перезагрузки роутер выдал адрес компа другому устройству) — тогда был бы белый экран.
                    view.evaluateJavascript("document.getElementById('screen-main') ? 'pult' : 'other'") { res ->
                        if (loadFailed) return@evaluateJavascript
                        if (res != null && res.contains("pult")) {
                            CookieManager.getInstance().flush()
                            onPageOk()
                        } else {
                            loadFailed = true
                            onPageFailed()
                        }
                    }
                }
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)

        statusTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
        }
        statusText = TextView(this).apply {
            setTextColor(Color.parseColor("#AAAAAA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(10))
        }
        progress = ProgressBar(this)
        buttons = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(makeButton("Повторить", "#FF0033") {
                showStatus("Подключаюсь к ПК…", Servers.currentPc(this@MainActivity)?.name ?: "", busy = true)
                connect(forceReload = true)
            })
            addView(makeButton("Найти ПК в сети", "#2E2E2E") { startSearch(showPicker = true) })
            addView(makeButton("Выбрать или ввести адрес", "#2E2E2E") { pickPc() })
        }
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(bg)
            setPadding(dp(28), dp(28), dp(28), dp(28))
            isClickable = true
            addView(statusTitle)
            addView(statusText)
            addView(progress)
            addView(buttons)
        }

        val root = FrameLayout(this)
        root.addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
    }

    private fun makeButton(text: String, color: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor(color))
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply {
                topMargin = dp(10)
            }
            setOnClickListener { onClick() }
        }

    private fun showStatus(title: String, text: String, busy: Boolean) {
        statusTitle.text = title
        statusText.text = text
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        buttons.visibility = if (busy) View.GONE else View.VISIBLE
        overlay.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        overlay.visibility = View.GONE
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
