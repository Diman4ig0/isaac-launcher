package com.diman4ig0.isaaclauncher

import android.content.Context
import android.net.Uri
import com.android.apksig.ApkSigner
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Patches the original port APK entirely on-device.
 *
 * The APK is never recompressed: every unchanged entry is copied as raw compressed bytes
 * from the source central directory, only classes.dex is replaced and the native runtime
 * library is appended. The result is then signed (v2 + v3) with the fork keystore.
 */
object ZipPatcher {
    private const val EOCD_SIG = 0x06054b50
    private const val ZIP64_LOCATOR_SIG = 0x07064b50
    private const val ZIP64_EOCD_SIG = 0x06064b50
    private const val CD_SIG = 0x02014b50
    private const val LFH_SIG = 0x04034b50

    private const val DEX_NAME = "classes.dex"
    private const val LIB_NAME = "lib/arm64-v8a/librepentogon_port.so"
    private const val LIB_ALIGN = 16384

    data class Entry(
        var versionMade: Int,
        var versionNeeded: Int,
        var flags: Int,
        var method: Int,
        var time: Int,
        var date: Int,
        var crc: Long,
        var compSize: Long,
        var uncompSize: Long,
        var name: String,
        var comment: ByteArray,
        var internalAttr: Int,
        var externalAttr: Int,
        var rawDataOffset: Long,
        var newData: ByteArray? = null,
        var storedNew: Boolean = false,
        var newExtra: ByteArray = ByteArray(0),
        var newLocalOffset: Long = 0
    )

    data class PatchResult(val output: File, val entries: Int, val dexSize: Int, val libSize: Int)

    fun patch(context: Context, inputUri: Uri, output: File, log: (String) -> Unit): PatchResult {
        val cache = File(context.cacheDir, "patch-work").apply { mkdirs() }
        val input = File(cache, "input.apk")
        val unsigned = File(cache, "unsigned.apk")
        try {
            log("Копирование исходного APK…")
            context.contentResolver.openInputStream(inputUri)?.use { ins ->
                FileOutputStream(input).use { outs -> ins.copyTo(outs, 1 shl 20) }
            } ?: throw IOException("Не удалось открыть выбранный APK")

            val dex = context.assets.open("classes.dex").use { it.readBytes() }
            val lib = context.assets.open("librepentogon_port.so").use { it.readBytes() }
            log("Модификация APK (dex + Repentogon runtime)…")
            val count = rewrite(input, unsigned, dex, lib)

            log("Подпись APK (v2/v3)…")
            output.parentFile?.mkdirs()
            val tmpOut = File(output.parentFile, output.name + ".tmp")
            sign(context, unsigned, tmpOut)
            if (output.exists()) output.delete()
            if (!tmpOut.renameTo(output)) {
                tmpOut.copyTo(output, overwrite = true)
                tmpOut.delete()
            }
            return PatchResult(output, count, dex.size, lib.size)
        } finally {
            input.delete()
            unsigned.delete()
            cache.delete()
        }
    }

    private fun sign(context: Context, unsigned: File, output: File) {
        val ks = KeyStore.getInstance("PKCS12")
        context.assets.open("fork.keystore").use { ks.load(it, "forkpass".toCharArray()) }
        val key = ks.getKey("fork", "forkpass".toCharArray()) as PrivateKey
        val chain = ks.getCertificateChain("fork").map { it as X509Certificate }
        val signer = ApkSigner.SignerConfig.Builder("fork", key, chain).build()
        ApkSigner.Builder(listOf(signer))
            .setInputApk(unsigned)
            .setOutputApk(output)
            .setV1SigningEnabled(false)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .setMinSdkVersion(26)
            .build()
            .sign()
    }

    private fun le16(b: ByteBuffer, off: Int): Int = b.getShort(off).toInt() and 0xFFFF
    private fun le32(b: ByteBuffer, off: Int): Long = b.getInt(off).toLong() and 0xFFFFFFFFL

    private fun readFully(ch: FileChannel, pos: Long, len: Int): ByteArray {
        val buf = ByteBuffer.allocate(len)
        var p = pos
        while (buf.hasRemaining()) {
            val n = ch.read(buf, p)
            if (n < 0) throw EOFException("Unexpected end of APK at $p")
            p += n
        }
        return buf.array()
    }

