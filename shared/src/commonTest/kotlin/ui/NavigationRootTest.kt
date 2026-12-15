package ui

import hideKeyboard
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.Modifier
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.NavigationRoot
import info.bitcoinunlimited.www.wally.ui.ScreenId
import info.bitcoinunlimited.www.wally.ui.SendScreenViewModelFake
import info.bitcoinunlimited.www.wally.ui.SyncViewModelFake
import info.bitcoinunlimited.www.wally.ui.assignAccountsGuiSlots
import info.bitcoinunlimited.www.wally.ui.nav
import info.bitcoinunlimited.www.wally.ui.setSelectedAccount
import info.bitcoinunlimited.www.wally.ui.views.AccountPill
import info.bitcoinunlimited.www.wally.ui.views.AccountPillViewModelFake
import info.bitcoinunlimited.www.wally.ui.views.AccountUiDataViewModel
import info.bitcoinunlimited.www.wally.ui.views.AccountUiDataViewModelFake
import info.bitcoinunlimited.www.wally.ui.views.AssetViewModel
import info.bitcoinunlimited.www.wally.ui.views.AssetViewModelFake
import info.bitcoinunlimited.www.wally.ui.views.BalanceViewModelImpl
import info.bitcoinunlimited.www.wally.ui.views.NativeSplash
import info.bitcoinunlimited.www.wally.ui.views.UnlockViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.*
import kotlin.concurrent.Volatile
import org.nexa.libnexakotlin.*
import org.nexa.threads.millisleep
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import org.nexa.threads.millinow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val LogIt = GetLog("BU.wally.navRootTest")

// Changing this value to several seconds (3000) makes the tests proceed at a human visible pace
var testSlowdown = 0 // runCatching { System.getProperty("testSlowdown").toInt() }.getOrDefault(0)
// Delay between tests to let async stuff finish.  NOTE: JVM tests WILL NOT RELIABLY WORK unless this delay is greater than about a half second
var afterTestDelay = 500 // runCatching { System.getProperty("testSlowdown").toInt() }.getOrDefault(0)
// Wait for a max of this time for the job pool to clear.  Its possible that periodic or long running jobs might make the pool never clear...
// But if it takes longer than this for ephemeral jobs to finish we have a problem anyway.
var maxPoolWait = 500

// Reset WallyApp for every test under JVM?
var jvmResetWallyApp = false

/**
 * Account deletion is two-phase and asynchronous: deleteAccount() returns immediately after the
 * synchronous Phase A, while Phase B (wallet teardown + file delete) runs on libNexaJobPool. Tests
 * that reuse a deleted account name, or that tear wallyApp down, must wait for Phase B to finish --
 * otherwise the leaked job races the next test's DB (manifesting as SQLITE_READONLY_DBMOVED /
 * "no such table" / a re-create returning null). This polls the same persisted "pendingDeletions"
 * list that finalizeAccountDeletion clears in its finally, so it is the real completion signal
 * rather than an assumption that delete is synchronous.
 */
fun awaitDeletionsComplete(timeoutMs: Long = 10_000)
{
    val start = millinow()
    while (millinow() - start < timeoutMs)
    {
        val pending = kvpDb?.getOrNull("pendingDeletions")?.decodeUtf8().orEmpty()
        if (pending.split(",").none { it.isNotEmpty() }) return
        millisleep(20U)
    }
    LogIt.warning("awaitDeletionsComplete timed out; pending deletions did not clear")
}

// Only apps the tests built get shut down; on Android wallyApp can be the Application's own app
private var testOwnedApp: CommonApp? = null

fun newTestWallyApp(): CommonApp
{
    discardWallyApp()
    val app = CommonApp(true)
    testOwnedApp = app
    wallyApp = app
    app.onCreate()
    return app
}

fun discardWallyApp()
{
    val app = wallyApp ?: return
    awaitDeletionsComplete()
    wallyApp = null
    if (app === testOwnedApp)
    {
        testOwnedApp = null
        app.shutdown()
    }
}

