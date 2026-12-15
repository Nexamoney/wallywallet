package ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.*
import info.bitcoinunlimited.www.wally.ui.views.*
import org.nexa.libnexakotlin.ChainSelector
import org.nexa.libnexakotlin.sourceLoc
import org.nexa.threads.millisleep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

fun SemanticsNodeInteraction.multiplatformImeAction()
{
    // There is no IME action on iOS
    // TODO create a specific platform() "hasSoftKeyboardAction" parameter
    // TODO is there some other way to "ok" or "dismiss" the IME on iOS?
    if (platform().target == KotlinTarget.iOS) return
    else this.performImeAction()
}

class TestTimeoutException(what: String): Exception(what)
fun<T> waitFor(timeout: Int = 10000, lazyErrorMsg: (()->String)? = null, checkIt: ()->T?):T
{
    var count = timeout
    var ret:T? = checkIt()
    while(ret == null || ret as? Boolean == false)
    {
        millisleep(100U)
        count-=100
        if (count < 0 )
        {
            val msg = lazyErrorMsg?.invoke()
            if (msg != null) println(msg)
            throw TestTimeoutException("Timeout waiting for predicate: $msg")
        }
        ret = checkIt()
    }
    return ret

}
fun<Boolean> waitFor1(timeout: Int = 10000, lazyErrorMsg: (()->String)? = null, checkIt: () -> Boolean):Boolean
{
    var count = timeout
    var ret: Boolean? = checkIt()
    while (ret == null || ret as? Boolean == false)
    {
        millisleep(100U)
        count -= 100
        if (count < 0)
        {
            val msg = lazyErrorMsg?.invoke()
            if (msg != null) println(msg)
            throw TestTimeoutException("Timeout waiting for predicate: $msg")
        }
        ret = checkIt()
    }
    return ret
}
/** Wait for the predicate, retrying if any exception happens */
fun<T> waitForCatching(timeout: Int = 100000, lazyErrorMsg: (()->String)? = null, checkIt: ()->T?):T
{
    var count = timeout
    var ret:T? = try { checkIt() } catch(_:Throwable) { null }
    while(ret == null || ret as? Boolean == false)
    {
        millisleep(100U)
        count-=100
        if (count < 0 )
        {
            val msg = lazyErrorMsg?.invoke()
            if (msg != null) println(msg)
            throw TestTimeoutException("Timeout waiting for predicate: $msg")
        }
        try
        {
            ret = checkIt()
        }
        catch(_:Throwable)
        {}
    }
    return ret
}


@OptIn(ExperimentalTestApi::class)
class HomeScreenTest: WallyUiTestBase()
{
    init
    {
        setupTestEnv()
    }
    @Test
    fun homeScreenTest() = runComposeUiTest {
        val viewModelStoreOwner = object : ViewModelStoreOwner
        {
            override val viewModelStore: ViewModelStore = ViewModelStore()
        }

        val cs = ChainSelector.NEXA
        val account = wallyApp!!.newAccount("nexaTest", 0U, "", cs)!!
        try
        {

        // Set selected account to populate the UI
        setSelectedAccount(account)
        assignAccountsGuiSlots()

        val assetViewModel = AssetViewModel()
        val balanceViewModel = BalanceViewModelImpl(account)
        val accountUiDataViewModel = AccountUiDataViewModel()
        val apvm = AccountPill(wallyApp!!.focusedAccount)
        val unlock = UnlockViewModel(wallyApp!!.focusedAccount)

        setContent {
            CompositionLocalProvider(
              LocalViewModelStoreOwner provides viewModelStoreOwner
            ) {
                HomeScreen(false, apvm, assetViewModel, accountUiDataViewModel, unlock = unlock)
            }
        }
        settle()
        balanceViewModel.setAccount(account)
        settle()

        // Verify that the account name is displayed in the account carousel
        val accountName = account.name
        onNodeWithTag("AccountPillAccountName").assertTextEquals(accountName)
        settle()
        // The carousel row's data is filled in on Dispatchers.Default, which settle() does not wait for
        waitForCatching(30000, { "nexaTest not shown in the carousel" }) {
            onNode(hasTestTag("CarouselAccountName") and hasText("nexaTest"), useUnmergedTree = true).assertTextEquals("nexaTest")
        }
        val expectedCurrencyCode = account.uiData().currencyCode
        onNodeWithTag("AccountPillCurrencyCode").assertTextEquals(expectedCurrencyCode)

        waitUntil(timeoutMillis = 5_000L) { account.balanceState.value != null }
        val expectedBalance = account.format(account.balanceState.value!!)
        onNodeWithTag("AccountPillBalance").assertTextEquals(expectedBalance)

        // Verify the fiat currency code and balance (if applicable)
        val expectedFiatBalance = balanceViewModel.fiatBalance()
        if (expectedFiatBalance.isNotEmpty())
        {
            onNodeWithTag("AccountPillFiatBalance").assertTextEquals(expectedFiatBalance)
        }
        // TODO: Click tabrowitem and verify
        }
        finally
        {
            wallyApp!!.deleteAccount(account)
        }
    }

