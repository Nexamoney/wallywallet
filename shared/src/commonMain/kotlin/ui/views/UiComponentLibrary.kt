package info.bitcoinunlimited.www.wally.ui.views

import androidx.compose.animation.Animatable
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.*
import info.bitcoinunlimited.www.wally.ui.theme.*
import io.github.alexzhirkevich.qrose.rememberQrCodePainter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import org.nexa.libnexakotlin.ChainSelector
import org.nexa.libnexakotlin.exceptionHandler
import androidx.compose.material3.ButtonDefaults
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import org.nexa.assets.AssetInfo
import org.nexa.libnexakotlin.*

private val LogIt = GetLog("wally.uicomp")

class Boxed<T>(var value: T)

@Composable
fun Overlay(modifier: Modifier = Modifier, content: @Composable () -> Unit)
{
    Layout(
        modifier = modifier,
        content = content
    ) { measurables, constraints ->

        val placeables = measurables.map {
            it.measure(Constraints())
        }

        layout(0, 0) {
            placeables.forEach {
                it.placeRelative(0, 0)
            }
        }
    }
}

val showRecompositions = MutableStateFlow(false)

@Composable
@NonRestartableComposable
fun RecomposeCounter(pfx:String="f", modifier: Modifier = Modifier.clip(RoundedCornerShape(25)).border(1.dp,Color.Blue, shape= RoundedCornerShape(25)).background(Color(1f,1f,0.2f,0.75f)).padding(horizontal = 3.dp))
{
    if (showRecompositions.collectAsState().value)
    {
        val count = remember { Boxed(0) }
        SideEffect {
            count.value++
            // LogIt.info("Recomposed $pfx${count.value}")
        }
        Overlay(Modifier.zIndex(100000f)) {
            Text("$pfx${count.value}", fontSize = 10.sp, modifier = modifier)
        }
    }
}

@Composable fun WallySwitch(isChecked: MutableState<Boolean>, modifier: Modifier = Modifier, onCheckedChange: (Boolean) -> Unit)
{
    Switch(
      checked = isChecked.value,
      onCheckedChange = onCheckedChange,
      modifier = Modifier.then(modifier),  // graphicsLayer(scaleX = 0.7f, scaleY = 0.7f)
      colors = SwitchDefaults.colors(
        checkedBorderColor = Color.Transparent,
        uncheckedBorderColor = Color.Transparent,
      )
    )
}

@Composable fun WallySwitch(isChecked: Boolean, modifier: Modifier = Modifier, onCheckedChange: (Boolean) -> Unit)
{
    Switch(
      checked = isChecked,
      onCheckedChange = onCheckedChange,
      modifier = Modifier.then(modifier),
      colors = SwitchDefaults.colors(
        checkedBorderColor = Color.Transparent,
        uncheckedBorderColor = Color.Transparent,
      )
    )
}

@Composable fun WallySwitch(isChecked: MutableState<Boolean>, onCheckedChange: (Boolean) -> Unit) = WallySwitch(isChecked, Modifier, onCheckedChange)

@Composable fun WallySwitch(isChecked: MutableState<Boolean>, textRes: Int, modifier: Modifier, onCheckedChange: (Boolean) -> Unit)
{
    Row(
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
        WallySwitch(isChecked, modifier, onCheckedChange)
        Text(text = i18n(textRes), modifier = Modifier.padding(4.dp, 0.dp, 0.dp, 0.dp))
    }
}

@Composable fun WallySwitch(isChecked: MutableState<Boolean>, textRes: Int, onCheckedChange: (Boolean) -> Unit) = WallySwitch(isChecked, textRes, Modifier, onCheckedChange)

@Composable fun WallySwitchRow(isChecked: Boolean, textRes: Int, onCheckedChange: (Boolean) -> Unit)
{
    Row(
      Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
        Text(i18n(textRes))
        WallySwitch(isChecked, true, onCheckedChange = onCheckedChange)
    }
}

@Composable fun WallySwitch(isChecked: Boolean, enabled: Boolean = true, modifier: Modifier=Modifier, onCheckedChange: (Boolean) -> Unit)
{
    Switch(
      checked = isChecked,
      enabled = enabled,
      onCheckedChange = onCheckedChange,
      modifier = Modifier.defaultMinSize(1.dp,1.dp).padding(0.dp).wrapContentHeight().then(modifier),
      colors = SwitchDefaults.colors(
        checkedBorderColor = Color.Transparent,
        uncheckedBorderColor = Color.Transparent,
      )
    )
}

@Composable fun WallySwitch(isChecked: Boolean, testTag: String? = null, onCheckedChange: (Boolean) -> Unit) =
  WallySwitch(isChecked, true, if (testTag!=null) Modifier.testTag(testTag) else Modifier, onCheckedChange)

@Composable fun WallySwitch(isChecked: Boolean, textRes: Int, enabled: Boolean = true, modifier: Modifier=Modifier, onCheckedChange: (Boolean) -> Unit)
{
    Row(
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier.defaultMinSize(1.dp, 1.dp).wrapContentHeight()
    ) {
        WallySwitch(isChecked, enabled, modifier, onCheckedChange)
        Text(text = i18n(textRes))
    }
}

@Composable fun WallySwitch(isChecked: Boolean, text: String, enabled: Boolean = true, modifier: Modifier=Modifier, textColor: Color = Color.Unspecified,
  onCheckedChange: (Boolean) -> Unit)
{
    Row(
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier.defaultMinSize(1.dp, 1.dp).wrapContentHeight()
    ) {
        WallySwitch(isChecked, enabled, modifier, onCheckedChange)
        Text(text = text, color = textColor)
    }
}

@Composable fun WallySwitch(isChecked: Boolean, textRes: Int, enabled: Boolean = true, onCheckedChange: (Boolean) -> Unit) = WallySwitch(isChecked, textRes, enabled,  Modifier, onCheckedChange)


@Composable fun WallySwitchRow(isChecked: Boolean, textRes: Int, testTag: String? = null, onCheckedChange: (Boolean) -> Unit)
{
    Row(
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
        WallySwitch(isChecked, testTag, onCheckedChange)
        Spacer(Modifier.width(4.dp))
        Text(
          text = i18n(textRes),
        )
    }
}

@Composable fun WallyWideSwitchRow(isChecked: Boolean, textRes: Int, testTag: String? = null, onCheckedChange: (Boolean) -> Unit)
{
    Row(
      Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
        Text(i18n(textRes))
        WallySwitch(isChecked, testTag, onCheckedChange)
    }
}

@Deprecated("Use theme to set font scale or set directly into the Text composable")
@Composable fun FontScale(amt: Double): TextUnit
{
    val currentStyle = LocalTextStyle.current
    val fontSize = if (currentStyle.fontSize.isUnspecified) {
        defaultFontSize
    } else {
        currentStyle.fontSize
    }

    return fontSize.times(amt)
}

@Deprecated("Use theme to set font scale or set directly into the Text composable")
@Composable fun FontScaleStyle(amt: Double): TextStyle
{
    val currentStyle = LocalTextStyle.current
    val fontSize = if (currentStyle.fontSize.isUnspecified) {
        defaultFontSize
    } else {
        currentStyle.fontSize
    }

    return LocalTextStyle.current.copy(
      fontSize = fontSize.times(amt)
    )
}

@Composable fun WallyTextStyle(fontScale: Double=1.0, fw: FontWeight = FontWeight.Normal, col:Color = Color.Unspecified) = TextStyle.Default.copy(color= col, lineHeight = 0.em, fontSize = FontScale(fontScale),
  lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.Both), fontWeight = fw)

/* Shortcut to center text */
@Composable
fun CenteredText(text: String, modifier: Modifier = Modifier)
{
    Text(text = text, modifier = Modifier.padding(0.dp).fillMaxWidth().then(modifier), textAlign = TextAlign.Center)
}

/* Shortcut to center text */
@Composable
fun CenteredText(text: String, textStyle: TextStyle, modifier: Modifier = Modifier)
{
    Text(text = text, modifier = Modifier.padding(0.dp).fillMaxWidth().then(modifier), textAlign = TextAlign.Center, style = textStyle)
}


@Composable fun CenteredFittedText(text: Int, startingFontScale: Double=1.0, fontWeight: FontWeight = FontWeight.Normal, color: Color = Color.Unspecified, modifier: Modifier = Modifier) =
  CenteredFittedText(i18n(text), startingFontScale, fontWeight, color, modifier)

@Composable fun CenteredFittedText(text: String, startingFontScale: Double=1.0, fontWeight: FontWeight = FontWeight.Normal, color: Color = Color.Unspecified, modifier: Modifier = Modifier)
{
    val ts = WallyTextStyle(startingFontScale, fontWeight, col = color).copy(textAlign = TextAlign.Center)
    BasicText(text, modifier = modifier.padding(0.dp).fillMaxWidth(), style = ts, maxLines = 1,
      autoSize = TextAutoSize.StepBased(2.sp, ts.fontSize, 0.50.sp))
    /*
    var textStyle by remember { mutableStateOf(tmp) }
    var drawIt by remember { mutableStateOf(false) }
    // see https://stackoverflow.com/questions/63971569/androidautosizetexttype-in-jetpack-compose
    Text(text = text, style = textStyle, color = color ?: Color.Unspecified, modifier = Modifier.padding(0.dp).fillMaxWidth().drawWithContent { if (drawIt) drawContent() }. then(modifier), textAlign = TextAlign.Center, maxLines = 1, softWrap = false,
      onTextLayout = {
          textLayoutResult ->
          if (textLayoutResult.didOverflowWidth)
              textStyle = textStyle.copy(fontSize = textStyle.fontSize * 0.95)
          else drawIt = true
      })

     */
}

@Composable fun CenteredFittedWithinSpaceText(text: String, startingFontScale: Double=1.0, fontWeight: FontWeight = FontWeight.Normal, fontColor: Color = Color.Unspecified, modifier: Modifier = Modifier)
{
    // see https://stackoverflow.com/questions/63971569/androidautosizetexttype-in-jetpack-compose
    val ts = WallyTextStyle(startingFontScale, fontWeight, col = fontColor).copy(textAlign = TextAlign.Center)
    BasicText(text, modifier = modifier.padding(0.dp).fillMaxWidth(), style = ts, maxLines = 1, autoSize = TextAutoSize.StepBased(2.sp, ts.fontSize, 0.50.sp))
    /*
    var textStyle by remember { mutableStateOf(tmp) }
    var drawIt by remember { mutableStateOf(false) }
    Text(text = text, style = textStyle, modifier = modifier.padding(0.dp).drawWithContent { if (drawIt) drawContent() }. then(modifier), textAlign = TextAlign.Center, maxLines = 1, softWrap = false,
      onTextLayout = {
          textLayoutResult ->
          if (textLayoutResult.didOverflowWidth)
              textStyle = textStyle.copy(fontSize = textStyle.fontSize * 0.95)
          else drawIt = true
      })

     */
}

