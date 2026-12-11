package com.example.m3umaker

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.File
import java.net.URI
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {
    data class Item(val group: String, val num: Int, val title: String, val url: String, val logo: String, val ref: String)
    data class Cand(val url: String, val q: Int)
    data class Found(val title: String, val cover: String, val cands: List<Cand>)
    data class Proposal(val page: String, val title: String, val cover: String, val url: String)

    private val items = mutableListOf<Item>()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    private val ua = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36"
    private val vidRx = Regex("""https?:[^\s"'<>\\]+?\.(mp4|m3u8|webm|mkv|mpd|mov)(\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
    private val qRx = Regex("(?<![0-9])(2160|1440|1080|720|480|360|240)(?![0-9])")
    private val attr = Regex("([\\w-]+)=\"([^\"]*)\"")
    private val sniffed: MutableSet<String> = Collections.synchronizedSet(linkedSetOf<String>())
    private val scope = MainScope()
    private var job: Job? = null

    private lateinit var store: File
    private lateinit var prefs: SharedPreferences
    private var fileUri: Uri? = null
    private var web: WebView? = null

    private lateinit var status: TextView
    private lateinit var info: TextView
    private lateinit var progress: ProgressBar
    private lateinit var box: LinearLayout
    private lateinit var siteF: EditText
    private lateinit var dirF: EditText
    private lateinit var dynamic: CheckBox
    private lateinit var urlF: EditText
    private lateinit var groupF: EditText
    private lateinit var numF: EditText
    private lateinit var titleF: EditText

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        val crashFile = File(filesDir, "crash.txt")
        if (crashFile.exists()) {
            val text = crashFile.readText().take(3000)
            crashFile.delete()
            showFatal(text)
            return
        }
        try {
            store = File(filesDir, "items.txt")
            prefs = getSharedPreferences("app", MODE_PRIVATE)
            fileUri = prefs.getString("uri", null)?.let { Uri.parse(it) }
            load()
            buildUi()
        } catch (e: Throwable) {
            showFatal(e.stackTraceToString().take(3000))
        }
    }

    private fun showFatal(text: String) {
        val tv = TextView(this).apply {
            this.text = text
            setTextIsSelectable(true)
            setPadding(24, 24, 24, 24)
        }
        setContentView(ScrollView(this).apply { addView(tv) })
    }

    private fun row(vararg v: Pair<View, Float>) = LinearLayout(this).apply {
        v.forEach { (view, w) -> addView(view, LinearLayout.LayoutParams(0, -2, w)) }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    private fun buildUi() {
        status = TextView(this)
        info = TextView(this).apply { setTextIsSelectable(true) }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        box = LinearLayout(this)

        siteF = EditText(this).apply {
            hint = "Ссылка на сайт (страница каталога)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val pasteSite = Button(this).apply { text = "Вставить"; setOnClickListener { pasteInto(siteF) } }
        dirF = EditText(this).apply { hint = "Директория в ссылках"; setText("/movie/") }
        dynamic = CheckBox(this).apply { text = "Динамический режим (медленнее)" }

        val crawl = Button(this).apply { text = "Найти страницы и проверить"; setOnClickListener { startCrawl() } }
        val single = Button(this).apply { text = "Эта страница: найти 1080p"; setOnClickListener { startSearch() } }
        val covers = Button(this).apply { text = "Обновить обложки"; setOnClickListener { updateCovers() } }
        val stop = Button(this).apply { text = "Стоп"; setOnClickListener { stopJob() } }

        urlF = EditText(this).apply {
            hint = "Или прямая ссылка на видео"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val pasteUrl = Button(this).apply { text = "Вставить"; setOnClickListener { pasteInto(urlF) } }
        groupF = EditText(this).apply {
            hint = "Имя группы"
            setText(items.lastOrNull()?.group ?: "")
        }
        numF = EditText(this).apply {
            hint = "Номер трансляции"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(nextNum(items.lastOrNull()?.group ?: "").toString())
        }
        titleF = EditText(this).apply { hint = "Название (необязательно)" }

        val add = Button(this).apply { text = "Добавить вручную"; setOnClickListener { addItem() } }
        val create = Button(this).apply { text = "Создать файл"; setOnClickListener { pickFile(1) } }
        val open = Button(this).apply { text = "Открыть файл"; setOnClickListener { pickFile(2) } }
        val list = Button(this).apply { text = "Список"; setOnClickListener { showList() } }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            addView(status, MATCH_PARENT, -2)
            addView(row(create to 1f, open to 1f), MATCH_PARENT, -2)
            addView(groupF, MATCH_PARENT, -2)
            addView(numF, MATCH_PARENT, -2)
            addView(titleF, MATCH_PARENT, -2)
            addView(row(siteF to 4f, pasteSite to 2f), MATCH_PARENT, -2)
            addView(dirF, MATCH_PARENT, -2)
            addView(dynamic, MATCH_PARENT, -2)
            addView(crawl, MATCH_PARENT, -2)
            addView(single, MATCH_PARENT, -2)
            addView(row(covers to 3f, stop to 1f), MATCH_PARENT, -2)
            addView(progress, MATCH_PARENT, -2)
            addView(info, MATCH_PARENT, -2)
            addView(row(urlF to 4f, pasteUrl to 2f), MATCH_PARENT, -2)
            addView(add, MATCH_PARENT, -2)
            addView(list, MATCH_PARENT, -2)
            addView(box, MATCH_PARENT, -2)
        }
        setContentView(ScrollView(this).apply { addView(content) })
        refresh()
    }

    private fun clean(s: String) =
        s.replace('\n', ' ').replace('\t', ' ').replace('"', '\'').trim()

    private fun nextNum(group: String) =
        (items.filter { it.group == group }.maxOfOrNull { it.num } ?: 0) + 1

    private fun curGroup() = clean(groupF.text.toString()).ifEmpty { "Без группы" }

    private fun pasteInto(et: EditText) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (t.isNullOrEmpty()) toast("Буфер обмена пуст") else et.setText(t)
    }

    private fun label(q: Int) = if (q > 0) "${q}p" else "качество не указано"

    private fun guess(s: String): Int = qRx.find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun fetch(u: String, ref: String): String {
        val req = Request.Builder().url(u).header("User-Agent", ua).header("Referer", ref).build()
        return client.newCall(req).execute().use { it.body?.string() ?: "" }
    }

    // ---------- загрузка страницы (обычная или через WebView) ----------

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWeb(): WebView = WebView(this).apply {
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 1)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.userAgentString = ua
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                val u = r.url.toString()
                if (vidRx.containsMatchIn(u)) sniffed += u
                return null
            }
        }
    }

    private suspend fun dynamicHtml(u: String): Pair<String, List<String>> {
        val w = web ?: createWeb().also { web = it; box.addView(it) }
        sniffed.clear()
        w.stopLoading()
        w.loadUrl(u)
        delay(4000)
        w.evaluateJavascript(
            "(function(){window.scrollTo(0,document.body.scrollHeight);" +
            "document.querySelectorAll('video').forEach(function(x){x.muted=true;try{x.play()}catch(e){}})})()", null
        )
        delay(5000)
        val html = suspendCancellableCoroutine<String> { cont ->
            w.evaluateJavascript("document.documentElement.outerHTML") { raw ->
                cont.resume(runCatching { JSONArray("[$raw]").getString(0) }.getOrDefault(""))
            }
        }
        return Pair(html, synchronized(sniffed) { sniffed.toList() })
    }

    private suspend fun loadPage(u: String): Pair<String, List<String>> =
        if (dynamic.isChecked) dynamicHtml(u)
        else Pair(withContext(Dispatchers.IO) { fetch(u, u) }, emptyList<String>())

    // ---------- разбор страницы ----------

    private fun coverOf(doc: Document): String {
        var c = doc.select("meta[property=og:image],meta[name=twitter:image]").firstOrNull()?.absUrl("content") ?: ""
        if (c.isEmpty()) c = doc.select("video[poster]").firstOrNull()?.absUrl("poster") ?: ""
        return c
    }

    private fun analyze(html: String, base: String, extra: Collection<String>): Found {
        val doc = Jsoup.parse(html, base)
        val title = clean(doc.select("meta[property=og:title]").attr("content").ifBlank { doc.title() })
        val cover = coverOf(doc)

        val map = linkedMapOf<String, Int>()
        fun put(u: String, q: Int, force: Boolean = false) {
            if (!u.startsWith("http")) return
            if (!force && !vidRx.containsMatchIn(u)) return
            if (q > (map[u] ?: -1)) map[u] = q
        }

        doc.select("video[src],source[src]").forEach {
            val hint = it.attr("label") + " " + it.attr("res") + " " + it.attr("title") + " " +
                it.attr("size") + " " + it.attr("data-res")
            val u = it.absUrl("src")
            put(u, guess(hint).takeIf { x -> x > 0 } ?: guess(u), true)
        }
        doc.select("meta[property^=og:video]").forEach { put(it.attr("content"), guess(it.attr("content"))) }
        doc.select("a[href]").forEach { put(it.absUrl("href"), guess(it.absUrl("href"))) }

        val text = html.replace("\\/", "/")
        for (m in vidRx.findAll(text)) {
            val u = m.value
            var q = guess(u)
            if (q == 0) {
                val s = maxOf(0, m.range.first - 60)
                val e = minOf(text.length, m.range.last + 30)
                q = guess(text.substring(s, e).replace(u, ""))
            }
            put(u, q)
        }
        extra.forEach { put(it, guess(it)) }

        val out = mutableListOf<Cand>()
        var fetched = 0
        for ((u, q) in map) {
            out += Cand(u, q)
            if (u.contains(".m3u8", true) && fetched < 5) {
                fetched++
                try {
                    val body = fetch(u, base)
                    if (body.contains("#EXT-X-STREAM-INF")) {
                        val lines = body.lines()
                        for (i in lines.indices) {
                            if (lines[i].startsWith("#EXT-X-STREAM-INF")) {
                                val h = Regex("RESOLUTION=\\d+x(\\d+)").find(lines[i])
                                    ?.groupValues?.get(1)?.toIntOrNull() ?: 0
                                val next = lines.drop(i + 1)
                                    .firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim() ?: continue
                                out += Cand(URI(u).resolve(next).toString(), h)
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }
        return Found(title, cover, out.distinctBy { it.url }.sortedByDescending { it.q })
    }

    private fun collectLinks(html: String, base: String, dir: String): List<String> {
        val doc = Jsoup.parse(html, base)
        val host = runCatching { URI(base).host }.getOrNull()
        return doc.select("a[href]")
            .map { it.absUrl("href").substringBefore('#') }
            .filter {
                it.startsWith("http") && it.contains(dir, true) &&
                    runCatching { URI(it).host }.getOrNull() == host
            }
            .distinct().take(300)
    }

    // ---------- управление задачами ----------

    private fun site(): String? {
        var u = siteF.text.toString().trim()
        if (u.isEmpty()) { toast("Вставьте ссылку на сайт"); return null }
        if (!u.startsWith("http")) u = "https://$u"
        return u
    }

    private fun busy(): Boolean {
        if (job?.isActive == true) { toast("Идёт работа. Нажмите «Стоп»"); return true }
        return false
    }

    private fun begin(msg: String) { progress.visibility = View.VISIBLE; info.text = msg }
    private fun end() { progress.visibility = View.GONE }

    private fun stopJob() {
        job?.cancel()
        end()
        info.text = "Остановлено"
    }

    private fun startSearch() {
        val u = site() ?: return
        if (busy()) return
        begin("Ищу видео...")
        job = scope.launch {
            try {
                val (html, extra) = loadPage(u)
                val f = withContext(Dispatchers.IO) { analyze(html, u, extra) }
                showFound(f, u)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                end(); info.text = "Ошибка: ${e.message}"
            }
        }
    }

    private fun startCrawl() {
        val u = site() ?: return
        if (busy()) return
        val dir = dirF.text.toString().trim().ifEmpty { "/movie/" }
        begin("Ищу ссылки с «$dir»...")
        job = scope.launch {
            try {
                val (html, _) = loadPage(u)
                val links = withContext(Dispatchers.IO) { collectLinks(html, u, dir) }
                end()
                if (links.isEmpty()) {
                    info.text = "Страниц с «$dir» не найдено. Попробуйте динамический режим."
                } else {
                    info.text = "Найдено страниц: ${links.size}"
                    pickPages(links) { chosen ->
                        if (chosen.isNotEmpty()) {
                            begin("Начинаю проверку...")
                            job = scope.launch { processPages(chosen) }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                end(); info.text = "Ошибка: ${e.message}"
            }
        }
    }

    private suspend fun processPages(pages: List<String>) {
        val proposals = mutableListOf<Proposal>()
        var noHd = 0; var failed = 0; var known = 0
        try {
            for ((i, p) in pages.withIndex()) {
                if (items.any { it.ref == p }) { known++; continue }
                info.text = "Проверяю ${i + 1}/${pages.size}\n${p.takeLast(70)}\nНайдено 1080p: ${proposals.size}"
                try {
                    val (html, extra) = loadPage(p)
                    val f = withContext(Dispatchers.IO) { analyze(html, p, extra) }
                    val c = f.cands.firstOrNull { it.q == 1080 }
                    if (c == null) noHd++
                    else if (proposals.none { it.url == c.url } && items.none { it.url == c.url })
                        proposals += Proposal(p, f.title, f.cover, c.url)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed++
                }
                delay(800)
            }
        } finally {
            end()
        }
        info.text = "Готово. 1080p найдено: ${proposals.size}, без 1080p: $noHd, " +
            "уже в списке: $known, ошибок: $failed"
        if (proposals.isNotEmpty()) confirmProposals(proposals)
    }

    private fun updateCovers() {
        if (busy()) return
        val targets = items.withIndex().filter { it.value.logo.isEmpty() }
        if (targets.isEmpty()) { toast("У всех записей уже есть обложки"); return }
        begin("Обновляю обложки...")
        job = scope.launch {
            var ok = 0; var noSrc = 0; var fail = 0
            try {
                for ((n, iv) in targets.withIndex()) {
                    val idx = iv.index
                    val item = iv.value
                    val src = item.ref.ifEmpty { if (vidRx.containsMatchIn(item.url)) "" else item.url }
                    info.text = "Обложки ${n + 1}/${targets.size}\n${item.title}"
                    if (src.isEmpty()) { noSrc++; continue }
                    try {
                        val (html, _) = loadPage(src)
                        val cover = withContext(Dispatchers.IO) { coverOf(Jsoup.parse(html, src)) }
                        if (cover.isNotEmpty() && items.getOrNull(idx) == item) {
                            items[idx] = item.copy(logo = cover)
                            ok++
                        } else fail++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        fail++
                    }
                    delay(500)
                }
            } finally {
                persist(); writeFile(); refresh(); end()
                info.text = "Обложки: добавлено $ok, без источника $noSrc, не найдено или ошибок $fail"
            }
        }
    }

    // ---------- диалоги ----------

    private fun pickPages(links: List<String>, onOk: (List<String>) -> Unit) {
        val checked = BooleanArray(links.size) { true }
        val labels = links.map { runCatching { URI(it).rawPath }.getOrNull()?.takeLast(80) ?: it.takeLast(80) }
            .toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Страниц найдено: ${links.size}")
            .setMultiChoiceItems(labels, checked) { _, i, c -> checked[i] = c }
            .setPositiveButton("Проверить выбранные") { _, _ ->
                onOk(links.filterIndexed { i, _ -> checked[i] })
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun confirmProposals(list: List<Proposal>) {
        val checked = BooleanArray(list.size) { true }
        val labels = list.map {
            val t = clean(it.title).ifEmpty { it.page.takeLast(60) }
            val c = if (it.cover.isEmpty()) " (без обложки)" else ""
            "1080p · $t$c"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Добавить в список?")
            .setMultiChoiceItems(labels, checked) { _, i, c -> checked[i] = c }
            .setPositiveButton("Добавить выбранные") { _, _ ->
                addProposals(list.filterIndexed { i, _ -> checked[i] })
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun addProposals(list: List<Proposal>) {
        if (list.isEmpty()) return
        val group = curGroup()
        list.forEach { p ->
            val num = nextNum(group)
            val title = clean(p.title).ifEmpty { "$group $num" }
            items += Item(group, num, title, p.url, p.cover, p.page)
        }
        persist()
        val ok = writeFile()
        groupF.setText(group)
        numF.setText(nextNum(group).toString())
        refresh()
        toast(
            when {
                fileUri == null -> "Добавлено ${list.size}. Файл не выбран: нажмите «Создать файл»"
                ok -> "Добавлено в файл: ${list.size}"
                else -> "Добавлено, но записать файл не удалось"
            }
        )
    }

    private fun showFound(f: Found, page: String) {
        end()
        if (f.cands.isEmpty()) {
            info.text = "Видео не найдено. Включите динамический режим и повторите."
            return
        }
        info.text = "Найдено вариантов: ${f.cands.size}"
        val best = f.cands.firstOrNull { it.q == 1080 }
        if (best != null) confirmDialog(f, page, best) else chooseDialog(f, page, "1080p не найдено. Выберите вариант")
    }

    private fun confirmDialog(f: Found, page: String, c: Cand) {
        val iv = ImageView(this).apply {
            adjustViewBounds = true
            maxHeight = 600
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val tv = TextView(this).apply {
            text = "${f.title}\nКачество: ${label(c.q)}\n${c.url}"
            setPadding(0, 16, 0, 0)
        }
        val v = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 16, 32, 0)
            addView(iv, MATCH_PARENT, -2)
            addView(tv, MATCH_PARENT, -2)
        }
        loadCover(f.cover, iv)
        AlertDialog.Builder(this)
            .setTitle("Добавить в список?")
            .setView(v)
            .setPositiveButton("Добавить") { _, _ -> addItem(c.url, f.cover, f.title, page) }
            .setNeutralButton("Другое качество") { _, _ -> chooseDialog(f, page, "Выберите качество") }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun chooseDialog(f: Found, page: String, title: String) {
        val labels = f.cands.map { "${label(it.q)}  ${it.url.takeLast(70)}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels) { _, i -> confirmDialog(f, page, f.cands[i]) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun loadCover(u: String, iv: ImageView) {
        if (u.isEmpty()) return
        scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching {
                    val req = Request.Builder().url(u).header("User-Agent", ua).build()
                    client.newCall(req).execute().use {
                        val o = BitmapFactory.Options().apply { inSampleSize = 2 }
                        BitmapFactory.decodeStream(it.body?.byteStream(), null, o)
                    }
                }.getOrNull()
            }
            if (bmp != null) iv.setImageBitmap(bmp)
        }
    }

    // ---------- список и файл ----------

    private fun addItem(urlOverride: String? = null, logo: String = "", titleHint: String = "", ref: String = "") {
        val url = (urlOverride ?: urlF.text.toString()).trim()
        if (!url.startsWith("http")) { toast("Нужна ссылка, начинающаяся с http"); return }
        val group = curGroup()
        val num = numF.text.toString().trim().toIntOrNull() ?: nextNum(group)
        var title = clean(titleF.text.toString())
        if (title.isEmpty()) title = clean(titleHint)
        if (title.isEmpty()) title = "$group $num"

        items += Item(group, num, title, url, logo, ref)
        persist()
        val ok = writeFile()

        urlF.setText("")
        titleF.setText("")
        groupF.setText(group)
        numF.setText(nextNum(group).toString())
        refresh()
        toast(
            when {
                fileUri == null -> "Добавлено. Файл не выбран: нажмите «Создать файл»"
                ok -> "Добавлено в файл: $group, №$num"
                else -> "Добавлено, но записать файл не удалось"
            }
        )
    }

    private fun sorted() = items.sortedWith(compareBy<Item>({ it.group }, { it.num }))

    private fun buildM3u(): String =
        "#EXTM3U\n" + sorted().joinToString("\n") {
            val logo = if (it.logo.isNotEmpty()) " tvg-logo=\"${it.logo.replace("\"", "%22")}\"" else ""
            val ref = if (it.ref.isNotEmpty()) "#EXTVLCOPT:http-referrer=${it.ref}\n" else ""
            "#EXTINF:-1 group-title=\"${it.group}\" tvg-chno=\"${it.num}\"$logo,${it.title}\n$ref${it.url}"
        } + "\n"

    private fun writeFile(): Boolean {
        val u = fileUri ?: return false
        return try {
            contentResolver.openOutputStream(u, "wt")?.use { it.write(buildM3u().toByteArray()) }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun parseM3u(text: String): List<Item> {
        val res = mutableListOf<Item>()
        var meta = ""
        var ref = ""
        for (raw in text.lines()) {
            val l = raw.trim()
            if (l.startsWith("#EXTINF")) {
                meta = l
            } else if (l.startsWith("#EXTVLCOPT:http-referrer=")) {
                ref = l.substringAfter("=")
            } else if (l.isNotEmpty() && !l.startsWith("#")) {
                val a = attr.findAll(meta).associate { it.groupValues[1] to it.groupValues[2] }
                val title = meta.substringAfterLast(',', "").trim()
                    .ifEmpty { l.substringAfterLast('/').substringBefore('?') }
                res += Item(
                    a["group-title"] ?: "Без группы",
                    a["tvg-chno"]?.toIntOrNull() ?: (res.size + 1),
                    title, l, a["tvg-logo"] ?: "", ref
                )
                meta = ""
                ref = ""
            }
        }
        return res
    }

    private fun pickFile(code: Int) {
        val i = if (code == 1) Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            type = "audio/x-mpegurl"
            putExtra(Intent.EXTRA_TITLE, "playlist.m3u")
        } else Intent(Intent.ACTION_OPEN_DOCUMENT).apply { type = "*/*" }
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
        startActivityForResult(i, code)
    }

    override fun onActivityResult(rc: Int, res: Int, data: Intent?) {
        super.onActivityResult(rc, res, data)
        if ((rc != 1 && rc != 2) || res != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {}
        fileUri = uri
        prefs.edit().putString("uri", uri.toString()).apply()

        if (rc == 2) {
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                val parsed = parseM3u(text)
                if (parsed.isNotEmpty()) {
                    items.clear()
                    items.addAll(parsed)
                    persist()
                }
            } catch (e: Exception) {
                toast("Не удалось прочитать файл: ${e.message}")
            }
        }
        val ok = writeFile()
        numF.setText(nextNum(groupF.text.toString().trim()).toString())
        refresh()
        toast(if (ok) "Файл подключён" else "Не удалось записать файл")
    }

    private fun refresh() {
        val name = fileUri?.let { Uri.decode(it.toString()).substringAfterLast('/').substringAfterLast(':') }
        val noLogo = items.count { it.logo.isEmpty() }
        status.text = "Файл: ${name ?: "не выбран"}\nЗаписей: ${items.size}, без обложки: $noLogo"
    }

    private fun showList() {
        val text = if (items.isEmpty()) "Список пуст"
        else sorted().joinToString("\n\n") {
            "[${it.group}] №${it.num}: ${it.title}" +
                (if (it.logo.isNotEmpty()) " (с обложкой)" else "") + "\n${it.url}"
        }
        AlertDialog.Builder(this)
            .setTitle("Записи (${items.size})")
            .setMessage(text)
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Удалить последнюю") { _, _ ->
                if (items.isNotEmpty()) {
                    items.removeAt(items.lastIndex)
                    persist(); writeFile(); refresh()
                }
            }
            .setNegativeButton("Очистить всё") { _, _ ->
                AlertDialog.Builder(this)
                    .setMessage("Удалить все записи?")
                    .setPositiveButton("Да") { _, _ ->
                        items.clear()
                        persist(); writeFile(); refresh()
                        numF.setText("1")
                    }
                    .setNegativeButton("Нет", null)
                    .show()
            }
            .show()
    }

    private fun persist() {
        store.writeText(items.joinToString("\n") {
            "${it.group}\t${it.num}\t${it.title}\t${it.url}\t${it.logo}\t${it.ref}"
        })
    }

    private fun load() {
        if (!store.exists()) return
        store.readLines().forEach { line ->
            val p = line.split("\t", limit = 6)
            val n = p.getOrNull(1)?.toIntOrNull()
            if (p.size == 6 && n != null) items += Item(p[0], n, p[2], p[3], p[4], p[5])
        }
    }

    override fun onDestroy() {
        scope.cancel()
        web?.destroy()
        super.onDestroy()
    }
} 