@OptIn(ExperimentalUnsignedTypes::class)
internal fun setupTestEnv(openAllAccounts:Boolean = true)
{
    LogIt.info(sourceLoc() + ": Setting up TEST environment")
    // On some platforms, wallyApp is set up by the platform-specific app instantiation.
    // This happens before any test code is given the chance to run.
    // In other platforms or contexts, the platform-specific app appears to not be instantiated (during tests).
    if (wallyApp == null)
    {
        LogIt.info(sourceLoc() + ": initializing libnexa")
        useTestDataDirectory()  // before anything opens a database
        initializeLibNexa()
        org.nexa.libnexakotlin.contracts.initializeTimeLockVaultLibrary()
        BLOCKCHAIN_LOGGING = true
        LogIt.info(sourceLoc() + ": creating wallyApp")
        newTestWallyApp()
    }
    if (openAllAccounts)
    {
        LogIt.info(sourceLoc() + ": opening all accounts")
        wallyApp!!.openAllAccounts()
        // CI reuses the workspace, so a previous session can leave a half-finished deletion in the
        // persisted pendingDeletions. openAllAccounts kicks off the resume of that deletion on a
        // background job; wait for it to actually finish (delete the old wallet + clear the flag)
        // before any test runs, otherwise that resume races a test recreating the same account name.
        awaitDeletionsComplete()
        LogIt.info(sourceLoc() + ": holding blockchain refs")
    }
    // HACK: In these tests, wallets are created and deleted rapidly.  This can cause the blockchains to be started up and shutdown
    // rapidly as well.  This means connecting and disconnecting from nodes repeatedly, which gets IPs banned.
    // So force the blockchains to remain open even if all wallets are deleted from it
    for(b in blockchains.values)
    {
        b.attachedWallets++
    }
    LogIt.info(sourceLoc() + ": setupTestEnv complete")
}

//val sched = TestCoroutineScheduler()
//val testDispatcher = StandardTestDispatcher(sched, "testDispatcher")
var installedTestDispatcher = 0
open class WallyUiTestBase(openAllAccounts: Boolean = true)
{
    var sched = TestCoroutineScheduler()
    var testDispatcher = StandardTestDispatcher(sched)

    // Accounts that existed before the test ran; anything else is the test's own and is deleted
    // in testDone() so a failed assert cannot leak a <name>_wallet.db into the working directory.
    private var preexistingAccounts: Set<String> = emptySet()

    // You only need to do this once
    init {
        setupTestEnv(openAllAccounts)
    }

    @BeforeTest
    fun testSetup()
    {
        preexistingAccounts = wallyApp?.accounts?.keys?.toSet() ?: emptySet()
        // Solves the error: Module with the Main dispatcher had failed to initialize. For tests Dispatchers.setMain from kotlinx-coroutines-test module can be used
        // On Android this code ends up running UI drawing in multiple threads which is disallowed.
        if (platform().target == KotlinTarget.JVM)
        {
            if (installedTestDispatcher==0)
            {
                sched = TestCoroutineScheduler()
                testDispatcher = StandardTestDispatcher(sched)
                // println("Installing test dispatcher")
                Dispatchers.setMain(testDispatcher)
                assert(wallyApp!=null)
            }
            installedTestDispatcher++
        }
    }

    // Stop signal for the runBlockingWithinTest pumper (org.nexa.threads.iThread has no
    // interrupt, so the pumper polls this flag and is join()ed once it observes the change).
    @Volatile
    private var pumpTestMain = false

    /**
     * You can't runBlocking in a test because it blocks and consumes the coroutine processing
     * thread.  But this thread needs to be free to advance the test scheduler.  So this function
     * launches a separate thread that calls sched.runCurrent() every 10ms, moving the test along
     * even though runBlocking was called.
     */
    fun <T> runBlockingWithinTest(block: suspend CoroutineScope.() -> T): T
    {
        pumpTestMain = true
        val pumper = org.nexa.threads.Thread("testMainPump") {
            while (pumpTestMain)
            {
                sched.runCurrent()
                millisleep(10U)
            }
        }
        try
        {
            return runBlocking(block = block)
        }
        finally
        {
            pumpTestMain = false
            pumper.join()
        }
    }

