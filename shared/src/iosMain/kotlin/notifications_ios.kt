package info.bitcoinunlimited.www.wally

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import org.nexa.libnexakotlin.GetLog
import org.nexa.libnexakotlin.laterJob
import org.nexa.threads.millisleep
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.UserNotifications.*
import platform.darwin.NSObject
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.Volatile

private val LogIt = GetLog("BU.wally.notifications")

/*
 * Wally's notifications on iOS (see notify): shown when Wally is not the active app.
 *  - A request that needs the user: it sounds, and (if it can be approved without opening Wally) has an Approve action (a checkmark),
 *    which iOS only runs once the phone is unlocked.  Approved, it says "Accepted" right away, then goes.  Tapping it opens Wally.
 *  - Informational (e.g. a request approved automatically): grouped (one thread), and it goes after a while.  It sounds unless the
 *    "quiet info notifications" setting is on: then it is delivered quietly (passive).
 */

private const val REQUEST_CATEGORY = "wallyRequest"
private const val APPROVABLE_REQUEST_CATEGORY = "wallyApprovableRequest"
private const val APPROVE_ACTION = "wallyApprove"
private const val INFO_THREAD = "wallyActivity"
private const val ID_PREFIX = "wally-"
private const val TITLE_KEY = "wallyTitle"
private const val BODY_KEY = "wallyBody"

/** Is Wally the active app (in front, on screen)?  Kept up to date from UIKit's notifications (see setupIosNotifications), since
 * UIApplication's state may only be read on the main thread, and notify is called from any. */
@Volatile private var iosAppActive = false

private val nextNotificationId = AtomicInt(1)

/** The replaceable notification (the request awaiting the user's decision: see notify's replace), or -1 */
@Volatile private var replaceableNotificationId = -1

@Volatile private var notificationsSetUp = false

private fun center(): UNUserNotificationCenter = UNUserNotificationCenter.currentNotificationCenter()

/** Handles the user's response to a notification (tapping it, or its Approve action).  The center keeps a weak reference: this keeps it. */
private val notificationDelegate = WallyNotificationDelegate()

/**
 * Get notifications going: ask the user's permission (the first time), register the request categories (Approve), take the user's
 * responses, and follow whether Wally is the active app.  Call on the main thread, as the UI is made (see MainViewController).
 */
@OptIn(ExperimentalForeignApi::class)
fun setupIosNotifications()
{
    iosAppActive = true  // the UI is being made, in front
    if (notificationsSetUp) return
    notificationsSetUp = true
    val nc = NSNotificationCenter.defaultCenter
    nc.addObserverForName(UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue) { _ -> iosAppActive = true }
    nc.addObserverForName(UIApplicationWillResignActiveNotification, null, NSOperationQueue.mainQueue) { _ -> iosAppActive = false }

    val c = center()
    c.delegate = notificationDelegate
    c.requestAuthorizationWithOptions(UNAuthorizationOptionAlert or UNAuthorizationOptionSound) { granted, err ->
        if (!granted) LogIt.info("notifications not allowed: ${err?.localizedDescription}")
    }
    val approve = UNNotificationAction.actionWithIdentifier(APPROVE_ACTION, i18n(S.NotifApprove), UNNotificationActionOptionAuthenticationRequired,
      UNNotificationActionIcon.iconWithSystemImageName("checkmark"))
    c.setNotificationCategories(setOf(
      UNNotificationCategory.categoryWithIdentifier(APPROVABLE_REQUEST_CATEGORY, listOf(approve), listOf<Any>(), UNNotificationCategoryOptionNone),
      UNNotificationCategory.categoryWithIdentifier(REQUEST_CATEGORY, listOf<Any>(), listOf<Any>(), UNNotificationCategoryOptionNone)))
}

private fun identifierOf(id: Int) = ID_PREFIX + id

private fun idOf(identifier: String): Int? = if (identifier.startsWith(ID_PREFIX)) identifier.removePrefix(ID_PREFIX).toIntOrNull() else null

/** Post (or replace) notification [id] */
private fun post(id: Int, content: UNNotificationContent)
{
    center().addNotificationRequest(UNNotificationRequest.requestWithIdentifier(identifierOf(id), content, null)) { err ->
        if (err != null) LogIt.info("cannot post notification $id: ${err.localizedDescription}")
    }
}

private fun remove(id: Int)
{
    center().removeDeliveredNotificationsWithIdentifiers(listOf(identifierOf(id)))
    center().removePendingNotificationRequestsWithIdentifiers(listOf(identifierOf(id)))
}

