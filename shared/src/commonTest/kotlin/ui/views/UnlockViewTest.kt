package ui.views

import hideKeyboard
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import info.bitcoinunlimited.www.wally.S
import info.bitcoinunlimited.www.wally.i18n
import info.bitcoinunlimited.www.wally.platform
import info.bitcoinunlimited.www.wally.ui.ScreenId
import info.bitcoinunlimited.www.wally.ui.TopBar
import info.bitcoinunlimited.www.wally.ui.nav
import info.bitcoinunlimited.www.wally.ui.views.UnlockTile
import info.bitcoinunlimited.www.wally.ui.views.UnlockViewModel
import info.bitcoinunlimited.www.wally.wallyApp
import kotlinx.coroutines.flow.MutableStateFlow
import org.nexa.threads.millisleep
import ui.WallyUiTestBase
import ui.waitForCatching
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UnlockViewTest:WallyUiTestBase()
{
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun unlockViewTest() = runComposeUiTest {
        val content = i18n(S.EnterPIN)
        val input = "1235"
        val unlock = UnlockViewModel(wallyApp!!.focusedAccount)
        setContent {
            UnlockTile(unlock)
        }
        unlock.unlockTileSize.value = 300

        waitForCatching { onNodeWithText(content).isDisplayed() }
        onNodeWithTag("EnterPIN").assertExists()
        onNodeWithTag("EnterPIN").performTextInput(input)
        onNodeWithTag("EnterPIN").assert(hasText(input))
        if (platform().hasDoneButton)
            onNodeWithTag("UnlockTileAccept").assertIsDisplayed()
        println("unlockViewTest complete")
        hideKeyboard()
    }

    /** Issue #393: the PIN request belongs to the screen that raised it, so backing out of that screen drops it. */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun unlockTileDismissedByBackTest() = runComposeUiTest {
        val unlock = UnlockViewModel(wallyApp!!.focusedAccount)
        setContent {
            UnlockTile(unlock)
        }
        runOnIdle { nav.switch(ScreenId.Home) }
        runOnIdle { nav.go(ScreenId.AccountDetails) }
        runOnIdle { unlock.triggerUnlockDialog(true) { println("Unlock attempted") } }

        // The tile stays up as long as we are on the screen that asked for the PIN
        waitForCatching(20000, { "PIN tile never appeared" }) {
            waitForIdle()
            unlock.unlockTileSize.value > 0
        }
        onNodeWithTag("EnterPIN", useUnmergedTree = true).assertExists()
        onNodeWithTag("EnterPIN", useUnmergedTree = true).performTextInput("12")

        runOnIdle { nav.back() }

        waitForCatching(20000, { "PIN tile survived the back button" }) {
            waitForIdle()
            unlock.unlockTileSize.value == 0
        }
        onNodeWithTag("EnterPIN", useUnmergedTree = true).assertDoesNotExist()
        assertEquals("", unlock.pin.value)
        assertNull(unlock.unlockThen)

        // Leave the navigation where the rest of the suite expects to find it
        runOnIdle { nav.switch(ScreenId.Home) }
        println("unlockTileDismissedByBackTest complete")
        hideKeyboard()
    }

    /** The key button in the title bar opens the PIN tile, and closes it if it is already open. */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun keyButtonTogglesUnlockTile() = runComposeUiTest {
        val unlock = UnlockViewModel(wallyApp!!.focusedAccount)
        setContent {
            Column {
                TopBar("", "", "", mutableStateOf(""), unlock)
                UnlockTile(unlock)
            }
        }
        // Some platforms have a native title bar, so no key button
        fun pressKey()
        {
            if (platform().hasNativeTitleBar) runOnIdle { unlock.toggleUnlockDialog() }
            else onNodeWithTag("GlobalLockIcon").performClick()
        }
        fun waitForSize(size: Int) = waitForCatching(20000, { "PIN tile size never became $size" }) {
            waitForIdle()
            unlock.unlockTileSize.value == size
        }

        pressKey()
        waitForSize(300)
        onNodeWithTag("EnterPIN", useUnmergedTree = true).performTextInput("12")

        pressKey()
        waitForSize(0)
        onNodeWithTag("EnterPIN", useUnmergedTree = true).assertDoesNotExist()
        assertEquals("", unlock.pin.value)
        assertNull(unlock.unlockThen)

        // and it opens again, even if pressed before it finished closing
        pressKey()
        waitForSize(300)
        pressKey()
        pressKey()
        waitForSize(300)

        pressKey()
        waitForSize(0)
        hideKeyboard()
    }

    /** If the unlock view open/close occurs while its closing/opening, then make sure the last one is the final state. */
    @Test
    fun theLastRequestWins()
    {
        val unlocks = List(40) { UnlockViewModel(MutableStateFlow(null)) }
        for ((i, u) in unlocks.withIndex())
        {
            u.triggerUnlockDialog(i % 2 == 0)
            u.triggerUnlockDialog(i % 2 != 0)
        }
        fun expected(i: Int) = if (i % 2 == 0) 0 else 300
        // How long the animations all take depends on how busy the machine is
        var waited = 0
        while (waited < 30000 && unlocks.withIndex().any { (i, u) -> u.unlockTileSize.value != expected(i) })
        {
            millisleep(100U)
            waited += 100
        }
        millisleep(1000U)  // a superseded animation must not change the size afterwards
        for ((i, u) in unlocks.withIndex()) assertEquals(expected(i), u.unlockTileSize.value, "tile $i")
    }
}
