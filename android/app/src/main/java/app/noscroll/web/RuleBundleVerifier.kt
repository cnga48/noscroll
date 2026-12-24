
package app.noscroll.web

import android.content.Context
import java.util.Base64
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONArray
import org.json.JSONObject
import android.util.Log

/**
 * Verifies signed rule bundles using the fork's committed Ed25519 public key.
 *
 * Canonicalisation mirrors tools/sign-bundle.mjs:
 * - remove the top-level "signature" property
 * - recursively sort object keys
 * - preserve array order
 * - encode compact JSON as UTF-8
 */
object RuleBundleVerifier {

    private const val PUBLIC_KEY_ASSET = "rules-signing.pub.raw"

    @Volatile
    private var cachedPublicKey: Ed25519PublicKeyParameters? = null

    private fun loadPublicKey(context: Context): Ed25519PublicKeyParameters {
        cachedPublicKey?.let { return it }

        val raw = context.assets.open(PUBLIC_KEY_ASSET).use { it.readBytes() }

        require(raw.size == Ed25519PublicKeyParameters.KEY_SIZE) {
            "Invalid Ed25519 public key length: ${raw.size}"
        }

        return Ed25519PublicKeyParameters(raw, 0).also {
            cachedPublicKey = it
        }
    }

    fun verify(context: Context, rawJson: String): Boolean {
    return try {
        verifyWithPublicKey(rawJson, loadPublicKey(context).encoded)
    } catch (error: Exception) {
        Log.e("NoScroll", "Rule verification error", error)
        false
    }
}

internal fun verifyWithPublicKey(
    rawJson: String,
    publicKeyRaw: ByteArray
): Boolean {
    return try {
        if (publicKeyRaw.size != Ed25519PublicKeyParameters.KEY_SIZE) {
            return false
        }

        val bundle = JSONObject(rawJson)
        val signatureText = bundle.optString("signature", "")
        if (signatureText.isBlank()) return false

        val signature = Base64.getDecoder().decode(signatureText)
        if (signature.size != 64) return false

        val canonical = canonicalize(bundle).toByteArray(Charsets.UTF_8)
        Log.e("NoScroll", "Canonical JSON: ${canonical.toString(Charsets.UTF_8)}")

        val publicKey = Ed25519PublicKeyParameters(publicKeyRaw, 0)
        val verifier = Ed25519Signer()

        verifier.init(false, publicKey)
        verifier.update(canonical, 0, canonical.size)

        val verified = verifier.verifySignature(signature)

val digest = java.security.MessageDigest
    .getInstance("SHA-256")
    .digest(canonical)
    .joinToString("") { "%02x".format(it) }

Log.e(
    "NoScroll",
    "Signature result: $verified, canonical SHA-256: $digest, bytes: ${canonical.size}"
)

verified
        } catch (error: Exception) {
        Log.e("NoScroll", "Signature verification processing error", error)
        false
    }
}
    internal fun canonicalize(bundle: JSONObject): String {
        val copy = JSONObject(bundle.toString())
        copy.remove("signature")
        return canonicalValue(copy)
    }
    
    private fun quoteJsonString(value: String): String {
    val result = StringBuilder("\"")
    var index = 0

    while (index < value.length) {
        val char = value[index]

        when {
            char == '"' -> result.append("\\\"")
            char == '\\' -> result.append("\\\\")
            char == '\b' -> result.append("\\b")
            char == '\t' -> result.append("\\t")
            char == '\n' -> result.append("\\n")
            char == '\u000C' -> result.append("\\f")
            char == '\r' -> result.append("\\r")

            char.code < 0x20 -> {
                result.append("\\u")
                result.append(char.code.toString(16).padStart(4, '0'))
            }

            char.isHighSurrogate() -> {
                if (index + 1 < value.length &&
                    value[index + 1].isLowSurrogate()
                ) {
                    result.append(char)
                    result.append(value[index + 1])
                    index++
                } else {
                    result.append("\\u")
                    result.append(char.code.toString(16).padStart(4, '0'))
                }
            }

            char.isLowSurrogate() -> {
                result.append("\\u")
                result.append(char.code.toString(16).padStart(4, '0'))
            }

            else -> result.append(char)
        }

        index++
    }

    return result.append('"').toString()
}

    private fun canonicalValue(value: Any?): String {
        return when (value) {
            is JSONObject -> {
                val keys = value.keys().asSequence().toList().sorted()
                keys.joinToString(
                    prefix = "{",
                    postfix = "}",
                    separator = ","
                ) { key ->
                    quoteJsonString(key) + ":" + canonicalValue(value.get(key))
                }
            }

            is JSONArray -> {
                (0 until value.length()).joinToString(
                    prefix = "[",
                    postfix = "]",
                    separator = ","
                ) { index ->
                    canonicalValue(value.get(index))
                }
            }

            JSONObject.NULL -> "null"
            is String -> quoteJsonString(value)
            is Number -> value.toString()
            is Boolean -> value.toString()
            else -> throw IllegalArgumentException(
                "Unsupported JSON value: ${value?.javaClass?.name}"
            )
        }
    }
}
