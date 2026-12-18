package com.diman4ig0.isaaclauncher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.ZipInputStream

data class WorkshopItem(
    val id: String,
    val title: String,
    val description: String,
    val previewUrl: String,
    val fileSize: Long,
    val subscriptions: Int,
    val hcontentFile: Long,
    val tags: List<String>
)

class WorkshopManager(private val context: Context, private val steam: SteamManager) {
    companion object {
        const val APP_ID = 250900
        const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    }

    val mediaRoot: File
        get() = File("/storage/emulated/0/Android/media/com.tboi.rebirth/launcher").let {
            if (it.exists() || it.mkdirs()) it else context.getExternalFilesDir("staging")!!
        }
    val modsDir: File get() = File(mediaRoot, "mods")
    val repentogonDir: File get() = File(mediaRoot, "repentogon")

    private fun httpGet(url: String, timeoutMs: Int = 30000): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code: $url")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPost(url: String, body: ByteArray, timeoutMs: Int = 30000): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("Content-Length", body.size.toString())
        }
        try {
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code: $url")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    fun browseIds(page: Int = 1, sort: String = "trend"): List<String> {
        val url = "https://steamcommunity.com/workshop/browse/?appid=$APP_ID&browsesort=$sort&section=readytouseitems&actualsort=$sort&p=$page"
        val html = String(httpGet(url), Charsets.UTF_8)
        val rx = Regex("filedetails/\\?id=(\\d+)")
        val out = LinkedHashSet<String>()
        for (m in rx.findAll(html)) {
            out.add(m.groupValues[1])
            if (out.size >= 30) break
        }
        return out.toList()
    }

    fun details(ids: List<String>): List<WorkshopItem> {
        if (ids.isEmpty()) return emptyList()
        val sb = StringBuilder()
        sb.append("itemcount=").append(ids.size)
        ids.forEachIndexed { i, id ->
            sb.append("&publishedfileids[").append(i).append("]=").append(URLEncoder.encode(id, "UTF-8"))
        }
        val resp = JSONObject(String(httpPost("https://api.steampowered.com/ISteamRemoteStorage/GetPublishedFileDetails/v1/", sb.toString().toByteArray()), Charsets.UTF_8))
        val arr = resp.optJSONObject("response")?.optJSONArray("publishedfiledetails") ?: JSONArray()
        val out = ArrayList<WorkshopItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optInt("result", 1) != 1) continue
            val tags = ArrayList<String>()
            val ta = o.optJSONArray("tags")
            if (ta != null) for (j in 0 until ta.length()) {
                ta.optJSONObject(j)?.optString("tag")?.let { if (it.isNotEmpty()) tags.add(it) }
            }
            out.add(
                WorkshopItem(
                    id = o.optString("publishedfileid"),
                    title = o.optString("title", "(без названия)"),
                    description = o.optString("description", ""),
                    previewUrl = o.optString("preview_url", ""),
                    fileSize = o.optLong("file_size", 0),
                    subscriptions = o.optInt("subscriptions", 0),
                    hcontentFile = o.optString("hcontent_file", "0").toLongOrNull() ?: 0L,
                    tags = tags
                )
            )
        }
        return out
    }

    fun slugFor(item: WorkshopItem): String {
        val base = item.title.lowercase().replace(Regex("[^a-z0-9а-яё]+"), "-").trim('-').take(40).ifEmpty { "mod" }
        return "$base-${item.id}"
    }

    fun downloadZip(url: String, log: (String) -> Unit): ByteArray {
        log("Загрузка с Steam CDN…")
        return httpGet(url, 120000)
    }

    fun installMod(item: WorkshopItem, log: (String) -> Unit): File {
        if (item.hcontentFile == 0L) throw IOException("У мода нет файла (возможно, это коллекция или не Lua-мод)")
        log("Получение ссылки через Steam…")
        val url = steam.ugcUrl(item.hcontentFile)
        val zip = downloadZip(url, log)
        log("Распаковка (${zip.size / 1024} КБ)…")
        val slug = slugFor(item)
        val dest = File(modsDir, slug)
        if (dest.exists()) dest.deleteRecursively()
        dest.mkdirs()
        extractZip(zip, dest)
        if (!File(dest, "main.lua").exists()) {
            // single top-level directory inside the archive?
            val sub = dest.listFiles()?.firstOrNull { it.isDirectory && File(it, "main.lua").exists() }
            if (sub != null) {
                val tmp = File(modsDir, slug + ".tmp")
                if (tmp.exists()) tmp.deleteRecursively()
                sub.renameTo(tmp)
                dest.deleteRecursively()
                tmp.renameTo(dest)
            }
        }
        // metadata.xml / description
        File(dest, ".workshop_id").writeText(item.id)
        File(dest, ".workshop_title").writeText(item.title)
        enableMod(slug)
        log("Установлено: ${item.title} → mods/$slug")
        return dest
    }

    fun enableMod(slug: String) {
        modsDir.mkdirs()
        val f = File(mediaRoot, "mods.txt")
        val lines = f.takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }?.toMutableList() ?: ArrayList()
        if (lines.none { it == "on $slug" || it == "off $slug" }) lines.add("on $slug")
        f.writeText(lines.joinToString("\n") + "\n")
    }

    fun setModEnabled(slug: String, enabled: Boolean) {
        modsDir.mkdirs()
        val f = File(mediaRoot, "mods.txt")
        val lines = f.takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() && !it.endsWith(" $slug") }?.toMutableList() ?: ArrayList()
        lines.add(if (enabled) "on $slug" else "off $slug")
        f.writeText(lines.joinToString("\n") + "\n")
    }

    fun deleteMod(slug: String) {
        File(modsDir, slug).deleteRecursively()
        val f = File(mediaRoot, "mods.txt")
        if (f.exists()) f.writeText(f.readLines().filter { !it.endsWith(" $slug") }.joinToString("\n").let { if (it.isEmpty()) it else "$it\n" })
    }

    fun installedMods(): List<String> {
        val d = modsDir
        if (!d.isDirectory) return emptyList()
        val enabled = File(mediaRoot, "mods.txt").takeIf { it.exists() }?.readLines()?.filter { it.startsWith("on ") }?.map { it.removePrefix("on ") }?.toSet() ?: emptySet()
        return d.listFiles()?.filter { it.isDirectory && File(it, "main.lua").exists() }?.map { dir ->
            val title = File(dir, ".workshop_title").takeIf { it.exists() }?.readText()?.ifBlank { null } ?: dir.name
            "${if (dir.name in enabled) "☑" else "☐"} $title [${dir.name}]"
        } ?: emptyList()
    }

    private fun extractZip(zip: ByteArray, dest: File) {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val e = zis.nextEntry ?: break
                val name = e.name.replace('\\', '/')
                if (name.startsWith("/") || name.contains("..")) continue
                val out = File(dest, name)
                if (e.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { os ->
                        while (true) {
                            val n = zis.read(buf)
                            if (n < 0) break
                            os.write(buf, 0, n)
                        }
                    }
                }
                zis.closeEntry()
            }
        }
        if (!File(dest, "main.lua").exists() && dest.listFiles()?.isEmpty() != false) throw IOException("Архив мода пуст")
    }

    /**
     * Downloads the official REPENTOGON Lua resources (GPL-2.0, fetched at runtime from GitHub)
     * into the launcher staging folder; the fork runtime copies them into the game files dir.
     */
    fun installRepentogon(log: (String) -> Unit): Int {
        log("Получение списка файлов REPENTOGON…")
        val treeJson = JSONObject(String(httpGet("https://api.github.com/repos/TeamREPENTOGON/REPENTOGON/git/trees/main?recursive=1"), Charsets.UTF_8))
        val tree = treeJson.optJSONArray("tree") ?: throw IOException("GitHub API не вернул дерево файлов")
        val prefix = "repentogon/resources/scripts/"
        val files = ArrayList<Pair<String, String>>()
        for (i in 0 until tree.length()) {
            val o = tree.optJSONObject(i) ?: continue
            val p = o.optString("path")
            if (o.optString("type") == "blob" && p.startsWith(prefix) && p.endsWith(".lua") && o.optInt("size", 0) < 512 * 1024) {
                files.add(p to p.removePrefix(prefix))
            }
        }
        if (files.isEmpty()) throw IOException("В репозитории REPENTOGON не найдены Lua-скрипты")
        repentogonDir.mkdirs()
        var done = 0
        for ((path, rel) in files) {
            val data = try {
                httpGet("https://raw.githubusercontent.com/TeamREPENTOGON/REPENTOGON/main/$path", 60000)
            } catch (e: Exception) {
                log("Пропуск $path: ${e.message}")
                continue
            }
            val out = File(repentogonDir, rel)
            out.parentFile?.mkdirs()
            out.writeBytes(data)
            done++
            if (done % 10 == 0 || done == files.size) log("Загружено $done/${files.size}…")
        }
        File(repentogonDir, ".installed").writeText("${System.currentTimeMillis()}\n$done\n")
        log("REPENTOGON Lua-ресурсы установлены: $done файл(ов)")
        return done
    }
}
