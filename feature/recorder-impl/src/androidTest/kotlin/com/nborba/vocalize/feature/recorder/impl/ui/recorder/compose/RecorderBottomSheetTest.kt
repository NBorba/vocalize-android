package com.nborba.vocalize.feature.recorder.impl.ui.recorder.compose

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.nborba.vocalize.RecorderUiStateFixture
import com.nborba.vocalize.core.designsystem.theme.VocalizeTheme
import com.nborba.vocalize.feature.recorder.impl.R
import com.nborba.vocalize.feature.recorder.impl.ui.recorder.model.RecorderState
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RecorderBottomSheetTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun verifyRecorderScreenContentIsDisplayed() {
        composeTestRule.setContent {
            VocalizeTheme {
                RecorderContent(
                    uiState = RecorderUiStateFixture.default(),
                    onMainButtonClick = {},
                    onStopButtonClick = {},
                )
            }
        }

        composeTestRule.onNodeWithTag(RECORDER_MAIN_BUTTON_TEST_TAG).assertIsDisplayed()
    }

    @Test
    fun verifyStopButtonIsHiddenWhenIdle() {
        composeTestRule.setContent {
            VocalizeTheme {
                RecorderContent(
                    uiState = RecorderUiStateFixture.default(),
                    onMainButtonClick = {},
                    onStopButtonClick = {},
                )
            }
        }

        composeTestRule.onNodeWithTag(RECORDER_STOP_BUTTON_TEST_TAG).assertDoesNotExist()
    }

    @Test
    fun verifyRecordingStateContentIsDisplayed() {
        composeTestRule.setContent {
            VocalizeTheme {
                RecorderContent(
                    uiState =
                        RecorderUiStateFixture.default().copy(
                            state = RecorderState.Recording,
                            durationMillis = 15000L,
                            audioWaveform = listOf(0.2f, 0.5f, 0.8f),
                        ),
                    onMainButtonClick = {},
                    onStopButtonClick = {},
                )
            }
        }

        composeTestRule.onNodeWithTag(RECORDER_MAIN_BUTTON_TEST_TAG).assertIsDisplayed()
        composeTestRule.onNodeWithTag(RECORDER_STOP_BUTTON_TEST_TAG).assertIsDisplayed()
        composeTestRule.onNodeWithText(context.getString(R.string.recorder_state_recording)).assertIsDisplayed()
        composeTestRule.onNodeWithText("00:15").assertIsDisplayed()
    }

    @Test
    fun verifyPausedStateContentIsDisplayed() {
        composeTestRule.setContent {
            VocalizeTheme {
                RecorderContent(
                    uiState =
                        RecorderUiStateFixture.default().copy(
                            state = RecorderState.Paused,
                            durationMillis = 65000L,
                            audioWaveform = listOf(0.1f, 0.4f),
                        ),
                    onMainButtonClick = {},
                    onStopButtonClick = {},
                )
            }
        }

        composeTestRule.onNodeWithTag(RECORDER_MAIN_BUTTON_TEST_TAG).assertIsDisplayed()
        composeTestRule.onNodeWithTag(RECORDER_STOP_BUTTON_TEST_TAG).assertIsDisplayed()
        composeTestRule.onNodeWithText(context.getString(R.string.recorder_state_paused)).assertIsDisplayed()
        composeTestRule.onNodeWithText("01:05").assertIsDisplayed()
    }

    @Test
    fun clickingMainButton_triggersCallback() {
        var callbackCalled = false

        composeTestRule.setContent {
            VocalizeTheme {
                RecorderContent(
                    uiState = RecorderUiStateFixture.default(),
                    onMainButtonClick = { callbackCalled = true },
                    onStopButtonClick = {},
                )
            }
        }

        composeTestRule.onNodeWithTag(RECORDER_MAIN_BUTTON_TEST_TAG).performClick()

        assertTrue("Expected onMainButtonClick callback to be invoked", callbackCalled)
    }

    @Test
    fun clickingStopButton_triggersCallback() {
        var callbackCalled = false

        composeTestRule.setContent {
            VocalizeTheme {
                RecorderContent(
                    uiState = RecorderUiStateFixture.default().copy(state = RecorderState.Recording),
                    onMainButtonClick = {},
                    onStopButtonClick = { callbackCalled = true },
                )
            }
        }

        composeTestRule.onNodeWithTag(RECORDER_STOP_BUTTON_TEST_TAG).performClick()

        assertTrue("Expected onStopButtonClick callback to be invoked", callbackCalled)
    }
}
