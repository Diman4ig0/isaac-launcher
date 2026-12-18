package com.diman4ig0.isaaclauncher

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import `in`.dragonbra.javasteam.steam.authentication.IAuthenticator
import `in`.dragonbra.javasteam.enums.EResult
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var steam: SteamManager
    private lateinit var ws: WorkshopManager
    private lateinit var cloud: CloudSync
    private lateinit var installer: AppInstaller

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var steamStatus: TextView
    private lateinit var userEdit: EditText
    private lateinit var passEdit: EditText
    private lateinit var slotEdit: EditText
    private lateinit var installAfterPatch: CheckBox
    private lateinit var modsList: LinearLayout
    private lateinit var storageStatus: TextView

    private var lastPatchedApk: File? = null

    private val openDocRequest = 4242
    private var pendingInstallAfterPatch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        steam = SteamManager(this)
        ws = WorkshopManager(this, steam)
        cloud = CloudSync(this, steam, ws)
        installer = AppInstaller(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }

        // ----- header -----
        root.addView(title("Isaac Launcher 0.1"))
        statusView = TextView(this).apply { text = "Готово." }
        root.addView(statusView)

        storageStatus = TextView(this).apply { text = "" }
        root.addView(storageStatus)
        root.addView(Button(this).apply {
            text = "Разрешить доступ к файлам (Android/media)"
            setOnClickListener { requestAllFilesAccess() }
        })

        // ----- section 1: patch & install -----
        root.addView(header("1. Форк игры (Repentogon runtime)"))
        installAfterPatch = CheckBox(this).apply {
            text = "Установить сразу после сборки"
            isChecked = true
        }
        root.addView(installAfterPatch)
        root.addView(Button(this).apply {
            text = "Выбрать APK порта (tboi.apk) и собрать форк"
            setOnClickListener { pickApk() }
        })
        lastPatchedApk = File(getExternalFilesDir("patched"), "isaac-fork.apk").takeIf { it.exists() }
        root.addView(Button(this).apply {
            text = "Установить собранный форк"
            setOnClickListener {
                val f = lastPatchedApk
                if (f == null || !f.exists()) {
                    setStatus("Сначала соберите форк")
                } else if (!installer.canInstall()) {
                    openUnknownSourcesSettings()
                } else {
                    setStatus("Установка форка…")
                    installer.install(f)
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Запустить игру (ru.isaac.port)"
            setOnClickListener { launchGame() }
        })

        // ----- section 2: Steam -----
        root.addView(header("2. Steam (профиль, облако, Workshop)"))
        steamStatus = TextView(this).apply { text = "Не выполнен вход" }
        root.addView(steamStatus)
        root.addView(EditText(this).apply {
            hint = "Логин Steam"
            inputType = InputType.TYPE_CLASS_TEXT
            userEdit = this
        })
        root.addView(EditText(this).apply {
            hint = "Пароль Steam"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            passEdit = this
        })
        root.addView(Button(this).apply {
            text = "Войти в Steam"
            setOnClickListener { doSteamLogin() }
        })
        root.addView(Button(this).apply {
            text = "Выйти / забыть сессию"
            setOnClickListener {
                io.execute {
                    steam.logout()
                    runOnUiThread { steamStatus.text = "Не выполнен вход" }
                }
            }
        })

        // ----- section 3: cloud saves -----
        root.addView(header("3. Сохранения (Steam Cloud, app 250900)"))
        root.addView(EditText(this).apply {
            hint = "Слот (1–3)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("1")
            slotEdit = this
        })
        root.addView(Button(this).apply {
            text = "Статус облака / снимка"
            setOnClickListener {
                io.execute {
                    run {
                        val slot = slot()
                        log(cloud.localSnapshotStatus(slot))
                        try {
                            log(cloud.describeCloud())
                        } catch (e: Throwable) {
                            log("Облако: ${e.message}")
                        }
                    }
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Скачать сохранение из Steam Cloud → в игру"
            setOnClickListener {
                runWithSteam {
                    val n = cloud.pullSlot(slot()) { msg -> log(msg) }
                    log("Скачано файлов: $n. Перезапустите игру — сохранение применится при старте.")
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Выгрузить локальный снимок → в Steam Cloud"
            setOnClickListener {
                runWithSteam {
                    val n = cloud.pushSlot(slot()) { msg -> log(msg) }
                    log("Загружено в облако файлов: $n")
                }
            }
        })

        // ----- section 4: Workshop -----
        root.addView(header("4. Моды (Steam Workshop)"))
        root.addView(Button(this).apply {
            text = "Установить Repentogon (Lua-скрипты)"
            setOnClickListener {
                io.execute {
                    try {
                        log("Установка REPENTOGON…")
                        val n = ws.installRepentogon { msg -> log(msg) }
                        log("Готово: $n Lua-файл(ов) в launcher/repentogon. Применится при следующем запуске игры.")
                    } catch (e: Throwable) {
                        log("Ошибка REPENTOGON: ${e.message}")
                    }
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Популярные моды Workshop"
            setOnClickListener { io.execute { loadWorkshop() } }
        })
        root.addView(Button(this).apply {
            text = "Установленные моды"
            setOnClickListener { io.execute { showInstalled() } }
        })
        modsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(modsList)

        root.addView(header("Журнал"))
        logView = TextView(this).apply {
            textSize = 11f
            setTextIsSelectable(true)
        }
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })

        installer.register { ok, msg -> runOnUiThread { setStatus(msg) } }
        updateStorageStatus()
        if (!Environment.isExternalStorageManager()) {
            requestAllFilesAccess()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        installer.unregister()
        io.execute { steam.close() }
    }

    private fun title(s: String) = TextView(this).apply {
        text = s
        textSize = 22f
        setPadding(0, 12, 0, 12)
    }

    private fun header(s: String) = TextView(this).apply {
        text = s
        textSize = 17f
        setPadding(0, 28, 0, 8)
    }

    private fun setStatus(s: String) {
        runOnUiThread { statusView.text = s }
    }

    private fun log(s: String) {
        runOnUiThread {
            logView.append(s + "\n")
        }
    }

    private fun slot(): Int = slotEdit.text.toString().toIntOrNull()?.coerceIn(1, 3) ?: 1

    private fun updateStorageStatus() {
        val ok = Environment.isExternalStorageManager() ||
            (Build.VERSION.SDK_INT < 30 && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == 0)
        val dir = ws.mediaRoot
        storageStatus.text = if (ok) "Хранилище: доступ есть (${dir.absolutePath})" else "Хранилище: нужен доступ «Все файлы»"
    }

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            if (Environment.isExternalStorageManager()) {
                updateStorageStatus()
                return
            }
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Throwable) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 77)
        }
    }

    override fun onResume() {
        super.onResume()
        updateStorageStatus()
        if (::steamStatus.isInitialized) {
            val saved = steam.savedAccount()
            if (saved.isNotEmpty() && !steam.loggedOn && !steam.anonymous) {
                steamStatus.text = "Сохранённая сессия: $saved (нажмите «Войти» для подключения)"
                userEdit.setText(saved)
            } else if (steam.loggedOn) {
                steamStatus.text = "Вы вошли: ${steam.personaName ?: ""} (${steam.accountName ?: ""})"
            } else if (steam.anonymous) {
                steamStatus.text = "Анонимный вход (Workshop)"
            }
        }
    }

    private fun openUnknownSourcesSettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        } catch (_: Throwable) {
            setStatus("Разрешите установку из неизвестных источников в настройках")
        }
    }

    private fun launchGame() {
        val intent = packageManager.getLaunchIntentForPackage("com.tboi.rebirth")
        if (intent == null) setStatus("Порт com.tboi.rebirth не установлен") else startActivity(intent)
    }

    private fun pickApk() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, openDocRequest)
        } catch (e: Throwable) {
            setStatus("Нет файлового менеджера: ${e.message}")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == openDocRequest && resultCode == Activity.RESULT_OK && data?.data != null) {
            patchApk(data.data!!)
        }
    }

    private fun patchApk(uri: Uri) {
        pendingInstallAfterPatch = installAfterPatch.isChecked
        io.execute {
            try {
                setStatus("Сборка форка…")
                val out = File(getExternalFilesDir("patched"), "isaac-fork.apk")
                val res = ZipPatcher.patch(this, uri, out) { msg -> log(msg) }
                lastPatchedApk = out
                log("Готово: ${res.entries} записей, dex ${res.dexSize} Б, runtime ${res.libSize} Б")
                log("APK: ${out.absolutePath} (${out.length() / 1024 / 1024} МБ)")
                setStatus("Форк собран")
                if (pendingInstallAfterPatch) {
                    runOnUiThread {
                        if (!installer.canInstall()) {
                            setStatus("Нужно разрешить установку из неизвестных источников")
                            openUnknownSourcesSettings()
                        } else {
                            setStatus("Установка форка (заменит com.tboi.rebirth)…")
                            installer.install(out)
                        }
                    }
                }
            } catch (e: Throwable) {
                log("Ошибка сборки: ${e.message}")
                setStatus("Ошибка: ${e.message}")
            }
        }
    }

    private fun runWithSteam(block: (() -> Unit)) {
        io.execute {
            try {
                if (!steam.loggedOn) {
                    if (steam.hasSavedSession()) {
                        log("Переподключение сохранённой сессии Steam…")
                        val cb = if (userEdit.text.isNotEmpty() && userEdit.text.toString() != steam.savedAccount()) {
                            steam.login(userEdit.text.toString(), passEdit.text.toString()) { msg -> log(msg) }
                        } else {
                            steam.loginWithSaved()
                        }
                        if (cb.result != EResult.OK) throw RuntimeException("Steam: ${cb.result}")
                        runOnUiThread { steamStatus.text = "Вы вошли: ${steam.personaName ?: ""} (${steam.accountName ?: ""})" }
                    } else {
                        throw RuntimeException("Сначала войдите в Steam")
                    }
                }
                runOnUiThread {
                    steamStatus.text = "Вы вошли: ${steam.personaName ?: ""} (${steam.accountName ?: ""})"
                }
                block()
            } catch (e: Throwable) {
                log("Steam ошибка: ${e.message ?: e.javaClass.simpleName}")
                setStatus("Ошибка: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun doSteamLogin() {
        val user = userEdit.text.toString().trim()
        val pass = passEdit.text.toString()
        if (user.isEmpty()) {
            setStatus("Введите логин Steam")
            return
        }
        if (pass.isEmpty() && steam.hasSavedSession() && steam.savedAccount() == user) {
            io.execute {
                try {
                    log("Вход по сохранённой сессии Steam…")
                    val cb = steam.loginWithSaved()
                    log("Steam: ${cb.result}")
                    if (cb.result == EResult.OK) {
                        runOnUiThread { steamStatus.text = "Вы вошли: ${steam.personaName ?: ""} (${steam.accountName ?: ""})" }
                    } else if (steam.hasSavedSession()) {
                        log("Требуется пароль — сессия недействительна")
                    }
                } catch (e: Throwable) {
                    log("Steam: ${e.message}")
                }
            }
            return
        }
        if (pass.isEmpty()) {
            setStatus("Введите пароль Steam")
            return
        }
        steam.authenticator = object : IAuthenticator {
            override fun getDeviceCode(previousCodeWasIncorrect: Boolean): CompletableFuture<String> {
                return promptCode("Код Steam Guard (Authenticator)", previousCodeWasIncorrect)
            }

            override fun getEmailCode(email: String?, previousCodeWasIncorrect: Boolean): CompletableFuture<String> {
                return promptCode("Код из письма Steam (${email ?: "email"})", previousCodeWasIncorrect)
            }

            override fun acceptDeviceConfirmation(): CompletableFuture<Boolean> {
                log("Подтвердите вход в приложении Steam Mobile (ожидание)…")
                return CompletableFuture.completedFuture(true)
            }
        }
        io.execute {
            try {
                log("Вход в Steam как $user…")
                val cb = steam.login(user, pass) { msg -> log(msg) }
                log("Steam: ${cb.result}" + (cb.extendedResult?.let { " / $it" } ?: ""))
                if (cb.result == EResult.OK) {
                    runOnUiThread {
                        passEdit.setText("")
                        steamStatus.text = "Вы вошли: ${steam.personaName ?: ""} (${steam.accountName ?: ""})"
                    }
                }
            } catch (e: Throwable) {
                val cause = (e.cause ?: e).message
                log("Steam ошибка: ${e.message}" + (if (cause != null && cause != e.message) " ($cause)" else ""))
            }
        }
    }

    private fun promptCode(titleText: String, wrong: Boolean): CompletableFuture<String> {
        val future = CompletableFuture<String>()
        runOnUiThread {
            val edit = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                hint = "XXXXX"
            }
            val msg = if (wrong) "Предыдущий код неверный. Введите новый код:" else "Введите код:"
            AlertDialog.Builder(this)
                .setTitle(titleText)
                .setMessage(msg)
                .setView(edit)
                .setCancelable(false)
                .setPositiveButton("OK") { _, _ -> future.complete(edit.text.toString().trim()) }
                .show()
        }
        return future
    }

    private fun loadWorkshop() {
        try {
            log("Загрузка популярных модов Workshop (app 250900)…")
            val ids = ws.browseIds(1)
            log("Найдено id: ${ids.size}")
            val items = ws.details(ids)
            log("Получено описаний: ${items.size}")
            runOnUiThread {
                modsList.removeAllViews()
                for (item in items) {
                    modsList.addView(Button(this).apply {
                        text = "${item.title}  [${item.fileSize / 1024} КБ, ${item.subscriptions} подп.]"
                        gravity = Gravity.START
                        setOnClickListener { showModDialog(item) }
                    })
                }
            }
        } catch (e: Throwable) {
            log("Workshop ошибка: ${e.message}")
        }
    }

    private fun showInstalled() {
        val installed = ws.installedMods()
        log("Установленные моды (${installed.size}):")
        installed.forEach { log("  $it") }
        runOnUiThread {
            modsList.removeAllViews()
            for (line in installed) {
                modsList.addView(TextView(this).apply { text = line.toString() })
            }
        }
    }

    private fun showModDialog(item: WorkshopItem) {
        val desc = item.description.replace(Regex("\\[.*?]"), "").take(1200)
        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setMessage("ID: ${item.id}\nТеги: ${item.tags.joinToString()}\nРазмер: ${item.fileSize / 1024} КБ\nПодписок: ${item.subscriptions}\n\n$desc")
            .setPositiveButton("Установить") { _, _ ->
                io.execute {
                    try {
                        ws.installMod(item) { msg -> log(msg) }
                        log("Мод «${item.title}» установлен. Применится при следующем запуске игры.")
                    } catch (e: Throwable) {
                        log("Ошибка установки мода: ${e.message}")
                    }
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }
}
