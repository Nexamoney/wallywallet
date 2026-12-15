package ui

import info.bitcoinunlimited.www.wally.ui.*
import kotlin.test.*

/** Wally brought forward by a notification: going back from its first screen returns to the app that was in front (ScreenNav.setReturnToPriorApp) */
class ReturnToPriorAppTest
{
    @Test
    fun goingBackFromTheFirstScreenReturnsToThePriorApp()
    {
        val nav = ScreenNav()
        nav.reset(ScreenId.Home)
        // A request arrived while Wally was behind another app: its screen was opened over the main screen
        nav.go(ScreenId.Settings)
        assertFalse(nav.returnsToPriorApp())

        // Then its notification brought Wally forward
        val left = mutableListOf<ScreenNav.Direction>()
        nav.setReturnToPriorApp { left.add(it) }
        assertTrue(nav.returnsToPriorApp(), "the main screen shows a back button")

        // Back from the request's screen: to the main screen, still in Wally
        nav.back()
        assertEquals(ScreenId.Home, nav.currentScreen.value)
        assertTrue(left.isEmpty())
        // Back from the main screen: to the prior app (once), and Wally is left on its main screen
        nav.back()
        assertEquals(listOf(ScreenNav.Direction.LEAVING), left)
        assertEquals(ScreenId.Home, nav.currentScreen.value)
        assertFalse(nav.returnsToPriorApp(), "it is used up: back from the main screen no longer leaves")
    }

    @Test
    fun anotherNotificationReplacesTheReturn()
    {
        val nav = ScreenNav()
        nav.reset(ScreenId.Home)
        val calls = mutableListOf<String>()
        nav.setReturnToPriorApp { calls.add("first") }
        nav.setReturnToPriorApp { calls.add("second") }
        assertEquals(1, nav.path.count { it.id == ScreenId.None })
        nav.back()
        assertEquals(listOf("second"), calls)
    }

    /** An app's request while Wally runs (ComposeActivity.handleIntent, not cold): the None goes over the current screen */
    @Test
    fun cancellingARequestSentWhileRunningReturnsAndKeepsTheScreen()
    {
        val nav = ScreenNav()
        nav.reset(ScreenId.Home)
        nav.go(ScreenId.Settings)
        val left = mutableListOf<ScreenNav.Direction>()
        nav.go(ScreenId.None)
        nav.onDepart { if (it == ScreenNav.Direction.LEAVING) left.add(it) }
        nav.go(ScreenId.Identity)  // the request's screen
        nav.back()  // cancel
        assertEquals(1, left.size, "back to the app that sent it")
        assertEquals(ScreenId.Settings, nav.currentScreen.value, "Wally is left where the user was")
        assertFalse(nav.returnsToPriorApp())
    }

    /** A request that launched Wally: the None is the first screen */
    @Test
    fun cancellingARequestThatLaunchedWallyReturns()
    {
        val nav = ScreenNav()
        val left = mutableListOf<ScreenNav.Direction>()
        nav.reset(ScreenId.None)
        nav.onDepart { if (it == ScreenNav.Direction.LEAVING) left.add(it) }
        nav.go(ScreenId.Identity)
        nav.back()
        assertEquals(1, left.size)
    }

    /** A finished request's None is forgotten, so going back later does not run its cancel (to an app long gone) */
    @Test
    fun aFinishedRequestLeavesNoWayBack()
    {
        val nav = ScreenNav()
        nav.reset(ScreenId.Home)
        val left = mutableListOf<ScreenNav.Direction>()
        nav.go(ScreenId.None)
        nav.onDepart { if (it == ScreenNav.Direction.LEAVING) left.add(it) }
        nav.go(ScreenId.Identity)
        nav.forgetPriorApp()  // what ComposeActivity's finishRequest does
        nav.reset(ScreenId.Home)
        nav.back()
        nav.back()
        assertTrue(left.isEmpty())
        assertFalse(nav.returnsToPriorApp())
    }

    /** A request (a screen shown with a notification) whose notification brought Wally forward: done with it (accept, reject or back), Wally
     * goes straight back to that app, not to its own screen beneath the request */
    @Test
    fun doneWithTheRequestThatBroughtWallyForwardReturnsToThePriorApp()
    {
        val nav = ScreenNav()
        nav.reset(ScreenId.Home)
        nav.go(ScreenId.SendToPerm)  // the request arrived while Wally was behind another app
        val left = mutableListOf<ScreenNav.Direction>()
        nav.setReturnToPriorApp { left.add(it) }  // its notification brought Wally forward
        nav.back()  // accepted (or rejected)
        assertEquals(listOf(ScreenNav.Direction.LEAVING), left, "straight back to the prior app")
        assertEquals(ScreenId.Home, nav.currentScreen.value, "Wally is left on its main screen")
        assertFalse(nav.returnsToPriorApp())
    }

    /** Only for the request that brought Wally forward: one that comes later, while the user is in Wally, leaves them in Wally */
    @Test
    fun aLaterRequestLeavesTheUserInWally()
    {
        val nav = ScreenNav()
        nav.reset(ScreenId.Home)
        val left = mutableListOf<ScreenNav.Direction>()
        nav.setReturnToPriorApp { left.add(it) }  // brought forward (to the main screen, not for a request)
        nav.go(ScreenId.SendToPerm)  // a request while the user is in Wally
        nav.back()
        assertTrue(left.isEmpty())
        assertEquals(ScreenId.Home, nav.currentScreen.value)
    }
}