@Composable fun FittedText(text: String, textStyle: TextStyle?=null, color: Color? = null, fontWeight: FontWeight = FontWeight.Normal, modifier: Modifier = Modifier)
{
    // see https://stackoverflow.com/questions/63971569/androidautosizetexttype-in-jetpack-compose
    val ts = textStyle ?: WallyTextStyle(1.0, fontWeight)
    BasicText(text, modifier = modifier.padding(0.dp).fillMaxWidth(), style = ts, maxLines = 1, autoSize = TextAutoSize.StepBased(2.sp, ts.fontSize, 0.50.sp))

    /*
    var rtextStyle by remember { mutableStateOf(tmp) }
    var drawIt by remember { mutableStateOf(false) }
    Text(text = text, style = rtextStyle, color = color ?: Color.Unspecified, modifier = Modifier.padding(0.dp).fillMaxWidth().drawWithContent { if (drawIt) drawContent() }. then(modifier), textAlign = TextAlign.Start, maxLines = 1, softWrap = false,
      onTextLayout = {
          textLayoutResult ->
          if (textLayoutResult.didOverflowWidth)
              rtextStyle = rtextStyle.copy(fontSize = rtextStyle.fontSize * 0.95)
          else drawIt = true
      })

     */
}

/** This fits multiple pieces of text into a single line
 * @param adjCount Provide the number of individual adjustable pieces of text
 * @param minFontSize Provide the smallest font size you are willing to see
 * @param textStyle Provide the initial text style
 * @param aLine Provide your composable for the line.  You must use the passed Modifier and TextStyle for every Text component that should be adjusted.  And onTextLayout must call the passed function
 *
 * This function currently has an issue where recompositions with different content keep the smaller font size of old content
*/
@Composable fun FittedText(adjCount: Int, minFontSize: TextUnit, textStyle: TextStyle?=null, aLine: @Composable (Modifier, TextStyle, (TextLayoutResult) -> Unit)->Unit)
{
    val tmp = textStyle ?: WallyTextStyle(1.0)
    val rtextStyle = remember { mutableStateOf(tmp) } // MutableStateFlow(tmp)
    var drawIt by remember { mutableStateOf(0) }
    val mod = Modifier.drawWithContent { if (drawIt>=adjCount) drawContent() }
    // rtextStyle.collectAsState().value
    aLine(mod, rtextStyle.value, { tlr ->
       // println("width ${tlr.didOverflowWidth} ${tlr.lineCount}")
        val ts = rtextStyle.value
       if ((tlr.didOverflowWidth || tlr.lineCount>1) && ts.fontSize > minFontSize)
       {
           rtextStyle.value = ts.copy(fontSize = ts.fontSize * 0.95)
           drawIt = 0
       }
       else drawIt+=1
    } )
}

/** Sets the title (at the native/platform level) if needed */
expect fun NativeTitle(title: String)

/** Sets/removes the native splashscreen, returning True if the platform HAS a native splashscreen */
expect fun NativeSplash(start: Boolean): Boolean

/** Call this when text entry has the focus -- this works around issues on some platforms in gaining knowledge of what the
 * system UX is doing.
 */
expect fun UxInTextEntry(boolean: Boolean)

data class MediaInfo(val width: Int, val height: Int,
  /** Is this a video? */
  val video:Boolean,
  /** If false, this platform cannot display this media.  A "can't display" icon is automatically substituted, or the wrapper can choose its
   * own error display by not calling the child composable. */
  val displayable: Boolean = true)


/** Provide a view for this piece of media.  If mediaData is non-null, use it as the media file contents.
 * However, still provide mediaUri (or at least dummy.ext) so that we can determine the media type from the file name within the Uri.
 * This composable is "unique" in that rather than providing a callback for contents, it provides a callback that allows you to wrap the final
 * media view.  This callback includes information about the piece of media being shown, so that you can create a custom wrapper based on the media.
 *
 * Your custom wrapper MUST call the passed composable to actually render the media.  You may pass a custom modifier.  If you pass null,
 * Modifier.fillMaxSize().background(Color.Transparent) is used.
 */
@Composable expect fun MpMediaView(mediaImage: ImageBitmap?, mediaData: ByteArray?, mediaUri: String?, autoplay: Boolean = false, hideMusicView: Boolean = false, wrapper: @Composable (MediaInfo, @Composable (Modifier?) -> Unit) -> Unit):Boolean


expect fun MpIcon(mediaUri: String, widthPx: Int, heightPx: Int): ImageBitmap

/** Run [decode] off the UI thread, keyed by [keys].  Returns the image (null until the decode lands, or if it
 * failed) and whether a decode is still outstanding, so a caller can hold back its "unsupported media" fallback.
 * Pass retry when the decode hunts for a file that another thread may still be writing: a null result is then
 * re-attempted for a few seconds rather than remembered as the final answer. */
@Composable
fun offThreadDecode(vararg keys: Any?, retry: Boolean = false, decode: () -> ImageBitmap?): Pair<ImageBitmap?, Boolean>
{
    val im = remember(*keys) { mutableStateOf<ImageBitmap?>(null) }
    val pending = remember(*keys) { mutableStateOf(true) }
    LaunchedEffect(*keys) {
        var tries = if (retry) 6 else 1
        var wait = 150L
        while (true)
        {
            val done = CompletableDeferred<ImageBitmap?>()
            later {
                var bmp: ImageBitmap? = null
                try
                {
                    bmp = decode()
                }
                catch (e: Exception)
                {
                    LogIt.warning(sourceLoc() + ": media decode failed: $e")
                }
                finally
                {
                    done.complete(bmp)
                }
            }
            val result = done.await()
            tries--
            if (result != null)
            {
                im.value = result
                break
            }
            if (tries <= 0) break
            delay(wait)
            wait *= 2
        }
        pending.value = false
    }
    return Pair(im.value, pending.value)
}

@Composable fun WallyBoldText(textRes: Int)
{
    val textstyle = TextStyle.Default.copy(lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.Both), fontWeight = FontWeight.Bold)
    val s = i18n(textRes)

    Text(text = s, modifier = Modifier.padding(0.dp, 0.dp).wrapContentWidth(Alignment.CenterHorizontally,false),
      style = textstyle, textAlign = TextAlign.Center, softWrap = true)
}

/** This is a button meant to look very very button-like */
@Composable
fun WallyBoringButton(onClick: () -> Unit, enabled: Boolean=true,  modifier: Modifier = Modifier, interactionSource: MutableInteractionSource = MutableInteractionSource(), content: @Composable() RowScope.() -> Unit)
{
    OutlinedButton(
      onClick = onClick,
      // Change button appearance based on current screen
      enabled = enabled,
      shape = RoundedCornerShape(10),
      contentPadding = PaddingValues(2.dp, 2.dp),
      border = WallyBoringButtonOutline,
      colors = ButtonDefaults.buttonColors(
        disabledContainerColor = WallyButtonBackgroundDisabled,
        disabledContentColor = WallyButtonForeground,
        containerColor = WallyButtonBackground,
        contentColor = WallyButtonForeground),
      modifier = Modifier.padding(0.dp).defaultMinSize(1.dp, 1.dp).then(modifier),
      interactionSource = interactionSource,
      content = content
    )
}

/** This is the basic Wally "fancy" button */
@Composable
fun WallyRoundedButton(onClick: () -> Unit, enabled: Boolean=true,  interactionSource: MutableInteractionSource= MutableInteractionSource(), content: @Composable() RowScope.() -> Unit)
{
    // BUG this button pads out vertically
    OutlinedButton(
      onClick = onClick,
      // Change button appearance based on current screen
      enabled = enabled,
      shape = RoundedCornerShape(40),
      contentPadding = PaddingValues(3.dp, 3.dp),
      border = WallyRoundedButtonOutline,
      colors = ButtonDefaults.buttonColors(
        disabledContainerColor = WallyButtonBackgroundDisabled,
        disabledContentColor = WallyButtonForeground,
        containerColor = WallyButtonBackground,
        contentColor = WallyButtonForeground),
      modifier = Modifier.width(IntrinsicSize.Max).padding(0.dp).defaultMinSize(1.dp, 1.dp),  // height(IntrinsicSize.Min)
      // .background(Color.Magenta),
      interactionSource = interactionSource,
      content = content
    )
}

@Composable
fun WallyBoringLargeTextButton(textRes: Int, enabled: Boolean=true, modifier: Modifier = Modifier, interactionSource: MutableInteractionSource= MutableInteractionSource(), onClick: () -> Unit)
{
    WallyBoringButton(onClick, enabled, modifier, interactionSource) { WallyLargeButtonText(i18n(textRes)) }
}

@Composable
fun WallyBoringIconButton(iconRes: String, modifier: Modifier = Modifier, enabled: Boolean=true,  interactionSource: MutableInteractionSource = MutableInteractionSource(), onClick: () -> Unit)
{
    WallyBoringButton(onClick, enabled, modifier, interactionSource) { ResImageView(iconRes, modifier.clickable { onClick() }) }
}

@Composable
fun WallyBoringIconButton(icon: ImageVector, modifier: Modifier = Modifier, enabled: Boolean=true, description:String? = null, interactionSource: MutableInteractionSource= MutableInteractionSource(), onClick: () -> Unit)
{
    WallyBoringButton(onClick, enabled, modifier, interactionSource) { Image(icon,description,modifier.clickable { onClick() }) }
}


@Composable
fun WallySmallTextButton(textRes: Int, enabled: Boolean=true,  interactionSource: MutableInteractionSource= MutableInteractionSource(), selected: Boolean = false, onClick: () -> Unit)
{
    val fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
    val tmp = TextStyle.Default.copy(
      lineHeight = 0.em,
      fontSize = FontScale(0.75),
      lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.Both),
      fontWeight = fontWeight
    )

    OutlinedButton(
      onClick = onClick,
      // Change button appearance based on current screen
      enabled = enabled,
      shape = RoundedCornerShape(50),
      contentPadding = PaddingValues(1.dp, 1.dp),
      border = WallyRoundedButtonOutline,
      colors = ButtonDefaults.buttonColors(
        disabledContainerColor = WallyButtonBackgroundDisabled,
        disabledContentColor = WallyButtonForeground,
        containerColor = WallyButtonBackground,
        contentColor = WallyButtonForeground),
      modifier = Modifier.width(IntrinsicSize.Max).padding(0.dp).defaultMinSize(1.dp, 1.dp),
      interactionSource = interactionSource
    )
    { Text(i18n(textRes), Modifier.padding(2.dp), style = tmp)}
}