    @AfterTest
    fun testDone()
    {
        // Account deletion is async (Phase B on libNexaJobPool). Several tests reuse the same
        // account name across methods, so wait for any in-flight deletion to finish before the next
        // test recreates that name -- otherwise newAccount() sees it still pending and returns null.
        // (The JVM-only pool drain below doesn't cover iOS, and never waited on a *running* job.)
        awaitDeletionsComplete()

        if (platform().target == KotlinTarget.JVM)
        {
            // println("settle scheduler")
            sched.advanceTimeBy(1000)
            sched.runCurrent()
            val poolWaitStart = millinow()
            while ((millinow() - poolWaitStart < maxPoolWait) && (libNexaJobPool.jobs.size != 0) && (libNexaJobPool.availableThreads.value!= libNexaJobPool.allThreads.size)) millisleep(50U)
        }

        millisleep(afterTestDelay.toULong())

        // After the pool drain and settle, so an account still being created on a background job
        // (the new-account screen creates asynchronously) has landed in the map by now.
        deleteAccountsCreatedByTest()
        deleteMockAccountDbs()

        if (platform().target == KotlinTarget.JVM)
        {
            installedTestDispatcher--
            if (installedTestDispatcher == 0)
            {
                // println("Removing test dispatcher")
                Dispatchers.resetMain()
                if (jvmResetWallyApp) discardWallyApp()
            }
        }

        // LeakCanary memory leak detector
        // Every Android pixel5Check and connectedDebugAndroidTest run triggers a heap analysis after each passing test
        // via WallyUiTestBase.testDone() and fails the test on any retained watched instance. JVM and iOS runs stay no-ops.
        // Expected cost: ~5–10s per test on the emulator.
        LeakAssertions.assertNoLeaks(this::class.simpleName ?: "test")
    }

    /** Delete any account the test itself created, waiting for the async Phase B file delete. Tests
     * that already delete their accounts are unaffected -- the account is gone from the map. */
    private fun deleteAccountsCreatedByTest()
    {
        val app = wallyApp ?: return
        val created = app.accounts.keys.toSet() - preexistingAccounts
        if (created.isEmpty()) return
        for (name in created) app.accounts[name]?.let { app.deleteAccount(it) }
        awaitDeletionsComplete()
    }
}


@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.settle(scope: TestScope? = null)
{
    val poolWaitStart = millinow()
    while ((millinow()-poolWaitStart < ui.maxPoolWait) && (libNexaJobPool.jobs.size != 0) && (libNexaJobPool.availableThreads.value != libNexaJobPool.allThreads.size))
    {
        LogIt.info("Settling")
        millisleep(1000U)
    }

    if (scope!=null)
    {
        LogIt.info("advanceTimeBy")
        scope.testScheduler.advanceTimeBy(1000)
        scope.testScheduler.runCurrent()
    }
    else
    {
        // The above does waitForIdle with a timeout
        // LogIt.info("waitForIdle")
        waitForIdle()
        //catch (e: TimeoutCancellationException)
        //{
        //    println("Warning: coroutine waitForIdle() never became idle.  However, we are seeing this without any actual busy resources, so continuing")
        //}
    }
    if (testSlowdown != 0)
    {
        val leftover = testSlowdown - (millinow() - poolWaitStart)
        if (leftover>0) millisleep(leftover.toULong())
    }
}

