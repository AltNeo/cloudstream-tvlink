package com.lagradost.cloudstream3.lanlink.noise

import com.lagradost.cloudstream3.lanlink.internal.bc.crypto.digests.SHA256Digest
import com.lagradost.cloudstream3.lanlink.internal.bc.crypto.macs.HMac
import com.lagradost.cloudstream3.lanlink.internal.bc.crypto.modes.ChaCha20Poly1305
import com.lagradost.cloudstream3.lanlink.internal.bc.crypto.params.AEADParameters
import com.lagradost.cloudstream3.lanlink.internal.bc.crypto.params.KeyParameter
import com.lagradost.cloudstream3.lanlink.internal.bc.math.ec.rfc7748.X25519
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

/** Single-thread owned: callers must not access this handshake concurrently from multiple threads. */
class NoiseHandshake internal constructor(
    private val protocolName: String,
    private val role: NoiseRole,
    prologue: ByteArray,
    localStaticPrivateKey: ByteArray,
    remoteStaticPublicKey: ByteArray?,
    preSharedKeys: List<ByteArray>,
    ephemeralPrivateKey: ByteArray?,
) {
    init {
        require(localStaticPrivateKey.size == KEY_SIZE) { "invalid X25519 private key" }
        require(ephemeralPrivateKey == null || ephemeralPrivateKey.size == KEY_SIZE) { "invalid X25519 private key" }
        require(protocolName == XXPSK3 || protocolName == IK) { "unsupported Noise protocol" }
        require(remoteStaticPublicKey == null || remoteStaticPublicKey.size == KEY_SIZE) { "invalid remote static key" }
        require(protocolName != XXPSK3 || remoteStaticPublicKey == null) { "XX does not accept a remote static key" }
        require(preSharedKeys.size == if (protocolName == XXPSK3) 1 else 0) { "invalid PSK count" }
        require(preSharedKeys.all { it.size == KEY_SIZE }) { "invalid PSK length" }
        require(role != NoiseRole.INITIATOR || protocolName == XXPSK3 || remoteStaticPublicKey != null) {
            "initiator requires responder static key"
        }
    }
    private val preSharedKeys = preSharedKeys.map(ByteArray::copyOf)
    private val xx = protocolName == XXPSK3
    private val initiator = role == NoiseRole.INITIATOR
    private val localStaticPrivate = privateKeyCopy(localStaticPrivateKey)
    private val localStaticPublic = publicKey(localStaticPrivate)
    private var remoteStaticPublic = remoteStaticPublicKey?.copyOf()
    private val localEphemeralPrivate = ephemeralPrivateKey?.let(::privateKeyCopy)
        ?: ByteArray(KEY_SIZE).also { X25519.generatePrivateKey(SecureRandom(), it) }
    private val localEphemeralPublic = publicKey(localEphemeralPrivate)
    private var remoteEphemeralPublic: ByteArray? = null
    private var chainingKey: ByteArray
    private var hash: ByteArray
    private var cipherKey: ByteArray? = null
    private var cipherNonce = 0L
    private var messageIndex = 0
    private var failed = false
    private var splitConsumed = false
    private var remoteKeyVerified = false
    private val patterns = if (xx) {
        listOf(
            MessagePattern(NoiseRole.INITIATOR, listOf(Token.E)),
            MessagePattern(NoiseRole.RESPONDER, listOf(Token.E, Token.EE, Token.S, Token.ES)),
            MessagePattern(NoiseRole.INITIATOR, listOf(Token.S, Token.SE, Token.PSK)),
        )
    } else {
        listOf(
            MessagePattern(NoiseRole.INITIATOR, listOf(Token.E, Token.ES, Token.S, Token.SS)),
            MessagePattern(NoiseRole.RESPONDER, listOf(Token.E, Token.EE, Token.SE)),
        )
    }

    init {
        val protocol = protocolName.toByteArray(Charsets.UTF_8)
        hash = if (protocol.size <= HASH_SIZE) protocol.copyOf(HASH_SIZE) else sha256(protocol)
        chainingKey = hash.copyOf()
        mixHash(prologue)
        if (!xx) {
            val responderStatic = if (initiator) remoteStaticPublic!! else localStaticPublic
            mixHash(responderStatic)
        }
    }

    fun writeMessage(payload: ByteArray): ByteArray {
        checkUsable {
            check(messageIndex < patterns.size && patterns[messageIndex].sender == role) { "unexpected Noise write" }
            if (xx && initiator && messageIndex == 2 && !remoteKeyVerified) {
                throw NoiseException("Noise peer key has not been verified")
            }
            if (!xx && role == NoiseRole.RESPONDER && messageIndex == 1 && !remoteKeyVerified) {
                failed = true
                clearHandshakeSecrets()
                throw NoiseException("Noise peer key has not been verified")
            }
            if (wireLength(patterns[messageIndex], payload.size) > MAX_MESSAGE_SIZE) {
                throw NoiseException("Noise message exceeds wire limit")
            }
        val output = ByteArrayOutputStream()
        patterns[messageIndex].tokens.forEach { token ->
            when (token) {
                Token.E -> writeEphemeral(output)
                Token.S -> writeStatic(output)
                Token.EE -> mixDh(localEphemeralPrivate, remoteEphemeralPublic!!)
                Token.ES -> mixEs()
                Token.SE -> mixSe()
                Token.SS -> mixSs()
                Token.PSK -> mixKeyAndHash(preSharedKeys[0])
            }
        }
        output.write(encryptAndHash(payload))
        messageIndex++
        return output.toByteArray()
        }
    }

    fun readMessage(ciphertext: ByteArray): ByteArray {
        checkUsable {
        check(messageIndex < patterns.size && patterns[messageIndex].sender != role) { "unexpected Noise read" }
        if (ciphertext.size > MAX_MESSAGE_SIZE) throw NoiseException("Noise message exceeds wire limit")
        var cursor = 0
        patterns[messageIndex].tokens.forEach { token ->
            when (token) {
                Token.E -> {
                    remoteEphemeralPublic = take(ciphertext, cursor, KEY_SIZE).also { cursor += KEY_SIZE }
                    mixHash(remoteEphemeralPublic!!)
                    if (xx) mixKey(remoteEphemeralPublic!!)
                }
                Token.S -> {
                    val encryptedStaticLength = KEY_SIZE + if (cipherKey == null) 0 else TAG_SIZE
                    remoteStaticPublic = decryptAndHash(take(ciphertext, cursor, encryptedStaticLength)).also { cursor += encryptedStaticLength }
                }
                Token.EE -> mixDh(localEphemeralPrivate, remoteEphemeralPublic!!)
                Token.ES -> mixEs()
                Token.SE -> mixSe()
                Token.SS -> mixSs()
                Token.PSK -> mixKeyAndHash(preSharedKeys[0])
            }
        }
        val payload = decryptAndHash(ciphertext.copyOfRange(cursor, ciphertext.size))
        messageIndex++
        return payload
        }
    }

    private fun wireLength(pattern: MessagePattern, payloadLength: Int): Int {
        var encrypted = cipherKey != null
        var length = 0
        pattern.tokens.forEach { token ->
            when (token) {
                Token.E -> {
                    length += KEY_SIZE
                    if (xx) encrypted = true
                }
                Token.S -> length += KEY_SIZE + if (encrypted) TAG_SIZE else 0
                Token.EE, Token.ES, Token.SE, Token.SS, Token.PSK -> encrypted = true
            }
        }
        return length + payloadLength + if (encrypted) TAG_SIZE else 0
    }

    private inline fun <T> checkUsable(operation: () -> T): T {
        if (failed) throw NoiseException("Noise handshake has failed")
        return try {
            operation()
        } catch (failure: NoiseException) {
            throw failure
        } catch (failure: Exception) {
            failed = true
            clearHandshakeSecrets()
            throw NoiseException("Noise handshake failed", failure)
        }
    }

    fun handshakeHash(): ByteArray {
        checkNotFailed()
        if (messageIndex != patterns.size) throw NoiseException("Noise handshake is incomplete")
        return hash.copyOf()
    }

    fun close() {
        failed = true
        clearHandshakeSecrets()
    }

    internal fun ownedKeyMaterialClearedForTest(includeTranscript: Boolean = false): Boolean {
        val cleared = localStaticPrivate.all { it == 0.toByte() } &&
            localEphemeralPrivate.all { it == 0.toByte() } &&
            preSharedKeys.all { key -> key.all { it == 0.toByte() } } &&
            chainingKey.all { it == 0.toByte() } &&
            cipherKey?.all { it == 0.toByte() } != false &&
            remoteEphemeralPublic?.all { it == 0.toByte() } != false
        return cleared && (!includeTranscript || hash.all { it == 0.toByte() })
    }

    fun remoteStaticPublicKey(): ByteArray? {
        checkNotFailed()
        return if (messageIndex != patterns.size) null else remoteStaticPublic?.copyOf()
    }

    fun requireRemoteKeyId(kid: ByteArray) {
        checkNotFailed()
        if (!xx || !initiator || messageIndex != 2) {
            throw NoiseException("Noise peer key is unavailable for QR verification")
        }
        val actual = remoteStaticPublic ?: throw NoiseException("Noise peer key is unavailable")
        val digest = sha256(actual)
        val expected = digest.copyOfRange(0, KEY_ID_SIZE)
        digest.fill(0)
        val matches = kid.size == KEY_ID_SIZE && MessageDigest.isEqual(kid, expected)
        expected.fill(0)
        if (!matches) {
            failed = true
            clearHandshakeSecrets()
            throw NoiseException("Noise peer key id mismatch")
        }
        remoteKeyVerified = true
    }

    fun authenticatedInitiatorStaticPublicKeyForLookup(): ByteArray? {
        checkNotFailed()
        if (xx || role != NoiseRole.RESPONDER || messageIndex != 1) return null
        return remoteStaticPublic?.copyOf()
    }

    fun requireRemoteStaticPublicKey(expected: ByteArray): ByteArray {
        checkNotFailed()
        val beforeIkResponse = !xx && role == NoiseRole.RESPONDER && messageIndex == 1
        if (messageIndex != patterns.size && !beforeIkResponse) {
            throw NoiseException("Noise handshake is incomplete")
        }
        val actual = remoteStaticPublic ?: throw NoiseException("Noise peer key is unavailable")
        if (expected.size != KEY_SIZE || !MessageDigest.isEqual(expected, actual)) {
            failed = true
            clearHandshakeSecrets()
            throw NoiseException("Noise peer key mismatch")
        }
        remoteKeyVerified = true
        return actual.copyOf()
    }

    fun toTransport(): NoiseTransport {
        checkNotFailed()
        if (messageIndex != patterns.size) throw NoiseException("Noise handshake is incomplete")
        if (splitConsumed) throw NoiseException("Noise split has already been consumed")
        val keys = deriveKeys(chainingKey, ByteArray(0), 2)
        val first = if (initiator) keys[0] else keys[1]
        val second = if (initiator) keys[1] else keys[0]
        splitConsumed = true
        val transport = NoiseTransport(first, second)
        clearHandshakeKeyMaterial()
        return transport
    }

    private fun checkNotFailed() {
        if (failed) throw NoiseException("Noise handshake has failed")
    }

    private fun clearHandshakeSecrets() {
        clearHandshakeKeyMaterial()
        hash.fill(0)
        remoteStaticPublic?.fill(0)
        remoteStaticPublic = null
        remoteKeyVerified = false
    }

    private fun clearHandshakeKeyMaterial() {
        chainingKey.fill(0)
        cipherKey?.fill(0)
        cipherKey = null
        remoteEphemeralPublic?.fill(0)
        remoteEphemeralPublic = null
        preSharedKeys.forEach { it.fill(0) }
        localStaticPrivate.fill(0)
        localEphemeralPrivate.fill(0)
    }

    private fun writeEphemeral(output: ByteArrayOutputStream) {
        output.write(localEphemeralPublic)
        mixHash(localEphemeralPublic)
        if (xx) mixKey(localEphemeralPublic)
    }

    private fun writeStatic(output: ByteArrayOutputStream) {
        output.write(encryptAndHash(localStaticPublic))
    }

    private fun mixDh(privateScalar: ByteArray, publicBytes: ByteArray) {
        val shared = ByteArray(KEY_SIZE)
        try {
            val valid = X25519.calculateAgreement(privateScalar, 0, publicBytes, 0, shared, 0)
            if (!valid || shared.all { it == 0.toByte() }) {
                throw IllegalStateException("X25519 agreement failed")
            }
            mixKey(shared)
        } finally {
            shared.fill(0)
        }
    }

    private fun mixEs() {
        if (initiator) mixDh(localEphemeralPrivate, remoteStaticPublic!!)
        else mixDh(localStaticPrivate, remoteEphemeralPublic!!)
    }

    private fun mixSe() {
        if (initiator) mixDh(localStaticPrivate, remoteEphemeralPublic!!)
        else mixDh(localEphemeralPrivate, remoteStaticPublic!!)
    }

    private fun mixSs() = mixDh(localStaticPrivate, remoteStaticPublic!!)

    private fun mixKey(input: ByteArray) {
        val output = deriveKeys(chainingKey, input, 2)
        chainingKey.fill(0)
        chainingKey = output[0]
        cipherKey?.fill(0)
        cipherKey = output[1]
        cipherNonce = 0
    }

    private fun mixKeyAndHash(input: ByteArray) {
        val output = deriveKeys(chainingKey, input, 3)
        chainingKey.fill(0)
        chainingKey = output[0]
        PskHashTemporary(output[1]).mixInto(::mixHash)
        cipherKey?.fill(0)
        cipherKey = output[2]
        cipherNonce = 0
    }

    private fun mixHash(input: ByteArray) {
        val previous = hash
        hash = sha256(previous, input)
        previous.fill(0)
    }

    private fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val key = cipherKey ?: return plaintext.copyOf().also(::mixHash)
        val ciphertext = aead(true, key, nextCipherNonce(), hash, plaintext)
        mixHash(ciphertext)
        return ciphertext
    }

    private fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val key = cipherKey ?: return ciphertext.copyOf().also(::mixHash)
        val plaintext = aead(false, key, nextCipherNonce(), hash, ciphertext)
        mixHash(ciphertext)
        return plaintext
    }

    private fun nextCipherNonce(): Long {
        if (cipherNonce == RESERVED_NONCE) {
            failed = true
            clearHandshakeSecrets()
            throw NoiseException("Noise handshake nonce exhausted")
        }
        return cipherNonce++
    }

    private fun take(source: ByteArray, offset: Int, count: Int): ByteArray {
        require(offset >= 0 && count >= 0 && offset + count <= source.size) { "truncated Noise message" }
        return source.copyOfRange(offset, offset + count)
    }

    companion object {
        private const val KEY_SIZE = 32
        private const val HASH_SIZE = 32
        private const val TAG_SIZE = 16
        private const val MAX_MESSAGE_SIZE = 65_535
        private const val RESERVED_NONCE = -1L
        private const val KEY_ID_SIZE = 16
        private const val XXPSK3 = "Noise_XXpsk3_25519_ChaChaPoly_SHA256"
        private const val IK = "Noise_IK_25519_ChaChaPoly_SHA256"
    }
}

