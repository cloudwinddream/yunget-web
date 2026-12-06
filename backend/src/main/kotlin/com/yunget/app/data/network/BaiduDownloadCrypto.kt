/*
 * YunX (云析) - A network drive share-link parser and high-speed downloader for Android.
 * Copyright (C) 2026 CYQawa
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.yunget.app.data.network

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * 百度下载协议中用到的纯计算（仅签名部分，移植自 YunX e54a88a5 的 BaiduDownloadCrypto）。
 *
 * 单独抽出来是为了能在 JVM 单测里验证：uinfo 解码、rand/psign 都不依赖 Android API。
 *
 * ★ 本文件只移植 locatedownload 动态签名所需函数（md5/sha、Base64、RC4、
 *   decodeUinfo、makeRand、makePsign）；P2P 的 Seed 包与分片 AES-CTR 解密
 *   部分未移植（P2P 通道本期不做）。
 */
object BaiduDownloadCrypto {

    /** 本版本 kernel.dll 的固定 psign 后缀。 */
    const val PSIGN_SK = "P7Fs7XWt0G1G0ZqmSVAXfYqt4K87xWnz"

    private const val BASE64_STANDARD =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun md5(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("MD5").digest(bytes)

    fun sha1(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-1").digest(bytes)

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun md5Hex(text: String): String = hex(md5(text.toByteArray(Charsets.UTF_8)))

    fun sha1Hex(text: String): String = hex(sha1(text.toByteArray(Charsets.UTF_8)))

    fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val value = bytes[i].toInt() and 0xFF
            out[i * 2] = digits[value ushr 4]
            out[i * 2 + 1] = digits[value and 0x0F]
        }
        return String(out)
    }

    /** 标准 Base64 解码（uinfo）；同时兼容 URL-safe 与无填充输入。 */
    fun decodeBase64(text: String): ByteArray? {
        val clean = text
            .filterNot { it.isWhitespace() }
            .replace('-', '+')
            .replace('_', '/')
        if (clean.isEmpty()) return null
        val out = ByteArrayOutputStream((clean.length * 3) / 4)
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            if (ch == '=') break
            val value = BASE64_STANDARD.indexOf(ch)
            if (value < 0) return null
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    fun rc4(data: ByteArray, key: ByteArray): ByteArray {
        if (key.isEmpty()) return ByteArray(0)
        val state = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + state[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = state[i]
            state[i] = state[j]
            state[j] = tmp
        }
        val out = ByteArray(data.size)
        var i = 0
        j = 0
        for (index in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + state[i]) and 0xFF
            val tmp = state[i]
            state[i] = state[j]
            state[j] = tmp
            out[index] = (data[index].toInt() xor state[(state[i] + state[j]) and 0xFF]).toByte()
        }
        return out
    }

    /** uinfo -> Base64 -> RC4(uid) -> sk 原始字节。 */
    fun decodeUinfo(uinfo: String, uid: String): ByteArray? {
        val cipher = decodeBase64(uinfo) ?: return null
        return rc4(cipher, uid.toByteArray(Charsets.US_ASCII))
    }

    fun makeRand(
        bduss: String,
        uid: String,
        sk: ByteArray,
        time: Long,
        devuid: String
    ): String {
        val bdussSha = sha1Hex(bduss).toByteArray(Charsets.US_ASCII)
        val material = ByteArrayOutputStream()
        material.write(bdussSha)
        material.write(uid.toByteArray(Charsets.US_ASCII))
        material.write(sk)
        material.write(time.toString().toByteArray(Charsets.US_ASCII))
        material.write(devuid.toByteArray(Charsets.UTF_8))
        return hex(sha1(material.toByteArray()))
    }

    /**
     * locatedownload psign：按 key 字典序只拼 value，再两级 MD5。
     * 传入的 value 必须是最终 URL 中已经百分号编码的形态。
     */
    fun makePsign(params: Map<String, String>, psignSk: String = PSIGN_SK): String {
        val data = params.entries
            .asSequence()
            .filter { it.key != "psign" }
            .sortedBy { it.key }
            .joinToString("") { it.value }
        val inner = md5Hex(data)
        return md5Hex(inner + psignSk)
    }
}