@Composable
fun WallyImageButton(resPath: String, enabled: Boolean=true, modifier: Modifier, onClick: () -> Unit)
{
    WallyRoundedButton(onClick, enabled) { ResImageView(resPath, modifier = modifier.clickable { onClick() })  }
}
@Composable
fun WallyBoringTextButton(textRes: Int, enabled: Boolean=true, modifier: Modifier = Modifier, interactionSource: MutableInteractionSource= MutableInteractionSource(), onClick: () -> Unit)
{
    WallyBoringButton(onClick, enabled, modifier, interactionSource) { WallyButtonText(i18n(textRes)) }
}
@Composable
fun WallyBoringTextButton(text: String, enabled: Boolean=true, modifier: Modifier = Modifier, interactionSource: MutableInteractionSource= MutableInteractionSource(), onClick: () -> Unit)
{
    WallyBoringButton(onClick, enabled, modifier, interactionSource) { WallyButtonText(text) }
}

/** Creates a horizontal row of evenly spaced objects that you add.  Meant to be used to provide a consistent look for
 * a row of buttons. */
@Composable fun WallyButtonRow(modifier: Modifier = Modifier, content: @Composable() (RowScope.() -> Unit))
{
    Row(modifier = Modifier.fillMaxWidth().then(modifier), horizontalArrangement = Arrangement.SpaceEvenly,
      verticalAlignment = Alignment.CenterVertically, content)
}

@Composable
fun WallyBoringLargeIconButton(iconRes: String, enabled: Boolean= true, modifier: Modifier = Modifier, interactionSource: MutableInteractionSource= MutableInteractionSource(), onClick: () -> Unit)
{
    // chosen height is comparable to the large text button
    WallyBoringButton(onClick, enabled, modifier, interactionSource)
    {
        if (iconRes.endsWith(".xml") || iconRes.endsWith(".png"))
            ResImageView(iconRes, Modifier.wrapContentWidth().height(32.dp).defaultMinSize(32.dp, 32.dp).clickable { onClick() })
        else
        {
            val imbytes = remember(iconRes) { getResourceBytes(iconRes) }
            MpMediaView(null, imbytes, iconRes) { mediaInfo, drawer ->
                drawer(Modifier.wrapContentWidth().height(32.dp).defaultMinSize(32.dp, 32.dp).clickable { onClick() })
            }
        }
    }
}

@Composable
fun WallyBoringMediumTextButton(textRes: Int, enabled: Boolean=true, modifier: Modifier = Modifier, interactionSource: MutableInteractionSource= MutableInteractionSource(), onClick: () -> Unit)
{
    WallyBoringButton(onClick, enabled, modifier, interactionSource) { WallyMediumButtonText(i18n(textRes)) }
}

@Composable fun WallyLargeButtonText(text: String)
{
    val tmp = TextStyle.Default.copy(lineHeight = 0.em, fontSize = FontScale(1.5),
      lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.Both), fontWeight = FontWeight.Bold)
    Text(text = text, modifier = Modifier.padding(0.dp, 0.dp).wrapContentWidth(Alignment.CenterHorizontally,true),
      style = tmp, textAlign = TextAlign.Center, softWrap = false, maxLines = 1 )
}


@Composable fun WallyMediumButtonText(text: String)
{
    val tmp = TextStyle.Default.copy(lineHeight = 0.em, fontSize = FontScale(1.25),
      lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.Both), fontWeight = FontWeight.Bold)
    Text(text = text, modifier = Modifier.padding(0.dp, 0.dp).wrapContentWidth(Alignment.CenterHorizontally,true),
      style = tmp, textAlign = TextAlign.Center, softWrap = false, maxLines = 1 )
}

@Composable fun WallyMediumButtonText(text: Int) = WallyMediumButtonText(i18n(text))



@Composable fun WallyButtonText(text: String)
{
    val tmp = TextStyle.Default.copy(lineHeight = 0.em,
      lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.Both), fontWeight = FontWeight.Bold)
    Text(text = text, modifier = Modifier.padding(0.dp, 0.dp).wrapContentWidth(Alignment.CenterHorizontally,true),
      style = tmp, textAlign = TextAlign.Center, softWrap = false, maxLines = 1 )
}

/* Styling for the text of titles that appear within a page */
@Composable
fun CenteredSectionText(text: String, modifier: Modifier = Modifier)
{
    val focusManager = LocalFocusManager.current
    Box(Modifier.fillMaxWidth())
    {
        Text(text = text, modifier = Modifier.padding(0.dp).fillMaxWidth().align(Alignment.Center).clickable {
              focusManager.clearFocus()
          }.then(modifier),
          //.background(Color.Red),  // for layout debugging
          style = WallySectionTextStyle(),
          textAlign = TextAlign.Center,
        )
    }
}

/* Styling for the text of titles that appear within a page */
@Composable
fun CenteredSectionText(text: Int, modifier: Modifier = Modifier) = CenteredSectionText(i18n(text), modifier)


/* Styling for the text of titles that appear within a page */
@Composable
fun CenteredFittedTitleText(text: String, modifier: Modifier = Modifier)
{
    val focusManager = LocalFocusManager.current
    val st = WallyTitleTextStyle()
    Box(Modifier.fillMaxWidth())
    {
        BasicText(text = text, modifier = Modifier.padding(start = 8.dp, end = 8.dp).align(Alignment.Center).clickable {
              focusManager.clearFocus()
          }.then(modifier),
          style = st,
          autoSize = TextAutoSize.StepBased(st.fontSize/3, st.fontSize)
        )
    }
}

@Composable
fun CenteredFittedTitleText(text: Int, modifier: Modifier = Modifier) = CenteredFittedTitleText(i18n(text), modifier)

/** Standard Wally data entry field. */
@Composable
fun WallyDataEntry(value: String, modifier: Modifier = Modifier, textStyle: TextStyle? = null, keyboardOptions: KeyboardOptions?=null, bkgCol: Color? = null, onValueChange: ((String) -> Unit)? = null)
{
    val ts2 = FontScaleStyle(1.25)
    val ts = ts2.merge(textStyle)
    val scope = rememberCoroutineScope()
    val bkgColor = remember { Animatable(BaseBkg) }
    val ia = remember { MutableInteractionSource() }
    // Track whenever we are inside a data entry field, because the soft keyboard will appear & we want to modify the screen based on soft
    // keyboard state
    LaunchedEffect(ia) {
        var entries=0
        try
        {
            ia.interactions.collect {
                //LogIt.info("WallyDataEntry interaction: $it")
                when (it)
                {
                    // Hover for mouse platforms, Focus for touch platforms
                    is HoverInteraction.Enter, is FocusInteraction.Focus ->
                    {
                        scope.launch(exceptionHandler) {
                            bkgColor.animateTo(bkgCol ?: SelectedBkg, animationSpec = tween(500))
                        }
                        if (entries==0) UxInTextEntry(true)
                        entries++
                    }

                    is HoverInteraction.Exit, is FocusInteraction.Unfocus ->
                    {
                        scope.launch(exceptionHandler) {
                            bkgColor.animateTo(bkgCol ?: BaseBkg, animationSpec = tween(500))
                        }
                        entries--
                        if (entries==0) UxInTextEntry(false)
                    }
                }
            }
        }
        catch(e: CancellationException)
        {
            // LogIt.info("WallyDataEntry cancelled $entries")
            if (entries>0) UxInTextEntry(false)
        }
    }

    BasicTextField(
      value,
      onValueChange ?: { },
      textStyle = ts,
      interactionSource = ia,
      modifier = modifier,
      keyboardOptions = keyboardOptions ?: KeyboardOptions(imeAction = ImeAction.Done),
      decorationBox = { tf ->
          Box(Modifier.hoverable(ia, true)
            .background(bkgCol ?: bkgColor.value)
            .drawBehind {
                val strokeWidthPx = 1.dp.toPx()
                val verticalOffset = size.height - 2.sp.toPx()
                drawLine(
                  color = Color.Black,
                  strokeWidth = strokeWidthPx,
                  start = Offset(0f, verticalOffset),
                  end = Offset(size.width, verticalOffset))
            })
          {
              Box(Modifier.padding(0.dp,0.dp, 0.dp, 2.dp)) {
                  tf()
              }
          }
      }
    )
}

/** Standard Wally data entry field. */
@Composable
fun WallyDataEntry(value: MutableState<TextFieldValue>, modifier: Modifier = Modifier, textStyle: TextStyle? = null, keyboardOptions: KeyboardOptions?=null, bkgCol: Color? = null, placeholder: (@Composable ()->Unit)? = null, onValueChange: ((TextFieldValue) -> Unit)? = null)
{
    WallyDataEntry(value.value, modifier, textStyle, keyboardOptions, bkgCol, placeholder, onValueChange)
}

/** Standard Wally data entry field. */
@Composable
fun WallyDataEntry(value: TextFieldValue, modifier: Modifier = Modifier, textStyle: TextStyle? = null, keyboardOptions: KeyboardOptions?=null, bkgCol: Color? = null, placeholder: (@Composable ()->Unit)? = null, onValueChange: ((TextFieldValue) -> Unit)? = null)
{
    val adjustedFontSize = FontScale(1.25)
    val ts2 = LocalTextStyle.current.copy(fontSize = adjustedFontSize)
    val ts = ts2.merge(textStyle)
    val scope = rememberCoroutineScope()
    val bkgColor = remember { Animatable(BaseBkg) }
    val ia = remember { MutableInteractionSource() }

    LaunchedEffect(ia)
    {
        var entries=0
        try
        {
            ia.interactions.collect {
                when (it)
                {
                    // Hover for mouse platforms, Focus for touch platforms
                    is HoverInteraction.Enter, is FocusInteraction.Focus ->
                    {
                        scope.launch {
                            bkgColor.animateTo(bkgCol ?: SelectedBkg, animationSpec = tween(500))
                        }
                        if (entries==0) UxInTextEntry(true)
                        entries++
                    }

                    is HoverInteraction.Exit, is FocusInteraction.Unfocus ->
                    {
                        scope.launch {
                            bkgColor.animateTo(bkgCol ?: BaseBkg, animationSpec = tween(500))
                        }
                        entries--
                        if(entries==0) UxInTextEntry(false)
                    }

                }
            }
        }
        catch(e: CancellationException)
        {
            // LogIt.info("WallyDataEntry cancelled $entries")
            if (entries>0) UxInTextEntry(false)
        }
    }

    Box {
        BasicTextField(
          value,
          onValueChange ?: { },
          textStyle = ts,
          interactionSource = ia,
          modifier = modifier,
          keyboardOptions = keyboardOptions ?: KeyboardOptions.Default,
          decorationBox = { tf ->
              Box(Modifier.hoverable(ia, true)
                .background(bkgCol ?: bkgColor.value)
                .drawBehind {
                    val strokeWidthPx = 1.dp.toPx()
                    val verticalOffset = size.height - 2.sp.toPx()
                    drawLine(
                      color = Color.Black,
                      strokeWidth = strokeWidthPx,
                      start = Offset(0f, verticalOffset),
                      end = Offset(size.width, verticalOffset))
                })
              {
                  Box(Modifier.padding(0.dp, 0.dp, 0.dp, 2.dp)) {
                      tf()
                  }
              }
          }
        )
        if (value.text.isBlank())
        {
            placeholder?.invoke()
        }
    }
}

