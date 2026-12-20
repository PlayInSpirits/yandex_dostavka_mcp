package ru.playinspirits.yandexedamcp

import android.view.View
import android.webkit.WebView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isClickable
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivityInstrumentedTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(MainActivity::class.java)

    @Test
    fun chatUiSettingsDialogPersistenceAndHiddenWebViewAreValid() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        assertTrue("UiDevice must be initialized", device.displayWidth > 0)

        // 1. All interactive chat elements are visible and clickable
        onView(withId(R.id.recyclerChat)).check(matches(isDisplayed()))
        onView(withId(R.id.editMessage)).check(matches(isDisplayed()))
        onView(withId(R.id.btnMic)).check(matches(isDisplayed())).check(matches(isClickable()))
        onView(withId(R.id.btnSend)).check(matches(isDisplayed())).check(matches(isClickable()))
        onView(withId(R.id.btnSettings)).check(matches(isDisplayed())).check(matches(isClickable()))

        // 2. Verify hidden WebView has valid layout dimensions AND is INVISIBLE (cannot intercept touches),
        //    and top bar has system status bar inset padding on Android 15 Edge-to-Edge.
        activityRule.scenario.onActivity { activity ->
            val wv = activity.findViewById<WebView>(R.id.webView)
            val webOverlay = activity.findViewById<View>(R.id.webOverlayPanel)
            val mainPanel = activity.findViewById<View>(R.id.mainPanel)
            assertTrue("WebView width must be > 0 even when hidden", wv.width > 0)
            assertTrue("WebView height must be > 0 even when hidden", wv.height > 0)
            assertEquals("webOverlayPanel must be INVISIBLE by default", View.INVISIBLE, webOverlay.visibility)
            assertTrue("MainPanel must apply top system inset padding", mainPanel.paddingTop > 0)
        }

        // 3. Typing into composer works
        onView(withId(R.id.editMessage)).perform(typeText("Test"), closeSoftKeyboard())

        // 4. Tap Settings button -> dialog actually opens -> enter URL & token -> test connection -> save
        val testUrl = "http://10.0.2.2:8765"
        val testToken = "test_bearer_token_0123456789abcdef"

        onView(withId(R.id.btnSettings)).perform(click())
        onView(withId(R.id.editGatewayUrl)).inRoot(isDialog()).check(matches(isDisplayed()))
            .perform(replaceText(testUrl), closeSoftKeyboard())
        onView(withId(R.id.editGatewayToken)).inRoot(isDialog()).check(matches(isDisplayed()))
            .perform(replaceText(testToken), closeSoftKeyboard())
        onView(withId(R.id.btnDialogTestConnection)).inRoot(isDialog()).check(matches(isDisplayed()))
            .perform(click())
        onView(withId(R.id.txtDialogConnectionStatus)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText("Сохранить")).inRoot(isDialog()).perform(click())

        // 5. Reopen Settings -> verify saved URL & token persisted
        onView(withId(R.id.btnSettings)).perform(click())
        onView(withId(R.id.editGatewayUrl)).inRoot(isDialog()).check(matches(withText(testUrl)))
        onView(withId(R.id.editGatewayToken)).inRoot(isDialog()).check(matches(withText(testToken)))
        onView(withText("Отмена")).inRoot(isDialog()).perform(click())
    }
}
