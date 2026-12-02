package com.nborba.vocalize.core.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import com.nborba.vocalize.core.audio.domain.AudioRecorder
import com.nborba.vocalize.core.audio.domain.AudioRecorderState
import com.nborba.vocalize.core.audio.domain.InterruptionReason
import com.nborba.vocalize.core.common.util.BuildVersionProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

internal class MediaRecorderAudioRecorder
    internal constructor(
        private val context: Context,
        private val recorderFactory: (Context) -> MediaRecorder,
        private val audioFocusRequestBuilder: (onFocusLost: () -> Unit) -> AudioFocusRequest,
        private val buildVersionProvider: BuildVersionProvider,
        private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) : AudioRecorder {
        @Inject
        constructor(
            @ApplicationContext context: Context,
            buildVersionProvider: BuildVersionProvider,
        ) : this(
            context = context,
            recorderFactory = { ctx ->
                if (buildVersionProvider.isAtLeast(Build.VERSION_CODES.S)) {
                    MediaRecorder(ctx)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }
            },
            audioFocusRequestBuilder = { onFocusLost ->
                AudioFocusRequest
                    .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes
                            .Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    ).setOnAudioFocusChangeListener { focusChange ->
                        if ((focusChange == AudioManager.AUDIOFOCUS_LOSS) ||
                            (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                        ) {
                            onFocusLost()
                        }
                    }.build()
            },
            buildVersionProvider = buildVersionProvider,
            defaultDispatcher = Dispatchers.Default,
        )

        private val audioManager: AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        private var audioFocusRequest: AudioFocusRequest? = null
        private var recorder: MediaRecorder? = null
        private var telephonyCallback: TelephonyCallback? = null
        private var audioRecordingCallback: AudioManager.AudioRecordingCallback? = null

        // Mutual exclusion lock ensuring background amplitude/duration sampling in startTracking()
        // and session teardown in stop() do not race or access a released MediaRecorder instance.
        private val stateLock = Any()

        private val _state = MutableStateFlow<AudioRecorderState>(AudioRecorderState.Idle())
        override val state: StateFlow<AudioRecorderState> = _state.asStateFlow()

        private val _durationMillis = MutableStateFlow(0L)
        override val durationMillis: StateFlow<Long> = _durationMillis.asStateFlow()

        private val _audioWaveform = MutableStateFlow<List<Float>>(emptyList())
        override val audioWaveform: StateFlow<List<Float>> = _audioWaveform.asStateFlow()

        private var trackingJob: Job? = null
        private var baseTimeMs = 0L
        private var pauseTimeMs = 0L

        override fun start(outputFile: File) {
            if (_state.value !is AudioRecorderState.Idle) {
                Log.w(TAG, "start() called while active (state=${_state.value}); stopping previous session first")
                stop()
            }

            if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
                Log.e(TAG, "RECORD_AUDIO permission not granted")
                _state.value = AudioRecorderState.Idle(InterruptionReason.UnknownError)
                return
            }

            val availableBytes = getAvailableStorageBytes(outputFile)
            if (availableBytes < MIN_FREE_BYTES) {
                Log.w(TAG, "Insufficient storage space ($availableBytes bytes free)")
                _state.value = AudioRecorderState.Idle(InterruptionReason.StorageFull)
                return
            }

            if (isCallActive) {
                Log.w(TAG, "start() failed: Active phone call")
                _state.value = AudioRecorderState.Idle(InterruptionReason.IncomingCall)
                return
            }

            val focusGranted = requestAudioFocus { pause(InterruptionReason.AudioFocusLoss) }
            if (!focusGranted) {
                _state.value = AudioRecorderState.Idle(InterruptionReason.AudioFocusLoss)
                return
            }

            registerCallStateListener { pause(InterruptionReason.IncomingCall) }
            registerAudioRecordingCallback { pause(InterruptionReason.MicrophoneSilenced) }

            val maxSizeBytes = (availableBytes - MAX_SIZE_BYTES).coerceAtLeast(MIN_FREE_BYTES)

            try {
                recorder = setupAndStartRecorder(outputFile, maxSizeBytes)
                resetTrackingData()
                _state.value = AudioRecorderState.Recording
                startTracking()
            } catch (ex: Exception) {
                Log.e(TAG, "Failed to prepare or start MediaRecorder", ex)
                stop(InterruptionReason.UnknownError)
            }
        }

        override fun pause(interruptionReason: InterruptionReason?) {
            synchronized(stateLock) {
                if (_state.value !is AudioRecorderState.Recording) {
                    Log.w(TAG, "pause() called when not recording (state=${_state.value})")
                    return
                }
                val currentRecorder = recorder ?: return
                try {
                    currentRecorder.pause()
                    pauseTimeMs = SystemClock.elapsedRealtime()
                    _durationMillis.value = pauseTimeMs - baseTimeMs
                    releaseAudioFocus()
                    _state.value = AudioRecorderState.Paused(interruptionReason)
                } catch (ex: Exception) {
                    Log.e(TAG, "Failed to pause recorder", ex)
                }
            }
        }

        @RequiresPermission(Manifest.permission.READ_PHONE_STATE)
        override fun resume() {
            synchronized(stateLock) {
                if (_state.value !is AudioRecorderState.Paused) {
                    Log.w(TAG, "resume() called when not paused (state=${_state.value})")
                    return
                }

                if (isCallActive) {
                    Log.w(TAG, "resume() failed: Active phone call")
                    _state.value = AudioRecorderState.Paused(InterruptionReason.IncomingCall)
                    return
                }

                val currentRecorder = recorder ?: return

                val focusGranted = requestAudioFocus { pause(InterruptionReason.AudioFocusLoss) }
                if (!focusGranted) {
                    Log.w(TAG, "resume() failed: Audio focus not granted")
                    _state.value = AudioRecorderState.Paused(InterruptionReason.AudioFocusLoss)
                    return
                }

                try {
                    currentRecorder.resume()
                    val pauseDuration = SystemClock.elapsedRealtime() - pauseTimeMs
                    baseTimeMs += pauseDuration
                    _state.value = AudioRecorderState.Recording
                } catch (ex: Exception) {
                    Log.e(TAG, "Failed to resume recorder", ex)
                    releaseAudioFocus()
                }
            }
        }

        override fun stop(interruptionReason: InterruptionReason?): Boolean {
            synchronized(stateLock) {
                stopTracking()
                unregisterCallStateListener()
                unregisterAudioRecordingCallback()
                releaseAudioFocus()

                val success = releaseRecorder()
                clearTrackingData()
                _state.value = AudioRecorderState.Idle(interruptionReason)
                return success
            }
        }

        override fun getMaxAmplitude(): Int =
            synchronized(stateLock) {
                readMaxAmplitude()
            }

        private fun readMaxAmplitude(): Int = recorder?.maxAmplitude ?: 0

        override fun close() {
            stop()
        }

        private fun hasPermission(permission: String): Boolean =
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

        private fun getAvailableStorageBytes(file: File): Long = file.parentFile?.freeSpace ?: 0L

        private fun createRecorder(): MediaRecorder =
            recorderFactory(context).apply {
                try {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                } catch (ex: Exception) {
                    reset()
                    release()
                    throw ex
                }
            }

        private fun setupAndStartRecorder(
            outputFile: File,
            maxSizeBytes: Long,
        ): MediaRecorder {
            val recorderInstance = createRecorder()
            recorder = recorderInstance

            return recorderInstance.apply {
                setOutputFile(outputFile.absolutePath)
                try {
                    setMaxFileSize(maxSizeBytes)
                } catch (ex: Exception) {
                    Log.e(TAG, "Failed to set max file size", ex)
                }

                setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) {
                        this@MediaRecorderAudioRecorder.stop(InterruptionReason.StorageFull)
                    }
                }

                setOnErrorListener { _, _, _ ->
                    this@MediaRecorderAudioRecorder.stop(InterruptionReason.UnknownError)
                }

                prepare()
                start()
            }
        }

        private fun releaseRecorder(): Boolean {
            val activeRecorder = recorder ?: return false
            val success =
                try {
                    activeRecorder.stop()
                    true
                } catch (ex: RuntimeException) {
                    Log.e(TAG, "Failed to stop", ex)
                    false
                }

            safeRun("Failed to reset") { activeRecorder.reset() }
            safeRun("Failed to release") { activeRecorder.release() }
            recorder = null

            return success
        }

        private inline fun safeRun(
            actionName: String,
            block: () -> Unit,
        ) {
            try {
                block()
            } catch (ex: RuntimeException) {
                Log.e(TAG, actionName, ex)
            }
        }

        private fun requestAudioFocus(onFocusLost: () -> Unit): Boolean {
            releaseAudioFocus()
            val request = audioFocusRequestBuilder(onFocusLost)
            audioFocusRequest = request
            return audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }

        private fun releaseAudioFocus() {
            audioFocusRequest?.let {
                audioManager.abandonAudioFocusRequest(it)
                audioFocusRequest = null
            }
        }

        private fun resetTrackingData() {
            _durationMillis.value = 0L
            baseTimeMs = SystemClock.elapsedRealtime()
            pauseTimeMs = 0L
            _audioWaveform.value = emptyList()
        }

        private fun clearTrackingData() {
            _durationMillis.value = 0L
            baseTimeMs = 0L
            pauseTimeMs = 0L
            _audioWaveform.value = emptyList()
        }

        private fun startTracking() {
            trackingJob?.cancel()
            trackingJob =
                CoroutineScope(defaultDispatcher).launch {
                    val currentJob = coroutineContext[Job]
                    while (isActive) {
                        delay(SAMPLE_INTERVAL_MS.milliseconds)

                        synchronized(stateLock) {
                            if (_state.value is AudioRecorderState.Recording && trackingJob === currentJob) {
                                val currentDuration = SystemClock.elapsedRealtime() - baseTimeMs
                                val rawAmplitude =
                                    try {
                                        readMaxAmplitude()
                                    } catch (ex: Exception) {
                                        Log.e(TAG, "Failed to sample max amplitude", ex)
                                        this@MediaRecorderAudioRecorder.stop(InterruptionReason.UnknownError)
                                        return@launch
                                    }

                                val normalized = (rawAmplitude / MAX_AMPLITUDE_RANGE).coerceIn(0f, 1f)

                                _durationMillis.value = currentDuration
                                _audioWaveform.update { current ->
                                    val updated = current + normalized
                                    if (updated.size > MAX_WAVEFORM_SAMPLES) {
                                        updated.takeLast(MAX_WAVEFORM_SAMPLES)
                                    } else {
                                        updated
                                    }
                                }
                            }
                        }
                    }
                }
        }

        private fun stopTracking() {
            trackingJob?.cancel()
            trackingJob = null
        }

        private val isCallActive: Boolean
            get() =
                hasPermission(Manifest.permission.READ_PHONE_STATE) &&
                    if (buildVersionProvider.isAtLeast(Build.VERSION_CODES.S)) {
                        val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                        @Suppress("MissingPermission")
                        telecomManager?.isInCall == true
                    } else {
                        @Suppress("DEPRECATION")
                        val telephonyManager =
                            context.getSystemService(
                                Context.TELEPHONY_SERVICE,
                            ) as? TelephonyManager
                        telephonyManager?.callState == TelephonyManager.CALL_STATE_RINGING ||
                            telephonyManager?.callState == TelephonyManager.CALL_STATE_OFFHOOK
                    }

        private fun registerCallStateListener(onCallStarted: () -> Unit) {
            if (buildVersionProvider.isAtLeast(Build.VERSION_CODES.S)) {
                if (hasPermission(Manifest.permission.READ_PHONE_STATE)) {
                    try {
                        val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                        val callback =
                            object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                                override fun onCallStateChanged(state: Int) {
                                    if (state == TelephonyManager.CALL_STATE_RINGING ||
                                        state == TelephonyManager.CALL_STATE_OFFHOOK
                                    ) {
                                        synchronized(stateLock) {
                                            if (telephonyCallback === this) {
                                                onCallStarted()
                                            }
                                        }
                                    }
                                }
                            }
                        telephonyCallback = callback
                        telephonyManager?.registerTelephonyCallback(context.mainExecutor, callback)
                    } catch (e: SecurityException) {
                        Log.w(TAG, "Failed to register call state listener", e)
                    }
                } else {
                    Log.w(
                        TAG,
                        "READ_PHONE_STATE permission not granted; skipping call state listener registration",
                    )
                }
            }
        }

        private fun unregisterCallStateListener() {
            if (buildVersionProvider.isAtLeast(Build.VERSION_CODES.S)) {
                telephonyCallback?.let { callback ->
                    try {
                        val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                        telephonyManager?.unregisterTelephonyCallback(callback)
                    } catch (e: SecurityException) {
                        Log.w(TAG, "Failed to unregister call state listener", e)
                    }
                }
                telephonyCallback = null
            }
        }

        private fun registerAudioRecordingCallback(onSilenced: () -> Unit) {
            if (buildVersionProvider.isAtLeast(Build.VERSION_CODES.Q)) {
                try {
                    val callback =
                        object : AudioManager.AudioRecordingCallback() {
                            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                                super.onRecordingConfigChanged(configs)
                                val isSilenced = configs.any { it.isClientSilenced }
                                if (isSilenced) {
                                    synchronized(stateLock) {
                                        if (audioRecordingCallback === this) {
                                            onSilenced()
                                        }
                                    }
                                }
                            }
                        }
                    audioRecordingCallback = callback
                    audioManager.registerAudioRecordingCallback(callback, null)
                } catch (e: Throwable) {
                    Log.w(TAG, "Failed to register audio recording callback", e)
                }
            }
        }

        private fun unregisterAudioRecordingCallback() {
            if (buildVersionProvider.isAtLeast(Build.VERSION_CODES.Q)) {
                audioRecordingCallback?.let { callback ->
                    try {
                        audioManager.unregisterAudioRecordingCallback(callback)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Failed to unregister audio recording callback", e)
                    }
                }
                audioRecordingCallback = null
            }
        }

        private companion object {
            private const val TAG = "MediaRecorderAudioRecorder"
            private const val SAMPLE_INTERVAL_MS = 100L
            private const val MAX_WAVEFORM_SAMPLES = 50
            private const val MAX_AMPLITUDE_RANGE = 32767f

            private const val MIN_FREE_BYTES = 5_000_000L // 5 MB
            private const val MAX_SIZE_BYTES = 50_000_000L // 50 MB
        }
    }
