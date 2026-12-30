package ai.muse.gadgeteverywhere

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * On-device recognition. Optional stranger alerts separately share a photo with Muse:
 * - Detection, pose & 5-point landmarks: Google ML Kit Face Detection (on-device).
 * - Embedding: InsightFace WebFace600K ArcFace MobileFaceNet (`user-supplied w600k_mbf.onnx`, 512-D).
 * - Accuracy enhancements:
 *   1) Multi-face priority: if ANY face in frame matches owner or family, never false-alert stranger.
 *   2) Strict quality gate (5 landmarks, face size, yaw/pitch pose, exposure, contrast, sharpness)
 *      before a stranger verdict — avoids false alerts when looking down, turning sideways, or dim.
 *   3) Horizontal-flip Test-Time Augmentation (Flip-TTA) + low-light adaptive gamma recovery.
 *   4) Multi-frame burst consensus fusion (`identifyBurst`) + sharpest-frame selection.
 *   5) Safe high-confidence owner lighting adaptation (separate rolling adaptive slots, never
 *      overwrites manual enrolled samples).
 */
object FaceIdEngine {
    private const val TAG = "FaceIdEngine"
    fun modelAvailable(context: Context): Boolean = FaceModel.file(context.filesDir).isFile
    private const val PROFILES_FILE = "face_profiles.json"
    private const val INPUT_SIZE = 112
    private const val EMBED_DIM = 512
    private const val MAX_SAMPLES_PER_PERSON = 12
    private const val MAX_ADAPTIVE_SAMPLES = 6
    private const val ADAPTIVE_COOLDOWN_MS = 6L * 3600_000L

    const val MATCH_THRESHOLD = 0.41f
    const val STRANGER_THRESHOLD = 0.34f
    const val ADAPTIVE_OWNER_MIN_SIM = 0.56f
    const val ADAPTIVE_DIVERSITY_MAX_SIM = 0.86f

    // Quality thresholds for reliable stranger verdicts (owner positive matches stay permissive).
    private const val MIN_DETECT_FACE_PX = 48
    private const val MIN_STRANGER_FACE_PX = 64
    private const val MAX_STRANGER_YAW_DEG = 32f
    private const val MAX_STRANGER_PITCH_DEG = 26f
    private const val MIN_LUMA = 32f
    private const val MAX_LUMA = 238f
    private const val MIN_LUMA_STD = 16f
    private const val MIN_SHARPNESS = 18f
    private const val LOW_LIGHT_RECOVERY_LUMA = 88f

    // InsightFace standard 5-point 112x112 reference template (viewer-left eye, viewer-right eye, nose, viewer-left mouth, viewer-right mouth)
    private val DST_X = floatArrayOf(38.2946f, 73.5318f, 56.0252f, 41.5493f, 70.7299f)
    private val DST_Y = floatArrayOf(51.6963f, 51.5014f, 71.7366f, 92.3655f, 92.2041f)

    data class PersonProfile(
        val id: String,
        val name: String,
        val role: String, // "owner" or "family"
        val embeddings: List<FloatArray>,
        val updatedAt: Long,
        val adaptiveEmbeddings: List<FloatArray> = emptyList(),
    ) {
        val allEmbeddings: List<FloatArray>
            get() = if (adaptiveEmbeddings.isEmpty()) embeddings else embeddings + adaptiveEmbeddings
    }

    data class FaceQuality(
        val hasFiveLandmarks: Boolean,
        val faceSizePx: Int,
        val absYaw: Float,
        val absPitch: Float,
        val meanLuma: Float,
        val lumaStd: Float,
        val sharpness: Float,
    ) {
        val reasonVi: String
            get() = when {
                !hasFiveLandmarks -> "thiếu mốc mặt"
                faceSizePx < MIN_STRANGER_FACE_PX -> "mặt quá xa"
                absYaw > MAX_STRANGER_YAW_DEG -> "quay nghiêng"
                absPitch > MAX_STRANGER_PITCH_DEG -> "cúi/ngẩng nhiều"
                meanLuma < MIN_LUMA -> "quá tối"
                meanLuma > MAX_LUMA -> "chói sáng"
                lumaStd < MIN_LUMA_STD || sharpness < MIN_SHARPNESS -> "ảnh hơi nhòe"
                else -> "rõ nét"
            }

        val goodForStrangerVerdict: Boolean
            get() = hasFiveLandmarks &&
                faceSizePx >= MIN_STRANGER_FACE_PX &&
                absYaw <= MAX_STRANGER_YAW_DEG &&
                absPitch <= MAX_STRANGER_PITCH_DEG &&
                meanLuma in MIN_LUMA..MAX_LUMA &&
                lumaStd >= MIN_LUMA_STD &&
                sharpness >= MIN_SHARPNESS

        val score: Float
            get() {
                val poseScore = (1f - (absYaw / 45f).coerceIn(0f, 1f)) * (1f - (absPitch / 35f).coerceIn(0f, 1f))
                val lightScore = 1f - (abs(meanLuma - 125f) / 125f).coerceIn(0f, 1f)
                val sharpScore = (sharpness / 80f).coerceIn(0f, 1f)
                val sizeScore = (faceSizePx / 180f).coerceIn(0f, 1f)
                return (poseScore * 0.35f + lightScore * 0.25f + sharpScore * 0.25f + sizeScore * 0.15f)
            }
    }

