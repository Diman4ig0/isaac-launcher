package com.diman4ig0.isaaclauncher

import android.content.Context
import android.util.Log
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesAuthSteamclient.EAuthTokenPlatformType
import `in`.dragonbra.javasteam.steam.authentication.AuthSessionDetails
import `in`.dragonbra.javasteam.steam.authentication.AuthPollResult
import `in`.dragonbra.javasteam.steam.authentication.IAuthenticator
import `in`.dragonbra.javasteam.steam.handlers.steamcloud.AppFileInfo
import `in`.dragonbra.javasteam.steam.handlers.steamcloud.SteamCloud
import `in`.dragonbra.javasteam.steam.handlers.steamfriends.SteamFriends
import `in`.dragonbra.javasteam.steam.handlers.steamuser.AnonymousLogOnDetails
import `in`.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails
import `in`.dragonbra.javasteam.steam.handlers.steamuser.SteamUser
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback
import `in`.dragonbra.javasteam.types.UGCHandle
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

class SteamManager(context: Context) {
    companion object {
        const val APP_ID = 250900
        private const val TAG = "IsaacSteam"
    }

    private val prefs = context.getSharedPreferences("steam", Context.MODE_PRIVATE)

    @Volatile
    private var client: SteamClient? = null
    private var callbackManager: CallbackManager? = null
    private var pump: Thread? = null

    @Volatile
    var loggedOn: Boolean = false
        private set
    @Volatile
    var anonymous: Boolean = false
        private set
    @Volatile
    var steamId: Long = 0
        private set
    @Volatile
    var personaName: String? = null
        private set
    @Volatile
    var accountName: String? = null
        private set
    @Volatile
    var clientId: Long = 0
        private set

    var authenticator: IAuthenticator? = null

    fun hasSavedSession(): Boolean = !prefs.getString("refreshToken", null).isNullOrEmpty()
    fun savedAccount(): String = prefs.getString("accountName", "") ?: ""

    fun savedGuardData(): String? = prefs.getString("guardData", null)

    @Synchronized
    fun connect(): SteamClient {
        val existing = client
        if (existing != null && existing.isConnected) return existing
        val c = SteamClient()
        val cm = CallbackManager(c)
        callbackManager = cm
        val connected = CompletableFuture<Boolean>()
        val sub = cm.subscribe(ConnectedCallback::class.java) { connected.complete(true) }
        c.connect()
        pump = Thread({
            try {
                while (!Thread.currentThread().isInterrupted) {
                    cm.runWaitCallbacks(250)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "callback pump stopped: ${t.message}")
            }
        }, "steam-callbacks").apply {
            isDaemon = true
            start()
        }
        try {
            connected.get(25, TimeUnit.SECONDS)
        } finally {
            sub.close()
        }
        client = c
        return c
    }

    private fun cm(): CallbackManager = callbackManager ?: throw IOException("Steam не подключён")

    private fun requireLoggedOn(): SteamClient {
        if (!loggedOn) throw IOException("Сначала войдите в Steam")
        return connect()
    }

    fun loginWithSaved(): LoggedOnCallback {
        val token = prefs.getString("refreshToken", null) ?: throw IOException("Нет сохранённой сессии Steam")
        val account = savedAccount()
        return logOnWithToken(account, token)
    }

    fun login(username: String, password: String, log: (String) -> Unit): LoggedOnCallback {
        val c = connect()
        val details = AuthSessionDetails().apply {
            this.username = username
            this.password = password
            persistentSession = true
            deviceFriendlyName = "Isaac Launcher (Android)"
            platformType = EAuthTokenPlatformType.k_EAuthTokenPlatformType_SteamClient
            guardData = savedGuardData()
            authenticator = this@SteamManager.authenticator
        }
        log("Запрос сессии Steam…")
        val session = c.authentication.beginAuthSessionViaCredentials(details).get(40, TimeUnit.SECONDS)
        clientId = session.clientID
        log("Ожидание подтверждения Steam Guard…")
        val result: AuthPollResult = session.pollingWaitForResult().get(240, TimeUnit.SECONDS)
        prefs.edit()
            .putString("refreshToken", result.refreshToken)
            .putString("accountName", result.accountName)
            .apply {
                val gd = result.newGuardData
                if (gd != null) putString("guardData", gd)
            }
            .apply()
        log("Вход выполнен, подключаюсь к игровому серверу…")
        return logOnWithToken(result.accountName, result.refreshToken)
    }