/** The iOS notify: see notify (utils.kt) */
fun iosNotify(title: String, content: String, replace: Boolean, informational: Boolean, approve: (() -> Boolean)?): Int
{
    // Not until Wally's UI has set notifications up (not in tests, which have no app bundle for the notification center, nor in background-only
    // launches); and not while Wally is in front: it shows its own alerts
    if (!notificationsSetUp || iosAppActive) return -1
    val c = UNMutableNotificationContent()
    c.setTitle(title)
    c.setBody(content)
    val id: Int
    if (informational)
    {
        id = nextNotificationId.addAndGet(1)
        c.setThreadIdentifier(INFO_THREAD)
        if (infoNotificationsQuietSetting()) c.setInterruptionLevel(UNNotificationInterruptionLevel.UNNotificationInterruptionLevelPassive)
        else
        {
            c.setSound(UNNotificationSound.defaultSound)
            c.setInterruptionLevel(UNNotificationInterruptionLevel.UNNotificationInterruptionLevelActive)
        }
    }
    else
    {
        // (the request awaiting the user's decision replaces the one before it, as on Android)
        id = if (replace && (replaceableNotificationId != -1)) replaceableNotificationId else nextNotificationId.addAndGet(1)
        if (replace) replaceableNotificationId = id
        c.setSound(UNNotificationSound.defaultSound)
        c.setInterruptionLevel(UNNotificationInterruptionLevel.UNNotificationInterruptionLevelActive)
        c.setCategoryIdentifier(if (approve != null) APPROVABLE_REQUEST_CATEGORY else REQUEST_CATEGORY)
        c.setUserInfo(mapOf<Any?, Any?>(TITLE_KEY to title, BODY_KEY to content))
        if (approve != null) NotificationApprovals.register(id, approve) else NotificationApprovals.forget(id)
    }
    post(id, c)
    if (informational) laterJob {
        millisleep(INFO_NOTIFICATION_TIMEOUT_MS.toULong())
        remove(id)
    }
    return id
}

/** The iOS denotify: see denotify (utils.kt) */
fun iosDenotify(id: Int): Boolean
{
    if ((id == -1) || !notificationsSetUp) return false
    if (replaceableNotificationId == id) replaceableNotificationId = -1
    // Approved from the notification itself (which leaves the request's screen): it stays, to say so, and removes itself after
    if (NotificationApprovals.isApproving(id)) return true
    NotificationApprovals.forget(id)
    remove(id)
    return true
}

/** The user approved notification [id]'s request from it (its Approve action): say so right away ("Accepted"), approve it, and remove the
 * notification (a moment later if it was approved; at once if not: the user is told why).  [done] when finished. */
private fun approveFromNotification(id: Int, title: String, body: String, done: () -> Unit)
{
    val approve = NotificationApprovals.take(id)
    if (approve == null)
    {
        remove(id)
        done()
        return
    }
    // First, the notification says so (the same notification, updated: no sound, and no Approve any more)
    val c = UNMutableNotificationContent()
    c.setTitle(acceptedNotificationTitle(title))
    c.setBody(body)
    c.setInterruptionLevel(UNNotificationInterruptionLevel.UNNotificationInterruptionLevelPassive)
    post(id, c)
    // Approving may use the network (e.g. sending a payment): not on the main thread
    laterJob {
        try
        {
            val approved = try { approve() } catch (e: Exception) { LogIt.info("approving notification $id's request: $e"); false }
            if (approved) millisleep(APPROVED_NOTIFICATION_SHOWN_MS.toULong())
            remove(id)
        }
        finally
        {
            NotificationApprovals.done(id)
            done()
        }
    }
}

class WallyNotificationDelegate : NSObject(), UNUserNotificationCenterDelegateProtocol
{
    /** The user tapped a notification (Wally opens) or its Approve action */
    @ObjCSignatureOverride
    override fun userNotificationCenter(center: UNUserNotificationCenter, didReceiveNotificationResponse: UNNotificationResponse,
      withCompletionHandler: () -> Unit)
    {
        val request = didReceiveNotificationResponse.notification.request
        val id = idOf(request.identifier)
        if ((didReceiveNotificationResponse.actionIdentifier == APPROVE_ACTION) && (id != null))
        {
            val info = request.content.userInfo
            approveFromNotification(id, (info[TITLE_KEY] as? String) ?: request.content.title, (info[BODY_KEY] as? String) ?: request.content.body,
              withCompletionHandler)
        }
        else withCompletionHandler()  // tapped: iOS brings Wally forward, on the request's screen
    }

    /** A notification while Wally is in front: not shown (Wally shows its own alerts) */
    @ObjCSignatureOverride
    override fun userNotificationCenter(center: UNUserNotificationCenter, willPresentNotification: UNNotification,
      withCompletionHandler: (UNNotificationPresentationOptions) -> Unit)
    {
        withCompletionHandler(0u)
    }
}
