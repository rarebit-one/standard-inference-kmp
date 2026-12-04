package one.rarebit.standardinference.voidwhichbinds

import kotlinx.coroutines.test.runTest
import one.rarebit.standardinference.SigningRequest
import one.rarebit.voidwhichbinds.Ed25519Signer
import one.rarebit.voidwhichbinds.auth.DeviceCredential
import one.rarebit.voidwhichbinds.delegation.Delegation
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A delegate request signed with a real, freshly minted delegation (JDK Ed25519 keys). */
class VoidWhichBindsDelegateSignerTest {
    private class Key {
        private val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val private: PrivateKey = pair.private
        val public: PublicKey = pair.public

        /** The raw 32-byte public key: the tail of the X.509 SubjectPublicKeyInfo encoding. */
        val raw: ByteArray = public.encoded.copyOfRange(public.encoded.size - 32, public.encoded.size)
        val ref: String = "ed25519:" + raw.joinToString("") { "%02x".format(it) }
        val signer = Ed25519Signer { message ->
            Signature.getInstance("Ed25519").run { initSign(private); update(message); sign() }
        }

        fun verifies(message: ByteArray, signature: ByteArray): Boolean =
            Signature.getInstance("Ed25519").run { initVerify(public); update(message); verify(signature) }
    }

    private val user = Key()
    private val org = Key()
    private val member = Key() // the person's member key that issues the delegation
    private val agent = Key() // the delegate's own key (prn)
    private val now = 1_800_000_000L
    private val origin = "https://router.test"
    private val request = SigningRequest("POST", "$origin/v1/chat/completions", "/v1/chat/completions", origin, ByteArray(0))

    private fun mint(): String = Delegation.signWith(
        signer = member.signer,
        signerPublicKey = member.raw,
        d = Delegation(
            user = user.ref,
            org = org.ref,
            issuer = member.ref,
            principal = agent.ref,
            audience = origin,
            scopes = listOf("inference:use"),
            jti = Delegation.newJti(),
            nonce = Delegation.newNonce(),
            issuedAt = now,
            expiresAt = now + 3600,
        ),
    )

    private fun decode(part: String): ByteArray = Base64.getUrlDecoder().decode(part)

    @Test
    fun sendsTheDelegationAndAProofButNoDeviceCredential() = runTest {
        val token = mint()
        val signer = VoidWhichBindsDelegateSigner(
            delegation = DelegationPresenter(token, agent.signer, agent.raw, clock = { now + 5 }),
            membershipOps = { listOf("op-1") },
        )
        val headers = signer.sign(request)

        assertFalse("Authorization" in headers, "the router refuses a device credential together with a delegation")
        assertEquals(token, headers[Delegation.HEADER])
        assertTrue(DeviceCredential.MEMBERSHIP_HEADER in headers, "the person's ops travel with the delegation")

        // The proof is signed by the agent key, names the router as audience and hashes this delegation.
        val (body, sig) = headers.getValue(Delegation.PROOF_HEADER).split('.')
        assertTrue(agent.verifies(decode(body), decode(sig)), "proof signature")
        val json = decode(body).decodeToString()
        assertTrue("\"typ\":\"void-which-binds.delegation-pop\"" in json, json)
        assertTrue("\"aud\":\"$origin\"" in json, json)
        assertTrue("\"dlg\":\"${Delegation.bodyHash(token)}\"" in json, json)

        // The delegation itself verifies under the member key and carries the router's scope.
        val (dBody, dSig) = token.split('.')
        assertTrue(member.verifies(decode(dBody), decode(dSig)), "delegation signature")
        assertEquals(listOf("inference:use"), Delegation.parse(token).scopes)
    }

    @Test
    fun aRefusedDelegationIsNotRetried() = runTest {
        val signer = VoidWhichBindsDelegateSigner(DelegationPresenter(mint(), agent.signer, agent.raw, clock = { now }))
        assertFalse(signer.onUnauthenticated(), "only the person can issue a new delegation")
    }
}