    data class RecognitionResult(
        val faceDetected: Boolean,
        val role: String, // "no_face", "unenrolled", "owner", "family", "uncertain", "stranger"
        val name: String,
        val similarity: Float,
        val bestOwnerSim: Float,
        val faceCount: Int,
        val faceBox: Rect? = null,
        val qualityNote: String = "",
        val qualityScore: Float = 0f,
        internal val embedding: FloatArray? = null,
    )

    data class BurstRecognitionResult(
        val result: RecognitionResult,
        val bestFrame: Bitmap?,
        val verifiedStrangerFrames: Int,
        val totalFramesEvaluated: Int,
    )

    private val lock = Any()
    @Volatile private var ortEnv: OrtEnvironment? = null
    @Volatile private var ortSession: OrtSession? = null
    @Volatile private var inputName: String = "input.1"
    @Volatile private var detector: FaceDetector? = null
    @Volatile private var cachedProfiles: MutableList<PersonProfile>? = null
    @Volatile private var lastAdaptiveUpdateMs: Long = 0L

    @Volatile var lastRole: String = "unknown"; private set
    @Volatile var lastName: String = ""; private set
    @Volatile var lastSimilarity: Float = 0f; private set
    @Volatile var lastQualityNote: String = ""; private set
    @Volatile var lastSeenMs: Long = 0L; private set
    @Volatile var strangerAlertsSent: Int = 0; private set

    fun isStrangerAlertEnabled(context: Context): Boolean = try {
        modelAvailable(context) && AppSettings.read(context).optBoolean("stranger_alert_enabled", false)
    } catch (_: Exception) {
        false
    }

    fun setStrangerAlertEnabled(context: Context, enabled: Boolean) {
        try {
            val s = AppSettings.read(context).put("stranger_alert_enabled", enabled)
            AppSettings.write(context, s)
        } catch (_: Exception) {
        }
    }

    fun noteStrangerAlertSent() {
        strangerAlertsSent++
    }

    fun listProfiles(context: Context): List<PersonProfile> = synchronized(lock) {
        loadProfilesLocked(context).toList()
    }

    fun hasOwnerEnrolled(context: Context): Boolean = synchronized(lock) {
        loadProfilesLocked(context).any { it.role == "owner" && it.allEmbeddings.isNotEmpty() }
    }

    fun summaryText(context: Context): String {
        val list = listProfiles(context)
        if (list.isEmpty()) return "Chưa đăng ký khuôn mặt (tạm tắt báo người lạ)"
        return list.joinToString(" · ") { p ->
            val roleTag = if (p.role == "owner") "Chủ" else "Người thân"
            val adapt = if (p.adaptiveEmbeddings.isNotEmpty()) "+${p.adaptiveEmbeddings.size} tự học" else ""
            "${p.name} ($roleTag, ${p.embeddings.size} mẫu${if (adapt.isNotEmpty()) " $adapt" else ""})"
        }
    }

