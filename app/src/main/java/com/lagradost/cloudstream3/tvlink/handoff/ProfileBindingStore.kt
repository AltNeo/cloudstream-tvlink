package com.lagradost.cloudstream3.tvlink.handoff

import androidx.core.util.AtomicFile
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

enum class ProfileBindingInvalidationResult {
    REMOVED,
    UNCHANGED,
    FAILED_CLOSED,
}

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
 *
 * Generation high-water marks are persisted as bounded tombstones independent of
 * the current binding so invalidation + reload cannot accept a replayed approval.
 */
class ProfileBindingStore(
    private val directory: File,
) {
    private val lock = Any()
    private val file = AtomicFile(File(directory, FILE_NAME))
    private var bindings = LinkedHashMap<String, ProfileBinding>()
    private var tombstones = LinkedHashMap<String, Long>()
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
     * profiles, mismatched requests, non-positive gens, and replay of a gen at or
     * below the peer's persisted high-water mark all store nothing.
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
        // Corrupt/poisoned state requires an explicit repair policy; never reset
        // generation high-water marks by accepting a new binding automatically.
        if (repairRequiredFlag) return false
        if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES) ||
            !ProfileBindingBounds.isValidOpaqueId(requestId, ProfileBindingBounds.MAX_REQUEST_ID_BYTES) ||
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
        val priorHighWater = maxOf(
            existing?.bindingGen ?: 0L,
            tombstones[authenticatedPeerId] ?: 0L,
        )
        if (priorHighWater > 0L && bindingGen <= priorHighWater) return false
        val knownPeer =
            existing != null || tombstones.containsKey(authenticatedPeerId)
        if (!knownPeer &&
            bindings.size + tombstones.size >= ProfileBindingBounds.MAX_TRACKED_PEERS
        ) {
            // Capacity is the union of live bindings and high-water tombstones.
            // Never evict trusted high-water marks to admit a new peer.
            return false
        }

        val binding = ProfileBinding(
            peerId = authenticatedPeerId,
            phoneAccountKeyIndex = phoneProfile.accountKeyIndex,
            tvAccountKeyIndex = tvProfile.accountKeyIndex,
            phoneProfileName = phoneProfile.profileName,
            tvProfileName = tvProfile.profileName,
            bindingGen = bindingGen,
        )
        if (!ProfileBindingBounds.isValidBinding(binding)) return false
        val updatedBindings = LinkedHashMap(bindings)
        updatedBindings[authenticatedPeerId] = binding
        val updatedTombstones = LinkedHashMap(tombstones)
        updatedTombstones.remove(authenticatedPeerId)
        if (updatedTombstones.size > ProfileBindingBounds.MAX_TOMBSTONES) return false
        if (updatedBindings.size + updatedTombstones.size > ProfileBindingBounds.MAX_TRACKED_PEERS) return false
        if (!persist(updatedBindings, updatedTombstones)) return false
        bindings = updatedBindings
        tombstones = updatedTombstones
        true
    }

    /** Removes a peer's binding while retaining its generation tombstone. */
    fun invalidateBinding(authenticatedPeerId: String): ProfileBindingInvalidationResult =
        synchronized(lock) {
            if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES)) {
                return ProfileBindingInvalidationResult.UNCHANGED
            }
            if (!bindings.containsKey(authenticatedPeerId)) {
                return ProfileBindingInvalidationResult.UNCHANGED
            }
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
    ): ProfileBindingInvalidationResult = synchronized(lock) {
        if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES)) {
            return ProfileBindingInvalidationResult.UNCHANGED
        }
        val existing = bindings[authenticatedPeerId]
            ?: return ProfileBindingInvalidationResult.UNCHANGED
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
        if (matches) return ProfileBindingInvalidationResult.UNCHANGED
        removeLocked(authenticatedPeerId)
    }

    private fun removeLocked(authenticatedPeerId: String): ProfileBindingInvalidationResult {
        val existing = bindings[authenticatedPeerId]
            ?: return ProfileBindingInvalidationResult.UNCHANGED
        val highWater = existing.bindingGen
        val updatedBindings = LinkedHashMap(bindings)
        updatedBindings.remove(authenticatedPeerId)
        val updatedTombstones = LinkedHashMap(tombstones)
        val priorTombstone = updatedTombstones[authenticatedPeerId] ?: 0L
        updatedTombstones[authenticatedPeerId] = maxOf(priorTombstone, highWater)
        if (updatedBindings.size + updatedTombstones.size > ProfileBindingBounds.MAX_TRACKED_PEERS) {
            // Union count must stay within bounds; existing peer invalidation replaces
            // its binding with a tombstone so this is only defensive fail-closed.
            bindings = updatedBindings
            tombstones = updatedTombstones
            poisonPersistedStateLocked()
            repairRequiredFlag = true
            return ProfileBindingInvalidationResult.FAILED_CLOSED
        }
        if (repairRequiredFlag) {
            // Already fail-closed: update in-memory protection, never implicitly repair.
            bindings = updatedBindings
            tombstones = updatedTombstones
            poisonPersistedStateLocked()
            return ProfileBindingInvalidationResult.FAILED_CLOSED
        }
        if (!persist(updatedBindings, updatedTombstones)) {
            // Never leave the invalidated binding usable if its tombstone could not
            // be durably written. Preserve other in-memory records, poison persisted
            // state (including legacy backups) so reload cannot resurrect it, and
            // require explicit repair.
            bindings = updatedBindings
            tombstones = updatedTombstones
            poisonPersistedStateLocked()
            repairRequiredFlag = true
            return ProfileBindingInvalidationResult.FAILED_CLOSED
        }
        bindings = updatedBindings
        tombstones = updatedTombstones
        return ProfileBindingInvalidationResult.REMOVED
    }

    /**
     * Best-effort fail-closed poisoning: truncate the persisted file so a reload
     * fails digest/format parsing instead of loading a stale binding. Never logs.
     */
    private fun poisonPersistedStateLocked() {
        val base = file.baseFile
        val backup = File(base.path + ".bak")
        poisonFile(base)
        poisonFile(backup)
        try {
            backup.delete()
        } catch (_: SecurityException) {
            // Primary file is already fail-closed; best effort for legacy backup.
        }
    }

    private fun poisonFile(target: File) {
        val poisoned = try {
            FileOutputStream(target, false).use { stream -> stream.write(0) }
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!poisoned) {
            try {
                target.delete()
            } catch (_: SecurityException) {
                // All I/O failed; in-memory fail-closed + requiresRepair still apply.
            }
        }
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
            tombstones = LinkedHashMap()
            return
        }
        val parsed = parse(bytes)
        if (parsed == null) {
            repairRequiredFlag = true
            bindings = LinkedHashMap()
            tombstones = LinkedHashMap()
            return
        }
        bindings = parsed.first
        tombstones = parsed.second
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

    private fun parse(bytes: ByteArray): Pair<LinkedHashMap<String, ProfileBinding>, LinkedHashMap<String, Long>>? {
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
            val bindingCount = input.readInt()
            val tombstoneCount = input.readInt()
            if (bindingCount < 0 || bindingCount > ProfileBindingBounds.MAX_BINDINGS) return null
            if (tombstoneCount < 0 || tombstoneCount > ProfileBindingBounds.MAX_TOMBSTONES) return null
            if (bindingCount + tombstoneCount > ProfileBindingBounds.MAX_TRACKED_PEERS) return null
            val resultBindings = LinkedHashMap<String, ProfileBinding>()
            repeat(bindingCount) {
                val peerId = readString(input, ProfileBindingBounds.MAX_PEER_ID_BYTES, opaque = false) ?: return null
                val phoneAccountKeyIndex = input.readInt()
                val tvAccountKeyIndex = input.readInt()
                val bindingGen = input.readLong()
                val phoneProfileName = readString(input, ProfileBindingBounds.MAX_PROFILE_NAME_BYTES, opaque = false) ?: return null
                val tvProfileName = readString(input, ProfileBindingBounds.MAX_PROFILE_NAME_BYTES, opaque = false) ?: return null
                val binding = ProfileBinding(
                    peerId = peerId,
                    phoneAccountKeyIndex = phoneAccountKeyIndex,
                    tvAccountKeyIndex = tvAccountKeyIndex,
                    phoneProfileName = phoneProfileName,
                    tvProfileName = tvProfileName,
                    bindingGen = bindingGen,
                )
                if (!ProfileBindingBounds.isValidBinding(binding)) return null
                if (resultBindings.put(peerId, binding) != null) return null
            }
            val resultTombstones = LinkedHashMap<String, Long>()
            repeat(tombstoneCount) {
                val peerId = readString(input, ProfileBindingBounds.MAX_PEER_ID_BYTES, opaque = false) ?: return null
                val highWater = input.readLong()
                if (highWater < 1) return null
                if (resultBindings.containsKey(peerId)) return null
                if (resultTombstones.put(peerId, highWater) != null) return null
            }
            if (input.read() != -1) return null
            Pair(resultBindings, resultTombstones)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun readString(input: DataInputStream, maxBytes: Int, opaque: Boolean): String? {
        val size = input.readInt()
        if (size !in 1..maxBytes) return null
        val bytes = ByteArray(size)
        input.readFully(bytes)
        val value = bytes.toString(Charsets.UTF_8)
        if (!value.toByteArray(Charsets.UTF_8).contentEquals(bytes)) return null
        val valid = if (opaque) {
            ProfileBindingBounds.isValidOpaqueId(value, maxBytes)
        } else {
            ProfileBindingBounds.isValidText(value, maxBytes)
        }
        return if (valid) value else null
    }

    private fun persist(
        bindingsToWrite: Map<String, ProfileBinding>,
        tombstonesToWrite: Map<String, Long>,
    ): Boolean {
        if (bindingsToWrite.size > ProfileBindingBounds.MAX_BINDINGS) return false
        if (tombstonesToWrite.size > ProfileBindingBounds.MAX_TOMBSTONES) return false
        if (bindingsToWrite.size + tombstonesToWrite.size > ProfileBindingBounds.MAX_TRACKED_PEERS) return false
        // Legacy backup recovery is never allowed to resurrect an older binding.
        val legacyBackup = File(file.baseFile.path + ".bak")
        if (legacyBackup.exists() && !legacyBackup.delete()) return false
        val encoded = encode(bindingsToWrite, tombstonesToWrite) ?: return false
        return try {
            // AtomicFile owns the pending stream: finishWrite commits/takes over on
            // success; failWrite discards/closes it on failure. Do not close it directly.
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

    private fun encode(
        bindingsToWrite: Map<String, ProfileBinding>,
        tombstonesToWrite: Map<String, Long>,
    ): ByteArray? {
        val body = ByteArrayOutputStream()
        DataOutputStream(body).use { stream ->
            stream.writeInt(MAGIC)
            stream.writeInt(FORMAT_VERSION)
            stream.writeInt(bindingsToWrite.size)
            stream.writeInt(tombstonesToWrite.size)
            bindingsToWrite.values.sortedBy { it.peerId }.forEach { binding ->
                if (!ProfileBindingBounds.isValidBinding(binding)) return null
                if (tombstonesToWrite.containsKey(binding.peerId)) return null
                writeString(stream, binding.peerId)
                stream.writeInt(binding.phoneAccountKeyIndex)
                stream.writeInt(binding.tvAccountKeyIndex)
                stream.writeLong(binding.bindingGen)
                writeString(stream, binding.phoneProfileName)
                writeString(stream, binding.tvProfileName)
            }
            tombstonesToWrite.entries.sortedBy { it.key }.forEach { (peerId, highWater) ->
                if (!ProfileBindingBounds.isValidText(peerId, ProfileBindingBounds.MAX_PEER_ID_BYTES)) return null
                if (highWater < 1) return null
                if (bindingsToWrite.containsKey(peerId)) return null
                writeString(stream, peerId)
                stream.writeLong(highWater)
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
        const val MAX_FILE_BYTES = 96 * 1024

        private const val MAGIC = 0x544C4244
        private const val FORMAT_VERSION = 2
        private const val HEADER_BYTES = 16
        private const val DIGEST_SIZE = 32
    }
}
