package com.lagradost.cloudstream3.tvlink.handoff

import androidx.core.util.AtomicFile
import com.lagradost.cloudstream3.lanlink.wire.HandoffLimits
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Durable store for explicitly approved phone/TV profile bindings.
 *
 * The injected directory is expected to be `noBackupFilesDir/tvlink`; the store
 * writes only its private `handoff-bindings.bin` file there using [AtomicFile].
 * Construction performs blocking file I/O and must run off the main thread.
 *
 * Pairing never calls this store. [recordApprovedBinding] requires both device
 * decisions to approve the same request and random TV-issued binding id, plus
 * unlocked current profile snapshots. No implicit/default approval exists.
 *
 * There is no lifetime peer cap or tombstone table: revoking a binding deletes
 * its entry, and a later explicit approval uses a fresh random binding id.
 * Corrupt/oversized/missing state yields no bindings; the next explicit approval
 * writes a fresh atomic file. Failed writes fail closed with no bindings exposed.
 */
class ProfileBindingStore(
    private val directory: File,
) {
    private val lock = Any()
    private val file = AtomicFile(File(directory, FILE_NAME))
    private var bindings = LinkedHashMap<String, ProfileBinding>()

    /** Called after the stored bindings changed (approve, revoke, forget); must not block. */
    @Volatile var onChanged: (() -> Unit)? = null
    private fun changed() { try { onChanged?.invoke() } catch (_: Throwable) {} }

    init {
        directory.mkdirs()
        bindings = load()
    }

    /** Looks up only by the caller-supplied authenticated peer id. */
    fun bindingFor(authenticatedPeerId: String): ProfileBinding? = synchronized(lock) {
        if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES)) {
            return null
        }
        bindings[authenticatedPeerId]
    }

    /**
     * Records an explicit binding only when both decisions approve the same request
     * id and random TV-issued binding id, and both current profile snapshots are
     * unlocked and valid. Declines, cancellations, locked/blank profiles, invalid
     * ids and mismatched requests store nothing.
     */
    fun recordApprovedBinding(
        authenticatedPeerId: String,
        requestId: String,
        bindingId: String,
        phoneProfile: ProfileSnapshot,
        tvProfile: ProfileSnapshot,
        phoneDecision: ProfileBindingDecision,
        tvDecision: ProfileBindingDecision,
        stillCurrent: () -> Boolean = { true },
    ): Boolean = synchronized(lock) {
        if (!stillCurrent()) return false
        if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES) ||
            !ProfileBindingBounds.isValidOpaqueId(requestId, ProfileBindingBounds.MAX_REQUEST_ID_BYTES) ||
            !HandoffValidation.isValidBindingId(bindingId) ||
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
                phoneDecision.bindingId == bindingId &&
                tvDecision.bindingId == bindingId
        if (!explicitDualApproval) return false

        val binding = ProfileBinding(
            peerId = authenticatedPeerId,
            phoneAccountKeyIndex = phoneProfile.accountKeyIndex,
            tvAccountKeyIndex = tvProfile.accountKeyIndex,
            phoneProfileName = phoneProfile.profileName,
            tvProfileName = tvProfile.profileName,
            bindingId = bindingId,
        )
        if (!ProfileBindingBounds.isValidBinding(binding)) return false
        val updated = LinkedHashMap(bindings)
        updated[authenticatedPeerId] = binding
        val encoded = encode(updated) ?: return false
        if (!writeEncoded(encoded)) {
            failClosedLocked()
            return false
        }
        bindings = updated
        changed()
        true
    }

    /** Deletes a peer's binding entry. Returns true only when durably removed. */
    fun revokeBinding(authenticatedPeerId: String): Boolean = synchronized(lock) {
        deleteLocked(authenticatedPeerId)
    }

    /** Forgetting a paired peer deletes any binding for that peer. */
    fun forgetPeer(authenticatedPeerId: String): Boolean = synchronized(lock) {
        deleteLocked(authenticatedPeerId)
    }

    /** Idempotent deletion for a user Forget operation; absent approval is already removed. */
    fun forgetPeerDurably(authenticatedPeerId: String): Boolean = synchronized(lock) {
        if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES)) false
        else if (bindings.containsKey(authenticatedPeerId)) deleteLocked(authenticatedPeerId)
        else {
            // Confirm absence durably, including a retry after an earlier fail-closed write.
            val encoded = encode(bindings)
            if (encoded != null && writeEncoded(encoded)) true
            else { failClosedLocked(); false }
        }
    }

    /**
     * Revokes the stored binding when the caller's current local profile was
     * changed, deleted (null), or is now locked. Matching unlocked snapshot does
     * nothing.
     */
    fun revokeIfLocalProfileChanged(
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
        deleteLocked(authenticatedPeerId)
    }

    /** An account was deleted: every binding that points at it on [side] goes with it. */
    fun revokeBindingsForAccount(side: ProfileBindingSide, accountKeyIndex: Int): Int = synchronized(lock) {
        val doomed = bindings.values.filter {
            when (side) {
                ProfileBindingSide.PHONE -> it.phoneAccountKeyIndex == accountKeyIndex
                ProfileBindingSide.TV -> it.tvAccountKeyIndex == accountKeyIndex
            }
        }.map { it.peerId }
        doomed.count { deleteLocked(it) }
    }

    private fun deleteLocked(authenticatedPeerId: String): Boolean {
        if (!ProfileBindingBounds.isValidText(authenticatedPeerId, ProfileBindingBounds.MAX_PEER_ID_BYTES)) {
            return false
        }
        if (!bindings.containsKey(authenticatedPeerId)) return false
        val updated = LinkedHashMap(bindings)
        updated.remove(authenticatedPeerId)
        val encoded = encode(updated)
        if (encoded == null || !writeEncoded(encoded)) {
            failClosedLocked()
            return false
        }
        bindings = updated
        changed()
        return true
    }

    /**
     * Failed writes expose no bindings and poison committed/backup state so a
     * reload cannot resurrect a stale binding. A later explicit both-approved
     * record writes a fresh atomic file.
     */
    private fun failClosedLocked() {
        bindings = LinkedHashMap()
        changed()
        val base = file.baseFile
        val backup = File(base.path + ".bak")
        val pending = File(base.path + ".new")
        poisonFile(base)
        poisonFile(backup)
        try {
            backup.delete()
        } catch (_: SecurityException) {
            // Best effort; in-memory state is already empty.
        }
        try {
            pending.delete()
        } catch (_: SecurityException) {
            // Best effort; pending file is never read as committed state.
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
                // All I/O failed; in-memory fail-closed still applies.
            }
        }
    }

    private fun load(): LinkedHashMap<String, ProfileBinding> {
        val base = file.baseFile
        if (!base.exists()) return LinkedHashMap()
        val bytes = try {
            readCommittedFile(base)
        } catch (_: IOException) {
            return LinkedHashMap()
        } ?: return LinkedHashMap()
        return parse(bytes) ?: LinkedHashMap()
    }

    /**
     * Reads only the committed base file. Legacy `.bak` and pending `.new` files
     * are never trusted, so restored/pending state cannot revive a revoked binding.
     */
    private fun readCommittedFile(base: File): ByteArray? {
        FileInputStream(base).use { stream ->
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
            return bytes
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
            val bindingCount = input.readInt()
            if (bindingCount < 0) return null
            val result = LinkedHashMap<String, ProfileBinding>()
            repeat(bindingCount) {
                val peerId = readString(input, ProfileBindingBounds.MAX_PEER_ID_BYTES) ?: return null
                val phoneAccountKeyIndex = input.readInt()
                val tvAccountKeyIndex = input.readInt()
                val phoneProfileName = readString(input, ProfileBindingBounds.MAX_PROFILE_NAME_BYTES) ?: return null
                val tvProfileName = readString(input, ProfileBindingBounds.MAX_PROFILE_NAME_BYTES) ?: return null
                val bindingId = readString(input, HandoffLimits.BINDING_ID_HEX_CHARS) ?: return null
                val binding = ProfileBinding(
                    peerId = peerId,
                    phoneAccountKeyIndex = phoneAccountKeyIndex,
                    tvAccountKeyIndex = tvAccountKeyIndex,
                    phoneProfileName = phoneProfileName,
                    tvProfileName = tvProfileName,
                    bindingId = bindingId,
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
        return if (ProfileBindingBounds.isValidText(value, maxBytes)) value else null
    }

    private fun writeEncoded(encoded: ByteArray): Boolean {
        // Legacy backup recovery is never allowed to resurrect an older binding.
        val legacyBackup = File(file.baseFile.path + ".bak")
        try {
            if (legacyBackup.exists() && !legacyBackup.delete()) return false
        } catch (_: SecurityException) {
            return false
        }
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
                writeString(stream, binding.phoneProfileName)
                writeString(stream, binding.tvProfileName)
                writeString(stream, binding.bindingId)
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
        const val BINDING_ID_BYTES = 16

        private const val MAGIC = 0x544C4244
        private const val FORMAT_VERSION = 3
        private const val HEADER_BYTES = 12
        private const val DIGEST_SIZE = 32
        private val HEX = "0123456789abcdef".toCharArray()

        /** Generates a fresh 128-bit random binding id as 32 lowercase hex chars. */
        fun newBindingId(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(BINDING_ID_BYTES)
            random.nextBytes(bytes)
            val chars = CharArray(BINDING_ID_BYTES * 2)
            for (index in bytes.indices) {
                val value = bytes[index].toInt() and 0xff
                chars[index * 2] = HEX[value ushr 4]
                chars[index * 2 + 1] = HEX[value and 0x0f]
            }
            return String(chars)
        }
    }
}
