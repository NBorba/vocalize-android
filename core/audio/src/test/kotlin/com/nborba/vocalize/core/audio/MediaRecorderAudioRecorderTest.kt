package com.nborba.vocalize.core.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.nborba.vocalize.core.audio.domain.AudioRecorderState
import com.nborba.vocalize.core.audio.domain.InterruptionReason
import com.nborba.vocalize.core.common.util.BuildVersionProvider
import com.nborba.vocalize.core.common.util.MainDispatcherExtension
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds

internal class MediaRecorderAudioRecorderTest {
    @JvmField
    @RegisterExtension
    val mainCoroutinesDispatcher = MainDispatcherExtension()

    private val context: Context = mockk(relaxed = true)
    private val audioManager: AudioManager = mockk(relaxed = true)
    private val outputFile: File = mockk(relaxed = true)
    private val parentFile: File = mockk(relaxed = true)
    private val mockMediaRecorder: MediaRecorder = mockk(relaxed = true)
    private val mockAudioFocusRequest: AudioFocusRequest = mockk(relaxed = true)
    private val buildVersionProvider: BuildVersionProvider = mockk()

    private lateinit var recorder: MediaRecorderAudioRecorder

    @BeforeEach
    fun setUp() {
        mockkStatic(ContextCompat::class)

        every { context.getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        every { outputFile.parentFile } returns parentFile
        every { parentFile.freeSpace } returns DEFAULT_FREE_SPACE_BYTES
        every { buildVersionProvider.currentVersion() } returns Build.VERSION_CODES.Q
        every { buildVersionProvider.isAtLeast(any()) } answers {
            val apiLevel = firstArg<Int>()
            buildVersionProvider.currentVersion() >= apiLevel
        }

        recorder =
            MediaRecorderAudioRecorder(
                context = context,
                recorderFactory = { mockMediaRecorder },
                audioFocusRequestBuilder = { mockAudioFocusRequest },
                buildVersionProvider = buildVersionProvider,
                defaultDispatcher = mainCoroutinesDispatcher.testDispatcher,
            )
    }

    @AfterEach
    fun tearDown() {
        recorder.close()
        unmockkStatic(ContextCompat::class)
    }

    @Test
    fun `initial state is Idle with zeroed duration and waveform`() {
        assertIdleState(null)
        assertEquals(0L, recorder.durationMillis.value)
        assertTrue(recorder.audioWaveform.value.isEmpty())
    }

    @Test
    fun `when RECORD_AUDIO permission is denied, start sets state to Idle with UnknownError`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_DENIED

        recorder.start(outputFile)
        assertIdleState(InterruptionReason.UnknownError)
    }

    @Test
    fun `when audio focus request is denied, start sets state to Idle with AudioFocusLoss`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_FAILED

