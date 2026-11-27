package com.colorbits.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class DecodedFile(val name: String, val data: ByteArray)

class WrongPasswordException : Exception("Contraseña incorrecta (o datos alterados)")
class CorruptException(msg: String) : Exception(msg)

/**
 * Contenedor: "CBX1" | iter u32 | salt[16] | iv[12] | AES-256-GCM(texto) ;
 * texto: "CBF1" | flags u8 | nameLen u16 | nombre | tamaño u64 | sha256[32] | cuerpo (gzip si flags&1)
 */
object Container {
    fun open(container: ByteArray, password: String): DecodedFile {
        if (container.size < 36 + 16 || container[0] != 'C'.code.toByte() || container[1] != 'B'.code.toByte() ||
            container[2] != 'X'.code.toByte() || container[3] != '1'.code.toByte()) throw CorruptException("Formato desconocido")
        val iter = u32(container, 4).toInt()
        if (iter <= 0 || iter > 10_000_000) throw CorruptException("Parámetros inválidos")
        val salt = container.copyOfRange(8, 24)
        val iv = container.copyOfRange(24, 36)
        val key = pbkdf2(password.toByteArray(Charsets.UTF_8), salt, iter)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val plain = try {
            cipher.doFinal(container, 36, container.size - 36)
        } catch (e: AEADBadTagException) {
            throw WrongPasswordException()
        }
        if (plain.size < 47 || String(plain, 0, 4, Charsets.US_ASCII) != "CBF1") throw CorruptException("Contenido inválido")
        val flags = plain[4].toInt()
        val nameLen = ((plain[5].toInt() and 255) shl 8) or (plain[6].toInt() and 255)
        var p = 7
        val name = String(plain, p, nameLen, Charsets.UTF_8); p += nameLen
        val size = (u32(plain, p) shl 32) or u32(plain, p + 4); p += 8
        val sha = plain.copyOfRange(p, p + 32); p += 32
        var body = plain.copyOfRange(p, plain.size)
        if (flags and 1 != 0) body = gunzip(body)
        if (body.size.toLong() != size) throw CorruptException("Tamaño no coincide")
        if (!MessageDigest.getInstance("SHA-256").digest(body).contentEquals(sha)) throw CorruptException("SHA-256 no coincide")
        return DecodedFile(name, body)
    }

    private fun u32(b: ByteArray, i: Int): Long =
        ((b[i].toLong() and 255) shl 24) or ((b[i + 1].toLong() and 255) shl 16) or
                ((b[i + 2].toLong() and 255) shl 8) or (b[i + 3].toLong() and 255)

    private fun gunzip(b: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(b.size * 3)
        GZIPInputStream(ByteArrayInputStream(b)).use { it.copyTo(out) }
        return out.toByteArray()
    }

    /** PBKDF2-HMAC-SHA256, 32 bytes (contraseña en UTF-8, igual que WebCrypto). */
    fun pbkdf2(pw: ByteArray, salt: ByteArray, iter: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (pw.isEmpty()) ByteArray(1) else pw, "HmacSHA256"))
        mac.update(salt)
        mac.update(byteArrayOf(0, 0, 0, 1))
        var u = mac.doFinal()
        val t = u.copyOf()
        for (i in 1 until iter) {
            u = mac.doFinal(u)
            for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
        }
        return t
    }
}

/** Reúne las partes de un archivo (identificado por fileId). */
class Assembler {
    var fileId: Long = -1; private set
    var count = 0; private set
    private var totalLen = 0
    private var capacity = 0
    private var parts: Array<ByteArray?> = emptyArray()
    var received = 0; private set

    val complete get() = count > 0 && received == count

    fun has(id: Long, idx: Int) = id == fileId && idx < parts.size && parts[idx] != null

    /** true si la parte es nueva. Si llega otro archivo distinto, se reinicia. */
    fun add(f: FrameResult): Boolean {
        val chunk = f.chunk ?: return false
        if (f.fileId != fileId || f.count != count || f.totalLen != totalLen) {
            fileId = f.fileId; count = f.count; totalLen = f.totalLen; capacity = f.capacity
            parts = arrayOfNulls(count); received = 0
        }
        if (parts[f.index] != null) return false
        parts[f.index] = chunk
        received++
        return true
    }

    fun missing(): List<Int> = parts.indices.filter { parts[it] == null }

    fun assemble(): ByteArray {
        val out = ByteArray(totalLen)
        for (i in parts.indices) {
            val p = parts[i] ?: throw IllegalStateException("Falta la parte ${i + 1}")
            System.arraycopy(p, 0, out, i * capacity, p.size)
        }
        return out
    }

    fun reset() { fileId = -1; count = 0; parts = emptyArray(); received = 0 }
}
