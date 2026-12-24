package app.noscroll.web

import java.io.File
import java.security.SecureRandom
import java.util.Base64
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleBundleVerifierTest {

    @Test
    fun canonicalizeSortsKeysAndPreservesArrayOrder() {
        val input = JSONObject(
            """
            {
                "z": 1,
                "signature": "ignored",
                "b": [3, 2, 1],
                "a": {
                    "y": true,
                    "x": "hello"
                }
            }
            """.trimIndent()
        )

        val result = RuleBundleVerifier.canonicalize(input)

        assertEquals(
            """{"a":{"x":"hello","y":true},"b":[3,2,1],"z":1}""",
            result
        )
    }

    @Test
    fun canonicalizeRemovesOnlyTopLevelSignature() {
        val input = JSONObject(
            """
            {
                "signature": "top-level",
                "nested": {
                    "signature": "nested-value"
                }
            }
            """.trimIndent()
        )

        val result = RuleBundleVerifier.canonicalize(input)

        assertEquals(
            """{"nested":{"signature":"nested-value"}}""",
            result
        )
    }

    @Test
    fun canonicalizeMatchesNodeForAllRuleBundles() {
        val projectRoot = File("../..")
        val rulesDir = projectRoot.resolve("rules")

        val ruleFiles = rulesDir.listFiles()
            ?.filter { it.extension == "json" }
            ?.sortedBy { it.name }
            ?: error("Rules directory not found")

        assertEquals(8, ruleFiles.size)

        for (file in ruleFiles) {
            val bundle = JSONObject(file.readText())
            val actual = RuleBundleVerifier.canonicalize(bundle)

            val expected = ProcessBuilder(
                "node",
                "tools/sign-bundle.mjs",
                "canonical",
                "rules/${file.name}"
            )
                .directory(projectRoot)
                .redirectErrorStream(true)
                .start()
                .inputStream
                .bufferedReader()
                .readText()

            assertEquals("Canonical JSON differs for ${file.name}", expected, actual)
        }
    }
    
    @Test
fun verifiesAllCheckedInRuleBundlesWithProjectPublicKey() {
    val projectRoot = File("../..")
    val rulesDir = projectRoot.resolve("rules")
    val publicKey = projectRoot.resolve("keys/rules-signing.pub.raw")
        .readBytes()

    val ruleFiles = rulesDir.listFiles()
        ?.filter { it.extension == "json" }
        ?.sortedBy { it.name }
        ?: error("Rules directory not found")

    assertEquals(8, ruleFiles.size)
    assertEquals(32, publicKey.size)

    for (file in ruleFiles) {
        assertTrue(
            "Signature verification failed for ${file.name}",
            RuleBundleVerifier.verifyWithPublicKey(
                file.readText(),
                publicKey
            )
        )
    }
}

    @Test
    fun verifiesValidEd25519Signature() {
        val keyPair = generateKeyPair()
        val bundle = signedBundle(keyPair.privateKey)

        assertTrue(
            RuleBundleVerifier.verifyWithPublicKey(
                bundle.toString(),
                keyPair.publicKey.encoded
            )
        )
    }

    @Test
    fun rejectsPayloadModifiedAfterSigning() {
        val keyPair = generateKeyPair()
        val bundle = signedBundle(keyPair.privateKey)

        bundle.put("version", 999)

        assertFalse(
            RuleBundleVerifier.verifyWithPublicKey(
                bundle.toString(),
                keyPair.publicKey.encoded
            )
        )
    }

    @Test
    fun rejectsSignatureFromDifferentKey() {
        val signingKeyPair = generateKeyPair()
        val differentKeyPair = generateKeyPair()
        val bundle = signedBundle(signingKeyPair.privateKey)

        assertFalse(
            RuleBundleVerifier.verifyWithPublicKey(
                bundle.toString(),
                differentKeyPair.publicKey.encoded
            )
        )
    }

    @Test
    fun rejectsMalformedSignatureAndPublicKey() {
        val keyPair = generateKeyPair()
        val bundle = JSONObject()
            .put("version", 1)
            .put("signature", "not-a-valid-base64-signature")

        assertFalse(
            RuleBundleVerifier.verifyWithPublicKey(
                bundle.toString(),
                keyPair.publicKey.encoded
            )
        )

        val validBundle = signedBundle(keyPair.privateKey)

        assertFalse(
            RuleBundleVerifier.verifyWithPublicKey(
                validBundle.toString(),
                ByteArray(12)
            )
        )
    }

    private data class TestKeyPair(
        val privateKey: Ed25519PrivateKeyParameters,
        val publicKey: org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
    )

    private fun generateKeyPair(): TestKeyPair {
        val privateKey = Ed25519PrivateKeyParameters(SecureRandom())
        return TestKeyPair(privateKey, privateKey.generatePublicKey())
    }

    private fun signedBundle(
        privateKey: Ed25519PrivateKeyParameters
    ): JSONObject {
        val bundle = JSONObject()
            .put("version", 1)
            .put("minEngine", 1)
            .put("services", JSONObject())

        val canonical = RuleBundleVerifier.canonicalize(bundle)
            .toByteArray(Charsets.UTF_8)

        val signer = Ed25519Signer()
        signer.init(true, privateKey)
        signer.update(canonical, 0, canonical.size)

        val signature = Base64.getEncoder()
            .encodeToString(signer.generateSignature())

        bundle.put("signature", signature)
        return bundle
    }
}
