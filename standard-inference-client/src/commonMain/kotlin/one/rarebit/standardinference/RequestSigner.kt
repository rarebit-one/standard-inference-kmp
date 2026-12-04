package one.rarebit.standardinference

/**
 * Adds authentication headers to each request the client sends.
 *
 * The library holds no secrets. The app supplies a signer that reaches its own credential
 * store (for Void-Which-Binds, the device credential in hardware-backed storage; see the
 * `standard-inference-voidwhichbinds` module).
 *
 * [sign] runs once per attempt, so a signer that mints short-lived proofs gets a fresh call
 * on every retry. It may suspend, for example while the platform asks for user presence.
 */
public interface RequestSigner {
    /** The headers to add to [request], typically `Authorization` and any companions. */
    public suspend fun sign(request: SigningRequest): Map<String, String>

    /**
     * Called after the router answered `401 unauthenticated`. Return `true` if the signer
     * refreshed its credential and one retry is worthwhile; the client retries at most once
     * per call. The default never retries.
     */
    public suspend fun onUnauthenticated(): Boolean = false
}

/**
 * What a [RequestSigner] may bind a proof to.
 *
 * @property method the HTTP method, upper case.
 * @property url the full request URL, including the query string.
 * @property path the encoded path, starting with the base URL's path (for example `/v1/jobs`).
 * @property origin the router's origin (`scheme://host[:port]`), the proof's audience.
 * @property body the exact bytes of the request body; empty when there is none.
 */
public class SigningRequest(
    public val method: String,
    public val url: String,
    public val path: String,
    public val origin: String,
    public val body: ByteArray,
) {
    override fun toString(): String = "SigningRequest($method $path, ${body.size} body bytes)"
}

/** A signer that adds nothing. For tests and for routers that sit behind another auth layer. */
public object NoAuth : RequestSigner {
    override suspend fun sign(request: SigningRequest): Map<String, String> = emptyMap()
}