    /** A one-shot [requestedHomeTab] (set when leaving the TimeLock screens) opens home on that tab, then clears. */
    @Test
    fun requestedHomeTabOpensContractsTab()
    {
        val account = wallyApp!!.newAccount("nexaTabTest", 0U, "", ChainSelector.NEXA)!!
        try
        {
            runComposeUiTest {
                val viewModelStoreOwner = object : ViewModelStoreOwner
                {
                    override val viewModelStore: ViewModelStore = ViewModelStore()
                }
                setSelectedAccount(account)
                assignAccountsGuiSlots()
                val assetViewModel = AssetViewModel()
                val accountUiDataViewModel = AccountUiDataViewModel()
                val apvm = AccountPill(wallyApp!!.focusedAccount)
                val unlock = UnlockViewModel(wallyApp!!.focusedAccount)

                requestedHomeTab = 2
                setContent {
                    CompositionLocalProvider(
                      LocalViewModelStoreOwner provides viewModelStoreOwner
                    ) {
                        HomeScreen(false, apvm, assetViewModel, accountUiDataViewModel, unlock = unlock)
                    }
                }
                settle()
                // The pager landed on the contracts tab (its Time Lock Vaults card shows) and the request is consumed.
                onNodeWithText(i18n(S.tlvTitle)).assertIsDisplayed()
                assertEquals(null, requestedHomeTab)
            }
        }
        finally
        {
            wallyApp!!.deleteAccount(account)
        }
    }

