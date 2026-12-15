package info.bitcoinunlimited.www.wally.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.theme.wallyTranslucentPurple


@Composable
fun ThumbButton(icon: ImageVector, textRes: Int, modifier: Modifier = Modifier, color: Color = Color.White)
{
    Column(
      modifier = modifier.wrapContentHeight().wrapContentWidth(),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(8.dp))
        Icon(icon, contentDescription = i18n(textRes), tint = color)
        Spacer(Modifier.height(4.dp))
        Text(i18n(textRes), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall, color = color)
        Spacer(Modifier.height(8.dp))
    }
}

/**
 * What the paste button of the screen shown now does with the pasted text (see [ThumbButtonFAB]), or null if it has none.  The desktop's
 * Ctrl+V (or Cmd+V) pastes through it, as if the button was pressed (the desktop does not show the button: see [pasteFromKeyboard]).
 */
@kotlin.concurrent.Volatile var screenPasteAction: ((String) -> Unit)? = null

/**
 * Paste [clipText] (from the keyboard's paste, e.g. the desktop's Ctrl+V) as the shown screen's paste button would; if it has none, handle
 * it as a scanned or pasted link (as the main screen's paste button does).  Empty: the user is told.
 */
fun pasteFromKeyboard(clipText: String?)
{
    clearAlerts()
    if (clipText.isNullOrBlank())
    {
        displayNotice(S.pasteIsEmpty)
        return
    }
    val action = screenPasteAction
    if (action != null) action(clipText)
    else tlater("handlePastedUri") { wallyApp?.handlePaste(clipText) }
}

@Composable
fun ThumbButtonFAB(
  pasteIcon: ImageVector = Icons.Outlined.ContentPaste,
  onResult: (String) -> Unit,
  onScanQr: () -> Unit,
  onPickImage: (() -> Unit)? = null, // Optional for testing purposes
  clipmgr: ClipboardManager = LocalClipboardManager.current
)
{
    // This screen's paste (for the keyboard's paste, see pasteFromKeyboard), while it is shown
    val currentOnResult by rememberUpdatedState(onResult)
    DisposableEffect(Unit) {
        val action: (String) -> Unit = { currentOnResult(it) }
        screenPasteAction = action
        onDispose { if (screenPasteAction === action) screenPasteAction = null }
    }
    Row(
      modifier = Modifier.wrapContentHeight().fillMaxWidth(),
      horizontalArrangement = Arrangement.Center
    ) {
        Row(
          modifier = Modifier.wrapContentHeight()
            .wrapContentWidth()
            .shadow(elevation = 8.dp, shape = RoundedCornerShape(32.dp))
            .background(wallyTranslucentPurple, shape = RoundedCornerShape(32.dp)),
          horizontalArrangement = Arrangement.Center
        ) {
            val deadPadding = 3.dp
            val deadMod = Modifier.padding(start = deadPadding, end = deadPadding)
            val butMod = Modifier // Use this to see the hitboxes: .background(Color(0x20000000))
            Spacer(Modifier.width(6.dp))
            if (platform().hasGallery)
                Box(modifier = deadMod)
                {
                    ThumbButton(
                      icon = Icons.Outlined.DocumentScanner,
                      textRes = S.imageQr,
                      modifier = butMod.clickable {
                          if (onPickImage != null)
                              onPickImage()
                          else
                              ImageQrCode { qrContent ->
                                  qrContent?.let {
                                      clearAlerts()
                                      onResult(it)
                                  }
                              }
                      }.padding(start = 4.dp, end = 4.dp))
                }
            if (platform().hasQrScanner)
                Box(modifier = deadMod)
                {
                    ThumbButton(
                      icon = Icons.Outlined.QrCodeScanner,
                      textRes = S.scanQr,
                      modifier = butMod.clickable {
                          clearAlerts()
                          onScanQr()
                      }.padding(start = 8.dp, end = 8.dp))
                }
            if (!platform().usesMouse)
                Box(modifier = deadMod)
                {
                    ThumbButton(
                      icon = pasteIcon,
                      textRes = S.paste,
                      modifier = butMod.clickable {
                          clearAlerts()
                          val clipText = clipmgr.getText()?.text
                          if (clipText != null && clipText != "")
                              onResult(clipText)
                          else
                              displayNotice(S.pasteIsEmpty)
                      }.padding(start = 12.dp, end = 12.dp)
                    )
                }
            Spacer(Modifier.width(5.dp))
        }
    }
}