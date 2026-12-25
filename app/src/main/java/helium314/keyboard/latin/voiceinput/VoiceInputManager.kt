// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voiceinput

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.prefs
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody

enum class VoiceInputState {
    IDLE, RECORDING, TRANSCRIBING, ERROR,
}

/**
 * Reasons [VoiceInputManager.transcribe] can fail, so callers can show a specific message
 * instead of one generic one for every failure. Anything not caught here (an uncategorized
 * [Exception]) is reported as-is and the caller falls back to a generic message.
 */
sealed class VoiceTranscriptionException(message: String, cause: Throwable? = null) : Exception(message, cause)
class NoEndpointConfiguredException :
    VoiceTranscriptionException("No transcription endpoint configured")
class TranscriptionNetworkException(cause: Throwable) :
    VoiceTranscriptionException("Network error while uploading recording", cause)
class TranscriptionHttpException(val code: Int) :
    VoiceTranscriptionException("Server returned HTTP $code")
class TranscriptionResponseException(cause: Throwable) :
    VoiceTranscriptionException("Server returned an unparsable response", cause)

/**
 * Records microphone audio to a local WAV file and uploads it to a user-configured
 * OpenAI-compatible transcription endpoint via a single (non-streaming) multipart POST.
 */
class VoiceInputManager private constructor() {
    private lateinit var appContext: Context

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private val httpClient = OkHttpClient.Builder()
        // short: an unreachable/dead server should fail fast rather than leave the user waiting
        .connectTimeout(3, TimeUnit.SECONDS)
        // generous: real transcription processing (e.g. larger whisper models, longer
        // recordings) can legitimately take several seconds after the upload completes, with
        // no bytes written back until the server is done - a short read timeout here reads as
        // a network failure even though the request is still being served successfully
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    // written from a background dispatcher (see stopRecordingAndTranscribe) and read from the main thread
    @Volatile
    var state: VoiceInputState = VoiceInputState.IDLE
        private set

    private var recordingThread: Thread? = null

    @Volatile
    private var isRecording = false
    private var audioFile: File? = null

    // the last recording whose transcription failed, kept around so the user can retry it
    // instead of having to record again; cleared on a successful retry or on discardFailedRecording
    private var failedAudioFile: File? = null

    // auto-discards failedAudioFile once it's been displayed for ERROR_DISCARD_DELAY_MS with no retry tap
    private var errorDiscardJob: Job? = null

    // called (on the main thread) when errorDiscardJob fires on its own, so the UI can repaint
    // the mic key back to idle; a tap-driven state change already triggers its own UI refresh,
    // this is only needed for the timer-driven one
    var onAutoDiscard: (() -> Unit)? = null

    // the in-flight upload, so a tap during TRANSCRIBING can abort it instead of waiting it out
    @Volatile
    private var activeCall: Call? = null
    @Volatile
    private var cancelledByUser = false

    private fun initInternal(context: Context) {
        appContext = context.applicationContext
    }

    fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }

    // permission is checked explicitly above via hasRecordAudioPermission(), lint can't see across the function call
    @SuppressLint("MissingPermission")
    fun startRecording() {
        if (state != VoiceInputState.IDLE || !hasRecordAudioPermission()) return

        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBufferSize <= 0) return
        val bufferSize = minBufferSize * 2

        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            CHANNEL_CONFIG,
            AUDIO_FORMAT,
            bufferSize,
        )
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            return
        }

        val file = File(appContext.cacheDir, "voice_input_${System.currentTimeMillis()}.wav")
        audioFile = file
        val writer = WavFileWriter(file, SAMPLE_RATE, CHANNEL_COUNT)

        isRecording = true
        state = VoiceInputState.RECORDING
        audioRecord.startRecording()

        recordingThread = Thread {
            val buffer = ByteArray(bufferSize)
            while (isRecording) {
                val read = audioRecord.read(buffer, 0, buffer.size)
                if (read > 0) {
                    writer.write(buffer, read)
                }
            }
            audioRecord.stop()
            audioRecord.release()
            writer.close()
        }.apply { start() }
    }

    /**
     * Stops the active recording and uploads it for transcription. [onSuccess]/[onFailure] are
     * always invoked on the main thread so callers can safely commit text to the editor from them.
     * On failure, the recording is kept (not deleted) so it can be retried via
     * [retryLastFailedTranscription] without having to record again.
     */
    fun stopRecordingAndTranscribe(onSuccess: (String) -> Unit, onFailure: (Throwable) -> Unit) {
        if (state != VoiceInputState.RECORDING) return
        isRecording = false
        val file = audioFile
        audioFile = null
        val threadToJoin = recordingThread
        recordingThread = null

        if (file == null) {
            state = VoiceInputState.IDLE
            scope.launch { withContext(Dispatchers.Main) { onFailure(IllegalStateException("No recording found")) } }
            return
        }
        state = VoiceInputState.TRANSCRIBING
        runTranscription(file, awaitThread = threadToJoin, onSuccess, onFailure)
    }

    /** Re-uploads the recording from the last failed attempt, without recording again. No-ops unless currently in [VoiceInputState.ERROR]. */
    fun retryLastFailedTranscription(onSuccess: (String) -> Unit, onFailure: (Throwable) -> Unit) {
        if (state != VoiceInputState.ERROR) return
        val file = failedAudioFile ?: return
        errorDiscardJob?.cancel()
        errorDiscardJob = null
        state = VoiceInputState.TRANSCRIBING
        runTranscription(file, awaitThread = null, onSuccess, onFailure)
    }

    /** Runs [transcribe] for [file] in the background and routes the result into state + callbacks on the main thread. */
    private fun runTranscription(file: File, awaitThread: Thread?, onSuccess: (String) -> Unit, onFailure: (Throwable) -> Unit) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                awaitThread?.join()
                transcribe(file)
            }
            val wasCancelled = cancelledByUser
            cancelledByUser = false
            if (wasCancelled) return@launch
            result.fold(
                onSuccess = {
                    file.delete()
                    failedAudioFile = null
                    state = VoiceInputState.IDLE
                },
                onFailure = {
                    failedAudioFile = file
                    state = VoiceInputState.ERROR
                    scheduleAutoDiscard()
                },
            )
            withContext(Dispatchers.Main) {
                result.fold(onSuccess, onFailure)
            }
        }
    }

    private fun scheduleAutoDiscard() {
        errorDiscardJob?.cancel()
        errorDiscardJob = scope.launch {
            delay(ERROR_DISCARD_DELAY_MS)
            discardFailedRecordingInternal()
            withContext(Dispatchers.Main) { onAutoDiscard?.invoke() }
        }
    }

    /**
     * Discards a failed recording immediately: deletes the file, forgets it, and resets
     * [state] back to [VoiceInputState.IDLE] if it was [VoiceInputState.ERROR]. Called when
     * the keyboard is closed, as well as internally once [ERROR_DISCARD_DELAY_MS] elapses
     * with no retry tap.
     */
    fun discardFailedRecording() {
        // only ERROR has a stable failed recording sitting idle; a retry may be actively using
        // failedAudioFile while TRANSCRIBING, so leave it alone and let that attempt resolve on
        // its own rather than deleting the file out from under it
        if (state != VoiceInputState.ERROR) return
        errorDiscardJob?.cancel()
        errorDiscardJob = null
        discardFailedRecordingInternal()
    }

    private fun discardFailedRecordingInternal() {
        failedAudioFile?.delete()
        failedAudioFile = null
        if (state == VoiceInputState.ERROR) state = VoiceInputState.IDLE
    }

    fun cancelRecording() {
        if (state != VoiceInputState.RECORDING) return
        isRecording = false
        recordingThread?.join()
        recordingThread = null
        audioFile?.delete()
        audioFile = null
        state = VoiceInputState.IDLE
    }

    /** Aborts an in-flight upload/transcription request started by [stopRecordingAndTranscribe] or [retryLastFailedTranscription]. */
    fun cancelTranscription() {
        if (state != VoiceInputState.TRANSCRIBING) return
        cancelledByUser = true
        state = VoiceInputState.IDLE // flip back immediately so the UI responds right away
        activeCall?.cancel()
    }

    private fun transcribe(file: File): Result<String> {
        return try {
            val endpointUrl = appContext.prefs().getString(
                Settings.PREF_VOICE_INPUT_ENDPOINT_URL, Defaults.PREF_VOICE_INPUT_ENDPOINT_URL,
            )
            if (endpointUrl.isNullOrBlank()) {
                return Result.failure(NoEndpointConfiguredException())
            }
            val requestBody = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", file.name, file.asRequestBody("audio/wav".toMediaType()))
                .build()
            val request = Request.Builder()
                .url(endpointUrl)
                .post(requestBody)
                .build()
            val call = httpClient.newCall(request)
            activeCall = call
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(TranscriptionHttpException(response.code))
                }
                val body = response.body.string()
                val transcription = try {
                    Json.decodeFromString<TranscriptionResponse>(body)
                } catch (e: SerializationException) {
                    return Result.failure(TranscriptionResponseException(e))
                }
                Result.success(transcription.text)
            }
        } catch (e: IOException) {
            if (!cancelledByUser) Log.e(TAG, "Voice input transcription request failed", e)
            Result.failure(TranscriptionNetworkException(e))
        } catch (e: Exception) {
            if (!cancelledByUser) Log.e(TAG, "Voice input transcription request failed", e)
            Result.failure(e)
        } finally {
            activeCall = null
        }
    }

    @Serializable
    private data class TranscriptionResponse(val text: String)

    companion object {
        private const val TAG = "VoiceInputManager"
        private const val SAMPLE_RATE = 16000
        private const val CHANNEL_COUNT = 1
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

        // how long the ERROR state (and its toast) is shown before the failed recording is
        // auto-discarded; matches KeyboardSwitcher.showToast's long-toast duration so the icon
        // reverts exactly when the toast the user is reading disappears
        private const val ERROR_DISCARD_DELAY_MS = 3500L

        private val instance = VoiceInputManager()

        @JvmStatic
        fun getInstance(): VoiceInputManager = instance

        @JvmStatic
        fun init(context: Context) {
            instance.initInternal(context)
        }
    }
}
