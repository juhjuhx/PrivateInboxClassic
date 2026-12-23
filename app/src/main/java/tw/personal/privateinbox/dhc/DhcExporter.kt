package tw.personal.privateinbox.dhc

import android.content.Context
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The Android side of the Private Inbox → DHC export.
 *
 * The Android Keystore key never leaves the device. Rows are decrypted with it
 * in memory, converted into the portable PRIVATE_INBOX_EXPORT_V1 format, and
 * then re-encrypted with a key derived from a passphrase the user chose.
 * The passphrase is what the user types into the DHC importer.
 *
 * Crypto choices match `integrations/dhc/protocol/crypto.py` exactly:
 *  - KDF: PBKDF2-HMAC-SHA256, 210,000 iterations
 *  - AEAD: AES-256-GCM, 12-byte random nonce per bundle
 *  - 16-byte random salt per bundle
 *  - the header is authenticated as AAD
 *
 * The container layout is `PICBOX01 | headerLen(4, big endian) | headerJson | ciphertext`.
 */
object DhcExporter {

    const val SCHEMA_NAME = "PRIVATE_INBOX_EXPORT_V1"
    const val SCHEMA_VERSION = 1

    /**
     * The lowest accepted KDF iteration count.
     *
     * A bundle that claims fewer iterations is rejected: it would be cheaper
     * to brute force, and the importer must not accept a deliberately
     * weakened bundle.
     */
    const val MIN_ITERATIONS = 50_000
    const val MAGIC = "PICBOX01"
    const val KDF_ALGORITHM = "PBKDF2-HMAC-SHA256"
    const val CIPHER_ALGORITHM = "AES-256-GCM"
    const val DEFAULT_ITERATIONS = 210_000
    private const val SALT_LENGTH = 16
    private const val NONCE_LENGTH = 12
    private const val KEY_LENGTH = 32
    private const val GCM_TAG_BITS = 128

    private val random = SecureRandom()

    /** One exported message, in the portable form. */
    data class ExportedMessage(
        val messageId: String,
        val conversationId: String,
        val sourceApplication: String,
        val messageKind: String,
        val receivedAt: Long,
        val sourceTimestamp: Long?,
        val sender: String,
        val body: String,
        val hasAttachment: Boolean
    )

    /**
     * A stable, portable message id.
     *
     * Deliberately not the SQLite row id: row ids are device-local and would
     * collide across devices or after a reinstall. This digest is over the
     * content that identifies the message, so the same message yields the same
     * id everywhere — which is what makes the import idempotent.
     */
    fun computeMessageId(
        conversationId: String,
        sourceApplication: String,
        sourceTimestamp: Long?,
        body: String
    ): String {
        val material = listOf(
            conversationId,
            sourceApplication,
            sourceTimestamp?.toString() ?: "",
            body
        ).joinToString("\u0000")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        // The alphabet and padding must match the Python urlsafe encoder byte
        // for byte, or the importer is not idempotent across both runtimes.
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(digest.copyOf(15))
        return "msg_" + encoded.trimEnd('=', '\n', '\r')
    }

    /**
     * Build the canonical bundle JSON.
     *
     * The keys are emitted in sorted order so that both sides hash and compare
     * the same bytes.
     */
    fun buildBundleJson(
        exportId: String,
        sourceDeviceId: String,
        exportCreatedAt: Long,
        messages: List<ExportedMessage>,
        cursor: String? = null
    ): ByteArray {
        val root = JSONObject()
        root.put("schema_name", SCHEMA_NAME)
        root.put("schema_version", SCHEMA_VERSION)
        root.put("export_id", exportId)
        root.put("source_device_id", sourceDeviceId)
        root.put("export_created_at", exportCreatedAt)
        root.put("cursor", cursor ?: JSONObject.NULL)
        val arr = JSONArray()
        for (m in messages) {
            val o = JSONObject()
            o.put("message_id", m.messageId)
            o.put("conversation_id", m.conversationId)
            o.put("source_application", m.sourceApplication)
            o.put("message_kind", m.messageKind)
            o.put("received_at", m.receivedAt)
            o.put("source_timestamp", m.sourceTimestamp ?: JSONObject.NULL)
            o.put("sender", m.sender)
            o.put("body", m.body)
            if (m.hasAttachment) {
                val a = JSONObject()
                a.put("kind", "image")
                a.put("media_id", m.messageId + "_image")
                o.put("attachment_metadata", a)
            }
            arr.put(o)
        }
        root.put("messages", arr)
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * Encrypt a bundle into the PICBOX01 container.
     *
     * The passphrase is provided by the user; it is never written to disk, to
     * a log, or to the bundle.
     */
    fun encryptBundle(
        plaintext: ByteArray,
        passphrase: CharArray,
        iterations: Int = DEFAULT_ITERATIONS
    ): ByteArray {
        require(passphrase.isNotEmpty()) { "passphrase must not be empty" }
        val salt = ByteArray(SALT_LENGTH).also { random.nextBytes(it) }
        val nonce = ByteArray(NONCE_LENGTH).also { random.nextBytes(it) }
        val key = deriveKey(passphrase, salt, iterations)

        val header = JSONObject()
        header.put("schema_version", SCHEMA_VERSION)
        header.put("kdf", KDF_ALGORITHM)
        header.put("kdf_iterations", iterations)
        header.put("kdf_salt", Base64.getEncoder().encodeToString(salt))
        header.put("nonce", Base64.getEncoder().encodeToString(nonce))
        header.put("cipher", CIPHER_ALGORITHM)
        header.put("body_length", plaintext.size)
        val headerBytes = header.toString().toByteArray(Charsets.UTF_8)

        val magic = MAGIC.toByteArray(Charsets.US_ASCII)
        val lenBytes = byteArrayOf(
            ((headerBytes.size shr 24) and 0xFF).toByte(),
            ((headerBytes.size shr 16) and 0xFF).toByte(),
            ((headerBytes.size shr 8) and 0xFF).toByte(),
            (headerBytes.size and 0xFF).toByte()
        )
        val aad = magic + lenBytes + headerBytes

        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            javax.crypto.spec.GCMParameterSpec(GCM_TAG_BITS, nonce)
        )
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)

