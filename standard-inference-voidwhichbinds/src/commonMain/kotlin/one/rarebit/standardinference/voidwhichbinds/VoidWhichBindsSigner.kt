package one.rarebit.standardinference.voidwhichbinds

import kotlinx.coroutines.withContext
import one.rarebit.standardinference.RequestSigner
import one.rarebit.standardinference.SigningRequest
import one.rarebit.voidwhichbinds.Ed25519Signer
import one.rarebit.voidwhichbinds.auth.DeviceCredential
import one.rarebit.voidwhichbinds.auth.OrgRequest
import one.rarebit.voidwhichbinds.delegation.Delegation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * A [RequestSigner] that authenticates as an enrolled Void-Which-Binds device.
 *
 * Every request carries `Authorization: Device <cert>~<proof>` from [credential], whose
 * possession proof is minted by the device key and reused for its short lifetime (so a phone
 * does not ask for user presence on every request). On a `401` the proof is re-minted once.
 *
 * Which membership headers go with it depends on how the router knows the person:
 * - **org path** ([org] set): the org, roster and person ops from [OrgRequest];
 * - **sovereign path** ([org] null): the person ops from [membershipOps], when there are any.
 *
 * A delegate (an automation acting for a person) also passes [delegation], which adds the
 * person's grant and a fresh proof that this delegate holds the granted key.
 *
 * The signer keeps no secrets of its own: keys stay in the app's keystore behind
 * [DeviceCredential] and [Ed25519Signer].
 *
 * **Not covered yet.** The contract (§2) asks for a proof bound to the method, path and body
 * hash. Void-Which-Binds' possession proof binds only the cert and a time window, so the
 * request itself is not signed. See the contract notes in `docs/contract.md`.
 *
 * @param signingContext where proofs are minted. Minting may block on a hardware keystore or a
 *   user-presence prompt, so pass a dispatcher suited to blocking work (for example
 *   `Dispatchers.IO`).
 */
public class VoidWhichBindsSigner(
    private val credential: DeviceCredential,
    private val org: OrgRequest? = null,
    private val membershipOps: () -> List<String> = { emptyList() },
    private val delegation: DelegationPresenter? = null,
    private val signingContext: CoroutineContext = EmptyCoroutineContext,
) : RequestSigner {

    override suspend fun sign(request: SigningRequest): Map<String, String> = withContext(signingContext) {
        val headers = LinkedHashMap<String, String>()
        headers[DeviceCredential.HEADER] = credential.headerValue()
        if (org != null) {
            headers.putAll(org.presentedHeaders())
        } else {
            val ops = DeviceCredential.membershipHeaderValue(membershipOps())
            if (ops.isNotEmpty()) headers[DeviceCredential.MEMBERSHIP_HEADER] = ops
        }
        delegation?.let { headers.putAll(it.headers(request.origin)) }
        headers
    }

    override suspend fun onUnauthenticated(): Boolean = withContext(signingContext) {
        credential.refresh()
        true
    }
}

/**
 * Presents a Void-Which-Binds delegation grant: the token a person signed for this delegate,
 * plus a proof of possession of the delegate's key, minted per request.
 *
 * @param token the delegation token from the granting person.
 * @param signer the delegate's own Ed25519 key (the grant's `prn`).
 * @param publicKey that key's 32-byte public key.
 * @param clock unix seconds now.
 * @param audience the proof's audience; the router's origin when null.
 */
public class DelegationPresenter(
    private val token: String,
    private val signer: Ed25519Signer,
    private val publicKey: ByteArray,
    private val clock: () -> Long,
    private val audience: String? = null,
) {
    internal fun headers(origin: String): Map<String, String> = mapOf(
        Delegation.HEADER to token,
        Delegation.PROOF_HEADER to Delegation.signProofWith(
            signer = signer,
            signerPublicKey = publicKey,
            delegationToken = token,
            aud = audience ?: origin,
            now = clock(),
        ),
    )
}