/** Standard Wally text entry field.*/
@Composable
fun WallyDecimalEntry(value: MutableState<String>, modifier: Modifier = Modifier, textStyle: TextStyle? = null, bkgCol: Color? = null, placeholder: (@Composable ()->Unit)? = null, onValueChange: ((String) -> String) = { it })
{
    val tfv = remember { mutableStateOf(TextFieldValue(value.value)) }
    val focusManager = LocalFocusManager.current
    WallyDataEntry(tfv, modifier.onKeyEvent {
        if ((it.key == Key.Enter) || (it.key == Key.NumPadEnter))
        {
            focusManager.moveFocus(FocusDirection.Next)
            true
        }
        else false// Do not accept this key
    },
      textStyle, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done), bkgCol, placeholder,
      {
          if (it.text.onlyDecimal())  // Only allow characters to be entered that are part of decimal numbers
          {
              val tmp = onValueChange.invoke(it.text)
              tfv.value = TextFieldValue(tmp, selection = it.selection)
          }
      }
    )
}

/** Standard Wally text entry field.*/
@Composable
fun WallyTextEntry(value: String, modifier: Modifier = Modifier, textStyle: TextStyle? = null, bkgCol: Color? = null, keyboardOptions: KeyboardOptions? = null, onValueChange: ((String) -> Unit)? = null) = WallyDataEntry(value, modifier, textStyle, keyboardOptions, bkgCol, onValueChange)

@Composable fun WallyError(message: String)
{
    Text(
      text = message,
      color = Color.Red
    )
}

@Composable
fun WallyRoundedTextButton(textRes: Int, enabled: Boolean=true,  interactionSource: MutableInteractionSource= MutableInteractionSource(), onClick: () -> Unit)
{
    WallyRoundedButton(onClick, enabled, interactionSource) { WallyButtonText(i18n(textRes)) }
}
@Composable
fun WallyRoundedTextButton(text: String, enabled: Boolean=true,  interactionSource: MutableInteractionSource= MutableInteractionSource(), onClick: () -> Unit)
{
    WallyRoundedButton(onClick, enabled, interactionSource) { WallyButtonText(text) }
}

/** Standard Wally text entry field.*/
@Composable
fun WallyDigitEntry(value: String, modifier: Modifier = Modifier, textStyle: TextStyle? = null, bkgCol: Color? = null, placeholder: (@Composable ()->Unit)? = null, onValueChange: ((String) -> String) = { it })
{
    val tfv = remember { mutableStateOf(TextFieldValue(value)) }
    val focusManager = LocalFocusManager.current
    WallyDataEntry(tfv, modifier.onKeyEvent {
        if ((it.key == Key.Enter) || (it.key == Key.NumPadEnter))
        {
            focusManager.moveFocus(FocusDirection.Next)
            true
        }
        else false// Do not accept this key
    },
      textStyle, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done), bkgCol, placeholder,
      {
          if (it.text.onlyDigits())  // Only allow characters to be entered that digits
          {
              val tmp = onValueChange.invoke(it.text)
              tfv.value = TextFieldValue(tmp, selection = it.selection)
          }
      }
    )
}

/* Styling for the text of titles that appear within a page */
@Composable
fun SectionText(textRes: Int, modifier: Modifier? = null) = SectionText(i18n(textRes), modifier)

/* Styling for the text of titles that appear within a page */
@Composable
fun SectionText(text: String, modifier: Modifier? = null)
{
    val focusManager = LocalFocusManager.current
    val mod = modifier ?: Modifier.padding(0.dp).clickable {
        focusManager.clearFocus()
    }
    Text(
      text = text,
      modifier = mod,
      //.background(Color.Red),  // for layout debugging
      style = WallySectionTextStyle()
    )
}

@Composable fun WallyBrightEmphasisBox(modifier: Modifier = Modifier, content: @Composable () -> Unit)
{
    val surfShape = RoundedCornerShape(20.dp)
    Surface(
      shape = surfShape,
      contentColor = BrightBkg,
      modifier = Modifier.border(WallyModalOutline, surfShape).then(modifier)
    ) {
        Box(Modifier.wrapContentSize().padding(8.dp)) { content() }
    }
}

@Composable
fun WallySectionTextStyle(): TextStyle {
    val currentStyle = LocalTextStyle.current

    val fontSize = FontScale(1.25)

    return currentStyle.copy(
      color = Color.Black,
      textAlign = TextAlign.Center,
      fontWeight = FontWeight.Bold,
      fontSize = fontSize
    )
}

@Composable
fun WallyTitleTextStyle(): TextStyle {
    return MaterialTheme.typography.headlineLarge.copy(
      color = Color.Black,
      textAlign = TextAlign.Center
    )
}

/** Standard Wally text entry field.*/
@Composable
fun WallyOutLineDecimalEntryTFV(tfv: MutableState<TextFieldValue>, modifier: Modifier = Modifier, textStyle: TextStyle? = null, bkgCol: Color? = null, suffix: @Composable() (() -> Unit)? = null, label: String, onValueChange: ((String) -> String) = { it })
{
    val focusManager = LocalFocusManager.current
    WallyOutlineDataEntry(tfv, modifier.onKeyEvent {
        if ((it.key == Key.Enter) || (it.key == Key.NumPadEnter))
        {
            focusManager.moveFocus(FocusDirection.Next)
            true
        }
        else false// Do not accept this key
    },
      textStyle, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done), bkgCol,
      {
          if (it.text.onlyDecimal())  // Only allow characters to be entered that are part of decimal numbers
          {
              val tmp = onValueChange.invoke(it.text)
              tfv.value = TextFieldValue(tmp, selection = it.selection)
          }
      }, suffix = suffix, label = label
    )
}

/** Standard Wally text entry field.*/
@Composable
fun WallyOutLineDecimalEntry(value: MutableState<String>, modifier: Modifier = Modifier, textStyle: TextStyle? = null, bkgCol: Color? = null, suffix: @Composable() (() -> Unit)? = null, label: String, onValueChange: ((String) -> String) = { it })
{
    val tfv = remember { mutableStateOf(TextFieldValue(value.value)) }
    val focusManager = LocalFocusManager.current
    WallyOutlineDataEntry(tfv, modifier.onKeyEvent {
        if ((it.key == Key.Enter) || (it.key == Key.NumPadEnter))
        {
            focusManager.moveFocus(FocusDirection.Next)
            true
        }
        else false// Do not accept this key
    },
      textStyle, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done), bkgCol,
      {
          if (it.text.onlyDecimal())  // Only allow characters to be entered that are part of decimal numbers
          {
              val tmp = onValueChange.invoke(it.text)
              tfv.value = TextFieldValue(tmp, selection = it.selection)
          }
      }, suffix = suffix, label = label
    )
}

/** Standard Wally data entry field. */
@Composable
fun WallyOutlineDataEntry(value: MutableState<TextFieldValue>, modifier: Modifier = Modifier, textStyle: TextStyle? = null, keyboardOptions: KeyboardOptions?=null, bkgCol: Color? = null, onValueChange: ((TextFieldValue) -> Unit)? = null, suffix: @Composable() (() -> Unit)?, label: String)
{
    val adjustedFontSize = FontScale(1.25)
    val ts2 = LocalTextStyle.current.copy(fontSize = adjustedFontSize)
    val ts = ts2.merge(textStyle)
    val scope = rememberCoroutineScope()
    val bkgColor = remember { Animatable(BaseBkg) }
    val ia = remember { MutableInteractionSource() }
    val localFocusManager = LocalFocusManager.current

    LaunchedEffect(ia)
    {
        var entries=0
        try
        {
            ia.interactions.collect {
                when (it)
                {
                    // Hover for mouse platforms, Focus for touch platforms
                    is HoverInteraction.Enter, is FocusInteraction.Focus ->
                    {
                        scope.launch {
                            bkgColor.animateTo(bkgCol ?: SelectedBkg, animationSpec = tween(500))
                        }
                        if (entries==0) UxInTextEntry(true)
                        entries++
                    }

                    is HoverInteraction.Exit, is FocusInteraction.Unfocus ->
                    {
                        scope.launch {
                            bkgColor.animateTo(bkgCol ?: BaseBkg, animationSpec = tween(500))
                        }
                        entries--
                        if(entries==0) UxInTextEntry(false)
                    }

                }
            }
        }
        catch(e: CancellationException)
        {
            // LogIt.info("WallyDataEntry cancelled $entries")
            if (entries>0) UxInTextEntry(false)
        }
    }

    OutlinedTextField(
      value = value.value,
      onValueChange = onValueChange ?: { },
      label = { Text(label) },
      textStyle = ts,
      interactionSource = ia,
      modifier = modifier,
      keyboardOptions = keyboardOptions ?: KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
      keyboardActions = KeyboardActions(
        onDone = { localFocusManager.clearFocus() }
      ),
      suffix = suffix
    )
}


@Composable
fun QrCode(qrText: String, modifier: Modifier)
{
    val qrcodePainter = rememberQrCodePainter(qrText)
    Image(painter = qrcodePainter, contentDescription = null, modifier = modifier.padding(16.dp))
}

/**
 * Title bar alert text.  A long message first shrinks (down to ALERT_TEXT_MIN_SCALE of its normal size) to fit in
 * [fitHeight].  If it still doesn't fit at the minimum size, it is shown at that size on up to [maxLines] lines, so the
 * caller's height must be allowed to grow (e.g. Modifier.heightIn(min = ...)) rather than being fixed.
 * The modifier must give this a bounded width.
 */
