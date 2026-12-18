package com.diman4ig0.isaaclauncher

import android.content.Context
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CloudSync(private val context: Context, private val steam: SteamManager, private val ws: WorkshopManager) {
    companion object {
        val SAVE_RE = Regex("^rep\\+?(persistentgamedata|gamestate)[1-3]\\.dat$")
        val SLOTS = intArrayOf(1, 2, 3)
    }

    val savesRoot: File get() = File(ws.mediaRoot, "saves")
    val applyDir: File get() = File(savesRoot, "apply")
    val snapshotDir: File get() = File(savesRoot, "snapshot")

    data class CloudFile(val name: String, val size: Int, val timestamp: Date)

    fun cloudFiles(): List<CloudFile> {
        return steam.listCloudFiles()
            .filter { SAVE_RE.matches(it.filename) && it.filename.startsWith("rep_") }
            .map { CloudFile(it.filename, it.rawFileSize, it.timestamp) }
            .sortedBy { it.name }
    }

    fun describeCloud(): String {
        val files = cloudFiles()
        if (files.isEmpty()) return "В Steam Cloud нет файлов сохранений Isaac (app 250900)."
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        return files.joinToString("\n") { "${it.name}  ${it.size} Б  ${fmt.format(it.timestamp)}" }
    }

    /** Downloads cloud saves for the given slot into the staging apply dir (applied at next game launch). */
    fun pullSlot(slot: Int, log: (String) -> Unit): Int {
        if (slot !in 1..3) throw IllegalArgumentException("slot")
        val want = listOf("rep_persistentgamedata$slot.dat", "rep_gamestate$slot.dat")
        val cloudNames = cloudFiles().map { it.name }.toSet()
        val targets = want.filter { it in cloudNames }
        if (targets.isEmpty()) throw IOException("В облаке нет сохранений для слота $slot")
        applyDir.mkdirs()
        var n = 0
        for (name in targets) {
            log("Скачивание $name из Steam Cloud…")
            val data = steam.downloadCloudFile(name)
            File(applyDir, name).writeBytes(data)
            n++
            log("  ${data.size} Б → будет применено при следующем запуске игры")
        }
        if (targets.contains("rep_persistentgamedata$slot.dat") && !targets.contains("rep_gamestate$slot.dat")) {
            File(applyDir, "rep_gamestate$slot.dat").delete()
        }
        return n
    }

    fun localSnapshotStatus(slot: Int): String {
        val p = File(snapshotDir, "rep_persistentgamedata$slot.dat")
        if (!p.exists()) return "Снимок слота $slot отсутствует. Запустите игру один раз через лаунчер — она снимет копию сохранений."
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val g = File(snapshotDir, "rep_gamestate$slot.dat")
        return "Снимок слота $slot: ${p.length()} Б, изменён ${fmt.format(Date(p.lastModified()))}" +
            (if (g.exists()) ", gamestate ${g.length()} Б" else "")
    }

    /** Uploads the local snapshot of a slot to Steam Cloud. */
    fun pushSlot(slot: Int, log: (String) -> Unit): Int {
        val p = File(snapshotDir, "rep_persistentgamedata$slot.dat")
        if (!p.exists()) throw IOException("Нет снимка слота $slot — сначала запустите игру через лаунчер")
        val names = listOf("rep_persistentgamedata$slot.dat", "rep_gamestate$slot.dat")
        var n = 0
        for (name in names) {
            val f = File(snapshotDir, name)
            if (!f.exists() || f.length() == 0L) continue
            val data = f.readBytes()
            log("Загрузка $name в Steam Cloud (${data.size} Б)…")
            steam.uploadCloudFile(name, data)
            log("  $name загружен")
            n++
        }
        return n
    }
}