@OptIn(ExperimentalTestApi::class)
class NavigationRootTest: WallyUiTestBase()
{
    @Test fun unlockTest()
    {
        runComposeUiTest {
            val ap = AccountPill(wallyApp!!.focusedAccount)
            val unlock = UnlockViewModel(wallyApp!!.focusedAccount)
            setContent {
                NavigationRoot(Modifier, WindowInsets(0,0,0,0), ap, unlock = unlock)
            }
            // On Android, Compose state writes have to be dispatched to the UI
            // thread — `runOnIdle` does that, avoiding "Detected multithreaded
            // access to SnapshotStateObserver" from the test worker.
            runOnIdle { nav.switch(ScreenId.Home) }
            waitForCatching { onNodeWithTag("AccountPillAccountName").isDisplayed() }
            runOnIdle { unlock.triggerUnlockDialog(true) { println("Unlock attempted") } }
            // The unlock dialog composes asynchronously, so wait for the PIN
            // field before interacting. Its testTag is merged into a parent's
            // semantics, so on Skiko/iOS it only appears in the unmerged tree —
            // find it there (otherwise: "Expected exactly '1' node … the
            // unmerged tree contains '1' node that matches").
            waitForCatching { onNodeWithTag("EnterPIN", useUnmergedTree = true).isDisplayed() }
            onNodeWithTag("EnterPIN", useUnmergedTree = true).performTextInput("1111")
            onNodeWithTag("EnterPIN", useUnmergedTree = true).multiplatformImeAction()
            hideKeyboard()
        }
    }
    @Test fun navRootTest()
    {
        runComposeUiTest {
            val viewModelStoreOwner = object : ViewModelStoreOwner
            {
                override val viewModelStore: ViewModelStore = ViewModelStore()
            }

            val assetViewModel = AssetViewModelFake()
            val accountUiDataViewModel = AccountUiDataViewModelFake()
            val apvm = AccountPill(wallyApp!!.focusedAccount)
            val unlock = UnlockViewModel(wallyApp!!.focusedAccount)
            setContent {
                CompositionLocalProvider(
                  LocalViewModelStoreOwner provides viewModelStoreOwner
                ) {
                    NavigationRoot(Modifier, WindowInsets(0,0,0,0), apvm, assetViewModel, accountUiDataViewModel, unlock)
                }
            }

            val nativeSplash = NativeSplash(true)
            // This is not visible because the splash screen is showing on some targets
            if (nativeSplash)
                onNodeWithTag("RootScaffold").assertIsNotDisplayed()
            settle()
        }
    }