@Composable
fun AlertBarText(text: String, style: TextStyle, modifier: Modifier, alignment: Alignment = Alignment.CenterStart, fitHeight: Dp = 48.dp, maxLines: Int = 5)
{
    val maxSize = if (style.fontSize.isSpecified) style.fontSize else defaultFontSize
    val minSize = maxSize * ALERT_TEXT_MIN_SCALE
    val baseStyle = style.copy(lineHeight = TextUnit.Unspecified)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier, contentAlignment = alignment)
    {
        val widthPx = constraints.maxWidth
        val fitPx = with(density) { fitHeight.roundToPx() }
        // Largest size (in 0.5sp steps) whose wrapped text fits within fitHeight; null if even the minimum doesn't
        val fitted = remember(text, baseStyle, widthPx, fitPx) {
            var size = maxSize.value
            var result: TextUnit? = null
            while (size >= minSize.value)
            {
                val layout = measurer.measure(text, baseStyle.copy(fontSize = size.sp), constraints = Constraints(maxWidth = widthPx))
                if (layout.size.height <= fitPx) { result = size.sp; break }
                size -= 0.5f
            }
            result
        }
        BasicText(text = text,
          style = baseStyle.copy(fontSize = fitted ?: minSize),
          maxLines = if (fitted != null) Int.MAX_VALUE else maxLines,
          overflow = TextOverflow.Ellipsis  // only beyond maxLines at the minimum size
        )
    }
}

/**
 * Displays a notice with the given text
 */
@Composable
fun NoticeText(noticeText: String, modifier: Modifier)
{
    // Matches the native Android ActionBar title: 20sp sans-serif-medium, white, start aligned
    AlertBarText(noticeText,
      LocalTextStyle.current.copy(
        color = Color.White,
        fontSize = defaultFontSize * 1.25,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Start
      ),
      modifier
    )
}

@Composable
fun ErrorText(errorText: String, modifier: Modifier)
{
    AlertBarText(errorText,
      LocalTextStyle.current.copy(
        color = Color.White,
        fontWeight = FontWeight.Normal,
        textAlign = TextAlign.Center
      ),
      modifier, Alignment.Center
    )
}

@Composable
fun WarningText(errorText: String, modifier: Modifier)
{
    AlertBarText(errorText,
      LocalTextStyle.current.copy(
        color = Color.White,
        fontWeight = FontWeight.Normal,
        textAlign = TextAlign.Center
      ),
      modifier, Alignment.Center
    )
}

/* Styling for the text of page titles */
@Composable
fun TitleText(textRes: Int, modifier: Modifier = Modifier) = TitleText(i18n(textRes), modifier)

@Composable
fun TitleText(text: String, modifier: Modifier = Modifier)
{
    Text(
      text = text,
      modifier = modifier,
      //.background(Color.Red),  // for layout debugging
      style = LocalTextStyle.current.copy(
        color = colorTitleForeground,
        textAlign = TextAlign.Center,  // To make this actually work, you need to pass a modifier where the space given to the title is greedy using .weight()
        fontWeight = FontWeight.Bold,
        fontSize = FontScale(1.5)
      )
    )
}

@Composable
fun BlockchainIcon(label: String, value: String, chain: ChainSelector?)
{
    if (chain != null)
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
              verticalAlignment = Alignment.CenterVertically
            ) {
                ResImageView(getAccountIconResPath(chain), Modifier.size(32.dp), "Blockchain icon")
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                  text = label,
                  style = MaterialTheme.typography.labelLarge,
                  color = wallyPurple2
                )
            }
            Spacer(Modifier.width(24.dp))
            Text(
              text = value,
              style = MaterialTheme.typography.bodyMedium
            )
        }
}

/** Draws an ImageVector rasterized once into a cached bitmap of exactly the displayed size,
 *  rotated by degrees().  The angle is read in the draw phase, so changing it causes no
 *  recomposition and no layout — just a redraw of one cached bitmap. */
@Composable
fun RotatingIcon(imageVector: ImageVector, tint: Color, size: Dp,  modifier:Modifier = Modifier, initialScaleX: Float = 1f, initialScaleY: Float = 1f, degrees: () -> Float)
{
    val painter = rememberVectorPainter(imageVector)
    val sizePx = with(LocalDensity.current) { size.roundToPx() }
    val cache = remember(painter, sizePx, tint) { Boxed<ImageBitmap?>(null) }

    Canvas(modifier = modifier.size(size)) {
        // Rasterize the vector on first draw, at exactly the size and tint we display.
        // (Done here rather than in remember{} because the painter's vector content
        // isn't composed until after composition applies.)
        val bmp = cache.value ?: ImageBitmap(sizePx, sizePx).also { b ->
            CanvasDrawScope().draw(this, layoutDirection, Canvas(b), Size(sizePx.toFloat(), sizePx.toFloat())) {
                scale(scaleX = initialScaleX, scaleY = initialScaleY) {
                    with(painter) { draw(this@draw.size, colorFilter = ColorFilter.tint(tint)) }
                }
            }
            cache.value = b
        }
        rotate(degrees()) {       // DrawScope.rotate, pivots around center
            drawImage(bmp)
        }
    }
}

@Composable
fun Syncing(syncColor: Color = Color.White, syncViewModel: SyncViewModel = viewModel { SyncViewModelImpl() })
{
    val isSynced = syncViewModel.isSynced.collectAsState().value
    RecomposeCounter("s")
    Row {
        if (isSynced)
        {
            val syncedText = i18n(S.synced)
            Text(text = syncedText, modifier = Modifier.testTag("SyncStatusText"), style = MaterialTheme.typography.labelLarge.copy(
              color = syncColor,
              fontWeight = FontWeight.Bold,
              textAlign = TextAlign.Center
            ))
        }
        else
        {
            val syncingText = i18n(S.unsynced)
            Text(text = syncingText, modifier = Modifier.testTag("SyncStatusText"), style = MaterialTheme.typography.labelLarge.copy(
              color = syncColor,
              fontWeight = FontWeight.Bold,
              textAlign = TextAlign.Center
            ))
        }
        Spacer(modifier = Modifier.width(4.dp))
        if (isSynced)
        {
            val syncedText = i18n(S.synced)
            Icon(
              imageVector = Icons.Default.Check,
              contentDescription = syncedText,
              tint = syncColor,
              modifier = Modifier.size(18.dp).testTag("syncedCheckmark")
            )
        }
        else
        {
            if (platform().efficientRepaint)
            {
                val infiniteTransition = rememberInfiniteTransition()
                val animation by infiniteTransition.animateFloat(
                  initialValue = 0f,
                  targetValue = 360f,
                  animationSpec = infiniteRepeatable(
                    animation = tween(1000, easing = LinearEasing), // 1 second for full rotation
                    repeatMode = RepeatMode.Restart
                  )
                )
                RotatingIcon(imageVector = Icons.Default.Sync, tint = syncColor, 18.dp, Modifier.testTag("syncSpinner"), initialScaleX = -1f) { animation }
            }
            else
            {
                var animation by remember { mutableStateOf(0f) }
                LaunchedEffect(Unit)
                {
                    while (true)
                    {
                        delay(1000/7)
                        animation = (animation + 360/7) % 360
                    }
                }
                RotatingIcon(
                  imageVector = Icons.Default.Sync, tint = syncColor, 18.dp, Modifier.testTag("syncSpinner"), initialScaleX = -1f) { animation }
            }
        }
    }
}

/** Wally standard icon text button */
@Composable
fun IconTextButton(
  icon: ImageVector,
  modifier: Modifier = Modifier,
  description: String = "",
  color: Color = Color.White,
  rotateIcon: Boolean = false,
  onClick: () -> Unit
)
{
    val iconModifier = if (rotateIcon)
        Modifier.graphicsLayer(
          rotationZ = 90f // Rotate the icon 90 degrees
        )
    else
        Modifier

    Column(
      modifier = modifier.wrapContentWidth().wrapContentHeight().clip(RoundedCornerShape(12.dp)).clickable { onClick() }.padding(
        top = 8.dp,
        bottom = 8.dp,
        start = 4.dp,
        end = 4.dp
      ),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
          modifier = iconModifier.wrapContentWidth().wrapContentHeight(),
          imageVector = icon,
          contentDescription = description,
          tint = color,
        )
        Box(
          modifier = Modifier.wrapContentWidth().wrapContentHeight(),
          contentAlignment = Alignment.Center
        ) {
            Text(style = MaterialTheme.typography.labelSmall.copy(
                color = color
              ),
              text = description,
            )
        }
    }
}

@Composable
fun GeneralConfirmationCard(title: String = "", content: @Composable () -> Unit, accept: (Boolean) -> Unit)
{
    Card(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      colors = CardDefaults.cardColors(
        containerColor = Color.White,
      ),
      shape = RoundedCornerShape(12.dp),
      elevation = CardDefaults.cardElevation(2.dp)
    ) {
        Column(
          modifier = Modifier
            .padding(16.dp)
            .fillMaxWidth(),
          verticalArrangement = Arrangement.SpaceBetween,
          horizontalAlignment = Alignment.CenterHorizontally

        ) {
            Text(
              text = title,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              style = MaterialTheme.typography.bodyMedium
            )
            Spacer(Modifier.height(16.dp))
            content()
        }
        Row(
          modifier = Modifier
            .padding(16.dp)
            .fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            Button(
              onClick = { accept(true) },
              content = { Text(i18n(S.accept)) }
            )
            Button(
              onClick = { accept(false) },
              content = { Text(i18n(S.cancel)) }
            )
        }
    }
}

@Composable
fun GeneralWarningCard(icon: ImageVector, content: @Composable () -> Unit)
{
    Card(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      colors = CardDefaults.cardColors(
        containerColor = Color.White,
      ),
      shape = RoundedCornerShape(12.dp),
      elevation = CardDefaults.cardElevation(2.dp)
    ) {
        Column(
          modifier = Modifier
            .padding(16.dp)
            .fillMaxWidth(),
          verticalArrangement = Arrangement.SpaceBetween,
          horizontalAlignment = Alignment.CenterHorizontally

        ) {
            Icon(
              imageVector = icon,
              contentDescription = "Connection Warning",
              tint = MaterialTheme.colorScheme.secondary,
              modifier = Modifier
                .padding(end = 8.dp)
                .size(24.dp)
            )
            Spacer(Modifier.height(16.dp))
            content()
        }
    }
}