        recorder.start(outputFile)
        assertIdleState(InterruptionReason.AudioFocusLoss)
    }

    @Suppress("DEPRECATION")
    @Test
    fun `when incoming call is active on start, sets state to Idle with IncomingCall`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) } returns
            PackageManager.PERMISSION_GRANTED

        val mockTelecomManager: TelecomManager = mockk(relaxed = true)
        every { context.getSystemService(Context.TELECOM_SERVICE) } returns mockTelecomManager
        every { mockTelecomManager.isInCall } returns true

        val mockTelephonyManager: TelephonyManager = mockk(relaxed = true)
        every { context.getSystemService(Context.TELEPHONY_SERVICE) } returns mockTelephonyManager
        every { mockTelephonyManager.callState } returns TelephonyManager.CALL_STATE_OFFHOOK

        recorder.start(outputFile)

        assertIdleState(InterruptionReason.IncomingCall)
        verify(exactly = 0) { audioManager.requestAudioFocus(any()) }
    }

    @Test
    fun `when storage free space is below minimum, start sets state to Idle with StorageFull`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { parentFile.freeSpace } returns 1_000_000L

        recorder.start(outputFile)
        assertIdleState(InterruptionReason.StorageFull)
        verify(exactly = 0) { audioManager.requestAudioFocus(any<AudioFocusRequest>()) }
    }

    @Test
    fun `when permissions and focus are granted, start begins recording and sets max file size`() {
        grantPermissionsAndFocus()
        recorder.start(outputFile)

        assertRecordingState()
        verify { mockMediaRecorder.setMaxFileSize(MAX_SIZE_BYTES) }
    }

    @Test
    fun `when available storage is small, setMaxFileSize is coerced to MIN_FREE_BYTES`() {
        grantPermissionsAndFocus()
        every { parentFile.freeSpace } returns 10_000_000L

        recorder.start(outputFile)

        verify { mockMediaRecorder.setMaxFileSize(MIN_FREE_BYTES) }
    }

    @Test
    fun `when max filesize info limit is reached during recording, stops recording and transitions to StorageFull`() {
        grantPermissionsAndFocus()
        val infoListenerSlot = slot<MediaRecorder.OnInfoListener>()
        every { mockMediaRecorder.setOnInfoListener(capture(infoListenerSlot)) } returns Unit

        recorder.start(outputFile)

        infoListenerSlot.captured.onInfo(
            mockMediaRecorder,
            MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED,
            0,
        )
        assertIdleState(InterruptionReason.StorageFull)
    }

    @Test
    fun `when hardware error occurs during recording, stops recording and transitions to UnknownError`() {
        grantPermissionsAndFocus()
        val errorListenerSlot = slot<MediaRecorder.OnErrorListener>()
        every { mockMediaRecorder.setOnErrorListener(capture(errorListenerSlot)) } returns Unit

        recorder.start(outputFile)
        errorListenerSlot.captured.onError(mockMediaRecorder, 1, 0)

        assertIdleState(InterruptionReason.UnknownError)
    }

    @Test
    fun `when maxAmplitude throws exception during tracking, stops recording and transitions to UnknownError`() =
        runTest {
            grantPermissionsAndFocus()
            every { mockMediaRecorder.maxAmplitude } throws RuntimeException("Native amplitude read failed")

            recorder.start(outputFile)
            testScheduler.advanceTimeBy(150.milliseconds)

            assertIdleState(InterruptionReason.UnknownError)
        }

    @Test
    fun `when prepare throws exception during start, releases recorder resources and sets state to UnknownError`() {
        grantPermissionsAndFocus()
        every { mockMediaRecorder.prepare() } throws IOException("Native prepare failed")

        recorder.start(outputFile)

        assertIdleState(InterruptionReason.UnknownError)
        verify { mockMediaRecorder.release() }
    }

    @Test
    fun `when idle, pause and resume maintain Idle state`() {
        recorder.pause()
        assertIdleState(null)

        recorder.resume()
        assertIdleState(null)
    }

    @Test
    fun `pause and resume transition state correctly during active recording session`() {
        grantPermissionsAndFocus()
        recorder.start(outputFile)

        // Recording -> Paused
        recorder.pause()
        assertPausedState(null)

        // Redundant pause while Paused is ignored
        recorder.pause()
        assertPausedState(null)

        // Paused -> Recording
        recorder.resume()
        assertRecordingState()

        // Redundant resume while Recording is ignored
        recorder.resume()
        assertRecordingState()
    }

    @Test
    fun `duration is correctly calculated around pause and resume without drift`() {
        mockkStatic(SystemClock::class)
        grantPermissionsAndFocus()

        var simulatedTime = 1000L
        every { SystemClock.elapsedRealtime() } answers { simulatedTime }

        // Start recording at t=1000
        recorder.start(outputFile)

        // Advance 500ms and pause at t=1500
        simulatedTime = 1500L
        recorder.pause()

        // Duration should synchronously be exactly 500ms (1500 - 1000)
        assertEquals(500L, recorder.durationMillis.value)

        // Remain paused for 1000ms. Resume at t=2500
        simulatedTime = 2500L
        recorder.resume()

        // Advance another 200ms and pause again at t=2700
        simulatedTime = 2700L
        recorder.pause()

        // Total duration should be 500ms (first segment) + 200ms (second segment) = 700ms
        assertEquals(700L, recorder.durationMillis.value)

        unmockkStatic(android.os.SystemClock::class)
    }

    @Test
    fun `when audio focus request is denied on resume, resume leaves state as Paused with AudioFocusLoss`() {
        grantPermissionsAndFocus()
        recorder.start(outputFile)
        recorder.pause()

        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_FAILED

        recorder.resume()
        assertPausedState(InterruptionReason.AudioFocusLoss)
    }

    @Test
    fun `when recorder resume throws exception, releases audio focus`() {
        grantPermissionsAndFocus()
        recorder.start(outputFile)
        recorder.pause()

        clearMocks(audioManager, answers = false)
        every { mockMediaRecorder.resume() } throws RuntimeException("Native resume failed")

        recorder.resume()

        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any()) }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `when incoming call is active on resume, resume leaves state as Paused with IncomingCall`() {
        grantPermissionsAndFocus()
        recorder.start(outputFile)
        recorder.pause()

        every { ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) } returns
            PackageManager.PERMISSION_GRANTED

        val mockTelecomManager: TelecomManager = mockk(relaxed = true)
        every { context.getSystemService(Context.TELECOM_SERVICE) } returns mockTelecomManager
        every { mockTelecomManager.isInCall } returns true

        val mockTelephonyManager: TelephonyManager = mockk(relaxed = true)
        every { context.getSystemService(Context.TELEPHONY_SERVICE) } returns mockTelephonyManager
        every { mockTelephonyManager.callState } returns TelephonyManager.CALL_STATE_OFFHOOK

        recorder.resume()
        assertPausedState(InterruptionReason.IncomingCall)
    }

    @Test
    fun `when start is called while active, stops previous session before starting new recording`() {
        grantPermissionsAndFocus()
        recorder.start(outputFile)

        // Starting again seamlessly replaces the active session
        recorder.start(outputFile)

        assertRecordingState()
        verify(atLeast = 1) { mockMediaRecorder.reset() }
    }

    @Test
    fun `when audio capture is silenced, pauses recording with MicrophoneSilenced`() {
        grantPermissionsAndFocus()

        val callbackSlot = slot<AudioManager.AudioRecordingCallback>()
        every { audioManager.registerAudioRecordingCallback(capture(callbackSlot), any()) } returns Unit

        recorder.start(outputFile)
        assertRecordingState()

        val mockConfig: AudioRecordingConfiguration = mockk(relaxed = true)
        every { mockConfig.isClientSilenced } returns true

        callbackSlot.captured.onRecordingConfigChanged(listOf(mockConfig))

        assertPausedState(InterruptionReason.MicrophoneSilenced)
    }

    @Test
    fun `when stale audio recording callback fires during new session, ignores it`() {
        grantPermissionsAndFocus()

        val callbackSlot = slot<AudioManager.AudioRecordingCallback>()
        every { audioManager.registerAudioRecordingCallback(capture(callbackSlot), any()) } returns Unit

        // Session A
        recorder.start(outputFile)
        assertRecordingState()
        val callbackA = callbackSlot.captured

        // Stop Session A and start Session B
        recorder.stop()
        recorder.start(outputFile)
        assertRecordingState()

        // Stale Callback A fires
        val mockConfig: AudioRecordingConfiguration = mockk(relaxed = true)
        every { mockConfig.isClientSilenced } returns true

        callbackA.onRecordingConfigChanged(listOf(mockConfig))

        // Session B remains in Recording state
        assertRecordingState()
    }

    @Test
    fun `stop and close reset recorder state, duration, release resources and abandon focus`() {
        grantPermissionsAndFocus()
        recorder.start(outputFile)

        val stopped = recorder.stop()

        assertTrue(stopped)
        assertIdleState(null)
        assertEquals(0L, recorder.durationMillis.value)
        assertTrue(recorder.audioWaveform.value.isEmpty())

        verify { mockMediaRecorder.stop() }
        verify { mockMediaRecorder.reset() }
        verify { mockMediaRecorder.release() }
        verify { audioManager.abandonAudioFocusRequest(any()) }

        recorder.close()
        assertIdleState(null)
    }

    @Test
    fun `when recorder throws RuntimeException on stop, catches it, resets and returns false`() {
        grantPermissionsAndFocus()
        recorder.start(outputFile)
        every { mockMediaRecorder.stop() } throws RuntimeException("Native stop failed")

        val stopped = recorder.stop()

        assertFalse(stopped)
        assertIdleState(null)
        verify { mockMediaRecorder.reset() }
        verify { mockMediaRecorder.release() }
    }

    @Test
    fun `when recorder throws RuntimeException on reset, catches it, releases and sets state to Idle`() {
        grantPermissionsAndFocus()
        recorder.start(outputFile)
        every { mockMediaRecorder.reset() } throws RuntimeException("Native reset failed")

        val stopped = recorder.stop()

        assertTrue(stopped)
        assertIdleState(null)
        verify { mockMediaRecorder.release() }
    }

    @Test
    fun `getMaxAmplitude returns recorder amplitude when recording and 0 when idle`() {
        assertEquals(0, recorder.getMaxAmplitude())

        grantPermissionsAndFocus()
        every { mockMediaRecorder.maxAmplitude } returns 15000

        recorder.start(outputFile)
        assertEquals(15000, recorder.getMaxAmplitude())

        recorder.stop()
        assertEquals(0, recorder.getMaxAmplitude())
    }

    private fun grantPermissionsAndFocus() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun assertRecordingState() {
        assertEquals(AudioRecorderState.Recording, recorder.state.value)
    }

    private fun assertIdleState(expectedReason: InterruptionReason?) {
        val state = recorder.state.value
        assertTrue(state is AudioRecorderState.Idle)
        assertEquals(expectedReason, (state as AudioRecorderState.Idle).reason)
    }

    private fun assertPausedState(expectedReason: InterruptionReason?) {
        val state = recorder.state.value
        assertTrue(state is AudioRecorderState.Paused)
        assertEquals(expectedReason, (state as AudioRecorderState.Paused).reason)
    }

    private companion object {
        const val MIN_FREE_BYTES = 5_000_000L // 5 MB
        const val MAX_SIZE_BYTES = 50_000_000L // 50 MB
        const val DEFAULT_FREE_SPACE_BYTES = 100_000_000L // 100 MB
    }
}