    private fun rewrite(input: File, output: File, dex: ByteArray, lib: ByteArray): Int {
        FileInputStream(input).channel.use { inCh ->
            val fileLen = inCh.size()
            val tailLen = minOf(fileLen, 65557L).toInt()
            val tail = readFully(inCh, fileLen - tailLen, tailLen)
            val tb = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
            var eocd = -1
            for (i in tailLen - 22 downTo 0) {
                if (tb.getInt(i) == EOCD_SIG) {
                    eocd = i
                    break
                }
            }
            if (eocd < 0) throw IOException("В файле нет ZIP central directory (не APK?)")

            var entries = le16(tb, eocd + 10)
            var cdSize = le32(tb, eocd + 12)
            var cdOffset = le32(tb, eocd + 16)
            if (entries == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
                val locPos = fileLen - tailLen + eocd - 20
                if (locPos >= 0) {
                    val loc = ByteBuffer.wrap(readFully(inCh, locPos, 20)).order(ByteOrder.LITTLE_ENDIAN)
                    if (loc.getInt(0) == ZIP64_LOCATOR_SIG) {
                        val z64Pos = loc.getLong(8)
                        val z64 = ByteBuffer.wrap(readFully(inCh, z64Pos, 56)).order(ByteOrder.LITTLE_ENDIAN)
                        if (z64.getInt(0) == ZIP64_EOCD_SIG) {
                            entries = z64.getLong(32).toInt()
                            cdSize = z64.getLong(40)
                            cdOffset = z64.getLong(48)
                        }
                    }
                }
            }

            val list = ArrayList<Entry>(entries)
            var p = cdOffset
            for (i in 0 until entries) {
                val h = readFully(inCh, p, 46)
                val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
                if (b.getInt(0) != CD_SIG) throw IOException("Повреждён central directory APK")
                val nameLen = le16(b, 28)
                val extraLen = le16(b, 30)
                val commentLen = le16(b, 32)
                val nameBytes = readFully(inCh, p + 46, nameLen)
                val name = String(nameBytes, Charsets.UTF_8)
                val comment = readFully(inCh, p + 46 + nameLen + extraLen, commentLen)
                val localOffset = le32(b, 42)
                val lh = ByteBuffer.wrap(readFully(inCh, localOffset, 30)).order(ByteOrder.LITTLE_ENDIAN)
                if (lh.getInt(0) != LFH_SIG) throw IOException("Повреждён local header: $name")
                val lNameLen = le16(lh, 26)
                val lExtraLen = le16(lh, 28)
                val e = Entry(
                    versionMade = le16(b, 4),
                    versionNeeded = le16(b, 6),
                    flags = le16(b, 8) and 8.inv(),
                    method = le16(b, 10),
                    time = le16(b, 12),
                    date = le16(b, 14),
                    crc = le32(b, 16),
                    compSize = le32(b, 20),
                    uncompSize = le32(b, 24),
                    name = name,
                    comment = comment,
                    internalAttr = le16(b, 36),
                    externalAttr = b.getInt(38),
                    rawDataOffset = localOffset + 30 + lNameLen + lExtraLen
                )
                if (name == DEX_NAME) {
                    e.newData = dex
                    e.method = 8
                    e.flags = (e.flags or 0x0800) and 8.inv()
                }
                list.add(e)
                p += 46 + nameLen + extraLen + commentLen
            }
            if (list.none { it.name == DEX_NAME }) throw IOException("В APK не найден classes.dex")

            val libExtAttr = list.firstOrNull { it.name.startsWith("lib/") }?.externalAttr ?: 0
            list.add(
                Entry(
                    versionMade = 0x031E,
                    versionNeeded = 20,
                    flags = 0x0800,
                    method = 0,
                    time = 0x0021,
                    date = 0x5A21,
                    crc = 0,
                    compSize = 0,
                    uncompSize = 0,
                    name = LIB_NAME,
                    comment = ByteArray(0),
                    internalAttr = 0,
                    externalAttr = libExtAttr,
                    rawDataOffset = 0,
                    newData = lib,
                    storedNew = true
                )
            )

            FileOutputStream(output).channel.use { outCh ->
                var outPos = 0L
                val buf = ByteArray(1 shl 16)

                fun writeAll(data: ByteArray, off: Int = 0, len: Int = data.size) {
                    var o = off
                    var left = len
                    while (left > 0) {
                        val n = outCh.write(ByteBuffer.wrap(data, o, left))
                        if (n <= 0) throw IOException("write failed")
                        o += n
                        left -= n
                        outPos += n
                    }
                }

                for (e in list) {
                    var compBytes: ByteArray? = null
                    if (e.newData != null) {
                        val crc = CRC32().apply { update(e.newData!!) }.value
                        e.crc = crc
                        e.uncompSize = e.newData!!.size.toLong()
                        if (e.storedNew) {
                            e.method = 0
                            compBytes = e.newData
                            e.compSize = compBytes!!.size.toLong()
                        } else {
                            e.method = 8
                            val def = Deflater(Deflater.DEFAULT_COMPRESSION, true)
                            def.setInput(e.newData)
                            def.finish()
                            val bos = ByteArrayOutputStream(e.newData!!.size + 64)
                            while (!def.finished()) {
                                val n = def.deflate(buf)
                                if (n > 0) bos.write(buf, 0, n)
                            }
                            def.end()
                            compBytes = bos.toByteArray()
                            e.compSize = compBytes!!.size.toLong()
                        }
                    }
                    val nameBytes = e.name.toByteArray(Charsets.UTF_8)
                    val align = if (e.method == 0) {
                        if (e.name.endsWith(".so")) LIB_ALIGN else 4
                    } else 1
                    val base = outPos + 30 + nameBytes.size
                    var padLen = if (align > 1) ((align - (base % align)) % align).toInt() else 0
                    if (padLen in 1..3) padLen += align
                    e.newExtra = if (padLen >= 4) {
                        val ex = ByteBuffer.allocate(padLen).order(ByteOrder.LITTLE_ENDIAN)
                        ex.putShort(0xD935.toShort())
                        ex.putShort((padLen - 4).toShort())
                        ex.array()
                    } else ByteArray(0)
                    if (e.compSize > 0xFFFFFFFFL || e.uncompSize > 0xFFFFFFFFL || outPos > 0xFFFFFFFFL) {
                        throw IOException("APK превышает лимит ZIP32")
                    }
                    e.newLocalOffset = outPos
                    val lh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
                    lh.putInt(LFH_SIG)
                    lh.putShort(20.toShort())
                    lh.putShort((e.flags or (if (nameBytes.any { it.toInt() and 0x80 != 0 }) 0x0800 else 0)).toShort())
                    lh.putShort(e.method.toShort())
                    lh.putShort(e.time.toShort())
                    lh.putShort(e.date.toShort())
                    lh.putInt(e.crc.toInt())
                    lh.putInt(e.compSize.toInt())
                    lh.putInt(e.uncompSize.toInt())
                    lh.putShort(nameBytes.size.toShort())
                    lh.putShort(e.newExtra.size.toShort())
                    writeAll(lh.array())
                    writeAll(nameBytes)
                    if (e.newExtra.isNotEmpty()) writeAll(e.newExtra)

                    if (compBytes != null) {
                        writeAll(compBytes)
                    } else {
                        var remaining = e.compSize
                        var srcPos = e.rawDataOffset
                        while (remaining > 0) {
                            val n = inCh.transferTo(srcPos, remaining, outCh)
                            if (n <= 0) {
                                val chunk = minOf(remaining, buf.size.toLong()).toInt()
                                val data = readFully(inCh, srcPos, chunk)
                                writeAll(data)
                                srcPos += chunk
                                remaining -= chunk
                            } else {
                                srcPos += n
                                remaining -= n
                                outPos += n
                            }
                        }
                    }
                }

                val cdStart = outPos
                for (e in list) {
                    val nameBytes = e.name.toByteArray(Charsets.UTF_8)
                    val h = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
                    h.putInt(CD_SIG)
                    h.putShort(e.versionMade.toShort())
                    h.putShort(e.versionNeeded.toShort())
                    h.putShort((e.flags or (if (nameBytes.any { it.toInt() and 0x80 != 0 }) 0x0800 else 0)).toShort())
                    h.putShort(e.method.toShort())
                    h.putShort(e.time.toShort())
                    h.putShort(e.date.toShort())
                    h.putInt(e.crc.toInt())
                    h.putInt(e.compSize.toInt())
                    h.putInt(e.uncompSize.toInt())
                    h.putShort(nameBytes.size.toShort())
                    h.putShort(e.newExtra.size.toShort())
                    h.putShort(0)
                    h.putShort(0)
                    h.putShort(e.internalAttr.toShort())
                    h.putInt(e.externalAttr)
                    h.putInt(e.newLocalOffset.toInt())
                    writeAll(h.array())
                    writeAll(nameBytes)
                    if (e.newExtra.isNotEmpty()) writeAll(e.newExtra)
                }
                val cdSizeNew = outPos - cdStart
                val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
                eocd.putInt(EOCD_SIG)
                eocd.putShort(0)
                eocd.putShort(0)
                eocd.putShort(list.size.toShort())
                eocd.putShort(list.size.toShort())
                eocd.putInt(cdSizeNew.toInt())
                eocd.putInt(cdStart.toInt())
                eocd.putShort(0)
                writeAll(eocd.array())
                outCh.force(true)
            }
            return list.size
        }
    }
}