@Composable
fun ConnectionWarning()
{
    Card(
      colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceVariant,
      )
    ) {
        Row(
          modifier = Modifier
            .padding(16.dp)
            .fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
              imageVector = Icons.Default.WifiOff,
              contentDescription = "Connection Warning",
              tint = MaterialTheme.colorScheme.secondary,
              modifier = Modifier
                .padding(end = 8.dp)
                .size(24.dp)
            )
            Text(
              text = i18n(S.connectionWarning),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

/** Standard wally accept/deny button row */
@Composable
/** [acceptEnabled] false hides the accept button, unless [showDisabledAccept], which shows it disabled instead */
fun ButtonRowAcceptDeny(accept: () -> Unit, deny: () -> Unit, modifier: Modifier = Modifier, acceptText:Int=S.accept, denyText:Int=S.deny, acceptEnabled:Boolean = true, denyIcon: ImageVector = Icons.Outlined.Close, acceptIcon: ImageVector = Icons.Outlined.Check,
  showDisabledAccept: Boolean = false)
{
    @Composable fun ButtonContent(icon: ImageVector, text: Int)
    {
        Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(i18n(text), style = MaterialTheme.typography.labelLarge)
    }

    Row(
      modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
        if (acceptEnabled || showDisabledAccept)
        {
            Button(
              onClick = accept,
              enabled = acceptEnabled,
              modifier = Modifier.weight(1f).height(48.dp).testTag("AcceptButton"),
              shape = CircleShape,
              colors = ButtonDefaults.buttonColors(containerColor = wallyPurple, contentColor = Color.White),
            ) {
                ButtonContent(acceptIcon, acceptText)
            }
        }
        OutlinedButton(
          onClick = deny,
          modifier = Modifier.weight(1f).height(48.dp),
          shape = CircleShape,
          border = BorderStroke(1.dp, wallyPurple),
          colors = ButtonDefaults.outlinedButtonColors(contentColor = wallyPurple),
        ) {
            ButtonContent(denyIcon, denyText)
        }
    }
}

/**
 * A compact number entry: an inset, shaded box just big enough for the number, rather than a Material outlined text field.
 * It accepts digits with up to [decimals] decimal places, and shows nothing when empty (no hint of a value).
 */
@Composable
fun InsetNumberField(value: String, decimals: Int, modifier: Modifier = Modifier, onValueChange: (String) -> Unit)
{
    val keyboardController = LocalSoftwareKeyboardController.current
    val allowed = if (decimals > 0) Regex("^\\d*(\\.\\d{0,$decimals})?$") else Regex("^\\d*$")
    BasicTextField(
      value = value,
      onValueChange = { if (it.matches(allowed)) onValueChange(it) },
      singleLine = true,
      keyboardOptions = KeyboardOptions(keyboardType = if (decimals > 0) KeyboardType.Decimal else KeyboardType.Number, imeAction = ImeAction.Done),
      keyboardActions = KeyboardActions(onDone = { keyboardController?.hide() }),
      textStyle = TextStyle(fontSize = 16.sp, textAlign = TextAlign.End, color = Color.Black),
      modifier = modifier
        .widthIn(min = 44.dp, max = 120.dp)
        .width(IntrinsicSize.Min)
        .background(Color(0xFFE8E8EE), RoundedCornerShape(6.dp))
        .border(1.dp, Color(0xFFC8C8D0), RoundedCornerShape(6.dp))
        .padding(horizontal = 6.dp, vertical = 4.dp)
    )
}

enum class AmountSelector
{
    ALL,
    THOUSAND,
    MILLION,
    DONE // for ios Done button workaround
}

@Composable
fun WallyAmountSelectorRow(isActive: MutableState<Boolean>, doneButton:Boolean = false, setAmount: (AmountSelector) -> Unit)
{
    val MIN_SPACE = 1.dp
    val MAX_SPACE = 8.dp
    val cpad = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
    // if (isActive.value) OutlinedTextFieldDefaults.FocusedBorderThickness else OutlinedTextFieldDefaults.UnfocusedBorderThickness
    val borderStroke = BorderStroke(width = 1.5.dp,
      color = if (isActive.value) OutlinedTextFieldDefaults.colors().focusedLabelColor else OutlinedTextFieldDefaults.colors().unfocusedLabelColor
    )
    val numButtons = if (doneButton) 3 else 4
    val mod = Modifier.wrapContentHeight(align = Alignment.Top).defaultMinSize(minWidth = 1.dp, minHeight = 1.dp) // not really 1.dp, just picking the min so the button sizes are not overridden
    @Composable fun HelperButton(content: @Composable (RowScope.() -> Unit),onClick: () -> Unit)
    {
        OutlinedButton(
          modifier = mod, content = content, contentPadding = cpad, border = borderStroke, onClick = onClick)
    }

    @Composable fun buttonRow(spaceBetween: Dp, fontStyle: TextStyle)
    {
        Row(Modifier.wrapContentHeight(align = Alignment.Top), horizontalArrangement = Arrangement.Start) {
            HelperButton(
              content = { Text(i18n(S.sendAll), style = fontStyle) },
              onClick = { setAmount(AmountSelector.ALL) }
            )
            Spacer(Modifier.width(spaceBetween))
            HelperButton(
              content = { Text(i18n(S.thousand), style = fontStyle) },
              onClick = { setAmount(AmountSelector.THOUSAND) }
            )
            Spacer(Modifier.width(spaceBetween))
            HelperButton(
              content = { Text(i18n(S.million), style = fontStyle) },
              onClick = { setAmount(AmountSelector.MILLION) }
            )
            if (doneButton)
            {
                Spacer(Modifier.width(spaceBetween))
                HelperButton(
                  content = { Text(i18n(S.done), style = fontStyle) },
                  onClick = { setAmount(AmountSelector.DONE) }
                )
            }
        }
    }

    Spacer(Modifier.height(2.dp))
    // overriding LocalMinimumInteractiveComponentSize allows us to create buttons that are smaller than material3 minimums, whose huge looks is not appropriate
    // for a button that is of secondary importance
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 8.dp) {
        var spacing by remember { mutableStateOf(0.dp) }
        val big = MaterialTheme.typography.bodyLarge
        val small = MaterialTheme.typography.bodySmall
        var face by remember { mutableStateOf(big) }
        val expandedHeight = remember { mutableStateOf(0.dp) }
        val targetHeight = remember { mutableStateOf(0.dp) }
        val curHeight by animateDpAsState(
            targetValue = targetHeight.value,
            animationSpec = tween(durationMillis = 500),
            label = "heightAnim")

        SubcomposeLayout { constraints ->
            var measurables = subcompose("content") { buttonRow(0.dp, face) }
            var placeables = measurables.map { it.measure(Constraints())}
            var actualWidth = placeables.sumOf { it.width }

            var best = ((constraints.maxWidth - actualWidth) / numButtons).toDp()

            if (best < 0.dp)  // Reduce the size of the actual button by reducing the font
            {
                face = small
                // try again with a smaller font
                measurables = subcompose("content1") { buttonRow(0.dp, face) }
                placeables = measurables.map { it.measure(Constraints())}
                actualWidth = placeables.sumOf { it.width }
                best = ((constraints.maxWidth - actualWidth) / numButtons).toDp()
            }

            if (best < 0.dp) spacing = MIN_SPACE
            else if (best > MAX_SPACE) spacing = MAX_SPACE  // MAX spacing
            else spacing = best

            expandedHeight.value = (placeables.maxOfOrNull { it.height } ?: 0).toDp()

            // Do nothing, I'll actually do it below
            layout(0,0) {}
        }
        if (isActive.value) targetHeight.value = expandedHeight.value
        else targetHeight.value = 0.dp
        Box(Modifier.height(curHeight)) {
            buttonRow(spacing, face)
        }
    }
}

@Composable
fun WallyNumericInputFieldBalance(
  mod: Modifier = Modifier,
  amount: String,
  label: String,
  placeholder: String,
  singleLine: Boolean = true,
  decimals: Boolean = true,
  action: ImeAction = ImeAction.Done,
  isReadOnly: Boolean = false,
  hasIosDoneButton: Boolean = true,
  hasButtonRow: Boolean = true,
  isEnabled: Boolean = true,
  focusRequester: FocusRequester = remember { FocusRequester() },
  onValueChange: (String) -> Unit
)
{
    val isActive= remember { mutableStateOf(false) }
    val numericFocusManager = LocalFocusManager.current
    // Validate input and allow max 2 decimal places
    fun validateInput(input: String): Boolean {
        val regex = if (decimals)
        // Allow empty input or input that matches the regex for numbers with max 2 decimal places
            Regex("^\\d*(\\.\\d{0,2})?\$")
        else
        // Allow only whole numbers (no decimals)
            Regex("^\\d*\$")
        return input.matches(regex)
    }

    Column {
        Row {
            OutlinedTextField(
              value = TextFieldValue(
                text = amount,
                selection = TextRange(amount.length)
              ),
              onValueChange = { newValue ->
                  if (validateInput(newValue.text))
                  {
                      onValueChange(newValue.text)
                  }
              },
              modifier = mod.weight(1f).focusRequester(focusRequester).onFocusChanged { isActive.value = it.isFocused },
              enabled = isEnabled,
              keyboardOptions = KeyboardOptions(
                imeAction = action,
                keyboardType = KeyboardType.Number
              ),
              keyboardActions = KeyboardActions(onDone = { numericFocusManager.clearFocus(true) }),
              label = { Text(label) },
              placeholder = { Text(placeholder) },
              trailingIcon = {
                  if (amount.isNotEmpty())
                  {
                      IconButton(onClick = { if (!isReadOnly) onValueChange("") }) {
                          Icon(Icons.Filled.Close, contentDescription = i18n(S.clearAmount))
                      }
                  }
              },
              singleLine = singleLine,
              readOnly = isReadOnly,
            )

            if (!hasButtonRow)
            {
                if (hasIosDoneButton) DoneButtonOptional(Modifier.align(Alignment.CenterVertically).padding(top = OUTLINED_LABEL_INSET))
            }
        }
        if (hasButtonRow)
        {
            val keyboardController = LocalSoftwareKeyboardController.current
            val ctxt = rememberCoroutineScope()
            val platformNeedsDoneButton = platform().hasDoneButton

            WallyAmountSelectorRow(isActive, hasIosDoneButton && platformNeedsDoneButton) {
                when (it)
                {
                    AmountSelector.ALL ->
                    {
                        onValueChange("all")
                    }

                    AmountSelector.THOUSAND ->
                    {
                        try
                        {
                            var cur = BigDecimal.parseString(amount, 10)
                            if (cur == BigDecimal.ZERO) cur = BigDecimal.fromInt(1000)
                            else cur *= 1000
                            onValueChange(cur.toPlainString())
                        }
                        catch(e: NumberFormatException)  // just do not work, I don't think we need to tell the user anything
                        {
                            onValueChange("1000")
                        }
                        catch(e: ArithmeticException)
                        {
                            onValueChange("1000")
                        }
                    }

                    AmountSelector.MILLION ->
                    {
                        try
                        {
                            var cur = BigDecimal.parseString(amount, 10)
                            if (cur == BigDecimal.ZERO) cur = BigDecimal.fromInt(1000*1000)
                            else cur *= 1000 * 1000
                            onValueChange(cur.toPlainString())
                        }
                        catch(e: NumberFormatException)  // just do not work, I don't think we need to tell the user anything
                        {
                            onValueChange("1000000")
                        }
                        catch(e: ArithmeticException)
                        {
                            onValueChange("1000000")
                        }
                    }

                    AmountSelector.DONE ->
                    {
                        keyboardController?.hide()
                        focusRequester.freeFocus()
                    }
                }
                ctxt.launch { focusRequester.requestFocus() }
            }
        }
    }
}

@Composable fun WallyEmphasisBox(modifier: Modifier = Modifier, bkgCol: Color = Color.Transparent, content: @Composable () -> Unit)
{
    val surfShape = RoundedCornerShape(20.dp)
    Surface(
      shape = surfShape,
      contentColor = bkgCol,
      modifier = Modifier.border(WallyModalOutline, surfShape).then(modifier)
    ) {
        Box(Modifier.wrapContentSize().padding(0.dp)) { content() }
    }
}

@Composable
fun WallyIncognitoTextEntry(value: String, modifier: Modifier, onValueChange: (String) -> Unit)
{
    val ia = remember { MutableInteractionSource() }
    // Track whenever we are inside a data entry field, because the soft keyboard will appear & we want to modify the screen based on soft
    // keyboard state
    LaunchedEffect(ia) {
        var entries=0
        try
        {
            ia.interactions.collect {
                //LogIt.info("WallyDataEntry interaction: $it")
                when (it)
                {
                    // Hover for mouse platforms, Focus for touch platforms
                    is HoverInteraction.Enter, is FocusInteraction.Focus ->
                    {
                        if (entries==0) UxInTextEntry(true)
                        entries++
                    }

                    is HoverInteraction.Exit, is FocusInteraction.Unfocus ->
                    {
                        entries--
                        if (entries==0) UxInTextEntry(false)
                    }
                }
            }
        }
        catch(e: CancellationException)
        {
            // LogIt.info("WallyDataEntry cancelled $entries")
            if (entries>0) UxInTextEntry(false)
        }
    }

    BasicTextField(
      value,
      onValueChange,
      modifier = modifier,
      interactionSource = ia
    )
}

/**
 * Dropdown for selecting a string from a list
 */
@Composable
fun SelectStringDropDown(
  selected: String,
  options: List<String>,
  expanded: Boolean,
  onSelect: (String) -> Unit,
  onExpand: (Boolean) -> Unit,
  modifier: Modifier
)
{
    Column {
        Box {
            Row(
              verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                  text = selected,
                  modifier = modifier.clickable(onClick = { onExpand(true) })
                )
                IconButton(onClick = { onExpand(true) }) {
                    Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                }
            }
            DropdownMenu(
              expanded = expanded,
              onDismissRequest = { onExpand(false) },
            ) {
                options.forEach { currency ->
                    DropdownMenuItem(
                      onClick = {
                          onSelect(currency)
                          onExpand(false)
                      },
                      text = { Text(text = currency) }
                    )
                }
            }
        }
    }
}

