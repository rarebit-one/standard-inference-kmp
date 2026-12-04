# AGENTS.md

Kotlin Multiplatform client for a standard-inference router. This is a public repository:
keep code, docs, commits and PRs generic. Never name a real person, machine, host or site;
use the example names in `docs/contract.md` (alex, sam, gpu-a, text-small …).

## Workflow

- Work in a linked worktree (`git worktree add .worktrees/<slug> -b <branch> origin/main`), never in the main checkout.
- Commits are signed. Changes go through pull requests.
- Run `./gradlew jvmTest` before pushing (the Void-Which-Binds module needs GitHub Packages
  credentials; see README). Android compiles only where an SDK is installed; CI
  (`.github/workflows/ci.yml`) runs `check` and the Android compile with one.
- Public API changes need new ABI dumps (`api/`): `./gradlew updateKotlinAbi` with an SDK, or
  the `abi-dumps` artifact of the failed CI run.
- Releases: bump `VERSION_NAME`, merge, push a `v<version>` tag; `release.yml` publishes to
  GitHub Packages. Pin every third-party action to a full commit SHA with the tag in a comment.

## Layout

- `standard-inference-client`: `InferenceClient`, wire models, `InferenceException`, the
  `RequestSigner` seam, the SSE reader and the retry/idempotency transport. `commonMain` only:
  no platform APIs, no secrets. Public API is explicit (`explicitApi()`).
- `standard-inference-voidwhichbinds`: `VoidWhichBindsSigner` over `void-which-binds-client`.
  Keep that dependency out of the client module so apps without it pull only Maven Central.
- `docs/contract.md`: a copy of the router's contract. The router project owns the canonical
  text; update the copy (with private names replaced) when it changes, then make the tests match.

## Rules that matter

- Idempotency: a call that creates work gets one key for all its attempts. Retry with the same
  key on an unknown outcome; a new key only when the router said `admitted: false`. Do not
  retry a stream after output reached the caller.
- Errors: every contract error type maps to an `InferenceException` subclass in
  `InferenceException.kt`; add new types there and to `ErrorsTest`'s table.
- Tests run against Ktor's `MockEngine` (`FakeRouter` in `commonTest`).
