package com.lagradost.cloudstream3.tvlink

import androidx.core.util.AtomicFile
import com.lagradost.cloudstream3.lanlink.noise.NoiseEngineFactory
import com.lagradost.cloudstream3.lanlink.noise.NoiseException
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.QualifiedIdentityPublicKey
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.session.PinnedIkReconnect
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Persistent trust and identity state backed by [AtomicFile].
 *
 * Construction performs blocking file I/O and must run off the main thread.
 */
class TvLinkStateStore(
    private val directory: File,
    private val random: SecureRandom = SecureRandom(),
    private val onSessionClose: (String) -> Unit = {},
) : TvLinkStateContract, TvLinkPinnedHandshakeSource, TvLinkPinnedTrustStore {
    private val lock = Any()
    private var privateKey = ByteArray(KEY_SIZE)
    private var publicKey = ByteArray(KEY_SIZE)
    private var keyId = ByteArray(KEY_ID_SIZE)
    private var trusted = LinkedHashMap<String, TvLinkPeer>()
    private var repairRequired = false

    init {
        directory.mkdirs()
        loadOrCreateIdentity()
        loadTrust()
    }

    override fun localPublicKey(): ByteArray = synchronized(lock) { publicKey.copyOf() }

    override fun localKeyId(): ByteArray = synchronized(lock) { keyId.copyOf() }

    internal fun createReceiverHandshake(
        protocolName: String,
        role: NoiseRole,
        prologue: ByteArray,
        preSharedKeys: List<ByteArray> = emptyList(),
    ): NoiseHandshake = synchronized(lock) {
        val engine = NoiseEngineFactory.create(protocolName)
            ?: throw NoiseException("Unsupported receiver Noise protocol")
        val key = privateKey.copyOf()
        try {
            engine.newHandshake(role, prologue, key, preSharedKeys = preSharedKeys)
        } finally {
            key.fill(0)
        }
    }

    override fun createPinnedReconnectHandshake(
        peerStaticPublicKey: ByteArray,
        prologue: ByteArray,
    ): NoiseHandshake = synchronized(lock) {
        PinnedIkReconnect(privateKey, peerStaticPublicKey).use { pins ->
            pins.newPhoneHandshake(prologue)
        }
    }

    override fun trustPairingPeerIfCompatible(peer: TvLinkPeer): Boolean {
        require(peer.staticPublicKey.size == KEY_SIZE) { "static public key must be 32 bytes" }
        val entry = copyPeer(peer)
        synchronized(lock) {
            val existing = trusted[entry.deviceId]
            if (existing != null && !MessageDigest.isEqual(existing.staticPublicKey, entry.staticPublicKey)) {
                return false
            }
            val compatible = if (existing != null) {
                entry.copy(grants = LinkedHashSet(existing.grants))
            } else {
                entry
            }
            val updated = LinkedHashMap(trusted)
            updated[compatible.deviceId] = compatible
            persistTrust(updated)
            trusted = updated
            return true
        }
    }

    override fun updatePeerEndpointIfPinned(
        deviceId: String,
        staticPublicKey: ByteArray,
        endpoint: String,
    ): Boolean {
        require(staticPublicKey.size == KEY_SIZE) { "static public key must be 32 bytes" }
        synchronized(lock) {
            val existing = trusted[deviceId] ?: return false
            if (!MessageDigest.isEqual(existing.staticPublicKey, staticPublicKey)) return false
            val entry = copyPeer(existing).copy(endpoint = endpoint)
            val updated = LinkedHashMap(trusted)
            updated[deviceId] = entry
            return try {
                persistTrust(updated)
                trusted = updated
                true
            } catch (_: IOException) {
                false
            }
        }
    }

    override fun updatePeerDisplayNameIfPinned(
        deviceId: String,
        staticPublicKey: ByteArray,
        name: String,
    ): Boolean {
        if (staticPublicKey.size != KEY_SIZE || !HandoffValidation.isValidDisplayName(name)) return false
        synchronized(lock) {
            val existing = trusted[deviceId] ?: return false
            if (!MessageDigest.isEqual(existing.staticPublicKey, staticPublicKey)) return false
            if (existing.name == name) return true
            val entry = copyPeer(existing).copy(name = name)
            val updated = LinkedHashMap(trusted)
            updated[deviceId] = entry
            return try {
                persistTrust(updated)
                trusted = updated
                true
            } catch (_: IOException) {
                false
            }
        }
    }

    override fun peer(deviceId: String): TvLinkPeer? = synchronized(lock) {
        trusted[deviceId]?.let(::copyPeer)
    }

    override fun peers(): List<TvLinkPeer> = synchronized(lock) {
        trusted.values.map(::copyPeer)
    }

    override fun trustPeer(peer: TvLinkPeer) {
        require(peer.staticPublicKey.size == KEY_SIZE) { "static public key must be 32 bytes" }
        val entry = copyPeer(peer)
        synchronized(lock) {
            val updated = LinkedHashMap(trusted)
            updated[entry.deviceId] = entry
            persistTrust(updated)
            trusted = updated
        }
    }

    override fun forgetPeer(deviceId: String): Boolean {
        synchronized(lock) {
            if (!trusted.containsKey(deviceId)) return false
            val updated = LinkedHashMap(trusted)
            updated.remove(deviceId)
            try {
                persistTrust(updated)
            } catch (_: IOException) {
                return false
            }
            trusted = updated
        }
        onSessionClose(deviceId)
        return true
    }

    override val requiresRepair: Boolean
        get() = synchronized(lock) { repairRequired }

    private fun loadOrCreateIdentity() {
        val file = AtomicFile(File(directory, IDENTITY_FILE))
        val hadFile = file.baseFile.exists()
        val bytes = try {
            readFile(file, IDENTITY_BYTES)
        } catch (_: IOException) {
            null
        }
        val parsed = bytes?.let { parseIdentity(it) }
        if (parsed != null) {
            replacePrivateKey(parsed)
            deriveIdentity()
            return
        }
        if (bytes != null || hadFile) repairRequired = true
        val fresh = ByteArray(KEY_SIZE).also { random.nextBytes(it) }
        replacePrivateKey(fresh)
        deriveIdentity()
        persistIdentity()
        if (bytes != null || hadFile) repairTrust()
    }

    private fun replacePrivateKey(key: ByteArray) {
        val previous = privateKey
        privateKey = key
        if (previous !== key) previous.fill(0)
    }

    private fun deriveIdentity() {
        publicKey = QualifiedIdentityPublicKey.publicKey(privateKey)
        keyId = MessageDigest.getInstance("SHA-256")
            .digest(publicKey)
            .copyOfRange(0, KEY_ID_SIZE)
    }

    private fun persistIdentity() {
        val bytes = ByteBuffer.allocate(IDENTITY_BYTES)
            .putInt(IDENTITY_MAGIC)
            .putInt(FORMAT_VERSION)
            .put(privateKey)
            .array()
        try {
            writeFile(AtomicFile(File(directory, IDENTITY_FILE)), bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private fun parseIdentity(bytes: ByteArray): ByteArray? {
        if (bytes.size != IDENTITY_BYTES) return null
        return try {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            if (input.readInt() != IDENTITY_MAGIC) return null
            if (input.readInt() != FORMAT_VERSION) return null
            ByteArray(KEY_SIZE).also { input.readFully(it) }
        } catch (_: IOException) {
            null
        }
    }

    private fun loadTrust() {
        val file = AtomicFile(File(directory, TRUST_FILE))
        val bytes = try {
            readFile(file, TvLinkStateLimits.TRUST_FILE_BYTES)
        } catch (_: IOException) {
            repairTrustFailure()
            return
        } ?: return
        val parsed = parseTrust(bytes)
        if (parsed == null) {
            repairTrustFailure()
            return
        }
        trusted = parsed
    }

    private fun repairTrustFailure() {
        repairRequired = true
        trusted = LinkedHashMap()
        repairTrust()
    }

    private fun repairTrust() {
        try {
            persistTrust(trusted)
        } catch (_: IOException) {
            // Keep repairRequired set; next launch retries the repair.
        }
    }

    private fun persistTrust(entries: Map<String, TvLinkPeer>) {
        require(entries.size <= TvLinkStateLimits.MAX_PEERS) { "too many trusted peers" }
        entries.values.forEach(::validatePeer)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { stream ->
            stream.writeInt(TRUST_MAGIC)
            stream.writeInt(FORMAT_VERSION)
            stream.write(keyId)
            stream.writeInt(entries.size)
            for (peer in entries.values) {
                writeString(stream, peer.deviceId)
                writeString(stream, peer.name)
                stream.writeInt(peer.staticPublicKey.size)
                stream.write(peer.staticPublicKey)
                stream.writeBoolean(peer.endpoint != null)
                peer.endpoint?.let { writeString(stream, it) }
                stream.writeInt(peer.grants.size)
                peer.grants.forEach { writeString(stream, it) }
            }
        }
        writeFile(AtomicFile(File(directory, TRUST_FILE)), withDigest(out.toByteArray()))
    }

    private fun withDigest(body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(body.size + DIGEST_SIZE)
        out.write(body)
        out.write(MessageDigest.getInstance("SHA-256").digest(body))
        return out.toByteArray()
    }

    private fun parseTrust(bytes: ByteArray): LinkedHashMap<String, TvLinkPeer>? {
        if (bytes.size <= DIGEST_SIZE) return null
        val body = bytes.copyOfRange(0, bytes.size - DIGEST_SIZE)
        val digest = bytes.copyOfRange(bytes.size - DIGEST_SIZE, bytes.size)
        val expected = MessageDigest.getInstance("SHA-256").digest(body)
        if (!MessageDigest.isEqual(expected, digest)) return null
        return try {
            val input = DataInputStream(ByteArrayInputStream(body))
            if (input.readInt() != TRUST_MAGIC) return null
            if (input.readInt() != FORMAT_VERSION) return null
            val storedKeyId = ByteArray(KEY_ID_SIZE).also { input.readFully(it) }
            if (!storedKeyId.contentEquals(keyId)) return null
            val count = input.readInt()
            if (count < 0 || count > TvLinkStateLimits.MAX_PEERS) return null
            val result = LinkedHashMap<String, TvLinkPeer>()
            repeat(count) {
                val deviceId = readString(input, TvLinkStateLimits.ID_NAME_BYTES) ?: return null
                val name = readString(input, TvLinkStateLimits.ID_NAME_BYTES) ?: return null
                val keySize = input.readInt()
                if (keySize != KEY_SIZE) return null
                val staticKey = ByteArray(KEY_SIZE).also { input.readFully(it) }
                val endpoint = if (input.readBoolean()) {
                    readString(input, TvLinkStateLimits.ENDPOINT_BYTES) ?: return null
                } else {
                    null
                }
                val grantCount = input.readInt()
                if (grantCount < 0 || grantCount > TvLinkStateLimits.MAX_GRANTS) return null
                val grants = LinkedHashSet<String>()
                repeat(grantCount) {
                    grants += readString(input, TvLinkStateLimits.GRANT_BYTES) ?: return null
                }
                result[deviceId] = TvLinkPeer(deviceId, name, staticKey, endpoint, grants)
            }
            if (input.read() != -1) return null
            result
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun readFile(file: AtomicFile, maxBytes: Int): ByteArray? {
        return try {
            file.openRead().use { stream ->
                val size = stream.channel.size()
                if (size < 0 || size > maxBytes.toLong()) {
                    throw IOException("state file exceeds its size limit")
                }
                val bytes = ByteArray(size.toInt())
                var offset = 0
                while (offset < bytes.size) {
                    val read = stream.read(bytes, offset, bytes.size - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset != bytes.size || stream.read() != -1) {
                    throw IOException("state file size changed while reading")
                }
                bytes
            }
        } catch (error: FileNotFoundException) {
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) {
                null
            } else {
                throw error
            }
        }
    }

    private fun writeFile(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: IOException) {
            file.failWrite(stream)
            throw error
        }
    }

    private fun validatePeer(peer: TvLinkPeer) {
        require(peer.staticPublicKey.size == KEY_SIZE) { "static public key must be 32 bytes" }
        require(utf8Size(peer.deviceId) <= TvLinkStateLimits.ID_NAME_BYTES) { "device id too long" }
        require(utf8Size(peer.name) <= TvLinkStateLimits.ID_NAME_BYTES) { "peer name too long" }
        require(peer.endpoint == null || utf8Size(peer.endpoint) <= TvLinkStateLimits.ENDPOINT_BYTES) {
            "endpoint too long"
        }
        require(peer.grants.size <= TvLinkStateLimits.MAX_GRANTS) { "too many grants" }
        require(peer.grants.all { utf8Size(it) <= TvLinkStateLimits.GRANT_BYTES }) { "grant too long" }
    }

    private fun utf8Size(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    private fun writeString(stream: DataOutputStream, value: String) {
        val encoded = value.toByteArray(Charsets.UTF_8)
        stream.writeInt(encoded.size)
        stream.write(encoded)
    }

    private fun readString(input: DataInputStream, maxBytes: Int): String? {
        val size = input.readInt()
        if (size < 0 || size > maxBytes) return null
        val bytes = ByteArray(size)
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun copyPeer(peer: TvLinkPeer): TvLinkPeer = TvLinkPeer(
        deviceId = peer.deviceId,
        name = peer.name,
        staticPublicKey = peer.staticPublicKey.copyOf(),
        endpoint = peer.endpoint,
        grants = LinkedHashSet(peer.grants),
    )

    companion object {
        const val IDENTITY_FILE = "identity.bin"
        const val TRUST_FILE = "trust.bin"
        private const val KEY_SIZE = 32
        private const val KEY_ID_SIZE = 16
        private const val DIGEST_SIZE = 32
        private const val IDENTITY_BYTES = 8 + KEY_SIZE
        private const val FORMAT_VERSION = 1
        private const val IDENTITY_MAGIC = 0x54564931
        private const val TRUST_MAGIC = 0x54565431
    }
}
