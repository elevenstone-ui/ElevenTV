package com.eleventv.tv.data.store

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 本地小字段加密：目前只用来保护 SMB 密码。
 *
 * ## 为什么用 Keystore 而不是 EncryptedSharedPreferences
 *
 * `androidx.security` 会为了一个字段引入整个 crypto 库（还要吃 Tink），而这个项目
 * 需要加密的只有 `servers.json` 里的 `password`。Keystore 提供的是**硬件保护的非导出密钥**：
 * 密文被拷走也没用，密钥出不了 TEE，这一点比「用固定密钥做 AES」强得多。
 *
 * ## 兼容策略
 *
 * - 写入：`enc1:` + Base64(IV ‖ 密文)；
 * - 读取：没有前缀的按旧版明文处理，照常返回（老库无需迁移）；
 * - 失败：加密失败退回明文（个别廉价盒子没有可用 Keystore，不能因此让人登不上 NAS）；
 *   解密失败返回空串并打日志（密钥被重置只剩这一种可能，只能让用户重填）。
 */
object SecretBox {

    private const val TAG = "ElevenTV"
    private const val PREFIX = "enc1:"
    private const val KEY_ALIAS = "eleventv-local-secret"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    fun seal(plain: String): String {
        if (plain.isEmpty() || plain.startsWith(PREFIX)) return plain
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PREFIX + Base64.encodeToString(cipher.iv + body, Base64.NO_WRAP)
        }.getOrElse { e ->
            // 安全降级必须留痕：本设备 Keystore 不可用，密码将以明文写入 servers.json。
            // 这里只补日志、不改返回值，保证「没有可用 Keystore 也不能让人登不上 NAS」的兼容策略不变。
            Log.w(TAG, "凭证加密失败：Keystore 不可用，密码将以【明文】写入 servers.json（需提示用户）", e)
            plain
        }
    }

    /**
     * 解密；失败返回 null，让调用方能区分「解不开」与「本来就是空密码」。
     *
     * 返回 null 时调用方必须保留原始密文，绝不能把空串回写到 servers.json ——
     * Keystore 被重置后若再触发一次保存，原密文会被永久覆盖。
     *
     * ## 2.2.9：前缀的边界（P2-1）
     *
     * [seal] 对「本身就以 `enc1:` 开头的明文」是**原样返回**的（否则二次加密会无限套娃）。
     * 于是这类密码在磁盘上就是一段以 `enc1:` 开头的明文，读回时却被当成密文去解 ——
     * Base64 解不开就返回 null，调用方判定「Keystore 被重置」，密码永久丢失。
     *
     * 现在多一道判据：有前缀、但**明显不是合法密文**（Base64 解不开，或长度还不够
     * IV + GCM tag）时，按明文原样返回。真正的密文（长度合法、能解开）行为完全不变；
     * 真正解不开的密文（Keystore 重置）仍然返回 null，保留「等用户重填」的语义。
     *
     * 已知残留：明文形如 `enc1:<合法Base64且长度>12字节>` 时仍会被当密文试解，
     * 失败后返回 null（用户需重填一次密码）。这类值不可能自然出现，
     * 要彻底消掉得改存储格式（JSON 包装），那属于迁移而不是修 bug。
     */
    fun tryOpen(stored: String): String? = when (
        val result = openSecret(
            stored = stored,
            decode = { text -> runCatching { Base64.decode(text, Base64.NO_WRAP) }.getOrNull() },
            decrypt = { raw ->
                runCatching {
                    val cipher = Cipher.getInstance(TRANSFORM)
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        key(),
                        GCMParameterSpec(TAG_BITS, raw.copyOfRange(0, IV_BYTES)),
                    )
                    String(cipher.doFinal(raw.copyOfRange(IV_BYTES, raw.size)), Charsets.UTF_8)
                }
            },
        )
    ) {
        is SecretOpen.Plain -> result.value
        is SecretOpen.Malformed -> {
            Log.w(TAG, "字段以 $PREFIX 开头但不是合法密文（长度/编码不符），按明文处理")
            result.value
        }
        is SecretOpen.Decrypted -> result.value
        is SecretOpen.Failed -> {
            Log.w(TAG, "凭证解密失败（Keystore 可能被重置），需要重新填写密码", result.error)
            null
        }
    }

    /** [openSecret] 的结果分类：把纯逻辑与 Android Log/Keystore 解耦，JVM 单测覆盖全部分支。 */
    internal sealed class SecretOpen {
        data class Plain(val value: String) : SecretOpen()
        data class Malformed(val value: String) : SecretOpen()
        data class Decrypted(val value: String) : SecretOpen()
        data class Failed(val error: Throwable) : SecretOpen()
    }

    /**
     * 尝试打开凭证的纯逻辑（2.3.11 / F-25）：
     * - 无 `enc1:` 前缀 → 旧版明文原样返回；
     * - Base64 解不开，或解码后长度 ≤ IV(12) + GCM tag(16) = 28 字节 → 明显不是合法密文，
     *   按明文原样返回（[seal] 对空串不加密，合法密文至少还带 1 字节密文，即 29 字节起）；
     * - 长度合法才调用 [decrypt]：成功返回明文，失败判为真密文解不开（Keystore 重置）。
     */
    internal fun openSecret(
        stored: String,
        decode: (String) -> ByteArray?,
        decrypt: (ByteArray) -> Result<String>,
    ): SecretOpen {
        if (!stored.startsWith(PREFIX)) return SecretOpen.Plain(stored)
        val raw = decode(stored.removePrefix(PREFIX))
        if (raw == null || raw.size <= IV_BYTES + TAG_BITS / 8) {
            return SecretOpen.Malformed(stored)
        }
        return decrypt(raw).fold(
            onSuccess = { SecretOpen.Decrypted(it) },
            onFailure = { SecretOpen.Failed(it) },
        )
    }

    /** 兼容旧调用：解不开时返回空串。需要保护密文的路径请用 [tryOpen]。 */
    fun open(stored: String): String = tryOpen(stored) ?: ""

    /**
     * 本设备的 Keystore 是否真能加密。不可用时 [seal] 会静默退回明文，
     * 密码就以明文写进 servers.json——个别廉价盒子没有可用 Keystore，
     * 这条提示让 UI 能在设置页显式告知用户，而不是只有日志里一行警告。
     *
     * 用一个无害探测值实测一次加解密往返，比「KeyStore.getInstance 不抛异常」
     * 更贴近真实：有的设备能建 store 但生成不了 256 位 AES 密钥。
     */
    fun isAvailable(): Boolean = runCatching {
        val sealed = seal("probe")
        sealed.startsWith(PREFIX) && tryOpen(sealed) == "probe"
    }.getOrDefault(false)

    /**
     * 取（或首次生成）本地密钥。
     *
     * 必须同步：两个协程同时走到这里会各自 `generateKey()`，后一次会把前一次生成的密钥
     * 覆盖掉，于是前一次刚加密的密码再也解不开（Keystore 里同一 alias 是覆盖语义）。
     */
    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private const val KEYSTORE = "AndroidKeyStore"
}