    @Test
    fun testMultipleAccountsInCarouselAndAccountPill()
    {

        val cs = ChainSelector.NEXA
        // Create two accounts
        val account1 = try
        {
            wallyApp!!.newAccount("nexaTest1", 0U, "", cs)!!
        }
        catch (e: Exception)
        {
            println(sourceLoc() + ": ERROR creating nexaTest1: $e")
            throw e
        }

        val account2 = try
        {
            wallyApp!!.newAccount("nexaTest2", 0U, "", cs)!!
        }
        catch (e: Exception)
        {
            println(sourceLoc() + ": ERROR creating nexaTest2: $e")
            wallyApp!!.deleteAccount(account1)
            throw e
        }

        try
        {
        runComposeUiTest {
            val viewModelStoreOwner = object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = ViewModelStore()
            }

            /*
                Set the first account as selected initially
             */
            setSelectedAccount(account1)
            assignAccountsGuiSlots()
            val assetViewModel = AssetViewModel()
            val accountUiDataViewModel = AccountUiDataViewModel()
            val apvm = AccountPill(wallyApp!!.focusedAccount)
            val unlock = UnlockViewModel(wallyApp!!.focusedAccount)

            setContent {
                CompositionLocalProvider(
                  LocalViewModelStoreOwner provides viewModelStoreOwner
                ) {
                    HomeScreen(
                      isShowingRecoveryWarning = false,
                      apvm,
                      assetViewModel = assetViewModel,
                      accountUiDataViewModel = accountUiDataViewModel,
                      unlock = unlock
                    )
                }
            }
            settle()

            // Verify that both accounts are visible in the carousel. AccountListView fills in each row's data on
            // Dispatchers.Default, which settle() does not wait for, and a new account's wallet may hold its locks
            // while it connects, so give the rows time to appear.
            waitForCatching(30000, { "nexaTest1 not shown in the carousel" }) {
                onNode(hasTestTag("CarouselAccountName") and hasText("nexaTest1"), useUnmergedTree = true).assertTextEquals("nexaTest1")
            }
            waitUntil(timeoutMillis = 5_000L) { account1.balanceState.value != null }
            val expectedBalance1 = account1.format(account1.balanceState.value!!)
            waitForCatching(30000, { "nexaTest1 balance not shown in the carousel" }) {
                onNode(hasTestTag("AccountCarouselBalance_nexaTest1"), useUnmergedTree = true).assertTextEquals(expectedBalance1)
            }
            waitForCatching(30000, { "nexaTest2 not shown in the carousel" }) {
                onNode(hasTestTag("CarouselAccountName") and hasText("nexaTest2"), useUnmergedTree = true).assertTextEquals("nexaTest2")
            }
            waitUntil(timeoutMillis = 5_000L) { account2.balanceState.value != null }
            val expectedBalance2 = account2.format(account2.balanceState.value!!)
            waitForCatching(30000, { "nexaTest2 balance not shown in the carousel" }) {
                onNode(hasTestTag("AccountCarouselBalance_nexaTest2"), useUnmergedTree = true).assertTextEquals(expectedBalance2)
            }

            // Click on the second account in the carousel
            onNode(hasTestTag("CarouselAccountName") and hasText("nexaTest2"), useUnmergedTree = true).performClick()
            settle()

            // Verify that the second account's name is displayed in the account pill
            onNodeWithTag("AccountPillAccountName").assertTextEquals("nexaTest2")
            onNodeWithTag("AccountPillBalance").assertTextEquals(expectedBalance2)
            settle()
        }
        }
        finally
        {
            wallyApp!!.deleteAccount(account2)
            wallyApp!!.deleteAccount(account1)
        }
    }
    @Test
    fun testNavigationToReceiveScreenWithTwoAccounts()
    {
        // Create a normal account
        val normalAccount = wallyApp!!.newAccount("nexaAccount", 0U, "", ChainSelector.NEXA)!!
        // Create a testnet account
        val testnetAccount = try
        {
            wallyApp!!.newAccount("nexaTestnetAccount", 0U, "", ChainSelector.NEXATESTNET)!!
        }
        catch (e: Exception)
        {
            wallyApp!!.deleteAccount(normalAccount)
            throw e
        }
        try
        {
        val wInsets = WindowInsets(0,0,0,0)

        runComposeUiTest(testTimeout = 3.minutes) {
            val viewModelStoreOwner = object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = ViewModelStore()
            }

            // Initialize ViewModels
            val assetViewModel = AssetViewModel()
            val accountUiDataViewModel = AccountUiDataViewModel()
            val apvm = AccountPill(wallyApp!!.focusedAccount)
            val unlock = UnlockViewModel(wallyApp!!.focusedAccount)

            /*
                Set content to NavigationRoot (the root composable that handles navigation)
             */
            setContent {
                CompositionLocalProvider(
                  LocalViewModelStoreOwner provides viewModelStoreOwner
                ) {
                    NavigationRoot(Modifier, wInsets,
                      apvm,
                      assetViewModel = assetViewModel,
                      accountUiDataViewModel = accountUiDataViewModel,
                      unlock = unlock
                    )
                }
            }

            // List of accounts to verify
            val accounts = listOf(normalAccount, testnetAccount)

            // Iterate through each account and verify the address
            for (account in accounts)
            {
                // Select the account
                setSelectedAccount(account)
                assignAccountsGuiSlots()
                // Navigate to the Home Screen
                nav.switch(ScreenId.Home)
                settle()

                // Verify that the Home Screen is displayed
                onNodeWithTag("AccountPillAccountName").assertTextEquals(account.name)
                // On the desktop (a mouse platform) the pill has Paste, right after Receive; elsewhere it does not
                if (info.bitcoinunlimited.www.wally.platform().usesMouse)
                {
                    val receive = onNodeWithTag("ReceiveButton").fetchSemanticsNode().boundsInRoot
                    val paste = onNodeWithTag("PasteButton").assertExists().fetchSemanticsNode().boundsInRoot
                    kotlin.test.assertTrue(paste.left >= receive.right, "Paste should follow Receive: $receive $paste")
                }
                else onNodeWithTag("PasteButton").assertDoesNotExist()

                // Simulate clicking the "Receive" button to navigate to the Receive Screen
                onNodeWithTag("ReceiveButton").performClick()
                settle()
                val expectedAddress = account.wallet.getCurrentDestination().address.toString()
                println("Expected Address $expectedAddress")
                // Verify that the Receive Screen is displayed
                // Receive addresses need to be installed into connected nodes' bloom filters before they are
                // shown, so showing this QR code can actually take a lot of time
                waitForCatching(6000,{"QR code not displayed"}) {
                    var result = false
                    try
                    {
                        onNodeWithTag("qrcode").assertExists()
                        //onNodeWithText(expectedAddress).assertExists()
                        //onNodeWithText(expectedAddress).assertIsDisplayed()
                        result = true
                    }
                    catch(_:AssertionError) { }
                    result
                }
                onNodeWithTag("qrcode").assertIsDisplayed()
                // Check if the address displayed on the Receive Screen matches the expected address
                onNodeWithTag("receiveScreen:receiveAddress").assertIsDisplayed()
                // check that the address is correct
                onNodeWithTag("receiveScreen:receiveAddress").assertTextEquals(expectedAddress)
                //onNodeWithText(expectedAddress).assertIsDisplayed()
                // Navigate back to the Home Screen
                onNodeWithTag("BackButton").performClick()
                settle()
            }
        }
        }
        finally
        {
            wallyApp!!.deleteAccount(normalAccount)
            wallyApp!!.deleteAccount(testnetAccount)
        }
    }
}