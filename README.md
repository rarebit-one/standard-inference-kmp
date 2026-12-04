# standard-inference-kmp

A Kotlin Multiplatform client for a standard-inference router: one server in front of
self-hosted AI engines (text, image, video, audio) that authenticates each caller, applies
their policy, queues work, and can fall back to a hosted provider when the caller agrees.

The library is how an app talks to that router. It covers chat with streamed answers,
uploads, image/video/audio jobs with live progress, and the router's typed errors. It holds
no secrets: the app supplies a signer that reaches its own credential store.

The wire contract is in [docs/contract.md](docs/contract.md) (v0.1, draft).

Status: early, pre-1.0. Published to GitHub Packages. Targets: JVM and Android (iOS later).

## Modules

| Module | What it is |
|---|---|
| `standard-inference-client` | `InferenceClient`, the models, the errors and the `RequestSigner` seam. Needs only Ktor, kotlinx.coroutines and kotlinx.serialization from Maven Central. |
| `standard-inference-voidwhichbinds` | `VoidWhichBindsSigner`, which signs requests with an enrolled Void-Which-Binds device credential. Depends on `one.rarebit.voidwhichbinds:void-which-binds-client` from GitHub Packages. |

## Installing

Both modules are published to GitHub Packages. GitHub Packages needs a token with
`read:packages` even for public packages (in a workflow, the workflow token with
`packages: read`).

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
        maven {
            // rarebit-one/* also serves void-which-binds-client, which the signer module needs.
            url = uri("https://maven.pkg.github.com/rarebit-one/*")
            credentials {
                username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GITHUB_ACTOR")
                password = providers.gradleProperty("gpr.token").orNull ?: System.getenv("GITHUB_TOKEN")
            }
            content {
                includeGroup("one.rarebit.standardinference")
                includeGroup("one.rarebit.voidwhichbinds")
            }
        }
    }
}

// build.gradle.kts (commonMain)
implementation("one.rarebit.standardinference:standard-inference-client:0.1.0")
implementation("one.rarebit.standardinference:standard-inference-voidwhichbinds:0.1.0") // optional
```

## Usage

```kotlin
val client = InferenceClient(
    httpClient = HttpClient(OkHttp),   // any Ktor engine; the client never closes it
    config = InferenceConfig(baseUrl = "https://router.example/v1"),
    signer = VoidWhichBindsSigner(deviceCredential, signingContext = Dispatchers.IO),
)

// Chat, streamed.
try {
    client.chat(ChatRequest("text-small", listOf(ChatMessage.user("Hello")))).collect { event ->
        when (event) {
            is ChatEvent.Started -> showHostedLabel(event.servedBy?.isHosted == true)
            is ChatEvent.Delta -> append(event.content.orEmpty())
            else -> Unit
        }
    }
} catch (busy: InferenceException.LocalBusy) {
    // Local capacity is full. If the person's policy allows, the router offers the hosted
    // provider: show "Wait" (call chat again later) or "Use hosted".
    if (busy.hostedOffer != null && userChoseHosted()) {
        client.retryWithHostedConsent(busy).collect { /* as above */ }
    }
}

// An image job.
val image = client.upload(photoBytes, "image/png")
val mask = client.upload(maskBytes, "image/png")
val accepted = client.submitJob(
    JobRequest(
        type = JobType.IMAGE_INPAINT,
        model = "image-small",
        params = buildJsonObject { put("prompt", "a red door") },
        inputs = JobInputs(image = image.ref, mask = mask.ref),
    ),
)
client.jobEvents(accepted.jobId).collect { event ->
    if (event is JobEvent.State && event.job.state == "succeeded") {
        val bytes = client.output(accepted.jobId, event.job.outputs.first())
    }
}
```

Also: `me()`, `models()`, `status()`, `job(id)`, `jobs(state, limit)` and `cancel(id)`.

## Retries and idempotency

Every call that creates work (chat, upload, job) gets a fresh `Idempotency-Key`.

- If the outcome is unknown (a timeout, a dropped connection, a malformed response), the client
  retries with the **same** key, a few times with backoff. If it still doesn't know, it throws
  `InferenceException.OutcomeUnknown` with that key; pass it back as `idempotencyKey` to retry
  later. Never retry such a call with a new key.
- If the router says the work was not admitted (`admitted: false`), a new call with a new key is
  safe. `InferenceException.safeToRetryWithNewKey` says so.
- A chat stream that breaks after text has reached you is not retried, because a retry would
  repeat it. You get `OutcomeUnknown`.
- On `401` the signer may refresh its credential once.

## Errors

Each contract error type maps to a subclass of `InferenceException` (`InvalidRequest`,
`Unauthenticated`, `Forbidden`, `NotFound`, `Conflict`, `TooLarge`, `QueueFull`, `LocalBusy`,
`InferenceDeferred`, `LocalUnavailable`, `Unexpected`, plus the client-side `OutcomeUnknown`).
Each keeps the router's `type`, `admitted`, `retry_after_ms` and `details`.

## Authentication

`RequestSigner` gets the method, path, origin and exact body bytes of every attempt and
returns the headers to add. `VoidWhichBindsSigner` sends `Authorization: Device <cert>~<proof>`
and, depending on how the router knows the person, the org or membership headers; delegates add
a grant and a per-request proof. See the open points in the contract appendix: today's
Void-Which-Binds proof is not bound to the individual request.

## Building

JDK 21. Use the wrapper.

```sh
./gradlew :standard-inference-client:jvmTest      # no credentials needed
./gradlew jvmTest                                 # both modules; needs GitHub Packages access
```

The Void-Which-Binds module resolves from GitHub Packages, which needs a token with
`read:packages`: set `gpr.user`/`gpr.token` in `~/.gradle/gradle.properties`, or
`GITHUB_ACTOR`/`GITHUB_TOKEN`. The Android target is configured only when an Android SDK is
present (`ANDROID_HOME`, `ANDROID_SDK_ROOT` or `sdk.dir` in `local.properties`).

The public API is checked against the dumps in each module's `api/` directory, but only when
the Android target is configured, because the dump layout depends on the target set. After an
intended API change, run `./gradlew updateKotlinAbi` with an SDK and commit the result.
Without an SDK, push the change: the failed CI run uploads the regenerated dumps as the
`abi-dumps` artifact.

## Releasing

1. In a pull request, set `VERSION_NAME` in `gradle.properties` to the new version and merge it.
2. Tag the merge commit and push the tag: `git tag -s v0.1.0 && git push origin v0.1.0`.

The `Release` workflow checks that the tag equals `v$VERSION_NAME`, re-runs the checks, then
publishes every target of both modules to GitHub Packages. A version can be published only
once.

## Licence

Apache License 2.0. See [LICENSE](LICENSE).
