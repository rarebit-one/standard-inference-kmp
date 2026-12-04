<!-- Copy of the router's API contract, v0.1 draft. The router project owns the canonical text;
     update this copy when it changes. Names of people, machines and models here are examples. -->

# standard-inference API contract, v0.1 (draft)

Status: draft for review, 2026-12-04. Shared by the router (Go) and `standard-inference-kmp` (Kotlin Multiplatform). Where this file says **TBD**, the router work settles it and updates this file.

Scope: one router in front of self-hosted engines (text, image, video, audio) for a small group of people and their automations. The router authenticates callers, applies each person's policy, routes text, queues jobs and optionally falls back to a hosted provider. It stores no conversations and logs no prompts or outputs.

## 1. Conventions

- Base URL: `https://<router-host>/v1`. JSON bodies, UTF-8. Times are RFC 3339 UTC. Durations are integer milliseconds (`*_ms`).
- Every response carries `Inference-Contract: 0.1`. Clients send it too; the router rejects an unknown major version with `400 contract_unsupported`.
- `X-Request-ID` (client-generated UUID) is echoed back and appears in the metadata log.
- `Idempotency-Key` (UUID) is required on every `POST` that creates work (`/chat/completions`, `/jobs`, `/images/generations`, `/uploads`). Reusing a key with the same body returns the original outcome; with a different body, `409 idempotency_conflict`.
- Streaming uses Server-Sent Events (`text/event-stream`), with `X-Accel-Buffering: no`.

## 2. Authentication: Void-Which-Binds

The router is a Void-Which-Binds relying party. It pins the roster's genesis identity and each person's identity, and verifies offline with void-which-binds-go (`rp`, `roster`). Gen2 wire only.

Callers present one of:

| Caller | Credential | Header |
|---|---|---|
| A person's device (apps via `standard-inference-kmp`) | Device enrolment certificate + per-request possession proof | `Authorization: Device <cert>~<proof>` — **TBD**: confirm against void-which-binds-go |
| A delegate acting for a person (a chat assistant, automations, an operator's agent) | Signed, expiring grant from that person, plus the delegate's own device credential | `Void-Which-Binds-Grant: <grant>` + `Authorization: Device …` |
| An engine agent (a GPU machine) | That machine's enrolled device credential, roster role `engine` | `Authorization: Device …` |

- The proof binds method, path, a SHA-256 of the body, a timestamp and the router's audience (origin). The router allows ±120 s clock skew and refuses replays within that window. **TBD**: exact proof encoding per void-which-binds-go.
- The resolved principal is a **roster person** (for delegates, the granting person; the delegate is recorded too). Policy keys off the person.
- Failures: `401 unauthenticated` (missing or invalid credential), `403 forbidden` (valid person, action not allowed by policy). Error bodies never echo credentials.

## 3. Errors

```json
{"error": {"type": "local_busy", "message": "…", "retryable": true,
           "admitted": false, "retry_after_ms": 5000, "details": {}}}
```

- `admitted: false` means the work was definitely not dispatched. Only then may a client retry with a **new** `Idempotency-Key`. A timeout, dropped connection or malformed response means the outcome is unknown: retry with the **same** key, never a new one.

| HTTP | `type` | Meaning |
|---|---|---|
| 400 | `invalid_request`, `contract_unsupported`, `model_unknown`, `workflow_unknown`, `lora_not_allowed` | Fix the request |
| 401 | `unauthenticated` | Re-authenticate |
| 403 | `forbidden`, `hosted_not_allowed` | Policy refuses |
| 404 | `not_found` | Unknown job, upload or output, or not the caller's |
| 409 | `idempotency_conflict`, `job_not_cancellable` | |
| 413 | `too_large` | Upload or context over the limit |
| 429 | `queue_full` | Per-person job cap reached |
| 503 | `local_busy` | Local text capacity full; may carry a hosted offer (§5) |
| 503 | `inference_deferred` | Engine loading or reserved; `retry_after_ms` given |
| 503 | `local_unavailable` | Engine offline; for personal-data work this is final |

## 4. Discovery and status

- `GET /v1/me` → the caller's person, delegate (if any) and policy summary:
  ```json
  {"person": "alex", "delegate": null,
   "models": ["text-small", "image-small", "video-small"],
   "hosted": "ask", "data_class_default": "general",
   "loras": ["alex-portrait-v1"], "queue_cap": 20, "priority": "interactive"}
  ```
- `GET /v1/models` → OpenAI-shaped list of models this person may use, with an extension field per model: `{"kind": "text|image|video|audio", "machine": "…", "max_context": 50000, "workflows": ["generate","edit","inpaint"]}`. Listing never loads a model.
- `GET /v1/status` → per model: `state` (`ready`, `busy`, `queued`, `loading`, `reserved`, `offline`, `failed`), `slots_total`, `slots_free`, `queue_depth`, `estimate_ms` for a new job. No prompts, no other people's job details.

## 5. Text: OpenAI-compatible chat

`POST /v1/chat/completions` — OpenAI Chat Completions body and response, streaming or not. Images in messages use the standard `image_url` content parts (data URLs or `upload://<upload_id>`).

Router request headers:

| Header | Values | Default |
|---|---|---|
| `Inference-Data-Class` | `general`, `personal` | from policy (`data_class_default`) |
| `Inference-Max-Wait-Ms` | 0–30000: how long to wait for a local slot | 5000 |
| `Inference-Hosted-Consent` | a single-use offer token from a `local_busy` reply | none |

Flow:

1. The router admits the request to the model's machine if a slot frees within `Inference-Max-Wait-Ms`, then proxies the stream.
2. If no slot frees: for a person whose policy is `hosted: ask` and data class `general`, the router replies `503 local_busy` with an offer:
   ```json
   {"error": {"type": "local_busy", "admitted": false, "retryable": true,
              "retry_after_ms": 8000,
              "details": {"queue_estimate_ms": 45000,
                          "hosted_offer": {"token": "…", "model": "<provider>/<hosted-model>",
                                           "expires_at": "…"}}}}
   ```
   The client shows **Wait** (retry later with a new key) or **Use hosted** (resend the same body with a new key and `Inference-Hosted-Consent: <token>`). The token is bound to the person and the body hash, expires in 120 s and works once.
3. Policy `hosted: silent` (non-sensitive automations) goes hosted without an offer. Policy `hosted: never`, or data class `personal`, never goes hosted: the reply is `local_busy` with no offer, or `local_unavailable`.
4. Responses carry `Inference-Served-By: local:<machine>` or `hosted:<provider>/<model>`, so clients can label hosted answers.

Hosted requests: the router holds the only provider key. It sends `provider: {"zdr": true, "data_collection": "deny", "quantizations": [...], "only": [...]}`, where `only` lists providers whose zero-retention endpoint has `safety_retention: false` (refreshed daily from OpenRouter's `/api/v1/endpoints/zdr`). Monthly spend cap in policy; over it, hosted is refused with `403 hosted_not_allowed`.

## 6. Uploads

`POST /v1/uploads` (raw body, `Content-Type` image/png, image/jpeg, image/webp or audio types; `Idempotency-Key`) → `201 {"upload_id": "…", "sha256": "…", "size": 123, "expires_at": "…"}`. Limits: 20 MB per image, 200 MB per audio file (**TBD**). Uploads belong to the person, expire after 24 h and are deleted with the jobs that used them.

## 7. Jobs: images, video, long audio

`POST /v1/jobs` with `Idempotency-Key`:

```json
{"type": "image.inpaint",
 "model": "image-small",
 "priority": "interactive",
 "params": {"prompt": "…", "seed": 42, "width": 1024, "height": 1024},
 "inputs": {"image": "upload://u1", "mask": "upload://u2", "references": []},
 "loras": [{"name": "alex-portrait-v1", "strength": 0.8}],
 "reply_to": {"kind": "slack", "ref": "…"}}
```

| `type` | Required inputs | Notes |
|---|---|---|
| `image.generate` | — | text to image |
| `image.edit` | `references` (1–4 uploads) | multi-reference edit |
| `image.inpaint` | `image`, `mask` | white mask pixels are regenerated |
| `video.generate` | — (optional `first_frame`, `last_frame`) | always batch priority |
| `audio.transcribe` | `audio` | long files; short ones use §8 |
| `lora.train` | `images` (list), `captions` | admin policy only; always batch |

- Server-owned workflows: only the listed `params` keys are accepted per type (**TBD**: per-workflow param schema in `GET /v1/models`). No raw engine graphs.
- `loras` must be on the person's list and match the model's base; `strength` 0–1.5.
- `202 {"job_id": "…", "state": "queued", "position": 3, "estimate_ms": 42000}`.
- `GET /v1/jobs/{id}` → `{job_id, type, model, state, position, estimate_ms, created_at, started_at, finished_at, error, outputs: [{output_id, media_type, sha256, size, width, height, duration_ms}]}`.
- States: `queued` → `running` → `succeeded` | `failed` | `expired` | `cancelled`, or `unknown` when an engine stopped reporting mid-job. `unknown` is never re-run automatically.
- `GET /v1/jobs/{id}/events` (SSE): `event: state` with the job object on every change; `event: position` while queued.
- `GET /v1/jobs/{id}/outputs/{output_id}` → the bytes. Outputs expire 7 days after the job finishes (**TBD**: per-person override).
- `DELETE /v1/jobs/{id}` → cancels a queued job (`200`); running jobs are cancelled best-effort (`202`); finished jobs `409 job_not_cancellable`.
- `GET /v1/jobs?state=…&limit=…` → the caller's own jobs.
- `reply_to` is opaque to the router and returned on completion events, so a delegate such as a chat assistant can post the result in the right thread.

Scheduling (router-internal, stated so clients can explain waits): interactive before batch; round-robin across persons; same model + LoRA set grouped without starving older jobs; per-person `queue_cap`; one slot per image or video engine.

## 8. Synchronous wrappers

- `POST /v1/images/generations` — OpenAI Images body. Submits an `image.generate` job and holds the connection up to 60 s; returns the OpenAI response with `b64_json` if done, else `202` with the job object.
- `POST /v1/audio/transcriptions`, `POST /v1/audio/speech` — OpenAI-compatible, for short audio (≤ 60 s **TBD**); longer audio returns `413 too_large` pointing to `audio.transcribe` jobs.

## 9. Engine agents (router ↔ GPU machines)

Text engines are OpenAI-compatible servers on each machine's LAN address; the router proxies to them and counts slots itself. Each machine also runs an **engine agent** that reports health and, for job engines, pulls work. Agents authenticate as roster members with role `engine`.

- `POST /agent/v1/register` `{machine, engines: [{model, kind, slots, workflows, loras}]}` on start and every 60 s.
- `POST /agent/v1/lease` `{machine, free: [{model, slots}]}` → long-poll up to 30 s; `200` with one job (inputs as signed, expiring download URLs) or `204`.
- `POST /agent/v1/jobs/{id}/heartbeat` every 10 s while running; missing 3 → job `unknown`.
- `POST /agent/v1/jobs/{id}/outputs` (raw bytes, one per call) then `POST /agent/v1/jobs/{id}/complete` or `/fail {reason}`.
- A busy or sleeping machine simply stops leasing; the router never pushes work.

## 10. Policy file (router-side, YAML)

```yaml
roster_genesis: "ed25519:…"
persons:
  alex:  {identity: "ed25519:…", models: ["*"], hosted: ask, data_class_default: general, priority: interactive, queue_cap: 50, loras: ["*"], admin: true}
  sam:   {identity: "ed25519:…", models: [text-small, image-small, video-small], hosted: ask, data_class_default: general, priority: interactive, queue_cap: 20, loras: [sam-*]}
  robin: {identity: "ed25519:…", models: [text-small, image-small], hosted: ask, data_class_default: general, priority: interactive, queue_cap: 20, loras: []}
delegates:
  assistant: {identity: "ed25519:…", acts_for: [alex, sam, robin], requires_grant: true}
automations:
  daily-digest: {granted_by: alex, hosted: silent, data_class_default: general, priority: batch}
hosted:
  provider: openrouter
  monthly_cap_usd: 20
  models: {text: <provider>/<hosted-model>}
machines:
  gpu-a: {text: {model: text-small, slots: 8, max_context: 50000}, image: {model: image-small, slots: 1}}
  gpu-b: {text: [{model: text-large-a, slots: 1}, {model: text-large-b, slots: 1}]}
  gpu-c: {video: {models: [video-small, video-large], slots: 2}}
```

## 11. Metadata log

One line per request or job: time, request ID, person, delegate, model, machine or hosted provider, tokens in/out, queue/load/run milliseconds, outcome. Never prompts, outputs, uploads or credentials.

## Appendix: open points from the Kotlin client

Raised while building this library against v0.1. Each is a proposal until the router settles it.

1. **§2 proof binding.** Void-Which-Binds' possession proof binds the cert and a 2-minute window
   (`{"v":2,"typ":"void-which-binds.possession","crt":…,"iat":…,"exp":…}`), not the method, path,
   body hash or audience, and it is reused for its lifetime so phones do not prompt for user
   presence on every request. Either the contract accepts that (replay inside the window is
   limited by TLS and idempotency keys), or Void-Which-Binds gains a request-bound proof. The
   client already hands its signer the method, path, origin and exact body bytes.
2. **§2 delegate headers.** Void-Which-Binds names them `Void-Which-Binds-Delegation` (the grant)
   and `Void-Which-Binds-Delegation-Proof` (the delegate's proof, bound to the audience), not
   `Void-Which-Binds-Grant`. The org path adds `Void-Which-Binds-Org`, `-Roster` and
   `-Membership`.
3. **§4 shapes.** Assumed here: `GET /v1/status` → `{"models": [{"model", "state", …}]}`;
   `GET /v1/models` puts `kind`, `machine`, `max_context` and `workflows` directly on each model
   object; `GET /v1/jobs` → `{"jobs": [...]}`.
4. **§5 streams and idempotency.** Say what replaying an idempotency key returns for a chat
   stream that was already delivered (or partly delivered). The client retries with the same
   key only before any text arrived; after that it reports the outcome as unknown.
5. **§5 errors inside a stream.** Assumed: an OpenAI-style `data: {"error": {…}}` event with the
   §3 body.
6. **§5 expired or reused consent tokens.** Name the error (suggest `403 hosted_not_allowed`
   with `admitted: false`, or a new `offer_expired`).
7. **§7 `position` event payload.** Assumed `{"position": 2, "estimate_ms": 30000}`; and the job
   `error` field's shape (assumed free-form JSON).
8. **§3 `admitted` when absent.** The client treats a missing `admitted` as unknown, not false.