    private fun logOnWithToken(account: String, token: String): LoggedOnCallback {
        val c = connect()
        val user = c.getHandler(SteamUser::class.java)!!
        val future = CompletableFuture<LoggedOnCallback>()
        val sub = cm().subscribe(LoggedOnCallback::class.java) { future.complete(it) }
        try {
            user.logOn(
                LogOnDetails(
                    username = account,
                    accessToken = token,
                    shouldRememberPassword = true
                )
            )
            val cb = future.get(35, TimeUnit.SECONDS)
            if (cb.result == EResult.OK) {
                loggedOn = true
                anonymous = false
                steamId = cb.clientSteamID?.convertToUInt64() ?: 0
                accountName = account
                personaName = c.getHandler(SteamFriends::class.java)?.getPersonaName()
            } else if (cb.result == EResult.InvalidPassword || cb.result == EResult.AccessDenied ||
                cb.result == EResult.Expired || cb.result == EResult.Revoked || cb.result == EResult.Invalid
            ) {
                prefs.edit().remove("refreshToken").apply()
            }
            return cb
        } finally {
            sub.close()
        }
    }

    fun loginAnonymous(): LoggedOnCallback {
        val c = connect()
        val user = c.getHandler(SteamUser::class.java)!!
        val future = CompletableFuture<LoggedOnCallback>()
        val sub = cm().subscribe(LoggedOnCallback::class.java) { future.complete(it) }
        try {
            user.logOnAnonymous(AnonymousLogOnDetails())
            val cb = future.get(35, TimeUnit.SECONDS)
            if (cb.result == EResult.OK) {
                anonymous = true
                loggedOn = false
                accountName = null
                personaName = null
            }
            return cb
        } finally {
            sub.close()
        }
    }

    fun logout() {
        try {
            client?.getHandler(SteamUser::class.java)?.logOff()
        } catch (_: Throwable) {
        }
        try {
            client?.disconnect()
        } catch (_: Throwable) {
        }
        pump?.interrupt()
        pump = null
        callbackManager = null
        client = null
        loggedOn = false
        anonymous = false
        steamId = 0
        personaName = null
        accountName = null
        prefs.edit().remove("refreshToken").remove("accountName").remove("guardData").apply()
    }

    fun close() {
        try {
            client?.disconnect()
        } catch (_: Throwable) {
        }
        pump?.interrupt()
    }

    // ---------- Steam Cloud (app 250900) ----------

    fun listCloudFiles(): List<AppFileInfo> {
        val cloud = requireLoggedOn().getHandler(SteamCloud::class.java)!!
        return cloud.getAppFileListChange(APP_ID, 0).get(40, TimeUnit.SECONDS).files
    }