/**
 * Select a string from a list of strings. Takes a descriptionTextRes to display an internationalized string from resources
 */
@Composable
fun SelectStringDropdownRes(
  descriptionTextRes: Int,
  selected: String,
  options: List<String>,
  expanded: Boolean,
  textStyle: TextStyle,
  onSelect: (String) -> Unit,
  onExpand: (Boolean) -> Unit,
  modifier: Modifier = Modifier.fillMaxWidth(),
)
{
    Column(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
            Text(text = i18n(descriptionTextRes), style = textStyle)
            Spacer(modifier = Modifier.width(8.dp))
            Box {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                      text = selected,
                      style = textStyle,
                      modifier = Modifier.clickable(onClick = { onExpand(true) })
                    )
                    IconButton(onClick = { onExpand(true) }) {
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                    }
                }
                DropdownMenu(
                  expanded = expanded,
                  onDismissRequest = { onExpand(false) },
                ) {
                    options.forEach { name ->
                        DropdownMenuItem(
                          onClick = {
                              onSelect(name)
                              onExpand(false)
                          },
                          text = { Text(text = name) }
                        )
                    }
                }
            }
        }
    }
}



/**
 *  Input field that returns a string and is described and labelled by a res Int for internationalization
 */
@Composable
fun StringInputField(descriptionRes: Int, labelRes: Int, text: String, style: TextStyle = TextStyle(), modifier: Modifier = Modifier, onChange: (String) -> Unit)
{
    val focusManager = LocalFocusManager.current
    Row(
      modifier = Modifier.fillMaxWidth().then(modifier),
      verticalAlignment = Alignment.CenterVertically
    ) {
        Text(i18n(descriptionRes), style = style, modifier = Modifier.clickable {
            focusManager.clearFocus()
        })
        Spacer(modifier = Modifier.width(8.dp))
        StringInputTextField(labelRes, text, onChange = onChange)
    }
}

/**
 *  Input field that returns a string and is described and labelled by a res Int for internationalization
 */
@Composable
fun AddressInputField(descriptionRes: Int, labelRes: Int, text: String, style: TextStyle = TextStyle(), modifier: Modifier = Modifier, onChange: (String) -> Unit)
{
    Row(
      modifier = Modifier.fillMaxWidth().then(modifier),
      verticalAlignment = Alignment.CenterVertically
    ) {
        AddressInputTextField(labelRes, text, onChange)
    }
}

/**
 *  Input field that accepts decimal numbers and is described and labelled by a res Int for internationalization
 */
@Composable
fun DecimalInputField(descriptionRes: Int, labelRes: Int, text: String, style: TextStyle = TextStyle(), modifier: Modifier = Modifier, onChange: (String) -> Unit)
{
    val ia = remember { MutableInteractionSource() }
    // Track whenever we are inside a data entry field, because the soft keyboard will appear & we want to modify the screen based on soft
    // keyboard state
    LaunchedEffect(ia) {
        var entries=0
        try
        {
            ia.interactions.collect {
                //LogIt.info("WallyDataEntry interaction: $it")
                when (it)
                {
                    // Hover for mouse platforms, Focus for touch platforms
                    is HoverInteraction.Enter, is FocusInteraction.Focus ->
                    {
                        if (entries==0) UxInTextEntry(true)
                        entries++
                    }

                    is HoverInteraction.Exit, is FocusInteraction.Unfocus ->
                    {
                        entries--
                        if (entries==0) UxInTextEntry(false)
                    }
                }
            }
        }
        catch(e: CancellationException)
        {
            // LogIt.info("WallyDataEntry cancelled $entries")
            if (entries>0) UxInTextEntry(false)
        }
    }

    Row(
      modifier = Modifier.fillMaxWidth().then(modifier),
      verticalAlignment = Alignment.CenterVertically
    ) {
        Text(i18n(descriptionRes), style = style)
        Spacer(modifier = Modifier.width(8.dp))
        TextField(
          value = text,
          onValueChange = onChange,
          interactionSource = ia,
          label = { Text(i18n(labelRes)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth().wrapContentWidth(),

          colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
          ),
          textStyle = TextStyle(fontSize = 12.sp),
          keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = ImeAction.Done
          )
        )
    }
}

/**
 * Input field that returns a String
 */
@Composable
fun StringInputTextField(labelRes: Int, text: String, modifier: Modifier = Modifier, onChange: (String) -> Unit)
{
    val ia = remember { MutableInteractionSource() }
    val localFocusManager = LocalFocusManager.current
    // Track whenever we are inside a data entry field, because the soft keyboard will appear & we want to modify the screen based on soft
    // keyboard state
    LaunchedEffect(ia) {
        var entries=0
        try
        {
            ia.interactions.collect {
                //LogIt.info("WallyDataEntry interaction: $it")
                when (it)
                {
                    // Hover for mouse platforms, Focus for touch platforms
                    is HoverInteraction.Enter, is FocusInteraction.Focus ->
                    {
                        if (entries==0) UxInTextEntry(true)
                        entries++
                    }

                    is HoverInteraction.Exit, is FocusInteraction.Unfocus ->
                    {
                        entries--
                        if (entries==0) UxInTextEntry(false)
                    }
                }
            }
        }
        catch(e: CancellationException)
        {
            // LogIt.info("WallyDataEntry cancelled $entries")
            if (entries>0) UxInTextEntry(false)
        }
    }
    OutlinedTextField(
      value = text,
      onValueChange = onChange,
      label = { Text(i18n(labelRes)) },
      interactionSource = ia,
      modifier = Modifier.fillMaxWidth().then(modifier),
      keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
      keyboardActions = KeyboardActions(onNext = {
          localFocusManager.moveFocus(FocusDirection.Down)
      }),
      minLines = 2,
      colors = TextFieldDefaults.colors(
        focusedContainerColor = Color.Transparent,
        unfocusedContainerColor = Color.Transparent,
        disabledContainerColor = Color.Transparent,
      ),
      textStyle = TextStyle(fontSize = 14.sp),
    )
}

/**
 * Input field that returns a String
 */
