package dev.localml.bugos.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipInputStream

/** A validated .bug package: a zip of manifest.json, main.js, optional icon/assets/ui and signature.json. */
class BugPackage(
    val manifest: AppManifest,
    val files: Map<String, ByteArray>,
    /** Base64 public key, present only when the signature verified against the contents. */
    val signer: String?,
) {
    companion object {
        const val MAX_ENTRIES = 200
        const val MAX_TOTAL_BYTES = 8 * 1024 * 1024
        const val MAX_ENTRY_BYTES = 2 * 1024 * 1024
        private val ALLOWED = Regex("""^(manifest\.json|main\.js|icon\.(png|svg)|signature\.json|(assets|ui)/[A-Za-z0-9._\-/]+)$""")
        // DER prefix of an Ed25519 SubjectPublicKeyInfo; the 32-byte key follows.
        private val SPKI_PREFIX = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

        private fun invalid(message: String) = BugOSException(ErrorCode.INVALID_PACKAGE, message)

        /** Digest over every file except the signature itself. Must match the bundler's. */
        fun digest(files: Map<String, ByteArray>): String {
            val h = MessageDigest.getInstance("SHA-256")
            for (name in files.keys.sorted()) {
                if (name == "signature.json") continue
                h.update(name.toByteArray()); h.update(0)
                h.update(MessageDigest.getInstance("SHA-256").digest(files.getValue(name))); h.update('\n'.code.toByte())
            }
            return h.digest().joinToString("") { "%02x".format(it) }
        }

        /** Validates paths, sizes, manifest and signature. Throws INVALID_PACKAGE on any problem. */
        fun read(bytes: ByteArray): BugPackage {
            val files = LinkedHashMap<String, ByteArray>()
            try {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                    var total = 0L
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val name = entry.name
                        if (files.size >= MAX_ENTRIES) throw invalid("too many entries")
                        if (".." in name.split("/") || "\\" in name || name.startsWith("/") || !ALLOWED.matches(name))
                            throw invalid("path not allowed in package: \"$name\"")
                        if (name in files) throw invalid("duplicate entry $name")
                        val data = zip.readNBytes(MAX_ENTRY_BYTES + 1)
                        if (data.size > MAX_ENTRY_BYTES) throw invalid("$name is larger than $MAX_ENTRY_BYTES bytes")
                        total += data.size
                        if (total > MAX_TOTAL_BYTES) throw invalid("archive too large")
                        files[name] = data
                    }
                }
            } catch (e: BugOSException) {
                throw e
            } catch (e: Exception) {
                throw invalid("cannot read archive: ${e.message}")
            }
            if (files.isEmpty()) throw invalid("cannot read archive: not a zip archive")
            val manifestBytes = files["manifest.json"] ?: throw invalid("manifest.json is missing")
            if ("main.js" !in files) throw invalid("main.js is missing")
            val manifest = parseManifest(
                try { Json.parseToJsonElement(manifestBytes.decodeToString()) } catch (e: Exception) { throw invalid("manifest.json is not valid JSON") },
            )
            val signer = files["signature.json"]?.let { verify(files, it) }
            return BugPackage(manifest, files, signer)
        }

        private fun verify(files: Map<String, ByteArray>, signature: ByteArray): String {
            try {
                val sig = Json.parseToJsonElement(signature.decodeToString()).jsonObject
                val publicKey = sig.getValue("publicKey").jsonPrimitive.content
                val spki = Base64.getDecoder().decode(publicKey)
                val digest = digest(files)
                require(sig.getValue("algorithm").jsonPrimitive.content == "ed25519")
                require(sig.getValue("digest").jsonPrimitive.content == digest)
                require(spki.size == 44 && spki.copyOfRange(0, 12).contentEquals(SPKI_PREFIX))
                val verifier = Ed25519Signer().apply {
                    init(false, Ed25519PublicKeyParameters(spki, 12))
                    val message = digest.toByteArray()
                    update(message, 0, message.size)
                }
                require(verifier.verifySignature(Base64.getDecoder().decode(sig.getValue("signature").jsonPrimitive.content)))
                return publicKey
            } catch (e: Exception) {
                throw invalid("signature does not match package contents")
            }
        }
    }
}
