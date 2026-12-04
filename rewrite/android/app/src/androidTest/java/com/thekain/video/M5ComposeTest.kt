@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.thekain.video

import android.content.Context
import android.os.Build
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.thekain.video.domain.TransferState
import com.thekain.video.presentation.*
import com.thekain.video.source.AnalysisError
import java.io.File
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.rules.RuleChain
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M5ComposeTest {
    val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(compose)
        .around(UiWindowFailureRule { compose.activity })
    private lateinit var state: MutableState<ScreenState>
    private var parent = Page.HOME
    private var pasted = 0
    private var submitted = 0
    private fun start(initial: ScreenState = ScreenState(), fontScale: Float? = null,
                      remove: (String, Boolean) -> Unit = { _, _ -> }, snackbar: SnackbarHostState = SnackbarHostState()) {
        state = mutableStateOf(initial)
        compose.setContent {
            val systemDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(systemDensity.density, fontScale ?: systemDensity.fontScale)) {
            TheKaiNTheme(state.value.settings) {
                MainScreen(state.value, UiActions(
                    edit = { state.value = state.value.copy(home = HomeState(draft = it)) },
                    cancelAnalysis = { state.value = state.value.copy(home = HomeState(draft = state.value.home.draft)) },
                    paste = { pasted++; state.value = state.value.copy(home = HomeState(draft = "https://owned.example/owned.mp4")) },
                    navigate = { page -> if (page == Page.SETTINGS) parent = state.value.page; state.value = state.value.copy(page = page) },
                    back = { state.value = state.value.copy(page = if (state.value.page == Page.SETTINGS) parent else Page.HOME) },
                    select = { state.value = state.value.copy(home = state.value.home.copy(selected = it)) },
                    download = { if (!state.value.home.enqueuePending) { submitted++; state.value = state.value.copy(home = state.value.home.copy(enqueuePending = true)) } },
                    removeCompleted = remove,
                    theme = { state.value = state.value.copy(settings = state.value.settings.copy(theme = it)) },
                    language = { state.value = state.value.copy(settings = state.value.settings.copy(language = it)) }), snackbar)
            }
            }
        }
        compose.waitForIdle()
        UiWindowEvidence.await(compose.activity, "compose-start")
    }

    @Test fun explicitPasteClearAndAccessibleActions() {
        start()
        compose.onNodeWithTag("analyze_button").assertIsNotEnabled()
        assertEquals(0, pasted)
        compose.onNodeWithTag("paste_button").performClick()
        assertEquals(1, pasted)
        compose.onNodeWithTag("source_input").assertTextContains("https://owned.example/owned.mp4")
        compose.onNodeWithTag("analyze_button").assertIsEnabled().assertHeightIsAtLeast(androidx.compose.ui.unit.Dp(48f))
        compose.onNodeWithTag("clear_button").performClick()
        compose.onNodeWithTag("analyze_button").assertIsNotEnabled()
        compose.onNodeWithTag("clear_button").assertDoesNotExist()
        compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().forEach { node ->
            val density = compose.activity.resources.displayMetrics.density
            assertTrue("Touch target is shorter than 48dp: ${node.config}", node.boundsInRoot.height / density >= 47.5f)
        }
    }

    @Test fun navigationAndBackReturnToParent() {
        start()
        compose.onNodeWithTag("nav_downloads").performClick()
        compose.onNodeWithTag("task_search").assertIsDisplayed()
        compose.onNodeWithTag("settings_button").performClick()
        UiWindowEvidence.await(compose.activity, "espresso-back-settings")
        Espresso.pressBack()
        compose.onNodeWithTag("task_search").assertIsDisplayed()
        compose.onNodeWithTag("nav_library").performClick()
        compose.onNodeWithTag("library_list").assertIsDisplayed()
        UiWindowEvidence.await(compose.activity, "espresso-back-library")
        Espresso.pressBack()
        compose.onNodeWithTag("source_input").assertIsDisplayed()
    }

    @Test fun actualFormatChoicesAndUnsupportedPauseControls() {
        val snackbar = SnackbarHostState()
        start(ScreenState(home = UiFixtures.ready), snackbar = snackbar)
        val feedback = compose.activity.localized("ru").getString(R.string.accepted)
        compose.runOnIdle {
            compose.activity.lifecycleScope.launch { snackbar.showSnackbar(feedback, duration = SnackbarDuration.Indefinite) }
        }
        compose.onNodeWithText(feedback).assertIsDisplayed()
        val snackbarBounds = compose.onNodeWithTag("app_snackbar").fetchSemanticsNode().boundsInRoot
        val contentBounds = compose.onNodeWithTag("home_content").fetchSemanticsNode().boundsInRoot
        assertTrue("Queue feedback covers the home content", contentBounds.bottom <= snackbarBounds.top)
        compose.onNodeWithTag("format_selector").performScrollTo().performClick()
        compose.onNodeWithTag("variant_webm").performClick()
        compose.runOnIdle { assertEquals("webm", state.value.home.selected) }
        val download = compose.onNodeWithTag("download_button").assertIsDisplayed().assertIsEnabled()
        assertTrue("Queue feedback covers the download action", snackbarBounds.bottom <= download.fetchSemanticsNode().boundsInRoot.top)
        download.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(1, submitted)
            snackbar.currentSnackbarData?.dismiss()
        }
        compose.runOnIdle { state.value = state.value.copy(page = Page.DOWNLOADS, tasks = listOf(UiFixtures.task("owned", TransferState.DOWNLOADING))) }
        compose.onNodeWithTag("pause_owned").assertDoesNotExist()
        compose.onNodeWithTag("cancel_owned").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(tasks = listOf(UiFixtures.task("owned", TransferState.DOWNLOADING).copy(resumable = true))) }
        compose.onNodeWithTag("pause_owned").assertIsDisplayed()
    }

    @Test fun completedDownloadHasTwoExplicitRemovalChoicesAndCancelIsSafe() {
        val calls = mutableListOf<Pair<String, Boolean>>()
        val done = UiFixtures.task("done", TransferState.COMPLETED).copy(name = "owned.mp4")
        start(ScreenState(tasks = listOf(done), page = Page.LIBRARY),
            remove = { id, withFile -> calls += id to withFile })
        compose.onNodeWithTag("remove_done").performClick()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val evidence = java.io.File(context.filesDir, "removal-evidence").apply { mkdirs() }
        assertTrue(device.takeScreenshot(java.io.File(evidence, "library-confirmation.png")))
        compose.onNodeWithTag("remove_cancel_done").performClick()
        assertTrue(calls.isEmpty())
        compose.onNodeWithTag("remove_done").performClick()
        compose.onNodeWithTag("remove_record_done").performClick()
        compose.runOnIdle { assertEquals(listOf("done" to false), calls) }
        compose.onNodeWithTag("remove_done").performClick()
        compose.onNodeWithTag("remove_file_done").performClick()
        compose.runOnIdle { assertEquals(listOf("done" to false, "done" to true), calls) }
    }

    @Test fun downloadsShowBothChoicesAndPendingRemovalDisablesOpenAndRepeat() {
        val done = UiFixtures.task("pending", TransferState.COMPLETED)
        start(ScreenState(tasks = listOf(done), page = Page.DOWNLOADS))
        compose.onNodeWithTag("remove_pending").performClick()
        compose.onNodeWithTag("remove_record_pending").assertIsDisplayed()
        compose.onNodeWithTag("remove_file_pending").assertIsDisplayed()
        compose.onNodeWithTag("remove_cancel_pending").performClick()
        compose.runOnIdle { state.value = state.value.copy(removing = setOf(done.id)) }
        compose.onNodeWithTag("remove_pending").assertIsNotEnabled()
        compose.onNodeWithTag("open_pending").assertIsNotEnabled()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val evidence = java.io.File(context.filesDir, "removal-evidence").apply { mkdirs() }
        assertTrue(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).takeScreenshot(java.io.File(evidence, "downloads-pending.png")))
    }

    @Test fun libraryExcludesUnverifiedTasksAndFiltersAreFunctional() {
        val done = UiFixtures.task("done", TransferState.COMPLETED).copy(name = "verified.mp4")
        val failed = UiFixtures.task("bad", TransferState.FAILED).copy(name = "not-verified.mp4")
        start(ScreenState(tasks = listOf(done, failed), page = Page.LIBRARY))
        compose.onNodeWithTag("task_done").assertIsDisplayed()
        compose.onNodeWithTag("task_bad").assertDoesNotExist()
        compose.onNodeWithTag("nav_downloads").performClick()
        compose.onNodeWithTag("filter_3").performScrollTo().performClick()
        compose.onNodeWithTag("task_done").assertDoesNotExist()
        compose.onNodeWithTag("task_bad").assertIsDisplayed()
    }

    @Test fun languageSwitchAndPreferencesSurviveNewSettingsInstance() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = UiPreferences(context)
        val old = prefs.state.value
        try {
            prefs.theme(ThemeMode.DARK); prefs.language("en")
            assertEquals(UiSettings(ThemeMode.DARK, "en"), UiPreferences(context).state.value)
            start(ScreenState(page = Page.SETTINGS))
            compose.onNodeWithTag("locale_en").performClick()
            compose.onNodeWithText("Appearance").assertIsDisplayed()
            compose.onNodeWithTag("theme_dark").performClick()
            compose.runOnIdle { assertEquals(ThemeMode.DARK, state.value.settings.theme) }
        } finally { prefs.theme(old.theme); prefs.language(old.language) }
    }

    @Test fun keyboardDoesNotCoverPrimaryActionAndCtrlEnterSubmitsOnce() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        start(ScreenState(home = UiFixtures.ready))
        compose.onNodeWithTag("source_input").performClick()
        compose.waitUntil(10_000) {
            (ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0) > 0
        }
        compose.onNodeWithTag("download_button").assertIsDisplayed()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        UiWindowEvidence.await(compose.activity, "keyboard-cta-bounds")
        val cta = device.wait(Until.findObject(By.res("download_button")), 5000)!!.visibleBounds
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val ime = ViewCompat.getRootWindowInsets(view)!!.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val fullBottom = if (Build.VERSION.SDK_INT >= 30) compose.activity.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds.bottom else device.displayHeight
            assertTrue("Keyboard was not displayed", ime > 0)
            assertTrue("CTA overlapped the keyboard", cta.bottom <= fullBottom - ime + 1)
        }
        compose.onNodeWithTag("source_input").performKeyInput { keyDown(Key.CtrlLeft); pressKey(Key.Enter); keyUp(Key.CtrlLeft) }
        compose.runOnIdle { assertEquals(1, submitted) }
        compose.onNodeWithTag("download_button").assertIsNotEnabled()
    }


    @Test fun ctrlLReturnsHomeAndFocusesTheLinkField() {
        start(ScreenState(page = Page.DOWNLOADS))
        compose.onNodeWithTag("task_search").performClick()
        compose.onNodeWithTag("task_search").performKeyInput { keyDown(Key.CtrlLeft); pressKey(Key.L); keyUp(Key.CtrlLeft) }
        compose.onNodeWithTag("source_input").assertIsFocused()
    }

    @Test fun enlargedTextRetainsVisiblePrimaryAction() {
        start(ScreenState(home = UiFixtures.ready), fontScale = 1.3f)
        compose.onNodeWithTag("download_button").assertIsDisplayed()
        compose.onNodeWithText("TheKaiN Video").assertIsDisplayed()
    }

    @Test fun analysisTimeoutShowsActionableErrorAndOnlyAllowsReanalysis() {
        val draft = "https://owned.example/page"
        start(ScreenState(home = HomeState(draft = draft, phase = AnalysisPhase.ANALYZING)))
        val isApi29 = Build.VERSION.SDK_INT == 29
        val progressTag = if (isApi29) "analysis_progress_static" else "analysis_progress_animated"
        val otherProgressTag = if (isApi29) "analysis_progress_animated" else "analysis_progress_static"
        val progress = compose.onNodeWithTag(progressTag, useUnmergedTree = true)
        val analyzing = compose.onNodeWithText(compose.activity.localized("ru").getString(R.string.analyzing),
            useUnmergedTree = true)
        compose.onNodeWithTag("home_content", useUnmergedTree = true).performScrollToNode(hasTestTag(progressTag))
        progress.assertIsDisplayed().assert(SemanticsMatcher.expectValue(
            SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate))
        compose.onNodeWithTag(otherProgressTag, useUnmergedTree = true).assertDoesNotExist()
        analyzing.assertIsDisplayed().assert(hasAnyAncestor(SemanticsMatcher.expectValue(
            SemanticsProperties.LiveRegion, LiveRegionMode.Polite)))
        val cancel = compose.onNodeWithTag("cancel_analysis").assertIsDisplayed().assertIsEnabled()
        if (isApi29) {
            UiWindowEvidence.await(compose.activity, "home-analyzing-screenshot")
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val evidence = File(instrumentation.targetContext.filesDir, "analysis-progress-evidence")
            assertTrue(evidence.isDirectory || evidence.mkdirs())
            assertTrue(UiDevice.getInstance(instrumentation).takeScreenshot(File(evidence, "home-analyzing.png")))
        }
        cancel.performClick()
        compose.runOnIdle { assertEquals(HomeState(draft = draft), state.value.home) }
        progress.assertDoesNotExist()
        analyzing.assertDoesNotExist()
        cancel.assertDoesNotExist()
        compose.onNodeWithTag("analyze_button").assertIsEnabled()

        compose.runOnIdle {
            state.value = state.value.copy(home = HomeState(draft = draft, phase = AnalysisPhase.ERROR,
                analysisError = AnalysisError.TIMEOUT))
        }
        val text = compose.activity.localized("ru").getString(R.string.error_timeout)
        compose.onNodeWithText(text).assertIsDisplayed()
        compose.onNodeWithTag("download_button").assertDoesNotExist()
        compose.onNodeWithTag("analyze_button").assertIsEnabled()
    }
}
