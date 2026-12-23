package com.lagradost.cloudstream3.tvlink.handoff

import androidx.core.util.AtomicFile
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest

/**
 * Durable, fail-closed store for explicitly approved phone/TV profile bindings.
 *
 * The injected directory is expected to be `noBackupFilesDir/tvlink`; the store
 * writes only its private `handoff-bindings.bin` file there using [AtomicFile].
 * Construction performs blocking file I/O and must run off the main thread.
 *
 * Pairing never calls this store. [recordApprovedBinding] requires both device
 * decisions to approve the same request and positive TV-issued generation, plus
 * unlocked current profile snapshots. No implicit/default approval exists.
 */
class ProfileBindingStore(
    private val directory: File,
) {
    private val lock = Any()
    private val file = AtomicFile(File(directory, FILE_NAME))
    private var bindings = LinkedHashMap<String, ProfileBinding>()
    @Volatile
    private var repairRequiredFlag = false

    init {
        directory.mkdirs()
        load()
    }

    val requiresRepair: Boolean
        get() = repairRequiredFlag

    /** Looks up only by the caller-supplied authenticated peer id. */
    fun bindingFor(authenticatedPeerId: String): ProfileBinding? = synchronized(lock) {
        if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES)) {
            return null
        }
        bindings[authenticatedPeerId]
    }

    /**
     * Records an explicit binding only when the phone and TV decisions both approve
     * the same request id and TV-issued generation, and both current profile
     * snapshots are unlocked and valid. Declines, cancellations, locked/blank
     * profiles, mismatched requests and non-positive generations store nothing.
     */
    fun recordApprovedBinding(
        authenticatedPeerId: String,
        requestId: String,
        bindingGen: Long,
        phoneProfile: ProfileSnapshot,
        tvProfile: ProfileSnapshot,
        phoneDecision: ProfileBindingDecision,
        tvDecision: ProfileBindingDecision,
    ): Boolean = synchronized(lock) {
        if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES) ||
            !ProfileBindingBounds.isValidText(requestId, ProfileBindingBounds.MAX_REQUEST_ID_BYTES) ||
            bindingGen < 1 ||
            !ProfileBindingBounds.isValidProfile(phoneProfile) ||
            !ProfileBindingBounds.isValidProfile(tvProfile)
        ) {
            return false
        }
        val explicitDualApproval =
            phoneDecision.requestId == requestId &&
                tvDecision.requestId == requestId &&
                phoneDecision.approved &&
                tvDecision.approved &&
                phoneDecision.bindingGen == bindingGen &&
                tvDecision.bindingGen == bindingGen
        if (!explicitDualApproval) return false

        val existing = bindings[authenticatedPeerId]
        if (existing != null && bindingGen <= existing.bindingGen) return false
        if (existing == null && bindings.size >= ProfileBindingBounds.MAX_BINDINGS) return false

        val binding = ProfileBinding(
            peerId = authenticatedPeerId,
            phoneAccountKeyIndex = phoneProfile.accountKeyIndex,
            tvAccountKeyIndex = tvProfile.accountKeyIndex,
            phoneProfileName = phoneProfile.profileName,
            tvProfileName = tvProfile.profileName,
            bindingGen = bindingGen,
        )
        if (!ProfileBindingBounds.isValidBinding(binding)) return false
        val updated = LinkedHashMap(bindings)
        updated[authenticatedPeerId] = binding
        if (!persist(updated)) return false
        bindings = updated
        repairRequiredFlag = false
        true
    }

    /** Removes a peer's binding. Returns true only when removal was durably written. */
    fun invalidateBinding(authenticatedPeerId: String): Boolean = synchronized(lock) {
        if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES)) {
            return false
        }
        if (!bindings.containsKey(authenticatedPeerId)) return false
        removeLocked(authenticatedPeerId)
    }

    /**
     * Invalidates the stored binding when the caller's current local profile was
     * changed, deleted (null), or is now locked. A matching unlocked snapshot
     * leaves the binding untouched.
     */
    fun invalidateIfLocalProfileChanged(
        authenticatedPeerId: String,
        side: ProfileBindingSide,
        currentProfile: ProfileSnapshot?,
    ): Boolean = synchronized(lock) {
        if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES)) {
            return false
        }
        val existing = bindings[authenticatedPeerId] ?: return false
        val matches = currentProfile != null &&
            ProfileBindingBounds.isValidProfile(currentProfile) &&
            when (side) {
                ProfileBindingSide.PHONE ->
                    currentProfile.accountKeyIndex == existing.phoneAccountKeyIndex &&
                        currentProfile.profileName == existing.phoneProfileName
                ProfileBindingSide.TV ->
                    currentProfile.accountKeyIndex == existing.tvAccountKeyIndex &&
                        currentProfile.profileName == existing.tvProfileName
            }
        if (matches) return false
        removeLocked(authenticatedPeerId)
    }

    private fun removeLocked(authenticatedPeerId: String): Boolean {
        val updated = LinkedHashMap(bindings)
        updated.remove(authenticatedPeerId)
        if (!persist(updated)) return false
        bindings = updated
        return true
    }

    private fun load() {
        val hadFile = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()
        val bytes = try {
            readFile()
        } catch (_: IOException) {
            null
        }
        if (bytes == null) {
            if (hadFile) repairRequiredFlag = true
            bindings = LinkedHashMap()
            return
        }
        val parsed = parse(bytes)
        if (parsed == null) {
            repairRequiredFlag = true
            bindings = LinkedHashMap()
            return
        }
        bindings = parsed
        repairRequiredFlag = false
    }

    private fun readFile(): ByteArray? {
        return try {
            file.openRead().use { stream ->
                val size = stream.channel.size()
                if (size < 0 || size > MAX_FILE_BYTES.toLong()) {
                    throw IOException("binding file exceeds size limit")
                }
                val bytes = ByteArray(size.toInt())
                var offset = 0
                while (offset < bytes.size) {
                    val read = stream.read(bytes, offset, bytes.size - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset != bytes.size || stream.read() != -1) {
                    throw IOException("binding file size changed while reading")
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

    private fun parse(bytes: ByteArray): LinkedHashMap<String, ProfileBinding>? {
        if (bytes.size < HEADER_BYTES + DIGEST_SIZE || bytes.size > MAX_FILE_BYTES) return null
        val bodySize = bytes.size - DIGEST_SIZE
        val body = bytes.copyOfRange(0, bodySize)
        val digest = bytes.copyOfRange(bodySize, bytes.size)
        val expectedDigest = MessageDigest.getInstance("SHA-256").digest(body)
        if (!MessageDigest.isEqual(expectedDigest, digest)) return null
        return try {
            val input = DataInputStream(ByteArrayInputStream(body))
            if (input.readInt() != MAGIC) return null
            if (input.readInt() != FORMAT_VERSION) return null
            val count = input.readInt()
            if (count < 0 || count > ProfileBindingBounds.MAX_BINDINGS) return null
            val result = LinkedHashMap<String, ProfileBinding>()
            repeat(count) {
                val peerId = readString(input, ProfileBindingBounds.MAX_PEER_ID_BYTES) ?: return null
                val phoneAccountKeyIndex = input.readInt()
                val tvAccountKeyIndex = input.readInt()
                val bindingGen = input.readLong()
                val phoneProfileName = readString(input, ProfileBindingBounds.MAX_PROFILE_NAME_BYTES) ?: return null
                val tvProfileName = readString(input, ProfileBindingBounds.MAX_PROFILE_NAME_BYTES) ?: return null
                val binding = ProfileBinding(
                    peerId = peerId,
                    phoneAccountKeyIndex = phoneAccountKeyIndex,
                    tvAccountKeyIndex = tvAccountKeyIndex,
                    phoneProfileName = phoneProfileName,
                    tvProfileName = tvProfileName,
                    bindingGen = bindingGen,
                )
                if (!ProfileBindingBounds.isValidBinding(binding)) return null
                if (result.put(peerId, binding) != null) return null
            }
            if (input.read() != -1) return null
            result
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun readString(input: DataInputStream, maxBytes: Int): String? {
        val size = input.readInt()
        if (size !in 1..maxBytes) return null
        val bytes = ByteArray(size)
        input.readFully(bytes)
        val value = bytes.toString(Charsets.UTF_8)
        if (!value.toByteArray(Charsets.UTF_8).contentEquals(bytes)) return null
        if (!ProfileBindingBounds.isValidText(value, maxBytes)) return null
        return value
    }

    private fun persist(entries: Map<String, ProfileBinding>): Boolean {
        if (entries.size > ProfileBindingBounds.MAX_BINDINGS) return false
        val encoded = encode(entries) ?: return false
        return try {
            val stream = file.startWrite()
            try {
                stream.write(encoded)
                file.finishWrite(stream)
            } catch (error: IOException) {
                file.failWrite(stream)
                throw error
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun encode(entries: Map<String, ProfileBinding>): ByteArray? {
        val body = ByteArrayOutputStream()
        DataOutputStream(body).use { stream ->
            stream.writeInt(MAGIC)
            stream.writeInt(FORMAT_VERSION)
            stream.writeInt(entries.size)
            entries.values.sortedBy { it.peerId }.forEach { binding ->
                if (!ProfileBindingBounds.isValidBinding(binding)) return null
                writeString(stream, binding.peerId)
                stream.writeInt(binding.phoneAccountKeyIndex)
                stream.writeInt(binding.tvAccountKeyIndex)
                stream.writeLong(binding.bindingGen)
                writeString(stream, binding.phoneProfileName)
                writeString(stream, binding.tvProfileName)
            }
        }
        val bodyBytes = body.toByteArray()
        val fullSize = bodyBytes.size + DIGEST_SIZE
        if (fullSize > MAX_FILE_BYTES) return null
        val result = ByteArray(fullSize)
        System.arraycopy(bodyBytes, 0, result, 0, bodyBytes.size)
        val digest = MessageDigest.getInstance("SHA-256").digest(bodyBytes)
        System.arraycopy(digest, 0, result, bodyBytes.size, DIGEST_SIZE)
        return result
    }

    private fun writeString(stream: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        stream.writeInt(bytes.size)
        stream.write(bytes)
    }

    companion object {
        const val FILE_NAME = "handoff-bindings.bin"
        const val MAX_FILE_BYTES = 64 * 1024

        private const val MAGIC = 0x544C4244
        private const val FORMAT_VERSION = 1
        private const val HEADER_BYTES = 12
        private const val DIGEST_SIZE = 32
    }
}
