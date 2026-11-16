//
//  LifecycleUITests.swift
//  iosAppUITests
//
//  B8 — Background -> foreground (iOSApp.swift scenePhase). Backgrounding and
//       reactivating must restore state without crashing.
//  B9 — Lock-on-background -> PIN on resume. iOSApp.swift now calls
//       MainViewControllerKt.iosOnBackground()/iosOnForeground() from its
//       scenePhase handler, so the accounts lock after the same delays Android
//       uses (LOCK_IF_PAUSED_FOR_MILLIS in the background, or
//       LOCK_IF_SCREEN_OFF_FOR_MILLIS after the device locks). A UI test cannot
//       wait ten minutes in the background, so the test stays skipped; the lock
//       timing is covered by AppTest.onUiShownLocksOnlyAfterTheHiddenDelay
//       (commonTest) and the unlock dialog by AccountLockTest.
//

import XCTest

final class LifecycleUITests: XCTestCase {

    private var app: XCUIApplication!

    override func setUpWithError() throws {
        continueAfterFailure = false
        app = XCUIApplication()
    }

    override func tearDownWithError() throws {
        app = nil
    }

    /// B8 — Backgrounding then foregrounding restores the Home screen state.
    func testBackgroundThenForegroundRestoresState() throws {
        XCTAssertTrue(app.launchAndWaitForHome(), "App did not reach Home screen")

        // Capture a piece of state that should survive the round trip.
        let balance = app.staticTexts["AccountPillBalance"]
        XCTAssertTrue(balance.waitForExistence(timeout: 20), "Balance not shown before backgrounding")

        // Send to background via the Home button, then reactivate.
        XCUIDevice.shared.press(.home)
        XCTAssertTrue(app.wait(for: .runningBackground, timeout: 10),
                      "App did not enter the background")

        app.activate()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 10),
                      "App did not return to the foreground")

        // State is restored and the app is still interactive.
        XCTAssertTrue(app.homeSentinel.waitForExistence(timeout: 20),
                      "Home screen was not restored after foregrounding")
        XCTAssertTrue(app.staticTexts["AccountPillBalance"].exists,
                      "Account balance missing after foregrounding")
    }

    /// B9 — Lock on background -> PIN prompt on resume.
    /// Skipped: the accounts lock only after LOCK_IF_PAUSED_FOR_MILLIS (10 min)
    /// in the background, which is too long for a UI test (see file header).
    func testPinPromptAfterBackground() throws {
        throw XCTSkip("""
            The accounts lock only after 10 minutes in the background (or 20 s \
            after the device locks), which is too long to wait in a UI test. \
            The lock timing is covered by AppTest (commonTest) and the unlock \
            dialog logic by AccountLockTest (commonTest).
            """)
    }
}
