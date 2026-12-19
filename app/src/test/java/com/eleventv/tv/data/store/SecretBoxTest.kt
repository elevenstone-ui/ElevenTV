package com.eleventv.tv.data.store

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SecretBox 凭证打开纯逻辑单测（F-25）。
 *
 * 真机加密走 AndroidKeyStore（JVM 单测不可用），这里用注入的解码/解密覆盖全部判定分支；
 * 合法密文/坏 tag 的用 JVM 自带 AES/GCM 生成与校验，密码学语义与生产一致（IV 12 + GCM tag 16）。
 */
class SecretBoxTest {

    private val key = SecretKeySpec(ByteArray(32) { (it * 7 + 3).toByte() }, "AES")
    private val javaB64Decode: (String) -> ByteArray? =
        { text -> runCatching { Base64.getDecoder().decode(text) }.getOrNull() }
    private val jvmGcmDecrypt: (ByteArray) -> Result<String> = { raw ->
        runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(128, raw.copyOfRange(0, 12)),
            )
            String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
        }
    }

    private fun gcmEncrypted(plain: String, ivSeed: Int = 1): ByteArray {
        val iv = ByteArray(12) { (ivSeed + it).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        return iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
    }

    private fun storedOf(raw: ByteArray): String =
        "enc1:" + Base64.getEncoder().encodeToString(raw)

    @Test
    fun `无前缀旧明文原样返回且不解码解密`() {
        var touched = false
        val result = SecretBox.openSecret(
            stored = "legacy-plain-password",
            decode = { touched = true; null },
            decrypt = { touched = true; Result.success("unexpected") },
        )
        assertEquals(SecretBox.SecretOpen.Plain("legacy-plain-password"), result)
        assertTrue("旧明文不应进入解码/解密", !touched)
    }

    @Test
    fun `Base64解不开的伪密文按明文返回`() {
        val stored = "enc1:not-valid-base64!!!"
        val result = SecretBox.openSecret(
            stored = stored,
            decode = { null },
            decrypt = { Result.failure(IllegalStateException("不应尝试解密")) },
        )
        assertEquals(SecretBox.SecretOpen.Malformed(stored), result)
    }

    @Test
    fun `13到28字节伪密文判损坏并按明文返回且不尝试解密`() {
        var decryptCalls = 0
        for (size in 13..28) {
            val stored = "enc1:short-payload-$size"
            val result = SecretBox.openSecret(
                stored = stored,
                decode = { ByteArray(size) { 0x5A } },
                decrypt = {
                    decryptCalls++
                    Result.success("unexpected")
                },
            )
            assertEquals("raw.size=$size 必须按明文处理", SecretBox.SecretOpen.Malformed(stored), result)
        }
        assertEquals("13–28 字节伪密文不得进入 AES-GCM 解密", 0, decryptCalls)
    }

    @Test
    fun `最短合法密文29字节可正常解密`() {
        // 1 字节明文：IV(12) + 1 字节密文 + GCM tag(16) = 29
        val raw = gcmEncrypted("a")
        assertEquals(29, raw.size)
        val result = SecretBox.openSecret(
            stored = storedOf(raw),
            decode = javaB64Decode,
            decrypt = jvmGcmDecrypt,
        )
        assertEquals(SecretBox.SecretOpen.Decrypted("a"), result)
    }

    @Test
    fun `普通合法密文正常解密为原明文`() {
        val plain = "p@ssw0rd-中文-123"
        val raw = gcmEncrypted(plain, ivSeed = 7)
        assertTrue(raw.size > 29)
        val result = SecretBox.openSecret(
            stored = storedOf(raw),
            decode = javaB64Decode,
            decrypt = jvmGcmDecrypt,
        )
        assertEquals(SecretBox.SecretOpen.Decrypted(plain), result)
    }

    @Test
    fun `长度合法但GCM校验失败判为真密文解不开`() {
        val raw = gcmEncrypted("secret").also {
            it[it.lastIndex] = (it.last().toInt() xor 0x01).toByte()
        }
        val result = SecretBox.openSecret(
            stored = storedOf(raw),
            decode = javaB64Decode,
            decrypt = jvmGcmDecrypt,
        )
        assertTrue("坏 tag 必须落到 Failed（保留等用户重填语义），实际: $result", result is SecretBox.SecretOpen.Failed)
    }

    @Test
    fun `28字节截断密文不进入解密`() {
        val raw = gcmEncrypted("a").copyOfRange(0, 28)
        var decryptCalls = 0
        val stored = storedOf(raw)
        val result = SecretBox.openSecret(
            stored = stored,
            decode = javaB64Decode,
            decrypt = {
                decryptCalls++
                Result.success("unexpected")
            },
        )
        assertEquals(SecretBox.SecretOpen.Malformed(stored), result)
        assertEquals(0, decryptCalls)
    }
}