    @Test
    fun selectingSecondAccountShowsCorrectAccountInDetail()
    {
        // Without a loaded locale table i18n() returns "STR<id>" placeholders that drop the %num
        // token, so the rendered statistics carry no numbers to assert on. JVM and Android load it;
        // the iOS test binary keeps the .bin files in compose-resources/, where NSBundle misses them.
        val localized = setLocale("en", "US")

        val accountName1 = "detailSelAcc1"
        val accountName2 = "detailSelAcc2"
        val numTransactionsAccount1 = 12L
        val numLedgerEntriesAccount1 = 6
        val numTransactionsAccount2 = 24L
        val numLedgerEntriesAccount2 = 18

        val account1 = mockAccount(name = accountName1, numTransactions = numTransactionsAccount1, numLedgerEntries = numLedgerEntriesAccount1)
        val account2 = mockAccount(name = accountName2, numTransactions = numTransactionsAccount2, numLedgerEntries = numLedgerEntriesAccount2)

        // Replace with only mock accounts so the carousel shows just these two. The real accounts stay
        // open, so put them back afterwards -- otherwise the next setupTestEnv() reopens a second
        // AccountImpl on top of the still-live wallet DB.
        val savedAccounts = wallyApp!!.accounts.toMap()
        val savedFocus = wallyApp!!.focusedAccount.value
        wallyApp!!.accounts.clear()
        wallyApp!!.accounts[accountName1] = account1
        wallyApp!!.accounts[accountName2] = account2
        setSelectedAccount(account1)

        try
        {
            runComposeUiTest {
                val viewModelStoreOwner = object : ViewModelStoreOwner {
                    override val viewModelStore: ViewModelStore = ViewModelStore()
                }

                val assetViewModel = AssetViewModelFake()
                val accountUiDataViewModel = AccountUiDataViewModel()
                val apvm = AccountPillViewModelFake(
                  wallyApp!!.focusedAccount,
                  balance = BalanceViewModelImpl(wallyApp!!.focusedAccount),
                  sync = SyncViewModelFake(),
                )
                val unlock = UnlockViewModel(wallyApp!!.focusedAccount)
                val wInsets = WindowInsets(0, 0, 0, 0)

                setContent {
                    CompositionLocalProvider(
                      LocalViewModelStoreOwner provides viewModelStoreOwner
                    ) {
                        NavigationRoot(Modifier, wInsets, apvm, assetViewModel, accountUiDataViewModel, unlock)
                    }
                }
                settle()
                nav.switch(ScreenId.Home)
                settle()
                assignAccountsGuiSlots()
                settle()

                // Verify both accounts are visible in the carousel
                waitForCatching {
                    onNode(hasTestTag("CarouselAccountName") and hasText(accountName1), useUnmergedTree = true)
                      .assertTextEquals(accountName1)
                }
                onNode(hasTestTag("CarouselAccountName") and hasText(accountName2), useUnmergedTree = true)
                  .assertTextEquals(accountName2)

                // Verify the pill initially shows the first account
                onNodeWithTag("AccountPillAccountName").assertTextEquals(accountName1)

                // Click the second account in the carousel to select it
                onNode(hasTestTag("CarouselAccountName") and hasText(accountName2), useUnmergedTree = true)
                  .performClick()
                settle()

                // Verify the pill now shows the second account
                onNodeWithTag("AccountPillAccountName").assertTextEquals(accountName2)

                // Click the account details button (gear icon, only visible on selected account)
                onNode(hasTestTag("AccountDetailsButton"), useUnmergedTree = true).performClick()
                settle()

                // Verify the account detail screen shows the second account in the pill
                onNodeWithTag("AccountPillAccountName").assertTextEquals(accountName2)

                // Verify account statistics card exists (may require scrolling)
                onNodeWithText(i18n(S.AccountStatistics)).performScrollTo()
                onNodeWithText(i18n(S.AccountStatistics)).assertIsDisplayed()

                // Verify the stats shown are account2's, not account1's
                if (localized)
                {
                    onNodeWithText(i18n(S.AccountNumTx) % mapOf("num" to numTransactionsAccount2.toString()), substring = true).assertExists()
                    onNodeWithText(i18n(S.AccountNumUtxos) % mapOf("num" to numLedgerEntriesAccount2.toString()), substring = true).assertExists()
                    onNodeWithText(i18n(S.AccountNumTx) % mapOf("num" to numTransactionsAccount1.toString()), substring = true).assertDoesNotExist()
                    onNodeWithText(i18n(S.AccountNumUtxos) % mapOf("num" to numLedgerEntriesAccount1.toString()), substring = true).assertDoesNotExist()
                }
            }

            // The numbers the screen renders come from here, so check them on every platform
            val stats = account2.wallet.statistics()
            assertEquals(numTransactionsAccount2.toInt(), stats.numTransactions)
            assertEquals(numLedgerEntriesAccount2, stats.numUnspentTxos)
        }
        finally
        {
            wallyApp!!.accounts.clear()
            wallyApp!!.accounts.putAll(savedAccounts)
            savedFocus?.let { setSelectedAccount(it) }
        }
    }