@Composable
fun AddressInputTextField(labelRes: Int, text: String, onChange: (String) -> Unit)
{
    val ia = remember { MutableInteractionSource() }
    val localFocusManager = LocalFocusManager.current
    // Track whenever we are inside a data entry field, because the soft keyboard will appear & we want to modify the screen based on soft
    // keyboard state
    LaunchedEffect(ia) {
        var entries=0
        try
        {
            ia.interactions.collect {
                //LogIt.info("WallyDataEntry interaction: $it")
                when (it)
                {
                    // Hover for mouse platforms, Focus for touch platforms
                    is HoverInteraction.Enter, is FocusInteraction.Focus ->
                    {
                        if (entries==0) UxInTextEntry(true)
                        entries++
                    }

                    is HoverInteraction.Exit, is FocusInteraction.Unfocus ->
                    {
                        entries--
                        if (entries==0) UxInTextEntry(false)
                    }
                }
            }
        }
        catch(e: CancellationException)
        {
            // LogIt.info("WallyDataEntry cancelled $entries")
            if (entries>0) UxInTextEntry(false)
        }
    }
    OutlinedTextField(
      value = text,
      onValueChange = onChange,
      label = { Text(i18n(labelRes)) },
      singleLine = true,
      interactionSource = ia,
      modifier = Modifier.fillMaxWidth(),
      keyboardOptions = KeyboardOptions(autoCorrect = false, imeAction = ImeAction.Next),
      keyboardActions = KeyboardActions(onNext = {
          localFocusManager.moveFocus(FocusDirection.Down)
      }),
      colors = TextFieldDefaults.colors(
        focusedContainerColor = Color.Transparent,
        unfocusedContainerColor = Color.Transparent,
        disabledContainerColor = Color.Transparent,
      ),
      textStyle = TextStyle(fontSize = 12.sp),
    )
}

/**
 * Input field that returns a Kotlin Long
 */
@Composable
fun LongInputField(descriptionRes: Int, labelRes: Int, amount: Long, onChange: (Long) -> Unit)
{
    val ia = remember { MutableInteractionSource() }
    // Track whenever we are inside a data entry field, because the soft keyboard will appear & we want to modify the screen based on soft
    // keyboard state
    LaunchedEffect(ia) {
        var entries=0
        try
        {
            ia.interactions.collect {
                //LogIt.info("WallyDataEntry interaction: $it")
                when (it)
                {
                    // Hover for mouse platforms, Focus for touch platforms
                    is HoverInteraction.Enter, is FocusInteraction.Focus ->
                    {
                        if (entries==0) UxInTextEntry(true)
                        entries++
                    }

                    is HoverInteraction.Exit, is FocusInteraction.Unfocus ->
                    {
                        entries--
                        if (entries==0) UxInTextEntry(false)
                    }
                }
            }
        }
        catch(e: CancellationException)
        {
            // LogIt.info("WallyDataEntry cancelled $entries")
            if (entries>0) UxInTextEntry(false)
        }
    }
    Row(
      verticalAlignment = Alignment.CenterVertically
    ) {
        Text(i18n(descriptionRes))
        TextField(
          value =
            if (amount == 0L)
                ""
            else
                amount.toString(),
          onValueChange = {
              if (it.isEmpty() || it == "0")
                  onChange(0L)
              else
                  onChange(it.toLongOrNull() ?: amount)
          },
          label = { Text(i18n(labelRes)) },
          singleLine = true,
          interactionSource = ia,
          modifier = Modifier.width(180.dp),
          colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
          ),
          textStyle = TextStyle(fontSize = 12.sp),
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }
}


/**
 * Displays a confirm/dismiss dialog to users with optional confirm/dismiss button text and description
 */
@Composable fun ConfirmDismissNoteDialog(
  amount: BigDecimal,
  assets: List<AssetInfo>,
  displayed: Boolean,
  titleRes: Int,
  text: String,
  note: String,
  dismissRes: Int,
  confirmRes: Int,
  onDismiss: () -> Unit,
  onConfirm: (amount: BigDecimal) -> Unit
) {
    if (displayed) {
        AlertDialog(
          title = { Text(i18n(titleRes)) },
          text = {
              Column {
                  Text(text)
                  Text(note)
              }
          },
          confirmButton = {
              Button(onClick = { onConfirm(amount) }) {
                  Text(i18n(confirmRes))
              }
          },
          dismissButton = {
              Button(onClick = onDismiss) {
                  Text(i18n(dismissRes))
              }
          },
          onDismissRequest = onDismiss,
        )
    }
}

@Composable
fun WallyCardHeadlineContent(
  headline: String,
  content: String,
  cardModifier: Modifier = Modifier
) {
    Card(
      modifier = cardModifier.fillMaxWidth()
        .padding(vertical = 6.dp),
      shape = MaterialTheme.shapes.medium,
      colors = CardDefaults.cardColors(
        containerColor = Color.White,
      ),
      elevation = CardDefaults.cardElevation(
        defaultElevation = 4.dp
      )
    ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
              text = headline,
              style = MaterialTheme.typography.titleMedium,
              modifier = Modifier.padding(bottom = 4.dp)
            )

            Text(
              text = content,
              style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

@Composable
fun WallyCardContent(
  headline: String,
  cardModifier: Modifier = Modifier
) {
    Card(
      modifier = cardModifier.fillMaxWidth()
        .padding(vertical = 6.dp, horizontal = 12.dp),
      shape = MaterialTheme.shapes.medium,
      colors = CardDefaults.cardColors(
        containerColor = Color.White,
      ),
      elevation = CardDefaults.cardElevation(
        defaultElevation = 4.dp
      )
    ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
              text = headline,
              style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** A white card whose [title] sits on its top edge, at the left (like a fieldset's legend), so the title takes no room of its own.
 * [contentPadding]: around [content]; its top clears the half of the title that hangs into the card */
@Composable
fun EdgeTitledCard(title: String, modifier: Modifier = Modifier, contentPadding: PaddingValues = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp),
  outerPadding: Dp = 6.dp, content: @Composable ColumnScope.() -> Unit)
{
    Box(modifier.fillMaxWidth().padding(vertical = outerPadding)) {
        // The card starts halfway down the title, so the title straddles its edge
        Card(
          modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
          shape = MaterialTheme.shapes.medium,
          colors = CardDefaults.cardColors(containerColor = Color.White),
          elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(contentPadding), content = content)
        }
        Surface(
          modifier = Modifier.padding(start = 12.dp, end = 12.dp),
          shape = RoundedCornerShape(8.dp),
          color = Color.White,
          shadowElevation = 4.dp
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Normal, color = wallyPurple,
              modifier = Modifier.padding(horizontal = 8.dp))
        }
    }
}

// Wally options card that only accepts Enums as T
@Composable
fun <T> WallyOptionsCard(
  headline: String,
  options: List<T>,
  selectedOption: T,
  onOptionChanged: (T) -> Unit,
  optionToText: (T) -> String,
  /** Shown under the headline; null for none */
  description: String? = i18n(S.TpAssetInfoRequest),
  /** All the options on one line, rather than one per line */
  horizontal: Boolean = false,
) where T : Enum<*> {
    EdgeTitledCard(headline, contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 14.dp, bottom = 8.dp)) {
        WallyOptions(options, selectedOption, onOptionChanged, optionToText, description, horizontal)
    }
}

/** A choice of one of [options], as radio buttons, to put in a card of its own ([WallyOptionsCard]) or in a larger one.  [headline]: shown
 * above them as a subheading, if not null */
@Composable
fun <T> WallyOptions(
  options: List<T>,
  selectedOption: T,
  onOptionChanged: (T) -> Unit,
  optionToText: (T) -> String,
  /** Shown under the headline; null for none */
  description: String? = null,
  /** All the options on one line, rather than one per line */
  horizontal: Boolean = false,
  headline: String? = null,
) where T : Enum<*> {
    Column(Modifier.fillMaxWidth()) {
        if (headline != null) Text(
          modifier = Modifier.padding(horizontal = 12.dp),
          text = headline,
          style = MaterialTheme.typography.titleSmall
        )
        if (description != null) Text(
          modifier = Modifier.padding(horizontal = 16.dp),
          text = description,
          style = MaterialTheme.typography.bodyMedium
        )

        @Composable
        fun optionItem(option: T, modifier: Modifier)
        {
            Row(
              modifier = modifier.clickable{ onOptionChanged(option) },
              verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                  selected = option == selectedOption,
                  onClick = { onOptionChanged(option) }
                )
                Text(
                  modifier = Modifier.clickable{ onOptionChanged(option) },
                  text = optionToText(option),
                  style = MaterialTheme.typography.bodyMedium,
                  maxLines = 1,
                  softWrap = false  // each choice keeps its words on one line; the row gives it the room it needs
                )
            }
        }

        if (horizontal)
        {
            // Each choice is as wide as its words (not an equal share, which wraps a long one beside short ones); the spare room is
            // spread between them
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceEvenly) {
                options.forEach { optionItem(it, Modifier) }
            }
        }
        else options.forEach { optionItem(it, Modifier.fillMaxWidth().padding(horizontal = 4.dp)) }
    }
}

/**
 * Like clickable, but not fired by a drag: a touch that moves farther than the touch slop is a scroll, not a click (on iOS a slow drag in a
 * list could otherwise also open the item it started on).  [scrolling]: whether the enclosing list is scrolling, e.g. still flinging.
 */
@Composable
fun Modifier.dragSafeClickable(scrolling: () -> Boolean = { false }, onClick: () -> Unit): Modifier
{
    val slop = LocalViewConfiguration.current.touchSlop
    val dragged = remember { BooleanArray(1) }  // not state: nothing is drawn from it
    return this.pointerInput(Unit) {
        // Watches (in the Initial pass, before clickable sees the release) without consuming anything, so the list still scrolls
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            dragged[0] = false
            do
            {
                val ev = awaitPointerEvent(PointerEventPass.Initial)
                val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                if ((ch.position - down.position).getDistance() > slop) dragged[0] = true
            } while (ch.pressed)
        }
    }.clickable { if (!dragged[0] && !scrolling()) onClick() }
}

/** Animate this value to [end], in the background.  This is a coroutine, not a job in the app's thread pool, so that an animation does not
 * hold a thread between its steps, and does not have to wait for other jobs to finish.
 * @param setIfCurrent performs each step: it must call the passed function (which sets the value) and return true, or return false if this
 * animation was replaced by a newer one, which ends this one.  Otherwise two that overlap leave whichever value is set last. */
fun MutableStateFlow<Int>.interpolate(timeMs: Int, start: Int?=0, end: Int, setIfCurrent: (() -> Unit) -> Boolean = { it(); true })
{
    val FRAME_TIME = 20  // how
    val numSteps = timeMs/FRAME_TIME
    val st = start ?: value
    val delta = end-st
    val incr = delta.toFloat()/(numSteps+1)
    var cur:Float = st.toFloat()
    val scope = wallyApp?.coMiscScope ?: return  // if its null we are exiting
    later(scope + Dispatchers.Default) {
        for (i in 0 until numSteps)
        {
            cur = cur + incr
            if (!setIfCurrent { this.value = cur.toInt() }) return@later
            delay(FRAME_TIME.toLong())
        }
        setIfCurrent { this.value = end }
    }
}