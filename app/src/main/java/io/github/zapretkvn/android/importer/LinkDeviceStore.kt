package io.github.zapretkvn.android.importer

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.zapretkvn.android.config.JsonConfig
import io.github.zapretkvn.android.profiles.AndroidAtomicProfileWriter
import io.github.zapretkvn.android.profiles.AtomicProfileWriter
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Encrypts a short secret for a file. Null = this device cannot (a broken key store): then nothing is stored. */
interface SecretBox {
    fun seal(plain: String): String?
    fun open(sealed: String): String?
}

/** AES-GCM with a key that never leaves the Android key store. */
class KeystoreBox(private val alias: String = "kvn-link-device") : SecretBox {
    override fun seal(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.getEncoder().encodeToString(cipher.iv + sealed)
    }.getOrNull()

    override fun open(sealed: String): String? = runCatching {
        val bytes = Base64.getDecoder().decode(sealed)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES)) }
        String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
    }.getOrNull()

    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/** What this device knows about one subscription link of ours. [refused]: the service took the device off while this link was in use, so the same link does not bind it again. */
data class LinkDevice(val credential: String = "", val slot: Int? = null, val refused: Boolean = false) {
    override fun toString() = "LinkDevice(credential=${credential.isNotEmpty()}, slot=$slot, refused=$refused)"
}

/** The keys of this device by the hash of the subscription link, so that a link pasted later starts clean. The file has no link in it and the key is encrypted by [box]. */
class LinkDeviceStore(
    private val file: File,
    private val box: SecretBox = KeystoreBox(),
    private val writer: AtomicProfileWriter = AndroidAtomicProfileWriter(),
) {
    private var loaded: Map<String, LinkDevice>? = null

    /** Can this device keep a key at all? Asked before a binding, so that a phone with a broken key store does not fill the person's list of devices. */
    fun canKeep(): Boolean = box.seal("probe") != null

    @Synchronized
    fun get(url: String): LinkDevice? = SubscriptionSourceStore.urlHash(url)?.let { all()[it] }

    /** Writes what is known about [url]; false = the key could not be encrypted here and nothing was kept. */
    @Synchronized
    fun put(url: String, device: LinkDevice): Boolean {
        val hash = SubscriptionSourceStore.urlHash(url) ?: return false
        return save(all() + (hash to device))
    }

    /** The subscription moved from [old] to [new]: the key goes along. */
    @Synchronized
    fun move(old: String, new: String, device: LinkDevice): Boolean {
        val from = SubscriptionSourceStore.urlHash(old)
        val to = SubscriptionSourceStore.urlHash(new) ?: return false
        return save(all().filterKeys { it != from } + (to to device))
    }

    /** The service does not know this key any more: every link that had it starts clean. */
    @Synchronized
    fun forget(credential: String) {
        val kept = all().filterValues { it.credential != credential }
        if (kept.size != all().size) save(kept)
    }

    /** Forgets the links that belong to no subscription any more. */
    @Synchronized
    fun retain(urls: Collection<String>) {
        val hashes = urls.mapNotNull(SubscriptionSourceStore::urlHash).toSet()
        val kept = all().filterKeys(hashes::contains)
        if (kept.size != all().size) save(kept)
    }

    private fun all(): Map<String, LinkDevice> = loaded ?: read().also { loaded = it }

    private fun read(): Map<String, LinkDevice> {
        if (!file.isFile) return emptyMap()
        // A damaged file is no reason to break the subscriptions: the device binds itself again.
        val json = runCatching { JsonConfig.parse(file.readText(Charsets.UTF_8)) as? JsonObject }.getOrNull() ?: return emptyMap()
        return json.mapNotNull { (hash, value) ->
            val item = value as? JsonObject ?: return@mapNotNull null
            val credential = (item["key"] as? JsonPrimitive)?.contentOrNull?.let(box::open).orEmpty()
            val refused = (item["refused"] as? JsonPrimitive)?.booleanOrNull == true
            if (credential.isEmpty() && !refused) null else hash to LinkDevice(credential, (item["slot"] as? JsonPrimitive)?.intOrNull, refused)
        }.toMap()
    }

    private fun save(next: Map<String, LinkDevice>): Boolean {
        val sealed = next.mapValues { (_, device) -> if (device.credential.isEmpty()) "" else box.seal(device.credential) ?: return false }
        val json = buildJsonObject {
            next.toSortedMap().forEach { (hash, device) ->
                putJsonObject(hash) {
                    sealed.getValue(hash).takeIf(String::isNotEmpty)?.let { put("key", it) }
                    device.slot?.let { put("slot", it) }
                    if (device.refused) put("refused", true)
                }
            }
        }
        writer.writeAtomic(file, JsonConfig.format(json).toByteArray(Charsets.UTF_8))
        loaded = next
        return true
    }
}