    @Test
    fun deleteSecondAccountFromAccountDetail()
    {
        // Start from a clean slate so that "account number two" is unambiguous.
        val existing = wallyApp!!.accounts.values.toList()
        for (a in existing)
        {
            LogIt.info(sourceLoc() + ": Pre-clean: deleting account ${a.name}")
            wallyApp!!.deleteAccount(a)
        }

        // Names are crafted so alphabetical ordering (used by orderedAccounts) matches
        // creation order, making "account number two" deterministic across platforms.
        val mainnet1 = wallyApp!!.newAccount("delAct1main", 0U, "", ChainSelector.NEXA)!!
        val mainnet2 = wallyApp!!.newAccount("delAct2main", 0U, "", ChainSelector.NEXA)!!
        val testnet1 = wallyApp!!.newAccount("delAct3test", 0U, "", ChainSelector.NEXATESTNET)!!
        val testnet2 = wallyApp!!.newAccount("delAct4test", 0U, "", ChainSelector.NEXATESTNET)!!

        // orderedAccounts returns a ListifyMap which implements List<Account> directly.
        val ordered = wallyApp!!.orderedAccounts(false)
        assertEquals(4, ordered.size)
        val accountTwo = ordered[1]
        assertEquals(mainnet2.name, accountTwo.name)

        val wInsets = WindowInsets(0, 0, 0, 0)

        runComposeUiTest {
            val viewModelStoreOwner = object : ViewModelStoreOwner
            {
                override val viewModelStore: ViewModelStore = ViewModelStore()
            }
            val assetViewModel = AssetViewModel()
            val accountUiDataViewModel = AccountUiDataViewModel()
            val pill = AccountPill(wallyApp!!.focusedAccount)
            val unlock = UnlockViewModel(wallyApp!!.focusedAccount)

            setContent {
                CompositionLocalProvider(
                  LocalViewModelStoreOwner provides viewModelStoreOwner
                ) {
                    NavigationRoot(Modifier, wInsets, pill, assetViewModel, accountUiDataViewModel, unlock)
                }
            }
            assignAccountsGuiSlots()
            nav.switch(ScreenId.Home)
            settle()

            // Click the second account in the list to focus it.
            waitForCatching {
                onNode(hasTestTag("CarouselAccountName") and hasText(accountTwo.name), useUnmergedTree = true).isDisplayed()
            }
            onNode(hasTestTag("CarouselAccountName") and hasText(accountTwo.name), useUnmergedTree = true).performClick()
            settle()

            waitForCatching { onNodeWithTag("AccountPillAccountName").isDisplayed() }
            onNodeWithTag("AccountPillAccountName").assertTextEquals(accountTwo.name)

            // Tap the gear icon to navigate to AccountDetails.
            waitForCatching { onNodeWithTag("AccountDetailsButton").isDisplayed() }
            onNodeWithTag("AccountDetailsButton").performClick()
            settle()

            // Trigger the delete-account confirmation card.
            waitForCatching { onNodeWithText(i18n(S.deleteWalletAccount)).isDisplayed() }
            onNodeWithText(i18n(S.deleteWalletAccount)).performScrollTo()
            onNodeWithText(i18n(S.deleteWalletAccount)).performClick()
            settle()

            // Confirm the deletion.
            waitForCatching { onNodeWithText(i18n(S.accept)).isDisplayed() }
            onNodeWithText(i18n(S.accept)).performClick()
            settle()

            // Deletion is dispatched via tlater{}, so wait until wallyApp reflects the change.
            val deletedName = accountTwo.name
            waitForCatching<Boolean>(10000, { "Account $deletedName was not removed from wallyApp.accounts" }) {
                !wallyApp!!.accounts.containsKey(deletedName)
            }

            // After accept, AccountDetailScreen calls nav.back(), so we should be back on Home.
            // Verify in the UI that the deleted account's carousel row is gone, and the other
            // three accounts are still rendered.
            assignAccountsGuiSlots()
            settle()
            waitForCatching<Boolean>(10000, { "Carousel still shows deleted account $deletedName" }) {
                onAllNodes(hasTestTag("CarouselAccountName") and hasText(deletedName), useUnmergedTree = true)
                  .fetchSemanticsNodes().isEmpty()
            }
            onNode(hasTestTag("CarouselAccountName") and hasText(deletedName), useUnmergedTree = true).assertDoesNotExist()
            waitForCatching<Boolean> { onNode(hasTestTag("CarouselAccountName") and hasText(mainnet1.name), useUnmergedTree = true).isDisplayed() }
            waitForCatching<Boolean> { onNode(hasTestTag("CarouselAccountName") and hasText(testnet1.name), useUnmergedTree = true).isDisplayed() }
            waitForCatching<Boolean> { onNode(hasTestTag("CarouselAccountName") and hasText(testnet2.name), useUnmergedTree = true).isDisplayed() }
        }

        // The 2nd account is gone, the others remain.
        assertFalse(wallyApp!!.accounts.containsKey(mainnet2.name))
        assertTrue(wallyApp!!.accounts.containsKey(mainnet1.name))
        assertTrue(wallyApp!!.accounts.containsKey(testnet1.name))
        assertTrue(wallyApp!!.accounts.containsKey(testnet2.name))
        assertEquals(3, wallyApp!!.orderedAccounts(false).size)
        // accountTwo should not be present in the ordered list either.
        assertFalse(wallyApp!!.orderedAccounts(false).any { it.name == mainnet2.name })

        // Cleanup the remaining accounts so we leave a clean state for other tests.
        wallyApp!!.deleteAccount(mainnet1)
        wallyApp!!.deleteAccount(testnet1)
        wallyApp!!.deleteAccount(testnet2)
    }
}