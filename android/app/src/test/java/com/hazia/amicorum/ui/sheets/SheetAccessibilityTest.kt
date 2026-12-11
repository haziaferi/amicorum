package com.hazia.amicorum.ui.sheets

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertLeftPositionInRootIsEqualTo
import androidx.compose.ui.test.assertTopPositionInRootIsEqualTo
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.hazia.amicorum.ui.WordSafeRow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** SPEC §7 "Dialogs and focus", "Keyboard operability" and font scale, as the TalkBack walk heard them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SheetAccessibilityTest {
    @get:Rule val compose = createComposeRule()

    private fun role(r: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, r)

    // ── a sheet names itself as it opens ──

    @Test fun aSheetFocusesItsTitleNotAControl() {
        TestEnv()
        compose.setThemed {
            AppSheet("Theme", onDismiss = {}) { close -> InlineTextButton("Not now") { close() } }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Theme").assertIsFocused()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithText("Not now").assertIsNotFocused()
    }

    // Material's handle was a "Drag handle" stop, and where TalkBack started some sheets; the
    // sheet's own is drawn only, and the sheet is ordered before its scrim.
    @Test fun theHandleIsNotATalkBackStopAndTheSheetComesBeforeTheScrim() {
        TestEnv()
        compose.setThemed { AppSheet("Theme", onDismiss = {}) { Text("Body") } }
        compose.onAllNodes(hasContentDescription("Drag handle"), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.TraversalIndex, -1f), useUnmergedTree = true)
            .assertCountEquals(1)
    }

    @Test fun aNewTitleIsFocusedAgain() {
        TestEnv()
        var title by mutableStateOf("Welcome")
        compose.setThemed { AppSheet(title, onDismiss = {}) { Text("Body") } }
        compose.onNodeWithText("Welcome").assertIsFocused()
        compose.runOnIdle { title = "Pick a folder" }
        compose.waitForIdle()
        compose.onNodeWithText("Pick a folder").assertIsFocused()
    }

    @Test fun aPromptFocusesItsFieldNotItsTitle() {
        TestEnv()
        lateinit var ask: AskState
        compose.setThemed {
            ask = rememberAskState()
            val scope = rememberCoroutineScope()
            androidx.compose.runtime.LaunchedEffect(Unit) { scope.launch { ask.prompt("New tag", confirmLabel = "Add") } }
            AskHost(ask)
        }
        compose.waitForIdle()
        compose.onNodeWithTag("ask-input").assertIsFocused()
        // Not made focusable at all, so nothing can take focus from the field.
        compose.onNodeWithText("New tag").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Focused))
    }

    // ── pick-one chips are radio buttons ──

    @Test fun pickOneChipsAreRadioButtonsAndTheRestCheckboxes() {
        compose.setThemed {
            Column {
                ChoiceChip("Call", selected = true, onClick = {}, pickOne = true)
                ChoiceChip("Family", selected = false, onClick = {})
            }
        }
        compose.onNodeWithText("Call").assert(role(Role.RadioButton))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        compose.onNodeWithText("Family").assert(role(Role.Checkbox))
    }

    // ── a date button is read once ──

    @Test fun aDateFieldSaysItsLabelAndDateOnce() {
        compose.setThemed { DateField("", {}, "Birthday") }
        compose.onNodeWithTag("date-field")
            .assertContentDescriptionEquals("Birthday, Pick a date")
            .assert(SemanticsMatcher("no second reading of the date") { SemanticsProperties.Text !in it.config })
    }

    // SPEC §7: no text container has a fixed height. At 1.78 a fixed 40 dp date field cut its date in half.
    @Test fun aDateFieldGrowsWithLargeText() {
        var scale by mutableStateOf(1f)
        compose.setThemed {
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, scale),
            ) { DateField("2026-11-21", {}, "When", Modifier.width(320.dp)) }
        }
        fun height() = compose.onNodeWithTag("date-field").fetchSemanticsNode().boundsInRoot.height / compose.density.density
        val normal = height()
        scale = 1.78f
        compose.waitForIdle()
        val large = height()
        assertTrue("at least its 40 dp tier at 1.0: $normal", normal >= 39.5f)
        assertTrue("taller at 1.78 than at 1.0: $large vs $normal", large > normal + 1f)
    }

    // ── larger text stacks a row rather than breaking a word ──

    private fun row(longest: Int) = compose.setThemed {
        WordSafeRow(listOf(2f, 1f), 10.dp, Modifier.width(310.dp)) {
            Box(Modifier.size(120.dp, 20.dp).testTag("a"))
            Box(Modifier.size(longest.dp, 20.dp).testTag("b"))
        }
    }

    @Test fun itemsThatFitSitSideBySideByWeight() {
        row(longest = 90) // shares: 200 and 100
        compose.onNodeWithTag("a").assertLeftPositionInRootIsEqualTo(0.dp)
        compose.onNodeWithTag("b").assertLeftPositionInRootIsEqualTo(210.dp).assertTopPositionInRootIsEqualTo(0.dp)
    }

    @Test fun anItemWiderThanItsShareStacksTheRow() {
        row(longest = 110)
        compose.onNodeWithTag("b").assertLeftPositionInRootIsEqualTo(0.dp)
        val a = compose.onNodeWithTag("a").fetchSemanticsNode().boundsInRoot
        val b = compose.onNodeWithTag("b").fetchSemanticsNode().boundsInRoot
        assertEquals(a.bottom + with(compose.density) { 10.dp.toPx() }, b.top, 0.5f)
    }
}
