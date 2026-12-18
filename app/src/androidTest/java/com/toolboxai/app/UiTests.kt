package com.toolboxai.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.toolboxai.app.engine.Value
import com.toolboxai.app.miniapp.Field
import com.toolboxai.app.ui.tools.FieldInput
import com.toolboxai.app.ui.theme.ToolboxTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FieldInputTest {
    @get:Rule val rule = createComposeRule()

    @Test fun textInputUpdatesValue() {
        var captured = ""
        rule.setContent {
            ToolboxTheme {
                var v by remember { mutableStateOf<Value>(Value.Text("")) }
                FieldInput(Field("name", "text", "Name"), v) { v = it; captured = it.asText() }
            }
        }
        rule.onNodeWithText("Name").performTextInput("Ada")
        rule.runOnIdle { assertEquals("Ada", captured) }
    }

    @Test fun switchToggles() {
        var captured: Value? = null
        rule.setContent { ToolboxTheme { var v by remember { mutableStateOf<Value>(Value.Bool(false)) }; FieldInput(Field("flag", "switch", "Enable"), v) { v = it; captured = it } } }
        rule.onNode(isToggleable()).performClick()
        rule.runOnIdle { assertEquals(Value.Bool(true), captured) }
    }
}

@RunWith(AndroidJUnit4::class)
class NavigationSmokeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun allSixSectionsOpen() {
        listOf("My Tools", "Files", "App Builder", "Discover", "Activity", "Assistant").forEach { label ->
            rule.onAllNodesWithText(label).onFirst().performClick()
            rule.waitForIdle()
        }
        rule.onAllNodesWithText("Describe what you need.").onFirst().assertExists()
    }

    @Test fun builtInCalculatorComputes() {
        rule.onAllNodesWithText("Discover").onFirst().performClick()
        rule.onNodeWithText("Search", substring = true).performTextInput("Calculator")
        rule.onAllNodesWithText("Calculator").onFirst().performClick()
        rule.onNodeWithText("Expression").performTextInput("(1+2)*3")
        rule.waitUntil(5_000) { rule.onAllNodesWithText("9").fetchSemanticsNodes().isNotEmpty() }
    }
}