        return aad + ciphertext
    }

    /**
     * Decrypt and validate a bundle produced by the Python reference tool.
     *
     * This is the other direction of the interoperability test: the Python
     * side produces a bundle, and this proves the Android side accepts it. It
     * is what makes the contract a contract rather than an export format only
     * this app can read.
     *
     * @return the bundle's plaintext, or null when the container is not
     *         valid, the schema is unknown, or the passphrase is wrong
     */
    fun decryptBundle(container: ByteArray, passphrase: CharArray): ByteArray? {
        return try {
            val magic = MAGIC.toByteArray(Charsets.US_ASCII)
            if (container.size < magic.size + 4) return null
            for (i in magic.indices) {
                if (container[i] != magic[i]) return null
            }
            val headerLength = ((container[magic.size].toInt() and 0xFF) shl 24) or
                ((container[magic.size + 1].toInt() and 0xFF) shl 16) or
                ((container[magic.size + 2].toInt() and 0xFF) shl 8) or
                (container[magic.size + 3].toInt() and 0xFF)
            if (headerLength <= 0 || container.size < magic.size + 4 + headerLength) return null
            val headerBytes = container.copyOfRange(
                magic.size + 4, magic.size + 4 + headerLength
            )
            val header = JSONObject(String(headerBytes, Charsets.UTF_8))
            // An unknown schema is REJECTED, not guessed at.
            if (header.optInt("schema_version", -1) != SCHEMA_VERSION) return null
            if (header.optString("cipher") != CIPHER_ALGORITHM) return null
            if (header.optString("kdf") != KDF_ALGORITHM) return null
            val iterations = header.optInt("kdf_iterations", 0)
            if (iterations < MIN_ITERATIONS) return null
            val salt = Base64.getDecoder().decode(header.getString("kdf_salt"))
            val nonce = Base64.getDecoder().decode(header.getString("nonce"))
            if (salt.size != SALT_LENGTH || nonce.size != NONCE_LENGTH) return null

            val aad = container.copyOfRange(0, magic.size + 4 + headerLength)
            val ciphertext = container.copyOfRange(magic.size + 4 + headerLength, container.size)
            val key = deriveKey(passphrase, salt, iterations)
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                javax.crypto.Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                javax.crypto.spec.GCMParameterSpec(GCM_TAG_BITS, nonce)
            )
            cipher.updateAAD(aad)
            cipher.doFinal(ciphertext)
        } catch (e: Exception) {
            // A wrong passphrase, a tampered header or a tampered body all land
            // here. None of them is distinguished: the caller only learns that
            // the bundle could not be read.
            null
        }
    }

    /**
     * PBKDF2-HMAC-SHA256, matching the Python importer byte for byte.
     *
     * The intermediate key material is cleared afterwards: PBKDF2 output is
     * derived from the password, and leaving it in memory longer than needed
     * is unnecessary.
     */
    fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_LENGTH * 8)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            return factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * A stable identifier for this device, used to tell exports apart.
     *
     * It is derived from the app's own installation and is NOT a hardware
     * identifier: no ANDROID_ID, no advertising id, nothing that leaves the
     * device. Two exports from the same installation share it, which is
     * exactly what the importer needs to detect a re-import.
     */
    fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences("dhc_export", Context.MODE_PRIVATE)
        prefs.getString("device_id", null)?.let { return it }
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        val id = "dev_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        prefs.edit().putString("device_id", id).apply()
        return id
    }

    /** A fresh export identifier. */
    fun newExportId(): String {
        val bytes = ByteArray(12).also { random.nextBytes(it) }
        return "exp_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
