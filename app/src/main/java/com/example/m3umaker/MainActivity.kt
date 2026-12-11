package com.example.m3umaker

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import java.io.File

class MainActivity : AppCompatActivity() {
    data class Item(val group: String, val num: Int, val title: String, val url: String)

    private val items = mutableListOf<Item>()
    private lateinit var store: File
    private lateinit var prefs: SharedPreferences
    private var fileUri: Uri? = null

    private lateinit var urlF: EditText
    private lateinit var groupF: EditText
    private lateinit var numF: EditText
    private lateinit var titleF: EditText
    private lateinit var status: TextView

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

    private fun row(vararg v: Pair<android.view.View, Float>) = LinearLayout(this).apply {
        v.forEach { (view, w) -> addView(view, LinearLayout.LayoutParams(0, -2, w)) }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    private fun buildUi() {
        status = TextView(this).apply { textSize = 14f }

        urlF = EditText(this).apply {
            hint = "Ссылка на видео (https://...)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val paste = Button(this).apply { text = "Вставить"; setOnClickListener { pasteUrl() } }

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

        val add = Button(this).apply { text = "Добавить в файл"; setOnClickListener { addItem() } }
        val create = Button(this).apply { text = "Создать файл"; setOnClickListener { pickFile(1) } }
        val open = Button(this).apply { text = "Открыть файл"; setOnClickListener { pickFile(2) } }
        val list = Button(this).apply { text = "Список"; setOnClickListener { showList() } }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            addView(status, MATCH_PARENT, -2)
            addView(row(create to 1f, open to 1f), MATCH_PARENT, -2)
            addView(row(urlF to 4f, paste to 2f), MATCH_PARENT, -2)
            addView(groupF, MATCH_PARENT, -2)
            addView(numF, MATCH_PARENT, -2)
            addView(titleF, MATCH_PARENT, -2)
            addView(add, MATCH_PARENT, -2)
            addView(list, MATCH_PARENT, -2)
        }
        setContentView(ScrollView(this).apply { addView(content) })
        refresh()
    }

    private fun clean(s: String) =
        s.replace('\n', ' ').replace('\t', ' ').replace('"', '\'').trim()

    private fun nextNum(group: String) =
        (items.filter { it.group == group }.maxOfOrNull { it.num } ?: 0) + 1

    private fun pasteUrl() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (t.isNullOrEmpty()) toast("Буфер обмена пуст") else urlF.setText(t)
    }

    private fun addItem() {
        val url = urlF.text.toString().trim()
        if (!url.startsWith("http")) { toast("Нужна ссылка, начинающаяся с http"); return }
        val group = clean(groupF.text.toString()).ifEmpty { "Без группы" }
        val num = numF.text.toString().trim().toIntOrNull() ?: nextNum(group)
        var title = clean(titleF.text.toString())
        if (title.isEmpty()) title = "$group $num"

        items += Item(group, num, title, url)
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
            "#EXTINF:-1 group-title=\"${it.group}\" tvg-chno=\"${it.num}\",${it.title}\n${it.url}"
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

    private val attr = Regex("([\\w-]+)=\"([^\"]*)\"")

    private fun parseM3u(text: String): List<Item> {
        val res = mutableListOf<Item>()
        var meta = ""
        for (raw in text.lines()) {
            val l = raw.trim()
            if (l.startsWith("#EXTINF")) {
                meta = l
            } else if (l.isNotEmpty() && !l.startsWith("#")) {
                val a = attr.findAll(meta).associate { it.groupValues[1] to it.groupValues[2] }
                val title = meta.substringAfterLast(',', "").trim()
                    .ifEmpty { l.substringAfterLast('/').substringBefore('?') }
                res += Item(a["group-title"] ?: "Без группы", a["tvg-chno"]?.toIntOrNull() ?: (res.size + 1), title, l)
                meta = ""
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
        val g = items.lastOrNull()?.group ?: groupF.text.toString()
        numF.setText(nextNum(g).toString())
        refresh()
        toast(if (ok) "Файл подключён" else "Не удалось записать файл")
    }

    private fun refresh() {
        val name = fileUri?.let { Uri.decode(it.toString()).substringAfterLast('/').substringAfterLast(':') }
        status.text = "Файл: ${name ?: "не выбран"}\nЗаписей: ${items.size}"
    }

    private fun showList() {
        val text = if (items.isEmpty()) "Список пуст"
        else sorted().joinToString("\n\n") { "[${it.group}] №${it.num}: ${it.title}\n${it.url}" }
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
        store.writeText(items.joinToString("\n") { "${it.group}\t${it.num}\t${it.title}\t${it.url}" })
    }

    private fun load() {
        if (!store.exists()) return
        store.readLines().forEach { line ->
            val p = line.split("\t", limit = 4)
            val n = p.getOrNull(1)?.toIntOrNull()
            if (p.size == 4 && n != null) items += Item(p[0], n, p[2], p[3])
        }
    }
}
