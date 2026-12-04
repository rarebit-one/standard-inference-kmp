package one.rarebit.standardinference

/** Header names and values from the contract. */
public object InferenceHeaders {
    /** The contract version this library speaks, sent on every request. */
    public const val CONTRACT_VERSION: String = "0.1"

    public const val CONTRACT: String = "Inference-Contract"
    public const val REQUEST_ID: String = "X-Request-ID"
    public const val IDEMPOTENCY_KEY: String = "Idempotency-Key"
    public const val DATA_CLASS: String = "Inference-Data-Class"
    public const val MAX_WAIT_MS: String = "Inference-Max-Wait-Ms"
    public const val HOSTED_CONSENT: String = "Inference-Hosted-Consent"
    public const val SERVED_BY: String = "Inference-Served-By"
}