class NoiseException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

private enum class Token { E, S, EE, ES, SE, SS, PSK }

private data class MessagePattern(val sender: NoiseRole, val tokens: List<Token>)

/** Single-thread owned: callers must not access this transport concurrently from multiple threads. */
class NoiseTransport internal constructor(
    private val writeKey: ByteArray,
    private val readKey: ByteArray,
) {
    private var writeNonce = 0L
    private var readNonce = 0L
    private var failed = false

    fun close() {
        failed = true
        clearKeys()
    }

    internal fun ownedKeysClearedForTest(): Boolean = writeKey.all { it == 0.toByte() } && readKey.all { it == 0.toByte() }

    fun writeMessage(payload: ByteArray): ByteArray {
        return protect {
        if (payload.size > MAX_MESSAGE_SIZE - TAG_SIZE) throw NoiseException("Noise message exceeds wire limit")
        rejectReservedNonce(writeNonce)
        val message = aead(true, writeKey, writeNonce, ByteArray(0), payload)
        writeNonce++
        message
        }
    }

    fun readMessage(ciphertext: ByteArray): ByteArray {
        return protect {
        if (ciphertext.size > MAX_MESSAGE_SIZE) throw NoiseException("Noise message exceeds wire limit")
        rejectReservedNonce(readNonce)
        val message = aead(false, readKey, readNonce, ByteArray(0), ciphertext)
        readNonce++
        message
        }
    }

    private fun rejectReservedNonce(nonce: Long) {
        if (nonce == RESERVED_NONCE) {
            failed = true
            clearKeys()
            throw NoiseException("Noise transport nonce exhausted")
        }
    }

    private fun clearKeys() {
        writeKey.fill(0)
        readKey.fill(0)
    }

    private inline fun <T> protect(operation: () -> T): T {
        if (failed) throw NoiseException("Noise transport has failed")
        return try {
            operation()
        } catch (failure: NoiseException) {
            throw failure
        } catch (failure: Exception) {
            failed = true
            clearKeys()
            throw NoiseException("Noise transport failed", failure)
        }
    }

    companion object {
        private const val MAX_MESSAGE_SIZE = 65_535
        private const val TAG_SIZE = 16
        private const val RESERVED_NONCE = -1L
    }
}

