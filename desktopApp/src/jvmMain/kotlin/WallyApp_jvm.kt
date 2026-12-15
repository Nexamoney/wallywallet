package info.bitcoinunlimited.www.wally

import androidx.compose.ui.input.key.*
import androidx.compose.foundation.layout.WindowInsets
import org.nexa.libnexakotlin.*
import androidx.compose.ui.window.application
import androidx.compose.ui.window.Window
import androidx.compose.runtime.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.rememberWindowState
import info.bitcoinunlimited.www.wally.ui.ScreenId
import info.bitcoinunlimited.www.wally.ui.views.loadingAnimation
import info.bitcoinunlimited.www.wally.ui.UiRoot
import info.bitcoinunlimited.www.wally.ui.nav
import info.bitcoinunlimited.www.wally.ui.views.UnlockViewModel
import java.awt.AWTEvent
import java.awt.Toolkit
import java.io.File
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicLong

private val LogIt = GetLog("BU.wally.IdentityActivity")

fun loadTextResource(resFile: String):String?
{
    val nothing = Objectify<Int>(0)
    val loadTries = listOf<() -> ByteArray>(
      { nothing::class.java.getClassLoader().getResourceAsStream(resFile).readBytes() },
      { File(resFile).readBytes() }
    )

    var strs = byteArrayOf()
    for (i in loadTries)
    {
        try
        {
            strs = i()
            break
        }
        catch (e: Exception)
        {
        }
    }
    if (strs.size == 0) return null
    else return strs.decodeUtf8()
}


fun initializeGraphicsResources()
{
    loadingAnimation = loadTextResource("loading_animation.json")
}


object WallyJvmApp
{
    fun runningTest(): Boolean
    {
        return try
        {
            Class.forName("kotlin.test.Test")
            true
        }
        catch (e: ClassNotFoundException)
        {
            false
        }
        catch (e: Exception)
        {
            false
        }
    }

    @JvmStatic
    fun main(args: Array<String>)
    {
        initializeLibNexa()
        org.nexa.libnexakotlin.contracts.initializeTimeLockVaultLibrary()
        initializeGraphicsResources()
        setLocale()
        LogIt.warning("Starting Wally Enterprise Wallet")
        wallyApp = CommonApp(runningTest())
        wallyApp!!.onCreate()
        guiNewPanel()
    }

    var topWindow = mutableStateOf(i18n(S.app_name))
}


fun main(args: Array<String>)
{
    WallyJvmApp.main(args)
}


// How often to check whether the user has been idle long enough to lock the accounts
const val IDLE_LOCK_CHECK_MILLIS = 5*1000L

/** The desktop has no app pause or screen off events, so lock the accounts when nobody has used the keyboard or
 * mouse in this app for LOCK_IF_PAUSED_FOR_MILLIS, the same delay Android uses for a paused app */
fun startIdleLock()
{
    val lastInput = AtomicLong(System.currentTimeMillis())
    Toolkit.getDefaultToolkit().addAWTEventListener({ lastInput.set(System.currentTimeMillis()) },
      AWTEvent.KEY_EVENT_MASK or AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_MOTION_EVENT_MASK or AWTEvent.MOUSE_WHEEL_EVENT_MASK)
    Timer("idleLock", true).schedule(object : TimerTask()
    {
        override fun run()
        {
            if (System.currentTimeMillis() - lastInput.get() > LOCK_IF_PAUSED_FOR_MILLIS)
            {
                lastInput.set(System.currentTimeMillis())  // Lock once per idle period
                try
                {
                    wallyApp?.lockAccounts()
                }
                catch (e: Exception)
                {
                    LogIt.warning("Idle lock failed: ${e.message}")
                }
            }
        }
    }, IDLE_LOCK_CHECK_MILLIS, IDLE_LOCK_CHECK_MILLIS)
}

fun guiNewPanel()
{
    backgroundOnly = false
    startIdleLock()
    application(true)
    {
        var isOpen by remember { mutableStateOf(true) }

        if (isOpen)
        {
            val unlock = UnlockViewModel(wallyApp!!.focusedAccount)
            val windowState = rememberWindowState(width = (5 * 160).dp, height = (7 * 160).dp)
            // Minimising the window is like turning the phone screen off: lock the accounts if it stays minimised
            LaunchedEffect(windowState) {
                snapshotFlow { windowState.isMinimized }.collect {
                    if (it) wallyApp?.onUiHidden(LOCK_IF_SCREEN_OFF_FOR_MILLIS.toLong())
                    else wallyApp?.onUiShown()
                }
            }
            val w = Window(
              onCloseRequest = { isOpen = false },
              title = nav.title(),
              state = windowState,
              // Ctrl+V (Cmd+V on a Mac) anywhere but a text field (which pastes into itself first): as the screen's paste button would
              onKeyEvent = { e ->
                  if ((e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown) && (e.key == androidx.compose.ui.input.key.Key.V) &&
                    (e.isCtrlPressed || e.isMetaPressed) && !e.isAltPressed && !e.isShiftPressed)
                  {
                      val clip = try
                      {
                          java.awt.Toolkit.getDefaultToolkit().systemClipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
                      }
                      catch (ex: Exception) { null }  // nothing, or not text
                      info.bitcoinunlimited.www.wally.ui.pasteFromKeyboard(clip)
                      true
                  }
                  else false
              }
            )
            {
                // Notifications (see notify) are shown when this window is not in front; clicking one brings it forward
                DisposableEffect(window) {
                    val focus = object : java.awt.event.WindowFocusListener
                    {
                        override fun windowGainedFocus(e: java.awt.event.WindowEvent?) { desktopWindowActive = true }
                        override fun windowLostFocus(e: java.awt.event.WindowEvent?) { desktopWindowActive = false }
                    }
                    window.addWindowFocusListener(focus)
                    desktopWindowActive = window.isFocused
                    desktopBringToFront = {
                        java.awt.EventQueue.invokeLater {
                            windowState.isMinimized = false
                            window.isVisible = true
                            window.toFront()
                            window.requestFocus()
                        }
                    }
                    onDispose { window.removeWindowFocusListener(focus); desktopBringToFront = null }
                }
                UiRoot(Modifier,  WindowInsets(0,0,0,0), unlock)
            }
        }
    }
}
