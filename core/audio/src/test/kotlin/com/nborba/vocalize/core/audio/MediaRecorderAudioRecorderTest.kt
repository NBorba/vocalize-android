package com.nborba.vocalize.core.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.nborba.vocalize.core.audio.domain.AudioRecorderState
import com.nborba.vocalize.core.audio.domain.InterruptionReason
import com.nborba.vocalize.core.common.util.MainDispatcherExtension
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.io.File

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

    private lateinit var recorder: MediaRecorderAudioRecorder

    @BeforeEach
    fun setUp() {
        mockkStatic(ContextCompat::class)

        every { context.getSystemService(Context.AUDIO_SERVICE) } returns audioManager
        every { outputFile.parentFile } returns parentFile
        every { parentFile.freeSpace } returns DEFAULT_FREE_SPACE_BYTES

        recorder =
            MediaRecorderAudioRecorder(
                context = context,
                recorderFactory = { mockMediaRecorder },
                audioFocusRequestBuilder = { mockAudioFocusRequest },
            )
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(ContextCompat::class)
    }

    @Test
    fun `initial state is Idle with no interruption reason`() {
        assertEquals(AudioRecorderState.Idle(), recorder.state.value)
        assertEquals(0L, recorder.durationMillis.value)
        assertTrue(recorder.audioWaveform.value.isEmpty())
    }

    @Test
    fun `when RECORD_AUDIO permission is not granted, start sets state to Idle with UnknownError`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_DENIED

        recorder.start(outputFile)

        assertEquals(
            AudioRecorderState.Idle(InterruptionReason.UnknownError),
            recorder.state.value,
        )
    }

    @Test
    fun `when audio focus request is denied, start sets state to Idle with AudioFocusLoss`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_FAILED

        recorder.start(outputFile)

        assertEquals(
            AudioRecorderState.Idle(InterruptionReason.AudioFocusLoss),
            recorder.state.value,
        )
    }

    @Test
    fun `when storage free space is below minimum, start sets state to Idle with StorageFull`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { parentFile.freeSpace } returns 1_000_000L

        recorder.start(outputFile)

        assertEquals(
            AudioRecorderState.Idle(InterruptionReason.StorageFull),
            recorder.state.value,
        )
        verify(exactly = 0) { audioManager.requestAudioFocus(any<AudioFocusRequest>()) }
    }

    @Test
    fun `when audio focus request is granted, recording starts successfully`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        every { parentFile.freeSpace } returns DEFAULT_FREE_SPACE_BYTES

        recorder.start(outputFile)

        assertEquals(AudioRecorderState.Recording, recorder.state.value)
    }

    @Test
    fun `when starting recording, setMaxFileSize is calculated based on available storage`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        every { parentFile.freeSpace } returns DEFAULT_FREE_SPACE_BYTES

        recorder.start(outputFile)

        // 100 MB free space - 50 MB = 50 MB
        verify { mockMediaRecorder.setMaxFileSize(MAX_SIZE_BYTES) }
    }

    @Test
    fun `when available storage is small, setMaxFileSize is coerced to MIN_FREE_BYTES`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        every { parentFile.freeSpace } returns 10_000_000L // 10 MB (> 5 MB min)

        recorder.start(outputFile)

        // 10 MB - 50 MB = -40 MB, coerced to MIN_FREE_BYTES (5 MB)
        verify { mockMediaRecorder.setMaxFileSize(MIN_FREE_BYTES) }
    }

    @Test
    fun `when max filesize info limit is reached during recording, stops recording and transitions to StorageFull`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED

        val infoListenerSlot = slot<MediaRecorder.OnInfoListener>()
        every { mockMediaRecorder.setOnInfoListener(capture(infoListenerSlot)) } returns Unit

        recorder.start(outputFile)
        assertEquals(AudioRecorderState.Recording, recorder.state.value)

        infoListenerSlot.captured.onInfo(
            mockMediaRecorder,
            MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED,
            0,
        )

        assertEquals(
            AudioRecorderState.Idle(InterruptionReason.StorageFull),
            recorder.state.value,
        )
    }

    @Test
    fun `when hardware error occurs during recording, stops recording and transitions to UnknownError`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED

        val errorListenerSlot = slot<MediaRecorder.OnErrorListener>()
        every { mockMediaRecorder.setOnErrorListener(capture(errorListenerSlot)) } returns Unit

        recorder.start(outputFile)
        assertEquals(AudioRecorderState.Recording, recorder.state.value)

        errorListenerSlot.captured.onError(mockMediaRecorder, 1, 0)

        assertEquals(
            AudioRecorderState.Idle(InterruptionReason.UnknownError),
            recorder.state.value,
        )
    }

    @Test
    fun `when prepare throws exception during start, releases recorder resources and sets state to UnknownError`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        every { mockMediaRecorder.prepare() } throws java.io.IOException("Native prepare failed")

        recorder.start(outputFile)

        assertEquals(
            AudioRecorderState.Idle(InterruptionReason.UnknownError),
            recorder.state.value,
        )
        verify { mockMediaRecorder.release() }
    }

    @Test
    fun `when recorder is idle, pause leaves state as Idle`() {
        recorder.pause()

        assertEquals(AudioRecorderState.Idle(), recorder.state.value)
    }

    @Test
    fun `when recorder is idle, resume leaves state as Idle`() {
        recorder.resume()

        assertEquals(AudioRecorderState.Idle(), recorder.state.value)
    }

    @Test
    fun `when recording, pause transitions state to Paused`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED

        recorder.start(outputFile)
        assertEquals(AudioRecorderState.Recording, recorder.state.value)

        recorder.pause()
        assertEquals(AudioRecorderState.Paused(), recorder.state.value)
    }

    @Test
    fun `when paused, resume transitions state to Recording`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED

        recorder.start(outputFile)
        recorder.pause()
        assertEquals(AudioRecorderState.Paused(), recorder.state.value)

        recorder.resume()
        assertEquals(AudioRecorderState.Recording, recorder.state.value)
    }

    @Test
    fun `when paused, pause leaves state as Paused`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED

        recorder.start(outputFile)
        recorder.pause()
        assertEquals(AudioRecorderState.Paused(), recorder.state.value)

        recorder.pause()
        assertEquals(AudioRecorderState.Paused(), recorder.state.value)
    }

    @Test
    fun `when recording, resume leaves state as Recording`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED

        recorder.start(outputFile)
        assertEquals(AudioRecorderState.Recording, recorder.state.value)

        recorder.resume()
        assertEquals(AudioRecorderState.Recording, recorder.state.value)
    }

    @Test
    fun `when start is called while active, stops previous session before starting new recording`() {
        every { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) } returns
            PackageManager.PERMISSION_GRANTED
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returns
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED

        recorder.start(outputFile)
        assertEquals(AudioRecorderState.Recording, recorder.state.value)

        val secondOutputFile: File = mockk(relaxed = true)
        val secondParentFile: File = mockk(relaxed = true)
        every { secondOutputFile.parentFile } returns secondParentFile
        every { secondParentFile.freeSpace } returns DEFAULT_FREE_SPACE_BYTES

        recorder.start(secondOutputFile)
        assertEquals(AudioRecorderState.Recording, recorder.state.value)
        verify(atLeast = 1) { mockMediaRecorder.reset() }
    }

    @Test
    fun `stop updates state to Idle and resets duration and waveform`() {
        recorder.stop()

        assertEquals(AudioRecorderState.Idle(), recorder.state.value)
        assertEquals(0L, recorder.durationMillis.value)
        assertTrue(recorder.audioWaveform.value.isEmpty())
    }

    @Test
    fun `close calls stop and resets state`() {
        recorder.close()

        assertEquals(AudioRecorderState.Idle(), recorder.state.value)
    }

    private companion object {
        const val MIN_FREE_BYTES = 5_000_000L // 5 MB
        const val MAX_SIZE_BYTES = 50_000_000L // 50 MB
        const val DEFAULT_FREE_SPACE_BYTES = 100_000_000L // 100 MB
    }
}
