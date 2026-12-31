package com.recloudstream

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One playable source decoded from the page's `const datas` payload. */
data class AbyssLink(
    val url: String,
    val label: String,
    val codec: String,
)

/** Decrypted `const datas` payload: envelope fields plus the media JSON. */
data class AbyssDatas(
    val slug: String,
    val md5Id: String,
    val media: JSONObject,
)

/**
 * Reversed from `abyssplayer.stream.js`.
 *
 * `datas` is base64 of a JSON envelope whose `media` field is the latin-1
 * encoding of an AES-256-CTR ciphertext. The key is the ASCII hex MD5 of
 * `"<user_id>:<slug>:<md5_id>"` and the 16-byte counter is the first half of
 * that key. Each source URL is then signed with `bS("/mp4/<md5_id>/<res_id>/
 * <size>?v=<slug>", size)`: AES-CTR under the MD5 of the size with the same
 * first-16-bytes counter, then base64 twice with `=` stripped.
 */
object AbyssCrypto {
    private fun md5Hex(data: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02x".format(it) }

    /**
     * The player's MD5 helper encodes a JS number by mapping every digit to its
     * numeric value (`Uint8Array.from(String(n), c => Number(c))`), while a
     * string goes through UTF-8. `size` is a JSON number, so hashing its ASCII
     * digits produces a different key than the real one.
     */
    private fun sizeKeyBytes(size: Any?): ByteArray {
        val bytes = if (size is Number) {
            size.toString().map { (it.code - '0'.code).toByte() }.toByteArray()
        } else {
            size.toString().toByteArray(Charsets.UTF_8)
        }
        return md5Hex(bytes).toByteArray(Charsets.US_ASCII)
    }

    /** AES-CTR with a full 16-byte big-endian counter block. */
    private fun aesCtr(key: ByteArray, iv: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray {
        return try {
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(
                if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                IvParameterSpec(iv),
            )
            cipher.doFinal(data)
        } catch (_: Throwable) {
            // Some Android providers lack AES/CTR/NoPadding: build CTR over AES/ECB.
            ctrManual(key, iv, data)
        }
    }

    private fun ctrManual(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        val counter = iv.copyOf()
        val out = ByteArray(data.size)
        var offset = 0
        while (offset < data.size) {
            val block = ecb.doFinal(counter)
            val n = minOf(16, data.size - offset)
            for (i in 0 until n) {
                out[offset + i] = (data[offset + i].toInt() xor block[i].toInt()).toByte()
            }
            var pos = counter.size - 1
            while (pos >= 0) {
                val v = (counter[pos].toInt() and 0xff) + 1
                counter[pos] = v.toByte()
                if (v <= 0xff) break
                pos--
            }
            offset += n
        }
        return out
    }

    private fun base64NoPad(data: ByteArray): String =
        Base64.encodeToString(data, Base64.NO_WRAP).replace("=", "")

    /** `bS(text, size)` — base64(base64(AES-CTR(text))) with padding stripped. */
    fun hashFor(text: String, size: Any?): String {
        val key = sizeKeyBytes(size)
        val encrypted = aesCtr(key, key.copyOfRange(0, 16), text.toByteArray(Charsets.UTF_8), true)
        val inner = base64NoPad(encrypted)
        return base64NoPad(inner.toByteArray(Charsets.US_ASCII))
    }

    /** Decode `const datas` and decrypt `media`; returns null on any failure. */
    fun parseDatas(datasBase64: String): AbyssDatas? {
        return try {
            val raw = base64ToBytes(datasBase64)
            val envelope = JSONObject(String(raw, Charsets.ISO_8859_1))
            val mediaText = envelope.optString("media", "")
            if (mediaText.isEmpty()) return null
            val slug = envelope.optString("slug", "")
            val md5Id = envelope.optString("md5_id", "")
            if (slug.isEmpty() || md5Id.isEmpty()) return null
            val seed = envelope.optString("user_id", "") + ":" + slug + ":" + md5Id
            val key = md5Hex(seed.toByteArray(Charsets.UTF_8)).toByteArray(Charsets.US_ASCII)
            val plain = aesCtr(
                key,
                key.copyOfRange(0, 16),
                mediaText.toByteArray(Charsets.ISO_8859_1),
                false,
            )
            AbyssDatas(slug, md5Id, JSONObject(String(plain, Charsets.UTF_8)))
        } catch (_: Throwable) {
            null
        }
    }

    /** Build final `https://<domain>/sora/<size>/<hash>` links from decrypted media. */
    fun links(datas: AbyssDatas): List<AbyssLink> {
        val mp4 = datas.media.optJSONObject("mp4") ?: return emptyList()
        val sources = mp4.optJSONArray("sources") ?: return emptyList()
        val domainsArr = mp4.optJSONArray("domains") ?: JSONArray()
        val domains = (0 until domainsArr.length())
            .mapNotNull { domainsArr.optString(it).takeIf { d -> d.isNotBlank() } }
        if (domains.isEmpty()) return emptyList()

        val out = ArrayList<AbyssLink>()
        for (i in 0 until sources.length()) {
            val source = sources.optJSONObject(i) ?: continue
            if (!source.optBoolean("status", true)) continue
            val sizeValue = source.opt("size") ?: continue
            val sizeText = sizeValue.toString()
            val resId = source.optString("res_id", "")
            if (resId.isEmpty() || sizeText.isEmpty()) continue
            val sub = source.optString("sub", "")
            val label = source.optString("label", "").ifBlank { sizeText }
            val codec = source.optString("codec", "")
            val domain = domains.firstOrNull { sub.isNotEmpty() && it.contains(sub) }
                ?: domains.first()
            val path = "/mp4/${datas.md5Id}/$resId/$sizeText?v=${datas.slug}"
            val hash = hashFor(path, sizeValue)
            out.add(AbyssLink("https://$domain/sora/$sizeText/$hash", label, codec))
        }
        return out
    }
}