    fun downloadCloudFile(name: String): ByteArray {
        val cloud = requireLoggedOn().getHandler(SteamCloud::class.java)!!
        val info = cloud.clientFileDownload(APP_ID, name).get(40, TimeUnit.SECONDS)
        if (info.encrypted) throw IOException("Steam вернул зашифрованный файл")
        val url = (if (info.useHttps) "https" else "http") + "://" + info.urlHost + info.urlPath
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 60000
            for (h in info.requestHeaders) setRequestProperty(h.name, h.value)
        }
        val bytes = try {
            conn.inputStream.use { readLimited(it, 64 * 1024 * 1024) }
        } finally {
            conn.disconnect()
        }
        if (bytes.size != info.fileSize) throw IOException("Размер загруженного файла не совпадает (${bytes.size} != ${info.fileSize})")
        val raw = if (info.rawFileSize != 0 && info.rawFileSize != info.fileSize) unzipSingle(bytes) else bytes
        if (info.shaFile.isNotEmpty()) {
            val sha = MessageDigest.getInstance("SHA-1").digest(raw)
            if (!sha.contentEquals(info.shaFile)) throw IOException("SHA-1 не совпадает")
        }
        return raw
    }

    fun uploadCloudFile(name: String, data: ByteArray) {
        val cloud = requireLoggedOn().getHandler(SteamCloud::class.java)!!
        val sha = MessageDigest.getInstance("SHA-1").digest(data)
        val batch = cloud.beginAppUploadBatch(
            appId = APP_ID,
            machineName = "Isaac Launcher",
            filesToUpload = listOf(name),
            filesToDelete = emptyList(),
            clientId = clientId,
            appBuildId = 0L
        ).get(40, TimeUnit.SECONDS)
        if (batch.batchID == 0L) throw IOException("Steam не выдал batch ID")
        var started = false
        var committed = false
        try {
            val begin = cloud.beginFileUpload(
                appId = APP_ID,
                fileSize = data.size,
                rawFileSize = data.size,
                fileSha = sha,
                timestamp = Date(),
                filename = name,
                uploadBatchId = batch.batchID
            ).get(40, TimeUnit.SECONDS)
            started = true
            if (begin.encryptFile) throw IOException("Steam запросил шифрование файла")
            if (begin.blockRequests.isEmpty()) throw IOException("Steam не вернул блоки загрузки")
            for (block in begin.blockRequests) {
                val off = block.blockOffset.toInt()
                val len = block.blockLength
                if (off < 0 || len < 0 || off + len > data.size) throw IOException("Некорректный блок загрузки")
                val body = if (block.explicitBodyData.isNotEmpty()) block.explicitBodyData else data.copyOfRange(off, off + len)
                val url = (if (block.useHttps) "https" else "http") + "://" + block.urlHost + block.urlPath
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20000
                    readTimeout = 60000
                    requestMethod = when (block.httpMethod) {
                        2 -> "POST"
                        4 -> "PUT"
                        else -> throw IOException("Неподдерживаемый HTTP метод блока ${block.httpMethod}")
                    }
                    doOutput = true
                    setRequestProperty("Content-Type", "application/octet-stream")
                    setRequestProperty("Content-Length", body.size.toString())
                    for (h in block.requestHeaders) setRequestProperty(h.name, h.value)
                }
                try {
                    conn.outputStream.use { it.write(body) }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        val err = conn.errorStream?.use { String(it.readBytes()) } ?: ""
                        throw IOException("Steam CDN отклонил блок: HTTP $code $err")
                    }
                } finally {
                    conn.disconnect()
                }
            }
            val ok = cloud.commitFileUpload(true, APP_ID, sha, name).get(40, TimeUnit.SECONDS)
            committed = true
            if (!ok) throw IOException("Steam вернул file_committed=false")
            cloud.completeAppUploadBatch(APP_ID, batch.batchID, EResult.OK).get(40, TimeUnit.SECONDS)
        } catch (e: Throwable) {
            if (started && !committed) {
                try {
                    cloud.commitFileUpload(false, APP_ID, sha, name).get(15, TimeUnit.SECONDS)
                } catch (_: Throwable) {
                }
            }
            try {
                cloud.completeAppUploadBatch(APP_ID, batch.batchID, EResult.Fail).get(15, TimeUnit.SECONDS)
            } catch (_: Throwable) {
            }
            throw e
        }
    }

    // ---------- Steam UGC (Workshop) ----------

    fun ugcUrl(hcontent: Long): String {
        val c = if (loggedOn) requireLoggedOn() else {
            if (!anonymous) {
                val cb = loginAnonymous()
                if (cb.result != EResult.OK) throw IOException("Анонимный вход Steam не удался: ${cb.result}")
            }
            connect()
        }
        val cloud = c.getHandler(SteamCloud::class.java)!!
        val cb = cloud.requestUGCDetails(UGCHandle(hcontent)).toFuture().get(40, TimeUnit.SECONDS)
        if (cb.result != EResult.OK || cb.url.isEmpty()) throw IOException("Steam не выдал ссылку на UGC: ${cb.result}")
        return cb.url
    }

    private fun unzipSingle(bytes: ByteArray): ByteArray {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null && entry.isDirectory) entry = zis.nextEntry
            if (entry == null) throw IOException("Пустой ZIP в облаке")
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1 shl 16)
            var total = 0
            while (true) {
                val n = zis.read(buf)
                if (n < 0) break
                total += n
                if (total > 64 * 1024 * 1024) throw IOException("Файл из облака слишком большой")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun readLimited(ins: java.io.InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1 shl 16)
        var total = 0
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw IOException("Файл слишком большой")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