internal class PskHashTemporary(private val bytes: ByteArray) {
    fun mixInto(mix: (ByteArray) -> Unit) {
        try {
            mix(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    internal fun isClearedForTest(): Boolean = bytes.all { it == 0.toByte() }
}

private fun privateKeyCopy(bytes: ByteArray): ByteArray {
    require(bytes.size == 32) { "invalid X25519 private key" }
    return bytes.copyOf()
}

private fun publicKey(privateScalar: ByteArray): ByteArray = ByteArray(32).also {
    X25519.generatePublicKey(privateScalar, 0, it, 0)
}

private fun deriveKeys(chainingKey: ByteArray, input: ByteArray, count: Int): Array<ByteArray> {
    val temporary = hmac(chainingKey, input)
    val output = ArrayList<ByteArray>(count)
    var previous = ByteArray(0)
    repeat(count) { index ->
        previous = hmac(temporary, previous, byteArrayOf((index + 1).toByte()))
        output += previous
    }
    temporary.fill(0)
    return output.toTypedArray()
}

private fun sha256(vararg inputs: ByteArray): ByteArray {
    val digest = SHA256Digest()
    inputs.forEach { digest.update(it, 0, it.size) }
    return ByteArray(digest.digestSize).also { digest.doFinal(it, 0) }
}

private fun hmac(key: ByteArray, vararg inputs: ByteArray): ByteArray {
    val mac = HMac(SHA256Digest())
    mac.init(KeyParameter(key))
    inputs.forEach { mac.update(it, 0, it.size) }
    return ByteArray(mac.macSize).also { mac.doFinal(it, 0) }
}

private fun aead(encrypt: Boolean, key: ByteArray, nonce: Long, associatedData: ByteArray, input: ByteArray): ByteArray {
    val nonceBytes = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putLong(nonce).array()
    val cipher = ChaCha20Poly1305()
    cipher.init(encrypt, AEADParameters(KeyParameter(key), 128, nonceBytes, associatedData))
    val output = ByteArray(cipher.getOutputSize(input.size))
    var length = cipher.processBytes(input, 0, input.size, output, 0)
    length += cipher.doFinal(output, length)
    return output.copyOf(length)
}
