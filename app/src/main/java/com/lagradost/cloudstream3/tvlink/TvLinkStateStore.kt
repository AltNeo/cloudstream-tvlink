package com.lagradost.cloudstream3.tvlink

import androidx.core.util.AtomicFile
import com.lagradost.cloudstream3.lanlink.noise.QualifiedIdentityPublicKey
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

class TvLinkStateStore(
    private val directory: File,
    private val random: SecureRandom = SecureRandom(),
    private val onSessionClose: (String) -> Unit = {},
) : TvLinkStateContract {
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

    override fun forgetPeer(deviceId: String): Boolean = synchronized(lock) {
        if (!trusted.containsKey(deviceId)) return false
        val updated = LinkedHashMap(trusted)
        updated.remove(deviceId)
        persistTrust(updated)
        trusted = updated
        onSessionClose(deviceId)
        true
    }

    override val requiresRepair: Boolean
        get() = synchronized(lock) { repairRequired }

    private fun loadOrCreateIdentity() {
        val file = AtomicFile(File(directory, IDENTITY_FILE))
        val bytes = readFile(file)
        val parsed = bytes?.let { parseIdentity(it) }
        if (parsed != null) {
            privateKey = parsed
            deriveIdentity()
            return
        }
        if (bytes != null) repairRequired = true
        privateKey = ByteArray(KEY_SIZE).also { random.nextBytes(it) }
        deriveIdentity()
        persistIdentity()
        if (bytes != null) repairTrust()
    }

    private fun deriveIdentity() {
        publicKey = QualifiedIdentityPublicKey.publicKey(privateKey)
        keyId = MessageDigest.getInstance("SHA-256")
            .digest(publicKey)
            .copyOfRange(0, KEY_ID_SIZE)
    }

    private fun persistIdentity() {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use {
            it.writeInt(IDENTITY_MAGIC)
            it.writeInt(FORMAT_VERSION)
            it.write(privateKey)
        }
        writeFile(AtomicFile(File(directory, IDENTITY_FILE)), out.toByteArray())
    }

    private fun parseIdentity(bytes: ByteArray): ByteArray? {
        if (bytes.size != 8 + KEY_SIZE) return null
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
        val bytes = readFile(file) ?: return
        val parsed = parseTrust(bytes)
        if (parsed != null) {
            trusted = parsed
            return
        }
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
        require(entries.size <= MAX_ENTRIES) { "too many trusted peers" }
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
            if (count < 0 || count > MAX_ENTRIES) return null
            val result = LinkedHashMap<String, TvLinkPeer>()
            repeat(count) {
                val deviceId = readString(input) ?: return null
                val name = readString(input) ?: return null
                val keySize = input.readInt()
                if (keySize != KEY_SIZE) return null
                val staticKey = ByteArray(KEY_SIZE).also { input.readFully(it) }
                val endpoint = if (input.readBoolean()) {
                    readString(input) ?: return null
                } else {
                    null
                }
                val grantCount = input.readInt()
                if (grantCount < 0 || grantCount > MAX_GRANTS) return null
                val grants = LinkedHashSet<String>()
                repeat(grantCount) { grants += readString(input) ?: return null }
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

    private fun readFile(file: AtomicFile): ByteArray? {
        return try {
            file.openRead().use { it.readBytes() }
        } catch (_: FileNotFoundException) {
            null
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
        require(utf8Size(peer.deviceId) <= MAX_STRING_BYTES) { "device id too long" }
        require(utf8Size(peer.name) <= MAX_STRING_BYTES) { "peer name too long" }
        require(peer.endpoint == null || utf8Size(peer.endpoint) <= MAX_STRING_BYTES) { "endpoint too long" }
        require(peer.grants.size <= MAX_GRANTS) { "too many grants" }
        require(peer.grants.all { utf8Size(it) <= MAX_STRING_BYTES }) { "grant too long" }
    }

    private fun utf8Size(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    private fun writeString(stream: DataOutputStream, value: String) {
        val encoded = value.toByteArray(Charsets.UTF_8)
        stream.writeInt(encoded.size)
        stream.write(encoded)
    }

    private fun readString(input: DataInputStream): String? {
        val size = input.readInt()
        if (size < 0 || size > MAX_STRING_BYTES) return null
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
        private const val FORMAT_VERSION = 1
        private const val IDENTITY_MAGIC = 0x54564931
        private const val TRUST_MAGIC = 0x54565431
        private const val MAX_ENTRIES = 4096
        private const val MAX_GRANTS = 64
        private const val MAX_STRING_BYTES = 65536
    }
}
