package io.github.vexato.sample

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test

class OrbitTest {
    @get:Rule val app = createAndroidComposeRule<MainActivity>()

    @Test
    fun demoSurvivesRecreationAndSignsOut() {
        app.onNodeWithText("Start demo").performScrollTo().performClick()
        app.onNode(hasSetTextAction()).performScrollTo().performTextInput("Orbit")
        app.activityRule.scenario.recreate()
        app.onNode(hasSetTextAction() and hasText("Orbit")).assertExists()
        app.onNodeWithText("Send").performScrollTo().performClick()
        app.waitUntil(5000) {
            app.onAllNodesWithText("Offline echo · Orbit").fetchSemanticsNodes().isNotEmpty()
        }
        app.onNodeWithText("Sign out").performScrollTo().performClick()
        app.onNodeWithText("Start demo").assertExists()
    }

    @Test
    fun decliningExperimentalModeKeepsDemo() {
        app.onNodeWithText("Experimental").performClick()
        app.onNodeWithText("Cancel").performClick()
        app.onNodeWithText("Start demo").assertExists()
    }
}
