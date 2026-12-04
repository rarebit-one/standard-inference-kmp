package one.rarebit.standardinference

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// Wire models for discovery, status, uploads and jobs (contract §4, §6, §7). Times are RFC 3339
// strings as sent; durations are milliseconds. Unknown fields are ignored, so the router may add
// fields without breaking older clients.

/** `GET /v1/me`: who the router thinks the caller is, and their policy summary. */
@Serializable
public data class Me(
    val person: String,
    val delegate: String? = null,
    val models: List<String> = emptyList(),
    /** `ask`, `silent` or `never`. */
    val hosted: String? = null,
    /** `general` or `personal`. */
    @SerialName("data_class_default") val dataClassDefault: String? = null,
    val loras: List<String> = emptyList(),
    @SerialName("queue_cap") val queueCap: Int? = null,
    /** `interactive` or `batch`. */
    val priority: String? = null,
)

/** One entry of `GET /v1/models`: the OpenAI fields plus the router's extension fields. */
@Serializable
public data class ModelInfo(
    val id: String,
    @SerialName("owned_by") val ownedBy: String? = null,
    /** `text`, `image`, `video` or `audio`. */
    val kind: String? = null,
    val machine: String? = null,
    @SerialName("max_context") val maxContext: Int? = null,
    val workflows: List<String> = emptyList(),
)

@Serializable
internal data class ModelList(val data: List<ModelInfo> = emptyList())

/** One model's line in `GET /v1/status`. */
@Serializable
public data class ModelStatus(
    val model: String,
    /** `ready`, `busy`, `queued`, `loading`, `reserved`, `offline` or `failed`. */
    val state: String,
    @SerialName("slots_total") val slotsTotal: Int? = null,
    @SerialName("slots_free") val slotsFree: Int? = null,
    @SerialName("queue_depth") val queueDepth: Int? = null,
    @SerialName("estimate_ms") val estimateMs: Long? = null,
)

@Serializable
internal data class StatusReport(val models: List<ModelStatus> = emptyList())

/** `POST /v1/uploads`: an uploaded file, referenced from jobs and chat as [ref]. */
@Serializable
public data class Upload(
    @SerialName("upload_id") val uploadId: String,
    val sha256: String? = null,
    val size: Long? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
) {
    /** The `upload://<id>` reference used in job inputs and chat image parts. */
    val ref: String get() = "upload://$uploadId"
}

/** The job types a client may submit. (`lora.train` is admin-only and not exposed here.) */
@Serializable
public enum class JobType(public val wire: String) {
    @SerialName("image.generate") IMAGE_GENERATE("image.generate"),
    @SerialName("image.edit") IMAGE_EDIT("image.edit"),
    @SerialName("image.inpaint") IMAGE_INPAINT("image.inpaint"),
    @SerialName("video.generate") VIDEO_GENERATE("video.generate"),
    @SerialName("audio.transcribe") AUDIO_TRANSCRIBE("audio.transcribe"),
}

/** Job inputs: each value is an `upload://<id>` reference ([Upload.ref]). */
@Serializable
public data class JobInputs(
    val image: String? = null,
    val mask: String? = null,
    val references: List<String> = emptyList(),
    val audio: String? = null,
    @SerialName("first_frame") val firstFrame: String? = null,
    @SerialName("last_frame") val lastFrame: String? = null,
)

/** A LoRA to apply; it must be on the person's list. [strength] is 0 to 1.5. */
@Serializable
public data class LoraRef(val name: String, val strength: Double = 1.0)

/** Opaque to the router; returned on completion events so a delegate can route the result. */
@Serializable
public data class ReplyTo(val kind: String, val ref: String)

/**
 * The body of `POST /v1/jobs`. [params] holds the workflow's parameters (prompt, seed, size …);
 * the router accepts only the keys each workflow lists.
 */
@Serializable
public data class JobRequest(
    val type: JobType,
    val model: String,
    val params: JsonObject = JsonObject(emptyMap()),
    val inputs: JobInputs = JobInputs(),
    /** `interactive` or `batch`; the router's policy decides when omitted. */
    val priority: String? = null,
    val loras: List<LoraRef> = emptyList(),
    @SerialName("reply_to") val replyTo: ReplyTo? = null,
) {
    /** Checks the inputs each type requires (contract §7) before anything is sent. */
    public fun validate() {
        require(model.isNotBlank()) { "a job needs a model" }
        when (type) {
            JobType.IMAGE_GENERATE, JobType.VIDEO_GENERATE -> Unit
            JobType.IMAGE_EDIT -> require(inputs.references.size in 1..4) {
                "image.edit needs 1 to 4 reference uploads, got ${inputs.references.size}"
            }
            JobType.IMAGE_INPAINT -> require(inputs.image != null && inputs.mask != null) {
                "image.inpaint needs both an image and a mask upload"
            }
            JobType.AUDIO_TRANSCRIBE -> require(inputs.audio != null) { "audio.transcribe needs an audio upload" }
        }
        for (l in loras) require(l.strength in 0.0..1.5) { "LoRA ${l.name}: strength must be 0 to 1.5" }
    }
}

/** `202` reply to a job submission. */
@Serializable
public data class JobAccepted(
    @SerialName("job_id") val jobId: String,
    val state: String,
    val position: Int? = null,
    @SerialName("estimate_ms") val estimateMs: Long? = null,
)

/** A finished job's output, fetched with [InferenceClient.output]. */
@Serializable
public data class JobOutput(
    @SerialName("output_id") val outputId: String,
    @SerialName("media_type") val mediaType: String? = null,
    val sha256: String? = null,
    val size: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
)

/** `GET /v1/jobs/{id}`, and the payload of every `state` event. */
@Serializable
public data class Job(
    @SerialName("job_id") val jobId: String,
    val type: String? = null,
    val model: String? = null,
    /** `queued`, `running`, `succeeded`, `failed`, `expired`, `cancelled` or `unknown`. */
    val state: String,
    val position: Int? = null,
    @SerialName("estimate_ms") val estimateMs: Long? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("started_at") val startedAt: String? = null,
    @SerialName("finished_at") val finishedAt: String? = null,
    val error: JsonElement? = null,
    val outputs: List<JobOutput> = emptyList(),
    @SerialName("reply_to") val replyTo: ReplyTo? = null,
) {
    /**
     * True once the job will not change again. `unknown` counts: an engine stopped reporting
     * mid-job and the router never re-runs it automatically.
     */
    val isTerminal: Boolean get() = state in TERMINAL_STATES

    public companion object {
        public val TERMINAL_STATES: Set<String> = setOf("succeeded", "failed", "expired", "cancelled", "unknown")
    }
}

@Serializable
internal data class JobList(val jobs: List<Job> = emptyList())

/** An event from `GET /v1/jobs/{id}/events`. */
public sealed class JobEvent {
    /** The job changed; [job] is the whole job object. */
    public data class State(val job: Job) : JobEvent()

    /** The job is still queued, now at [position]. */
    public data class Position(val position: Int, val estimateMs: Long? = null) : JobEvent()
}

@Serializable
internal data class PositionPayload(
    val position: Int,
    @SerialName("estimate_ms") val estimateMs: Long? = null,
)

/** What `DELETE /v1/jobs/{id}` did. A finished job throws [InferenceException.Conflict] instead. */
public enum class CancelResult {
    /** The job was queued and is now cancelled (`200`). */
    CANCELLED,

    /** The job was running; cancellation is best-effort (`202`). Watch [InferenceClient.jobEvents]. */
    CANCEL_REQUESTED,
}
