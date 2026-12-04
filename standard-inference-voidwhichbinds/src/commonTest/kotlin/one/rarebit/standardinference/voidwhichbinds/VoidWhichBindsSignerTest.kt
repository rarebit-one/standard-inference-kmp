package one.rarebit.standardinference.voidwhichbinds

import kotlinx.coroutines.test.runTest
import one.rarebit.standardinference.SigningRequest
import one.rarebit.voidwhichbinds.Ed25519Signer
import one.rarebit.voidwhichbinds.auth.DeviceCredential
import one.rarebit.voidwhichbinds.auth.OrgRequest
import one.rarebit.voidwhichbinds.auth.PossessionProof
import one.rarebit.voidwhichbinds.auth.RpHeaders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class VoidWhichBindsSignerTest {
    // A stand-in device key: the proof's shape is checked here, not its signature.
    private var signatures = 0
    private val deviceKey = Ed25519Signer { signatures++; ByteArray(64) }
    private var now = 1_000_000L
    private val cert = "cert-payload.cert-signature"
    private val request = SigningRequest("POST", "https://router.test/v1/jobs", "/v1/jobs", "https://router.test", ByteArray(0))

    @Test
    fun sendsTheDeviceCredentialAndReusesTheProof() = runTest {
        val signer = VoidWhichBindsSigner(DeviceCredential(cert, deviceKey, clock = { now }))
        val first = signer.sign(request)
        val auth = first.getValue("Authorization")
        assertTrue(auth.startsWith("Device $cert~"))
        val (sentCert, proof) = DeviceCredential.parse(auth)
        assertEquals(cert, sentCert)
        assertEquals(PossessionProof.certHash(cert), PossessionProof.parse(proof).certHash)
        assertFalse(DeviceCredential.MEMBERSHIP_HEADER in first, "no ops, no membership header")

        now += 10
        assertEquals(auth, signer.sign(request).getValue("Authorization"), "the proof is reused inside its window")
        assertEquals(1, signatures)

        now += 1
        assertTrue(signer.onUnauthenticated())
        assertEquals(2, signatures, "a 401 re-mints")
        assertNotEquals(auth, signer.sign(request).getValue("Authorization"))
    }

    @Test
    fun orgPathAddsTheOrgHeader() = runTest {
        val org = "ed25519:d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        val signer = VoidWhichBindsSigner(DeviceCredential(cert, deviceKey, clock = { now }), org = OrgRequest(org))
        val headers = signer.sign(request)
        assertEquals(org, headers[RpHeaders.ORG_HEADER])
        assertTrue(headers.getValue("Authorization").startsWith("Device "))
    }
}