    fun statusJson(context: Context): JSONObject {
        val profiles = JSONArray()
        var adaptiveCount = 0
        for (p in listProfiles(context)) {
            adaptiveCount += p.adaptiveEmbeddings.size
            profiles.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("role", p.role)
                    .put("samples", p.embeddings.size)
                    .put("adaptive_samples", p.adaptiveEmbeddings.size)
                    .put("updated_at", p.updatedAt),
            )
        }
        val now = System.currentTimeMillis()
        val sched = SecuritySchedule.readState(context, now)
        val today = SecuritySchedule.dateKeyFor(now)
        return JSONObject()
            .put("model_available", modelAvailable(context))
            .put("owner_enrolled", hasOwnerEnrolled(context))
            .put("stranger_alert_enabled", isStrangerAlertEnabled(context))
            .put("profiles", profiles)
            .put("adaptive_samples", adaptiveCount)
            .put("daily_checks_used", sched.count)
            .put("daily_checks_limit", SecuritySchedule.MAX_DAILY_CHECKS)
            .put("daily_slots_done", JSONArray(sched.slotsDone.toList()))
            .put("next_check_window", SecuritySchedule.nextWindowLabel(sched, today, SecuritySchedule.minuteOfDayFor(now)))
            .put("last_check_ms", sched.lastCheckMs)
            .put("last_role", lastRole)
            .put("last_name", lastName)
            .put("last_similarity", String.format(java.util.Locale.US, "%.3f", lastSimilarity).toDouble())
            .put("last_quality_note", lastQualityNote)
            .put("last_seen_ms", lastSeenMs)
            .put("stranger_alerts_sent", strangerAlertsSent)
    }

    fun deleteProfile(context: Context, id: String): Boolean = synchronized(lock) {
        val list = loadProfilesLocked(context)
        val removed = list.removeAll { it.id == id }
        if (removed) saveProfilesLocked(context, list)
        removed
    }

    fun clearAllProfiles(context: Context) = synchronized(lock) {
        cachedProfiles = mutableListOf()
        saveProfilesLocked(context, mutableListOf())
    }

    private fun extractAlignedFace(context: Context, bitmap: Bitmap, face: Face, allowLightingBoost: Boolean): Pair<FloatArray, FaceQuality>? {
        val aligned = alignFace112(bitmap, face) ?: return null
        val (bmp112, hasFive) = aligned
        return try {
            val metrics = measureFaceQuality(bmp112, face, hasFive)
            val raw = embedAligned112(context, bmp112) ?: return null
            val flipped = flipHorizontal(bmp112)
            val flipEmb = try {
                embedAligned112(context, flipped)
            } finally {
                flipped.recycle()
            }
            var best = if (flipEmb != null) normalizeSum(raw, flipEmb) ?: raw else raw
            if (allowLightingBoost && metrics.meanLuma in MIN_LUMA..LOW_LIGHT_RECOVERY_LUMA) {
                val boosted = enhanceLowLight(bmp112, metrics.meanLuma)
                val boostedEmb = try {
                    embedAligned112(context, boosted)
                } finally {
                    boosted.recycle()
                }
                if (boostedEmb != null) {
                    best = normalizeSum(best, boostedEmb) ?: best
                }
            }
            best to metrics
        } finally {
            bmp112.recycle()
        }
    }

    /** Extracts a 512-D normalized embedding from the largest upright face in [bitmap], or null if no clear face. */
    fun extractFaceEmbedding(context: Context, bitmap: Bitmap): Pair<FloatArray, Rect>? {
        val det = ensureDetector()
        val faces = try {
            Tasks.await(det.process(InputImage.fromBitmap(bitmap, 0)), 4, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "ML Kit face detection failed: ${e.javaClass.simpleName}")
            return null
        }
        if (faces.isNullOrEmpty()) return null
        val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() } ?: return null
        val box = face.boundingBox
        if (box.width() < MIN_DETECT_FACE_PX || box.height() < MIN_DETECT_FACE_PX) return null

        val extracted = extractAlignedFace(context, bitmap, face, allowLightingBoost = true) ?: return null
        return extracted.first to box
    }

    /** Enrolls one face sample for [name] ([role] = "owner" or "family"). Rejects blurry/dark/unaligned samples. */
    fun enrollBitmap(
        context: Context,
        bitmap: Bitmap,
        name: String,
        role: String,
        replaceExisting: Boolean = false,
    ): JSONObject {
        val cleanName = name.trim().ifBlank { if (role == "owner") DeskProfile.read(context).owner else "Người thân" }.take(40)
        val cleanRole = if (role == "owner") "owner" else "family"
        val det = ensureDetector()
        val faces = try {
            Tasks.await(det.process(InputImage.fromBitmap(bitmap, 0)), 4, TimeUnit.SECONDS)
        } catch (_: Exception) {
            null
        }
        if (faces.isNullOrEmpty()) {
            return JSONObject().put("ok", false).put("error", "Không thấy rõ khuôn mặt trong khung hình")
        }
        val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
        val box = face.boundingBox
        if (box.width() < MIN_STRANGER_FACE_PX || box.height() < MIN_STRANGER_FACE_PX) {
            return JSONObject().put("ok", false).put("error", "Khuôn mặt hơi xa — ngồi gần điện thoại hơn một chút")
        }
        val extracted = extractAlignedFace(context, bitmap, face, allowLightingBoost = true)
            ?: return JSONObject().put("ok", false).put("error", "Không trích xuất được đặc trưng khuôn mặt")
        val (emb, quality) = extracted
        if (!quality.hasFiveLandmarks || quality.meanLuma < 26f || quality.sharpness < 14f) {
            return JSONObject().put("ok", false).put("error", "Chưa đạt chất lượng (${quality.reasonVi}) — thử lại nhé")
        }

        synchronized(lock) {
            val list = loadProfilesLocked(context)
            val id = if (cleanRole == "owner") {
                "owner"
            } else {
                "fam_" + cleanName.lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "member" }
            }
            val existingIdx = list.indexOfFirst { it.id == id }
            val existingAdaptive = if (existingIdx >= 0 && !replaceExisting) list[existingIdx].adaptiveEmbeddings else emptyList()
            val updatedSamples = if (existingIdx >= 0 && !replaceExisting) {
                val cur = list[existingIdx].embeddings.toMutableList()
                cur.add(emb)
                while (cur.size > MAX_SAMPLES_PER_PERSON) cur.removeAt(0)
                cur
            } else {
                mutableListOf(emb)
            }
            val profile = PersonProfile(
                id = id,
                name = cleanName,
                role = cleanRole,
                embeddings = updatedSamples,
                updatedAt = System.currentTimeMillis(),
                adaptiveEmbeddings = existingAdaptive,
            )
            if (existingIdx >= 0) list[existingIdx] = profile else list.add(profile)
            saveProfilesLocked(context, list)
            return JSONObject()
                .put("ok", true)
                .put("id", id)
                .put("name", cleanName)
                .put("role", cleanRole)
                .put("samples", updatedSamples.size)
                .put("quality", quality.reasonVi)
        }
    }

    /**
     * Identifies who is sitting in front of Pixel 4 from an upright [bitmap].
     * Evaluates up to top 3 largest faces: if ANY face matches owner -> returns owner (never false-alerts stranger
     * when a colleague sits next to the owner!). Applies strict quality/pose/lighting gate before stranger verdict.
     */
    fun identify(context: Context, bitmap: Bitmap): RecognitionResult {
        val det = ensureDetector()
        val faces = try {
            Tasks.await(det.process(InputImage.fromBitmap(bitmap, 0)), 4, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "ML Kit face detection failed: ${e.javaClass.simpleName}")
            return RecognitionResult(false, "no_face", "", 0f, 0f, 0)
        }
        val validFaces = faces
            .filter { it.boundingBox.width() >= MIN_DETECT_FACE_PX && it.boundingBox.height() >= MIN_DETECT_FACE_PX }
            .sortedByDescending { it.boundingBox.width() * it.boundingBox.height() }
            .take(3)
        if (validFaces.isEmpty()) {
            return RecognitionResult(false, "no_face", "", 0f, 0f, faces.size)
        }

        val profiles = listProfiles(context)
        if (profiles.none { it.role == "owner" && it.allEmbeddings.isNotEmpty() }) {
            return RecognitionResult(true, "unenrolled", "", 0f, 0f, validFaces.size, validFaces.first().boundingBox)
        }

        var bestOwnerHit: RecognitionResult? = null
        var bestFamilyHit: RecognitionResult? = null
        var bestStrangerHit: RecognitionResult? = null
        var bestUncertainHit: RecognitionResult? = null

        for (face in validFaces) {
            val evaluated = evaluateSingleFace(context, bitmap, face, profiles, validFaces.size)
            when (evaluated.role) {
                "owner" -> if (bestOwnerHit == null || evaluated.similarity > bestOwnerHit.similarity) bestOwnerHit = evaluated
                "family" -> if (bestFamilyHit == null || evaluated.similarity > bestFamilyHit.similarity) bestFamilyHit = evaluated
                "stranger" -> if (bestStrangerHit == null || evaluated.qualityScore > bestStrangerHit.qualityScore) bestStrangerHit = evaluated
                else -> if (bestUncertainHit == null || evaluated.similarity > bestUncertainHit.similarity) bestUncertainHit = evaluated
            }
        }

        val result = bestOwnerHit ?: bestFamilyHit ?: bestStrangerHit ?: bestUncertainHit
            ?: RecognitionResult(true, "uncertain", "", 0f, 0f, validFaces.size, validFaces.first().boundingBox)

        lastRole = result.role
        lastName = result.name
        lastSimilarity = result.similarity
        lastQualityNote = result.qualityNote
        lastSeenMs = System.currentTimeMillis()
        Log.i(
            TAG,
            "Face identified: role=${result.role} name='${result.name}' sim=${"%.3f".format(result.similarity)} " +
                "ownerSim=${"%.3f".format(result.bestOwnerSim)} quality=${result.qualityNote} faces=${result.faceCount}",
        )
        return result
    }

    /**
     * Multi-frame smart recognition over a 2–3 frame desk burst:
     * - Any owner match immediately confirms owner (and optionally self-adapts lighting if high confidence).
     * - Any family match confirms family.
     * - Stranger requires >= 2 quality-verified frames AND consensus fused-embedding similarity strictly below [STRANGER_THRESHOLD].
     */
    fun identifyBurst(context: Context, frames: List<Bitmap>, allowAdaptOwner: Boolean = true): BurstRecognitionResult {
        if (frames.isEmpty()) {
            return BurstRecognitionResult(RecognitionResult(false, "no_face", "", 0f, 0f, 0), null, 0, 0)
        }
        val profiles = listProfiles(context)
        val strangerResults = mutableListOf<Pair<RecognitionResult, Bitmap>>()
        var bestUncertain: Pair<RecognitionResult, Bitmap>? = null
        var evaluatedCount = 0

        for (bmp in frames) {
            if (bmp.isRecycled) continue
            evaluatedCount++
            val res = identify(context, bmp)
            when (res.role) {
                "owner" -> {
                    if (allowAdaptOwner && res.faceCount == 1 && res.embedding != null &&
                        res.similarity >= ADAPTIVE_OWNER_MIN_SIM && res.qualityNote == "rõ nét"
                    ) {
                        maybeAdaptOwnerEmbedding(context, res.embedding)
                    }
                    return BurstRecognitionResult(res, bmp, 0, evaluatedCount)
                }
                "unenrolled" -> return BurstRecognitionResult(res, bmp, 0, evaluatedCount)
                "family" -> return BurstRecognitionResult(res, bmp, 0, evaluatedCount)
                "stranger" -> strangerResults.add(res to bmp)
                "uncertain" -> if (bestUncertain == null || res.similarity > bestUncertain.first.similarity) {
                    bestUncertain = res to bmp
                }
            }
        }

        if (strangerResults.size >= 2) {
            val embs = strangerResults.mapNotNull { it.first.embedding }
            val fused = averageNormalized(embs)
            var fusedBestSim = 0f
            var fusedOwnerSim = 0f
            var fusedMatchProfile: PersonProfile? = null
            if (fused != null) {
                for (p in profiles) {
                    val sim = profileSimilarity(fused, p.allEmbeddings)
                    if (p.role == "owner" && sim > fusedOwnerSim) fusedOwnerSim = sim
                    if (sim > fusedBestSim) {
                        fusedBestSim = sim
                        fusedMatchProfile = p
                    }
                }
            }
            val sharpest = strangerResults.maxByOrNull { it.first.qualityScore }!!
            if (fusedMatchProfile != null && fusedBestSim >= MATCH_THRESHOLD) {
                val rescued = sharpest.first.copy(
                    role = fusedMatchProfile.role,
                    name = fusedMatchProfile.name,
                    similarity = fusedBestSim,
                    bestOwnerSim = fusedOwnerSim.coerceAtLeast(0f),
                )
                return BurstRecognitionResult(rescued, sharpest.second, 0, evaluatedCount)
            }
            if (fused != null && fusedBestSim >= STRANGER_THRESHOLD) {
                val uncertain = sharpest.first.copy(
                    role = "uncertain",
                    similarity = fusedBestSim,
                    bestOwnerSim = fusedOwnerSim.coerceAtLeast(0f),
                )
                return BurstRecognitionResult(uncertain, sharpest.second, 0, evaluatedCount)
            }
            val confirmed = sharpest.first.copy(
                similarity = fusedBestSim.coerceAtLeast(0f),
                bestOwnerSim = fusedOwnerSim.coerceAtLeast(0f),
            )
            return BurstRecognitionResult(confirmed, sharpest.second, strangerResults.size, evaluatedCount)
        }

        val fallback = strangerResults.firstOrNull() ?: bestUncertain
        if (fallback != null) {
            // Single stranger frame without consensus -> stay cautious ("uncertain"), never false-alert!
            val cautious = if (fallback.first.role == "stranger") {
                fallback.first.copy(role = "uncertain", qualityNote = "chỉ 1 khung hình")
            } else {
                fallback.first
            }
            return BurstRecognitionResult(cautious, fallback.second, strangerResults.size, evaluatedCount)
        }
        return BurstRecognitionResult(RecognitionResult(false, "no_face", "", 0f, 0f, 0), null, 0, evaluatedCount)
    }

    private fun evaluateSingleFace(
        context: Context,
        bitmap: Bitmap,
        face: Face,
        profiles: List<PersonProfile>,
        faceCount: Int,
    ): RecognitionResult {
        val box = face.boundingBox
        val aligned = alignFace112(bitmap, face)
            ?: return RecognitionResult(true, "uncertain", "", 0f, 0f, faceCount, box, "không căn được mặt")
        val (bmp112, hasFive) = aligned
        return try {
            val quality = measureFaceQuality(bmp112, face, hasFive)
            val rawEmb = embedAligned112(context, bmp112)
                ?: return RecognitionResult(true, "uncertain", "", 0f, 0f, faceCount, box, "lỗi suy luận")
            val flipped = flipHorizontal(bmp112)
            val flipEmb = try {
                embedAligned112(context, flipped)
            } finally {
                flipped.recycle()
            }
            val ttaEmb = if (flipEmb != null) normalizeSum(rawEmb, flipEmb) ?: rawEmb else rawEmb

            var bestScore = scoreProfiles(rawEmb, ttaEmb, profiles)
            var finalEmb = ttaEmb

            // Low-light recovery pass when indoor desk/monitor lighting is dim.
            if (bestScore.bestSim < MATCH_THRESHOLD && quality.meanLuma in MIN_LUMA..LOW_LIGHT_RECOVERY_LUMA) {
                val boosted = enhanceLowLight(bmp112, quality.meanLuma)
                val boostEmb = try {
                    embedAligned112(context, boosted)
                } finally {
                    boosted.recycle()
                }
                if (boostEmb != null) {
                    val boostedScore = scoreProfiles(boostEmb, normalizeSum(ttaEmb, boostEmb) ?: boostEmb, profiles)
                    if (boostedScore.bestSim > bestScore.bestSim) {
                        bestScore = boostedScore
                        finalEmb = boostEmb
                    }
                }
            }

            when {
                bestScore.bestProfile != null && bestScore.bestSim >= MATCH_THRESHOLD -> RecognitionResult(
                    faceDetected = true,
                    role = bestScore.bestProfile!!.role,
                    name = bestScore.bestProfile!!.name,
                    similarity = bestScore.bestSim,
                    bestOwnerSim = bestScore.bestOwnerSim.coerceAtLeast(0f),
                    faceCount = faceCount,
                    faceBox = box,
                    qualityNote = quality.reasonVi,
                    qualityScore = quality.score,
                    embedding = finalEmb,
                )
                !quality.goodForStrangerVerdict -> RecognitionResult(
                    faceDetected = true,
                    role = "uncertain",
                    name = bestScore.bestProfile?.name.orEmpty(),
                    similarity = bestScore.bestSim.coerceAtLeast(0f),
                    bestOwnerSim = bestScore.bestOwnerSim.coerceAtLeast(0f),
                    faceCount = faceCount,
                    faceBox = box,
                    qualityNote = quality.reasonVi,
                    qualityScore = quality.score,
                    embedding = finalEmb,
                )
                bestScore.bestSim < STRANGER_THRESHOLD -> RecognitionResult(
                    faceDetected = true,
                    role = "stranger",
                    name = "Người lạ",
                    similarity = bestScore.bestSim.coerceAtLeast(0f),
                    bestOwnerSim = bestScore.bestOwnerSim.coerceAtLeast(0f),
                    faceCount = faceCount,
                    faceBox = box,
                    qualityNote = quality.reasonVi,
                    qualityScore = quality.score,
                    embedding = finalEmb,
                )
                else -> RecognitionResult(
                    faceDetected = true,
                    role = "uncertain",
                    name = bestScore.bestProfile?.name.orEmpty(),
                    similarity = bestScore.bestSim.coerceAtLeast(0f),
                    bestOwnerSim = bestScore.bestOwnerSim.coerceAtLeast(0f),
                    faceCount = faceCount,
                    faceBox = box,
                    qualityNote = quality.reasonVi,
                    qualityScore = quality.score,
                    embedding = finalEmb,
                )
            }
        } finally {
            bmp112.recycle()
        }
    }

    private data class ProfileScore(
        val bestProfile: PersonProfile?,
        val bestSim: Float,
        val bestOwnerSim: Float,
    )

    private fun scoreProfiles(rawEmb: FloatArray, ttaEmb: FloatArray, profiles: List<PersonProfile>): ProfileScore {
        var bestProfile: PersonProfile? = null
        var bestSim = -1f
        var bestOwnerSim = -1f
        for (p in profiles) {
            val all = p.allEmbeddings
            if (all.isEmpty()) continue
            val sim = max(profileSimilarity(rawEmb, all), profileSimilarity(ttaEmb, all))
            if (p.role == "owner" && sim > bestOwnerSim) bestOwnerSim = sim
            if (sim > bestSim) {
                bestSim = sim
                bestProfile = p
            }
        }
        return ProfileScore(bestProfile, bestSim, bestOwnerSim)
    }

    /** Safely adapts to new desk lighting/glasses when owner is recognized with very high confidence. */
    private fun maybeAdaptOwnerEmbedding(context: Context, emb: FloatArray) {
        val now = System.currentTimeMillis()
        if (now - lastAdaptiveUpdateMs < ADAPTIVE_COOLDOWN_MS) return
        synchronized(lock) {
            if (now - lastAdaptiveUpdateMs < ADAPTIVE_COOLDOWN_MS) return
            val list = loadProfilesLocked(context)
            val idx = list.indexOfFirst { it.role == "owner" && it.embeddings.isNotEmpty() }
            if (idx < 0) return
            val owner = list[idx]
            // Verify high similarity against MANUAL enrolled samples (prevents drift) and real diversity.
            val manualSim = profileSimilarity(emb, owner.embeddings)
            if (manualSim < ADAPTIVE_OWNER_MIN_SIM) return
            val maxExistingSim = owner.allEmbeddings.maxOfOrNull { dotProduct(emb, it) } ?: 0f
            if (maxExistingSim > ADAPTIVE_DIVERSITY_MAX_SIM) return
            val nextAdaptive = owner.adaptiveEmbeddings.toMutableList()
            nextAdaptive.add(emb)
            while (nextAdaptive.size > MAX_ADAPTIVE_SAMPLES) nextAdaptive.removeAt(0)
            list[idx] = owner.copy(adaptiveEmbeddings = nextAdaptive, updatedAt = now)
            saveProfilesLocked(context, list)
            lastAdaptiveUpdateMs = now
            Log.i(TAG, "Auto-adapted owner lighting sample (manualSim=${"%.3f".format(manualSim)}, adaptive=${nextAdaptive.size})")
        }
    }

    private fun measureFaceQuality(bmp112: Bitmap, face: Face, hasFive: Boolean): FaceQuality {
        val w = bmp112.width
        val h = bmp112.height
        val pixels = IntArray(w * h)
        bmp112.getPixels(pixels, 0, w, 0, 0, w, h)
        val luma = FloatArray(w * h)
        var sum = 0.0
        for (i in pixels.indices) {
            val px = pixels[i]
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            luma[i] = y
            sum += y
        }
        val mean = (sum / luma.size).toFloat()
        var varSum = 0.0
        for (y in luma) {
            val d = y - mean
            varSum += d * d
        }
        val std = sqrt(varSum / luma.size).toFloat()

        // Laplacian energy inside central face region (stride 2 for speed, ~0.2ms).
        var lapSum = 0.0
        var lapCount = 0
        for (row in 16 until h - 16 step 2) {
            val off = row * w
            for (col in 16 until w - 16 step 2) {
                val c = luma[off + col]
                val lap = abs(4f * c - luma[off + col - 1] - luma[off + col + 1] - luma[off - w + col] - luma[off + w + col])
                lapSum += lap
                lapCount++
            }
        }
        val sharpness = if (lapCount > 0) (lapSum / lapCount).toFloat() else 0f
        val box = face.boundingBox
        return FaceQuality(
            hasFiveLandmarks = hasFive,
            faceSizePx = min(box.width(), box.height()),
            absYaw = abs(face.headEulerAngleY),
            absPitch = abs(face.headEulerAngleX),
            meanLuma = mean,
            lumaStd = std,
            sharpness = sharpness,
        )
    }

    private fun flipHorizontal(src: Bitmap): Bitmap {
        val m = Matrix().apply { postScale(-1f, 1f, src.width / 2f, src.height / 2f) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    /** Gentle gamma/gain normalization for dim evening monitor-lit desk faces. */
    private fun enhanceLowLight(src: Bitmap, meanLuma: Float): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val gamma = (meanLuma / 118f).coerceIn(0.48f, 0.85f).toDouble()
        val lut = IntArray(256) { v ->
            ((v / 255.0).pow(gamma) * 255.0).toInt().coerceIn(0, 255)
        }
        for (i in pixels.indices) {
            val px = pixels[i]
            val r = lut[(px shr 16) and 0xFF]
            val g = lut[(px shr 8) and 0xFF]
            val b = lut[px and 0xFF]
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun dotProduct(a: FloatArray, b: FloatArray): Float {
        if (a.size != EMBED_DIM || b.size != EMBED_DIM) return -1f
        var dot = 0f
        for (i in 0 until EMBED_DIM) dot += a[i] * b[i]
        return dot
    }

    private fun normalizeSum(a: FloatArray, b: FloatArray): FloatArray? {
        if (a.size != EMBED_DIM || b.size != EMBED_DIM) return null
        val out = FloatArray(EMBED_DIM) { i -> a[i] + b[i] }
        val norm = l2Norm(out)
        if (norm < 1e-6f) return null
        for (i in 0 until EMBED_DIM) out[i] /= norm
        return out
    }

    private fun averageNormalized(vectors: List<FloatArray>): FloatArray? {
        if (vectors.isEmpty()) return null
        val sum = FloatArray(EMBED_DIM)
        var count = 0
        for (v in vectors) {
            if (v.size != EMBED_DIM) continue
            for (i in 0 until EMBED_DIM) sum[i] += v[i]
            count++
        }
        if (count == 0) return null
        val norm = l2Norm(sum)
        if (norm < 1e-6f) return null
        for (i in 0 until EMBED_DIM) sum[i] /= norm
        return sum
    }

    private fun profileSimilarity(probe: FloatArray, samples: List<FloatArray>): Float {
        var maxSim = -1f
        val centroid = FloatArray(EMBED_DIM)
        for (s in samples) {
            if (s.size != EMBED_DIM) continue
            var dot = 0f
            for (i in 0 until EMBED_DIM) {
                dot += probe[i] * s[i]
                centroid[i] += s[i]
            }
            if (dot > maxSim) maxSim = dot
        }
        val norm = l2Norm(centroid)
        var centroidSim = -1f
        if (norm > 1e-6f) {
            var dot = 0f
            for (i in 0 until EMBED_DIM) {
                dot += probe[i] * (centroid[i] / norm)
            }
            centroidSim = dot
        }
        return max(maxSim, centroidSim)
    }

    private fun ensureDetector(): FaceDetector {
        detector?.let { return it }
        synchronized(lock) {
            detector?.let { return it }
            val opts = FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .setMinFaceSize(0.12f)
                .build()
            return FaceDetection.getClient(opts).also { detector = it }
        }
    }

    private fun ensureSession(context: Context): OrtSession? {
        ortSession?.let { return it }
        synchronized(lock) {
            ortSession?.let { return it }
            return try {
                val modelFile = FaceModel.file(context.filesDir)
                if (!modelFile.isFile) return null
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(2)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                val session = env.createSession(modelFile.absolutePath, opts)
                ortEnv = env
                ortSession = session
                inputName = session.inputNames.firstOrNull() ?: "input.1"
                Log.i(TAG, "Loaded ArcFace ONNX model (${modelFile.length() / 1024} KB), input=$inputName")
                session
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load ArcFace ONNX model: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
        }
    }

    /** Aligns face to InsightFace's 112x112 5-point canonical pose using closed-form 2D similarity transform. */
    private fun alignFace112(src: Bitmap, face: Face): Pair<Bitmap, Boolean>? {
        val e1 = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
        val e2 = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position
        val nose = face.getLandmark(FaceLandmark.NOSE_BASE)?.position
        val m1 = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position
        val m2 = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position

        if (e1 != null && e2 != null && nose != null && m1 != null && m2 != null) {
            // Order eyes & mouth corners strictly by viewer X so subject-left vs image-left can NEVER swap!
            val eyeL = if (e1.x <= e2.x) e1 else e2
            val eyeR = if (e1.x <= e2.x) e2 else e1
            val mouthL = if (m1.x <= m2.x) m1 else m2
            val mouthR = if (m1.x <= m2.x) m2 else m1

            val srcX = floatArrayOf(eyeL.x, eyeR.x, nose.x, mouthL.x, mouthR.x)
            val srcY = floatArrayOf(eyeL.y, eyeR.y, nose.y, mouthL.y, mouthR.y)
            val matrix = estimateSimilarityMatrix(srcX, srcY, DST_X, DST_Y)
            if (matrix != null) {
                val out = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                canvas.drawBitmap(src, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
                return out to true
            }
        }

        // Fallback: padded square crop around bounding box (flagged hasFive=false so it never triggers stranger alert).
        val b = face.boundingBox
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val half = max(b.width(), b.height()) * 0.62f
        val left = max(0, (cx - half).toInt())
        val top = max(0, (cy - half).toInt())
        val right = min(src.width, (cx + half).toInt())
        val bottom = min(src.height, (cy + half).toInt())
        val w = right - left
        val h = bottom - top
        if (w < 20 || h < 20) return null
        val crop = Bitmap.createBitmap(src, left, top, w, h)
        return try {
            Bitmap.createScaledBitmap(crop, INPUT_SIZE, INPUT_SIZE, true) to false
        } finally {
            if (crop !== src) crop.recycle()
        }
    }

    private fun estimateSimilarityMatrix(
        srcX: FloatArray,
        srcY: FloatArray,
        dstX: FloatArray,
        dstY: FloatArray,
    ): Matrix? {
        val n = srcX.size
        var mx = 0f; var my = 0f; var nx = 0f; var ny = 0f
        for (i in 0 until n) {
            mx += srcX[i]; my += srcY[i]
            nx += dstX[i]; ny += dstY[i]
        }
        mx /= n; my /= n; nx /= n; ny /= n
        var denom = 0f
        var numA = 0f
        var numB = 0f
        for (i in 0 until n) {
            val ux = srcX[i] - mx
            val uy = srcY[i] - my
            val vx = dstX[i] - nx
            val vy = dstY[i] - ny
            denom += ux * ux + uy * uy
            numA += ux * vx + uy * vy
            numB += ux * vy - uy * vx
        }
        if (denom < 1e-3f) return null
        val a = numA / denom
        val b = numB / denom
        val tx = nx - (a * mx - b * my)
        val ty = ny - (b * mx + a * my)
        return Matrix().apply {
            setValues(floatArrayOf(a, -b, tx, b, a, ty, 0f, 0f, 1f))
        }
    }

    private fun embedAligned112(context: Context, bmp112: Bitmap): FloatArray? {
        val session = ensureSession(context) ?: return null
        val env = ortEnv ?: return null
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        bmp112.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

        val plane = INPUT_SIZE * INPUT_SIZE
        val data = FloatArray(3 * plane)
        // InsightFace ArcFace preprocessing: RGB channel order, (x - 127.5) / 127.5 in NCHW
        for (i in 0 until plane) {
            val px = pixels[i]
            val r = ((px shr 16) and 0xFF)
            val g = ((px shr 8) and 0xFF)
            val b = (px and 0xFF)
            data[i] = (r - 127.5f) / 127.5f
            data[plane + i] = (g - 127.5f) / 127.5f
            data[2 * plane + i] = (b - 127.5f) / 127.5f
        }

        val shape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
        return synchronized(lock) {
            try {
                OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape).use { tensor ->
                    session.run(Collections.singletonMap(inputName, tensor)).use { results ->
                        val raw = results[0].value
                        val vec: FloatArray = when (raw) {
                            is Array<*> -> (raw[0] as? FloatArray) ?: return null
                            is FloatArray -> raw
                            else -> return null
                        }
                        if (vec.size != EMBED_DIM) return null
                        val norm = l2Norm(vec)
                        if (norm < 1e-6f) return null
                        FloatArray(EMBED_DIM) { i -> vec[i] / norm }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "ONNX face inference failed: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
        }
    }

    private fun l2Norm(v: FloatArray): Float {
        var sum = 0.0
        for (x in v) sum += x * x
        return sqrt(sum).toFloat()
    }

    private fun parseEmbeddingArray(arr: JSONArray?): List<FloatArray> {
        if (arr == null) return emptyList()
        val embs = mutableListOf<FloatArray>()
        for (j in 0 until arr.length()) {
            val ea = arr.optJSONArray(j) ?: continue
            if (ea.length() != EMBED_DIM) continue
            embs.add(FloatArray(EMBED_DIM) { k -> ea.optDouble(k, 0.0).toFloat() })
        }
        return embs
    }

    private fun encodeEmbeddingArray(vectors: List<FloatArray>): JSONArray {
        val embsJson = JSONArray()
        for (vec in vectors) {
            val ea = JSONArray()
            for (v in vec) ea.put(v.toDouble())
            embsJson.put(ea)
        }
        return embsJson
    }

    private fun loadProfilesLocked(context: Context): MutableList<PersonProfile> {
        cachedProfiles?.let { return it }
        val file = File(context.applicationContext.filesDir, PROFILES_FILE)
        val out = mutableListOf<PersonProfile>()
        if (file.isFile) {
            try {
                val root = JSONObject(file.readText())
                val arr = root.optJSONArray("profiles") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").trim()
                    val name = o.optString("name").trim()
                    val role = o.optString("role", "family")
                    if (id.isEmpty() || name.isEmpty()) continue
                    val embs = parseEmbeddingArray(o.optJSONArray("embeddings"))
                    val adapt = parseEmbeddingArray(o.optJSONArray("adaptive_embeddings"))
                    if (embs.isNotEmpty() || adapt.isNotEmpty()) {
                        out.add(PersonProfile(id, name, role, embs, o.optLong("updated_at", 0L), adapt))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not parse face profiles: ${e.javaClass.simpleName}")
            }
        }
        cachedProfiles = out
        return out
    }

    private fun saveProfilesLocked(context: Context, list: List<PersonProfile>) {
        try {
            val arr = JSONArray()
            for (p in list) {
                arr.put(
                    JSONObject()
                        .put("id", p.id)
                        .put("name", p.name)
                        .put("role", p.role)
                        .put("updated_at", p.updatedAt)
                        .put("embeddings", encodeEmbeddingArray(p.embeddings))
                        .put("adaptive_embeddings", encodeEmbeddingArray(p.adaptiveEmbeddings)),
                )
            }
            val file = File(context.applicationContext.filesDir, PROFILES_FILE)
            val tmp = File(context.applicationContext.filesDir, "$PROFILES_FILE.tmp")
            tmp.writeText(JSONObject().put("version", 2).put("profiles", arr).toString())
            tmp.renameTo(file)
        } catch (e: Exception) {
            Log.w(TAG, "Could not save face profiles: ${e.javaClass.simpleName}")
        }
    }
}
