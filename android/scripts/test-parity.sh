#!/bin/bash
# Fails when an iPhone test has no Android twin of the same name, outside the list below.
# The Swift tests are the spec, so each is ported under its own name (testReadsTheConnectorsEscapes
# in Kotlin as in Swift), and a test added on one side shows up here.
#
#   android/scripts/test-parity.sh
#
# The Swift tests are read from the commit OVENLIGHT_SWIFT_SPEC names, this tree's HEAD by
# default.
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
spec="${OVENLIGHT_SWIFT_SPEC:-HEAD}"

# Swift tests with no Kotlin twin, each with its reason.
excluded() {
  sed 's/#.*//' <<'EOF' | awk 'NF { print $1 }'
testTheShareSheetClosesOnce                     # iOS presentation only: Android has its own Save, Share and Open sheet
testOnlyAShownSheetTakesItsFiles                # iOS presentation only, as above
testAppReplacedByAppStaysOnScreen               # SwiftUI only: a replaced cover's onDismiss
testSheetsReplaceEachOther                      # SwiftUI only: a replaced sheet's onDismiss
testSigningOutAsksInAnAlert                     # iPhone only: Android's Confirmation has always been an AlertDialog (LauncherView.kt)
testUseADifferentAccountAsksAgainRightAfterCancel # iPhone only: it pins how SwiftUI holds back a presentation, which Android's dialog doesn't have
testAnAskRightAfterAnAlertWentWaits             # iPhone only: the wait works around SwiftUI holding back an alert asked for right after one went, which Android's dialog doesn't have
testAWaitingAskLandsOnlyOnTheScreenItWasAskedOn # iPhone only, as above: the wait's check of the screen in front
testAWaitOnANodeEndsAtTheFirstOfTwoChanges      # Combine only: objectWillChange read as an async sequence traps on a second change
testASessionHeldAcrossAStopStillTakesRequests   # URLSession only: a request on an invalidated session ends the app; Android never invalidates its OkHttp clients
testOnlyTheAppsOwnPagesOpenAPopupInPlace        # Android opens no popups: setSupportMultipleWindows(false)
testAPageCantAnswerForItsViewport               # WebView has no script world apart from the page's: PageLook checks what comes back instead
testAShareDuringADownloadWaitsForAnEndedPageToShow    # Android: an ended renderer's view can't load again: it goes as the app opens, download and all (WebViewPool.page), so the share starts in the new page (testAShareReachesAPageWhoseProcessEndedWhileAway)
testAShareWaitingOutADownloadThatEndsGoesToTheNewView # Android: no share waits out a download, as above
testAShareWaitingForTheGateLeavesThePageItsDownAnswer # iPhone only: WebView can't cancel a response, and Android's down answer already fails only a started share (AppPage.shareLoadFailed)
testAShareWaitingForTheGateOutlastsThePagesOwnNavigation # iPhone only: WebKit's response and redirect callbacks end a share, and Android's ends only at its next load (AppPage.loadStart)
testAShareWaitingForTheGateOutlastsThePagesCancelledNavigation # iPhone only, as above: WebKit's cancelled navigation callback
testASignOutsLogoutGoesThroughAFreshNodeWhenTheOldOneIsGone # iPhone only: TailscaleKit's loopback listener, which can die while iOS suspends Ovenlight (Android's local API is in memory, through tsnet)
testAStepEndingAsItsWatchWakesIsntStuck       # iOS only: Swift's watch is checked with isCancelled after it wakes; a cancelled Kotlin watch never resumes past its delay (MembershipNode.inOrder)
testAnEndlessAddressGoesNowhere                 # Chromium loads no address past 2 MB, and Android hands on none past 64 KB (testAnOversizedAddressLeavesOvenlightRunning)
testBlocksLoopbackAndLocalAddressesOnly         # iOS only: WebKit loads loopback and the phone's own address past the proxy; Android's proxy refuses them (proxy_test.go)
testTheRulesCompile                             # iOS only, as above: WebKit's content rule list
testPagesAndTheirFramesHaveNoWebTransport       # iOS only: WebKit sends WebTransport past the proxy on iOS 26, Chromium refuses it behind one
testRedirectsToAddressesComeBackAndNamesFollow  # iOS only, as above: a redirect could take URLSession to them past the proxy
testATakenBackDownloadHoldsItsPlaceForHalfAMinute  # iOS only: WebKit leaks a process assertion for each download a later navigation replaced; Android's DownloadListener holds none
testPlainHTTPToATailnetNameIsRefused            # iPhone only: the App Transport Security exception for ts.net that Keep Warm needs; Android's proxy refuses plain HTTP (405, TestOnlyAConnectIsChallenged)
testParsesARequestHead                          # iPhone only: WebView hands a copy its requests parsed, and Android has no HTTP parser
testANoContentReplySendsNoBody                  # iPhone only: Android hands WebView each answer and writes no reply bytes
testLeavesOutANoContentEntryWithABody           # iPhone only, as above: the connector never writes a body for a 204 and keeps no 304
testABindingReadWithoutItsDefaultsIsKeptAndPutsNothing # iPhone only: UserDefaults can read empty at a prewarmed launch, and Android's binding is one sealed file whose read failure is its own result (testARecordThatWontOpenSendsNothing)
testABindingWhoseDefaultsWereLostIsTrustedAgainInFront # iPhone only: the binding's defaults flag beside its Keychain item, and Android's binding is one sealed file with no flag to lose
testABindingThatWontReadNowIsKeptAndClaimsNothing # iPhone only: the Keychain's status split, which Android's sealed binding file covers in testARecordThatWontOpenSendsNothing's binding phase
testAKeychainReadThatFailsLeavesTheRemovalOwed # iPhone only: a Keychain key names no host, so a later sweep finds the connector to tell from the hosts remembered beside the keys, and Android's keys file keeps each key's host with it
testTheBindingIsKeptInTheAppsOwnKeychainGroup # iPhone only: the notification extension shares a Keychain group with the app, and Android has no extension process, its binding a sealed file in the app's own noBackupFilesDir
testACertificateForTheHostOnly                  # iPhone only: Android's copy needs no certificate, since shouldInterceptRequest serves it
testTheKeychainServesIt                         # iPhone only, as above
testEachIdentityWithTheCertificateItServes      # iPhone only, as above
testOnlyTheCopyServersCertificateForTheAppsHost # iPhone only, as above
testAKeyAndCertificateLeftInTheKeychainGoWithTheNextIdentity # iPhone only, as above
testTheLaunchSweepTakesOnlyALeftoverKeyAndCertificate # iPhone only, as above
testTheRuleListsOfAppsGoneAreSwept              # iPhone only: Android keeps no rule list, since its interceptor fences the copy (testCopyContentRulesLetOnlyTheAppsAddressThrough)
testOnlyASleepAlertThatSoundsIsTimeSensitive   # iPhone only: a Focus's time-sensitive interruption level; Android's sleep alert channel sets how it sounds
testTheCopyIsRefusedWithoutItsTrust             # iPhone only: Android has no trust step, and a view serves only its own session's copy (testOnlyTheAppsOwnHost)
testOnlyTLSGoesThrough                          # iPhone only: the front proxy. Android's proxy takes CONNECT only, and a page's http:// gets 405 (TestOnlyAConnectIsChallenged)
testALongPressOnALinkCanOnlyCopyIt             # iPhone only: WKWebView's link preview and its Safari sheet; Android's WebView shows no link preview
testASignInClosedJustAfterLoggedInStillReachesTheMachinesPage  # SwiftUI only: the sign-in sheet's onDisappear routing
testTheJoinSheetCancelsOnlyAJoinNotRunning      # iPhone only: a sheet bar's Cancel or Done; Android's join page has one Close in its bar
testTheFrontProxyWantsItsCredential             # iPhone only: no front proxy. The one proxy's credential: ProxyAuthTests.kt, TestOnlyAConnectIsChallenged
testTheFrontProxySaysWhetherACallReachedTheComputer  # iPhone only: no front proxy. The one proxy says it: proxy_test.go, TestTheProxySaysWhetherAnAppsCallReachedItsHost
testACallLeftUnansweredSaysItDidntReachTheComputer   # iPhone only, as above: proxy_test.go, TestAnUnansweredCallOnAnOpenTunnelSaysSo
testNothingOvenlightStoresGoesIntoABackup       # iPhone only: Android makes no backup at all (allowBackup="false")
testASocksTargetsNameIsTheNormalizedHost        # iPhone only: the front proxy's SOCKS5 target. Android's one proxy takes CONNECT and reports a call's host as it resolved it (proxy_test.go, TestTheProxyReportsACallsHostAsItResolvedIt)
testANewListenerTakesANewCredential             # iPhone only: Android's listener never restarts, and the process ends (TestTheProcessEndsWhenTheListenerStops)
testComingToTheFrontReplacesAFrontProxyThatStoppedAnswering # iPhone only: no front proxy, and Android's one listener never restarts, as above
testARetriedLoadReplacesAFrontProxyThatStoppedAnswering     # iPhone only, as above
testAFrontProxyThatTakesConnectionsAndNeverAnswersIsReplacedInTime # iPhone only, as above
testAStopWhileTheFrontProxyIsCheckedStands                  # iPhone only, as above
testTheCopyServerServesOnlyItsFrontProxy        # iPhone only: no copy server or port, since the copy is answered inside the app's own web view
testAConnectionArrivingAsTheCopyServerStopsIsClosed # iPhone only, as above
testOnlyABarDownOneSideHasAnEdge               # iPhone only: the iPhone Duo's cover runs its status bar down one side; Android's light follows the camera cutout (LightSource.of)
testTheLightStopsAtABarDownOneSide             # iPhone only: the light stops at the iPhone Duo's status bar down one side, and Android has no Duo layout
testTheDrawnLightIsGonePastTheBar              # iPhone only, as above
testTheCoversLightIsEvenAboutTheContentsMiddle # iPhone only, as above
testOnlyAnIPhoneOnItsSideIsOnItsSide           # iPhone only: it moves the lock's name clear of the Face ID box, and Android's unlock prompt has no box in the middle
testOnItsSideTheNameSitsAboveTheFaceIDBox      # iPhone only, as above
testOnAShortScreenOnItsSideTheLockStillSaysItIsLocked # iPhone only, as above
testTheBandHoldsTheHandleOnlyWhereTheStatusBarLeavesNoRoom # iPhone only: the handle under an island and the top iOS keeps for the status bar; Android's band holds the handle below the status bar on every phone (ChromeHandleHeight)
testTheCornerControlsStartBelowTheTopTheStatusBarKeeps # iPhone only: the iPhone Duo's status bar runs down a side and the launcher's controls go in it; Android's status bar is always across the top, and the launcher's controls sit below it
testOpenTheControlsSitAtTheFootToo            # iPhone only, as above
testABarOnTheLeftMirrorsTheControls            # iPhone only, as above
testTheControlsInTheBarTakeTheirTaps           # iPhone only, as above
testOnItsSideTheControlsRiseToTheFirstRow      # iPhone only, as above
testEditingPutsAddAppAndDoneInTheBar           # iPhone only, as above
testAControlAloneStandsAtTheFoot               # iPhone only, as above
testTheControlsStayClearOfTheLongestGlyphs     # iPhone only, as above
testAKeyboardLeavesTheControlsInPlace          # iPhone only, as above
testTheStatusAtTheFootInsetsNothingWhileItShowsNothing # iPhone only: the status goes to the foot only beside the iPhone Duo's status bar down a side, and Android has no Duo layout
testTheStatusAtTheFootHidesWhileEditing        # iPhone only, as above
testTheBandTakesThePagesBackgroundWithoutAThemeColor # iPhone only: WKWebView's under-page color, which a transparent view reports as WebKit's default. Android's band reads the page's background through script (AppChrome.kt)
testOpensWhatTheConnectorSealed                # Android seals with the Go core, whose library loads only on a phone: android/core's TestOpensTheMailboxVectors and TestOpensThePushVectors open the same vectors through the same functions
testTheTrialReminderAutoRenewAndExpiry         # StoreKit only: Play gives a purchase no expiry, so Android times its reminders from the free month this phone bought (testTheTrialRemindersComeSeventeenAndThreeDaysBefore)
testTheTrialRemindersTapWaitsForAHold          # iPhone only: Android's reminder tap opens Pilot Light through the hold an Offline Alert's tap waits for (AppModel.openReminder)
testATapIsAnsweredOnTheMainThread              # iPhone only: the completion handler is UIKit's, which stops the app when it comes off the main thread for a tap that launched or resumed it
testAShownNotificationIsAnsweredOnTheMainThread # iPhone only, as above: the handler for a notification shown in front is answered the same way
testWhoPaysAndTheFreeMonthShowAboveThePlans    # iPhone only: Android's pinned plans are taller, so at 360 dp only the reasons fit above them (FitTests)
testThePlansScrollToTheirEndWithoutAStall      # iPhone only: StoreKit's SubscriptionStoreView measures the page again under a pinned bar that takes the height it's offered
testThePlansShowTheirPaperPastEitherEndOfTheirScroll # iPhone only: StoreKit's store scrolls the page's paper with the page. Android's page scrolls over the screen's own background, and its overscroll stretches or glows instead of opening a gap
testTheStoreKitFileOffersWhatTheAppAsksFor     # StoreKit only: Play Console holds the plans, which the phone reads from Play (testThePlansComeFromPlaysOffers)
testOnlyAPaidPurchaseOffersARefundAndAGrantedOneTurnsPilotLightOff # StoreKit only: Apple's refund sheet has no Play twin, and Android's row asks the relay (testARefundRequestCarriesTheOrderAndEndsThePurchaseHere)
testThePlanLineNamesThePlanAndItsPrice         # Play Billing's Purchase names no base plan, so Android's subscriber screen has no plan line
testAPlanThatWontRenewSaysTheDayItEnds         # iPhone only, as above: no plan line on Android
testAPaidPlanThatWontRenewPublishesItsEnd      # StoreKit only, as above: the end the plan line gives
testARenewalThatFailsReadsAsLapsing            # StoreKit only: SKTestSession's billing grace and retry. Android reads Play's hold from the purchase's state (testAHeldSubscriptionCanBeFixedFromTheApp), and its row and page say On while another purchase covers, as the iPhone's do in retry (testSettingsPilotLightRowSaysWhatIsWrong, testAHeldSubscriptionReadsAsOnWhileAnotherStoreCovers). Play gives the phone no grace state, so Android says nothing in grace. A computer holding the purchase in retry covers nothing, as a held one doesn't (testAHeldSubscriptionAComputerStillCountsReadsAsOff)
testAGuestNodeGoesOnceNothingHoldsIt           # iPhone only: ARC's retain cycle. The JVM's collector frees a node its own handlers capture (GuestManager.wire)
testAPurchaseTheScreenNeverHearsEndGoesWithIt  # iPhone only: StoreKit's store view holds its plans up until the purchase it began ends. Play's sheet is its own, and a purchase it took is found at the next return (PilotLight.cameToFront)
testOnlyARevokedLatestTransactionEndsAPurchase  # Android has no on-device revocation signal: Play Billing drops a refunded purchase as it drops another account's, so only the computer's 402 uncovers (offer design, Refund residual)
testThePrivacyManifestDeclaresWhatLeavesThePhone  # iPhone only: Apple's privacy manifest. Play's Data safety answers live in Play Console
testRememberedComputersOutlastALaunchBeforeTheFirstUnlock  # iPhone only: iOS prewarms Ovenlight before the first unlock, when UserDefaults reads nothing; Android starts no app that isn't direct-boot aware
testAnotherAppsViewReachesTheHostLiveWhileItsCopyShows  # iPhone only: no front proxy. Android routes per view by interception (shouldInterceptRequest)
testARefusedWriteOverTheLimitGetsItsAnswer      # iPhone only: WebView never hands a copy a request's body, which the copy server reads and drops
testCopyMissesLoadOverHostileValues            # iPhone only: Android's counts are Ints that wrap without trapping, and the connector drops a negative count
testALockedPageNeitherChecksNorLooks            # iPhone only: on Android the lock takes the page out of composition, which ends both
testLockingSuspendsAPagesMedia                  # iPhone only: on Android the lock takes the page out of composition, and its offScreen's WebView.onPause pauses its audio and video
testTheEmptyPageStaysOutOfTheBackForwardCache   # iPhone only: WebView keeps no back-forward cache
testBackDoesntBringTheCopysOwnDocumentToTheLiveApp     # iPhone only, as above
testForwardDoesntBringTheCopysOwnDocumentToTheLiveApp  # iPhone only, as above
testBackDoesntBringALivePageIntoItsCopy                # iPhone only, as above
testBackGoesBetweenTheCopysOwnPages                    # iPhone only, as above
testBackGoesBetweenLivePagesAfterACopy                 # iPhone only, as above
testTheCopysPageComesAfterABackRefusedAsItOpens        # iPhone only, as above
testBackDoesntBringALivePageThatMovedAsItsCopyOpened   # iPhone only, as above
testTheCopysPageComesAfterTheLivePageStepsBackAsItOpens  # iPhone only, as above
testTheCopysPageComesAfterAStepBackAsItLoads           # iPhone only, as above, and WebView refuses no step
testReloadLoadsACopysPageThatStepsBackAtEveryLoad      # iPhone only, as above
testTheCopysPageComesAfterThePagesProcessEndsAsItOpens   # iPhone only: Android starts over in a new view when the renderer goes (onRenderProcessGone)
testStoppedDialogsStayStoppedThroughANewView    # iPhone only: Android holds the dialogs' stop in each app's RendererEnds.Rule, which every page the pool makes for it shares
testAnEndOutOfItsWindowDuringADownloadLoadsOnlyBackInIt  # iPhone only: WebKit's end of a view out of its window. Android's page whose renderer goes while it downloads unseen waits as rendererGone, and the pool replaces it once its downloads end (AppPage.onRenderProcessGone)
testAnEndUnderTheCoverOrTheLockLoadsOnlyOnceThePageShows  # iPhone only: the lock screen and the privacy cover are iPhone windows over the page. On Android the lock takes the page out of composition (testALockedPageNeitherChecksNorLooks)
testACopyWhosePageEndsUnderTheLockGoesLiveOnceUnlocked  # iPhone only, as above
testTryAgainsLookGoesOnPastAnUnseenEnd         # iPhone only: on Android a page whose renderer goes gets a new view, and its copy's look starts over with it (AppPage.onRenderProcessGone)
testLaunchClearsTheSafariViewDataUnlessATailscaleSheetIsUp  # iPhone only: Ovenlight can't clear a browser's data on Android, so a page's tabs are ephemeral where the browser offers it (testOnlyTheSignInsTabsShareTheBrowsersSession)
testPushKeysAreStoredUnderAHashOfTheHost       # iPhone only: the Keychain outlives Ovenlight; Android's push keys are a file in noBackupFilesDir, deleted with the app
testAWaitingQuietWindowWithAProblemStaysOnScreen  # iPhone only: Android's picker keeps OK off while a window has a problem, so none leaves it (testTheSheetSaysWhyAQuietWindowWontSave)
testACoverAnswerFromBeforeACrossingCantEndIt  # iPhone only: the iPhone's crossing flag read as the cover's answer lands. Android drops a look begun before the copy opened by comparing AppPage's unloads count, which onPageStarted's unload moves as the empty page starts, and no device test can time a busy renderer across the copy opening
testABindingKeptAsOvenlightEndsAfterItsKeychainWrite  # iPhone only: the Keychain write and the folder's mark are two writes, which Ovenlight can end between. Android's push binding is one sealed file written whole (PushKeys.bind, CopyStore.write)
testOpeningAndClosingACopyLeaveTheMainActorFreeWhileTheStoreIsLocked  # iPhone only: a test holds the store's lock through the iPhone's DEBUG holdingFetchCount. Android's lock is private to CopyStore: it counts fetches up under it inside Dispatchers.IO (KeepWarmSession.start) and down with no lock (CopyStore.fetching)
testADownloadStartsUnderTheAskForMoreFiles     # iPhone only: its ask past a few sheets in a row, which lists the files waiting. Android has no such ask: its way out sits on the page's own dialogs in the run, and none is a cover (testADownloadStartsUnderThePagesOwnDialog)
testAPageUnderThePrivacyCoverIsNotOnTop        # iPhone only: on Android an inactive Ovenlight is a paused activity, where a page can't act (testNothingOpensWhileOvenlightIsAway)
testTheCoverComesDownWhenOvenlightIsActiveAgain  # iPhone only: the privacy cover is an iPhone window that UIKit's scene notices raise and lower; Android keeps Recents' screenshot off instead (MainActivity)
testReloadingAFormsResultDoesNotResendTheForm  # iPhone only: WebView's reload of a form's result never resends it, since WebViewClient.onFormResubmission, which Ovenlight leaves alone, answers dontResend
testWhatArrivedShowsQuietlyAndOpensNothingWhenTheExtensionIsOutOfTime  # iPhone only: the notification service extension's time limit. Android's FCM data message is drawn by the app itself, with no fallback text to deliver
testAnOlderRefreshFinishingLastLeavesTheNewerRenewalRead  # StoreKit only: Android reads no renewal apart from the purchase Play hands over, and its questions to Play take turns under one lock (PilotLightStore.restore)
testACancelledRefreshLetsTheNextOneRun  # StoreKit only, as above
testAStoreKitAnswerThatNeverComesLeavesEverythingAsItWas  # StoreKit only: Android bounds each answer from Play the same way in PlayBilling, as testAnAnswerPlayNeverGivesEndsAsAFailure shows
testAProductTheStoreDoesntGiveInTimeLeavesTheRestOfTheRead  # StoreKit only: Android reads Play's plans apart from the purchase (PilotLightStore.opened), and one Play doesn't give in time fails alone in PlayBilling (testAnAnswerPlayNeverGivesEndsAsAFailure)
testAPagesSafariViewWaitsForTheSignInToBeCleared  # iPhone only: Android's Custom Tabs have no Safari data to clear, since a page's tabs are ephemeral where the browser offers it (testOnlyTheSignInsTabsShareTheBrowsersSession)
testASignInTakenAwayWithItsAppStillGoes  # iPhone only, since SFSafariViewController shares one data store, while Android's page tabs are ephemeral Custom Tabs
testAPagesSafariViewAskedForDuringTheSignInsWaitWaitsForAClear  # iPhone only, since SFSafariViewController shares one data store, while Android's page tabs are ephemeral Custom Tabs
testAPagesSafariViewOpensOnlyOnClearedDataThroughAnyOrderOfEvents  # iPhone only, since SFSafariViewController shares one data store, while Android's page tabs are ephemeral Custom Tabs
testOutOfTimeTheExtensionHandsWhatItAlreadyOpened  # iPhone only: the notification service extension's time limit. Android draws its own notifications from FCM data messages
testEverySafariViewForgetsTheSignInAsItClosesButTheSignInPage  # iPhone only: the shared Safari view data. Android's other Custom Tabs are ephemeral where the browser offers it (testOnlyTheSignInsTabsShareTheBrowsersSession), and docs/security.md names the rest
testTheSignInPageHandsItsSignInToTheMachinesPage  # iPhone only, as above
testAPagesSafariViewForgetsTheSignInWhenWhatItSitsOnGoes  # iPhone only, as above
testAPagesSafariViewForgetsTheSignInAsItIsDismissed  # iPhone only, as above
testATappedNotificationForAnotherAppTakesThePagesSafariViewAway  # iPhone only, as above
testAnOvenlightLinkTakesThePagesSafariViewAway  # iPhone only, as above
testOpeningAnotherAppTakesThePagesSafariViewAway  # iPhone only, as above
testASheetOverTheAppTakesThePagesSafariViewAway  # iPhone only, as above
testClosingTheAppForGoodTakesThePagesSafariViewAway  # iPhone only, as above
testThePagesSafariViewStaysUnderTheLockWithItsSignIn  # iPhone only, as above
testEveryWebPageInSafariGoesThroughSafariController  # iPhone only, as above
testAnAppOpenedOverTheSignInOpensInsteadOfTheMachinesPage  # iPhone only: Android hands off as the sign-in tab returns, which already skips the Machines page once something else has opened (MainActivity.returnedFromTab)
testMessagesNotedAtOnceAreAllKept  # iPhone only: the extension's threads. Android's PushSeen holds one lock through each call (synchronized(PushSeen))
testAnAlertAndItsAllClearArrivingTogetherLeaveTheAlert  # iPhone only: the extension's threads, as above. Firebase hands the service one message at a time on a single thread that waits for each, and both orders of a tied pair are in testALateAllClearDoesntReplaceANewerAlert
testAFrameOfAnotherSiteCantReplaceThePageWithADataDocument  # iPhone only: drives WebKit's navigation delegate with a real frame. Android's shouldOverrideUrlLoading sees the same navigation as a main-frame request, which testNoDataDocumentLoadsInTheMainFrame refuses
testAMoveToTheDevicesOwnPersonsNameSaysTheyHaveIt  # iPhone only by name: Android checks the same words in its move sheet's test, testADeviceMovesToSomeoneElse
testTheSignInPageFollowsTheNodesLatestLink  # iPhone only: the sheet's Safari view swaps its page for a restarted node's new link. Android's sign-in is a Custom Tab no node restart reaches, since nodes start again only as Ovenlight comes back to the front (AppLifecycle), and that return closes the sheet (MainActivity.returnedFromTab), so Connect opens the node's link as it is then
testADisabledProminentButtonKeepsTheSystemsLabel  # iPhone only: its prominent style colors the label. Android's filled Buttons keep Material's own colors, disabled ones included, since none sets its content color
testAnEndOutOfItsWindowGivesTheAppsScreenANewView  # iPhone only: WebKit's end of a view out of its window. Android's end on screen always goes through WebViewPool.replace, whose revision gives the app's screen the new page (testACopyWhoseRendererGoesComesBackAsItWas), and a page that's off screen while downloading goes at the next open or when its downloads end
testAStoppedCopyStaysStoppedAsItsComputerComesBack  # iPhone only: one gate for every load into a page. Android's stop is the page itself: the pool makes the page after the third end stopped (WebViewPool.page, AppPage.failRenderer), and it never opens its gate, the only way to its copy or a load, until Try Again (testAPageWhoseRendererKeepsEndingStaysStoppedUntilTryAgain)
testAStoppedPageStaysStoppedThroughItsCopyAndItsComputer  # iPhone only, as above
testEveryPageLoadGoesThroughTheGate  # iPhone only: a source guard on WebCoordinator.start. Android's page loads sit in AppPage, PageEdges and the app's Back (AppHostView), and its stop is the stopped page above, not a gate on each load
testTryAgainOverAStoppedCopyGoesLiveThoughItsPageFailsAsItClears  # iPhone only: WebKit can report a navigation's start after Ovenlight's next load began, and Android has no navigation to lose. Its main-frame error during a clearing only ends the clearing, and a copy stays (AppPage.onReceivedError)
testARestartDuringTheLogoutStartsNoNode  # iPhone only: its forget hold. Android's restart during a logout waits its turn behind it, so its node starts once the old login is gone (testARestartDuringTheLogoutStartsItsNodeOnlyOnceTheOldLoginIsGone)
testAChangeAnsweredAfterASignOutShowsNothing  # iPhone only by name: Android's late answer after ownerForgotten shows nothing in testForgettingTheOwnerForgetsTheirSleepAlerts
testWaitsForUpOnANodeThatStaysOpenShareOneUp  # iPhone only: TailscaleKit's up() holds a thread until the node runs. Android's core hands tsnet's Up the wait's own deadline (Node.WaitUp), so no wait outlives its timeout
testTheWaitForSentEndsOnlyOnceVoiceOverHasSaidIt   # iPhone only: VoiceOver posts when an announcement ends. TalkBack posts nothing Ovenlight can wait for, so Android's Sent closes on its timer (FeedbackSheet)
testTheSignInPageWaitsForAClearUnderWay  # iPhone only, since SFSafariViewController shares one data store that a page's closing clears, while Android's page tabs are ephemeral Custom Tabs with nothing to clear (testOnlyTheSignInsTabsShareTheBrowsersSession)
testTheSignInSheetCountsItselfAndForgetsTheSignInAsItCloses  # iPhone only, as above: Android's sign-in is a Custom Tab in the browser's own session, which Ovenlight can't clear, and its return closes the sheet (MainActivity.returnedFromTab)
testTheShareNotificationStaysQuietInsideOvenlight  # iPhone only: the share extension's notification, which Android's share sheet never posts, as its picker opens in Ovenlight
testTheExtensionKeepsTheFirstTextItsGiven  # iPhone only: the share extension's NSItemProvider reading. Android reads its share Intent's one EXTRA_TEXT
testTheExtensionsDoneWaitsForTheOutcome  # iPhone only: the share extension's Done waits for its NSItemProvider loads. Android's ShareActivity reads its Intent at once and has no button
testTheSharePickersRowDetailsReadAtFourPointFiveToOneInLightMode  # iPhone only: SwiftUI's secondary style fades on the warm rows, so the picker's details take Color.secondaryText
testTheExtensionsDoneWaitsForTheWayBack  # iPhone only, as testTheExtensionsDoneWaitsForTheOutcome: Android's ShareActivity opens Ovenlight itself, with no notification to queue
testNoAnswerOnRecordOwesTheQuestionsAgain       # iPhone only: a flag carried over a restore or Reset All Settings, while iOS holds no authorization, owes the questions again. Android's per-app Notifications switch and live NOTIFICATIONS_OFF line ask Android or open Settings whatever its flags say
testAStopDuringAStartLeavesTheFrontProxyStopped  # iPhone only: no front proxy. Android's one proxy routes each view by its key to its node (AppPage, Core.setRoute)
testALogoutKeepsTheFrontProxyStopped  # iPhone only, as above. Android's logout drops its views at the start and again at the end (testLoggingOutDropsTheViewsMadeMeanwhile), and a view made between the two may load through the node on its way out on purpose, since its membership is still live
testALogoutBetweenTheCheckAndTheStartKeepsTheFrontProxyStopped  # iPhone only, as above
testFirstResultEndsAtTheWorkAndCancelsTheWait  # iPhone only: Swift's FirstResult race. Android's step races its limit with select, which cancels the limit once the step ends (MembershipNode.inOrder)
testNoSectionTakesABareTitle  # SwiftUI only: a title handed to Section takes the system's color. Android's group headers are SettingsGroup's own, in the theme's primary
testNoTextTakesTheSystemsSecondaryStyle  # SwiftUI only: a source guard on the system's .secondary style, which fails 4.5:1 on the rows. Android's Compose has no such style: its text takes the theme's colors
testFreeMonthEndsIsGregorian  # iPhone only: Calendar.current may be Hijri or Buddhist. Android's free month adds its Period to a LocalDate, which is always ISO (PilotLightScreen)
testTheCancelByDayLeavesApple24Hours  # iPhone only: Apple needs 24 hours, and Play takes a cancel until the end, so Android's day is the one before the end day
testThePlansTermsStateTheRenewalInBold  # iPhone only: the bold comes from Markdown in the terms' Text, which Android doesn't use
testThePilotLightPageMovesNothingWithReduceMotion  # iPhone only: each SwiftUI view reads Reduce Motion itself. Android's Compose animations follow the system's animation scale, which Remove animations sets to none
testThePilotLightPagesAnimationsAllGoThroughMotion  # iPhone only, as above: a source guard that each SwiftUI animation on the page reads Reduce Motion
testTheFirstReadLandsOnlyOnceRenewalIsRead  # iPhone only: StoreKit reads renewal in a second await after the purchase. Play Billing's Purchase carries isAutoRenewing, so Android's read lands in one step
testThePlansSayOnlyTheLinesThatLand  # iPhone only: the plans page posts VoiceOver an announcement for a line that lands late. Android's late lines (Arriving in PilotLightScreen.kt) are live regions, which TalkBack reads by itself, so no announcement is posted to twin
testTheRemindersPriceThePlanTheFreeMonthRenewsInto  # StoreKit only: the plan a free month renews into, from StoreKit's renewal info (autoRenewPreference). Android's reminder prices the base plan the free month was bought on, at Play's price when it comes, since a switch on Play replaces the purchase and takes the reminders back
testTheSixteenDayReminderLandsFifteenToTwentyOneDaysBefore  # iPhone only by its numbers: a UNCalendarNotificationTrigger fires on its day, so the iPhone's first reminder is set 16 days before. Android's is a job that can come late, so it is armed 17 days before and its twin holds it 16 to 21 days before the end (testTheFirstReminderLandsSixteenToTwentyOneDaysBeforeTheEnd)
testTheTrialRemindersComeSixteenAndThreeDaysBefore  # iPhone only by its numbers, as above: Android's twin is testTheTrialRemindersComeSeventeenAndThreeDaysBefore
testNoticeStaysForItsText  # iPhone only: its download notice is Ovenlight's own capsule. Android shows a long Toast, whose time the system sets (PageDownloads)
testThePitchRowsReadTitleFirst  # iPhone only: Android hides the pitch rows' icons (PilotLightScreen), so a row reads its title first already
testStatusLineIsWireText  # iPhone only: the copy server writes its own status line. Android's copy answers through WebResourceResponse, which needs a reason, from a fixed table (CopyServer.reason)
testOvenlightAsksForNoBadge  # iPhone only: APNs's badge, which iOS shows only with its authorization. Android draws each notification itself, with no number, and drops one Firebase would draw (testFirebaseDrawsNoNotificationItself)
testOnlyAnAncestorsRecognizersMayPull  # iPhone only: which UIKit recognizers may start the pull back to the launcher. Android's pull is the handle's and All apps' own pointer input (pullsHome), which the page never sees
testGoingBackFadesBeforeIOS26OrWithReduceMotion  # iPhone only: iOS versions and Reduce Motion. Android's app follows the pull on every version, unless Remove animations is on (testWithoutAnimationsThePullStillGoesHome)
testTheGateSitsOnTheWindowOnlyWhileTheCoversPullsAreOn  # iPhone only: the window's gate that holds UIKit's pulls off the page, as testOnlyAnAncestorsRecognizersMayPull
testRemovalFromOneAppNamesTheApp  # Android's twin is its own SharingViewTests, which drive the app page's menu, confirmation and screen-lock reason (h2t-android 778c2a9f); the iPhone's alert and menus can't be driven from a unit test, so this pins the words they share
testNoFraudulentWebsiteCheck  # Android's is the manifest's EnableSafeBrowsing false, which verify-bundle.sh checks in the built bundle
testTheNodesScreenIsAnnouncedBeforeTheFirstLoad  # iPhone only: VoiceOver's announcement. Android's node screen is a TalkBack pane with the same words (AppHostView.kt:410-416)
testAReturnWithinTheDelayDoesNotLock  # iPhone only: UIKit makes the page's window key as the scene enters the foreground, before it's active, so the lock is checked at willEnterForeground and again at didActivate, where Android checks it once at onStart. This is willEnterForeground's check within the delay
testALockThatCameDueOnTheWayComesUpAsOvenlightBecomesActive  # iPhone only, as above: didActivate's check
testAWaitingShareIsUnreadableWhileLocked  # iPhone only: iOS file protection. The Android privacy page makes no such promise, and its hand-off sits in the app's own storage
testPushKeysStayOnThisDevice  # iPhone only: Keychain accessibility. Android keeps its keys out of backups (verify-bundle.sh) and Keystore keys can't be exported
testATextFileTooLongToReadWholeIsUnread  # iPhone only: Android reads no shared file as text. A share with a file in it is refused as a file (ShareActivity.intake)
testTheCoverAloneLeavesTheKeyboardAlone  # iPhone only: the privacy cover is a window over the page while Ovenlight is inactive (Control Center, the app switcher). Android puts none there, and keeps Ovenlight out of the recents screenshot instead (MainActivity.onCreate)
testAPageFieldHasItsKeyboardBackWithNoHardwareKeyboard  # iPhone only: it turns off UIKit's hardware keyboard mode in the test, which WebKit reads before it brings a page's keyboard back. Android's keyboard return is tested by testAPageFieldThatHadTheKeyboardHasItsCaretBack
testAFieldInAFrameFromElsewhereKeepsItsFocus  # iPhone only for now: Android's FOCUS_AGAIN stops at the same frame, with no test of it
testTheKeyboardReturnDoesNothingPastItsDeadline  # iPhone only: the deadline is in the iPhone's script, and Android's FOCUS_AGAIN has none
testATextFileTooLongToReadWholeIsTooLongToSend  # iPhone only: Android reads no shared file as text. A share with a file in it is refused as a file (ShareActivity.intake)
testWhatWasShownStaysOutOfBackedUpPreferences  # iPhone only: Android backs up nothing (allowBackup="false", and data_extraction_rules.xml excludes every domain), so PushSeen's record in the app's preferences never leaves the phone
testHostKeyedRecordsStayOutOfBackedUpPreferences  # iPhone only: Android backs up nothing (allowBackup="false", and data_extraction_rules.xml excludes every domain), so its records of each app's notifications in the app's preferences never leave the phone
testAnUnreadableRecordIsNeverReplaced  # iPhone only: iOS file protection makes a saved file unreadable before the first unlock, and Android keeps these records in the app's preferences
testANewWindowDuringATapLeavesItsOtherNodeCounted # iPhone only: WebKit's response callback carries no request, so the node the load named is kept from its action, while Android reads each answer's own request (testAForgedOtherNodeOnALoadThatNamedNoNodeChangesNothing)
testASecondRemovalWaitsForTheFetchTheFirstEnded # iPhone only: nothing holds an iPhone commit, so the fetch runs on through its cancellation and the test waits on removing itself. Android holds the commit and pins the same wait through two revocations (testASecondRevocationWaitsForTheFetchTheFirstEnded)
testACancelledRegistrationBringsNoLook  # iPhone only: a cancelled iPhone send comes back with no answer, while Android's post rethrows the cancellation (fetchOrNull), so no send cut short reaches the look
testSettingsRowsMeetUnderTheirHeaders  # SwiftUI only: a List lays a section's first row out at a rounded offset under a header a fraction of a point tall, which leaves a pixel's gap. Compose measures and places in whole pixels
testTheConnectCardShowsASignInInProgress        # Android's cards already show a sign-in under way (LauncherView.kt OwnerCard)
testAPurchaseShowsOnBeforeItsHandOffs           # iPhone only: Android's take sets the purchase at once and forward runs after it (PilotLight.updated)
testRemovingSeveralAppsClearsEachBeforeRetryingAny  # iPhone only: WebKit won't remove a data store still in use, so the iPhone clears every store before retrying any. Android deletes each profile once and queues a failure for the next start (AppStores.kt:78-80), with nothing to wait on between apps
testAccessEndingForSeveralAppsClearsEachBeforeRetryingAny  # iPhone only, as above, for a guest's apps: GuestManager's loops remove each through AppRegistry.remove (GuestManager.kt:625, 647, 670, 687), which never retries
testACookieWrittenAsItsAppGoesLeavesNoStore  # iPhone only: a WebKit session can make a removed store's folder again (AppRegistry.removeDataStores). Android deletes a profile this process loaded at the next start, before any profile loads (AppStores.kt:20-25)
testASubmittedFormThatCantReachTheComputerKeepsItsTextWhereALinkOpensTheCopy  # iPhone only in 1.1.0: WebView's own error page takes a failed form's page before Ovenlight acts (AppPage.failed). On the 1.2.0 list
testAFormsAnswerThatBreaksOffOpensTheCopy  # iPhone only in 1.1.0: it pins that a form's answer which breaks off clears the iPhone's kept form, which Android doesn't have (see the line above).
testAFormWithNoAnswerSaysWhatWasSentMayNotHaveArrived  # iPhone only in 1.1.0: the words of the iPhone's kept form's alert, which Android doesn't have (see the lines above)
testSignOutClearsTheOwnersComputerNotifications  # iPhone only: Android deletes the Offline Alert's and Pilot Light's channels, and their notifications with them, once no owner app is left (testChannelsComeAndGoWithTheApps). Pilot Light's channel stays while this phone keeps a free month's reminders (testPilotLightsChannelStaysWhileAFreeMonthIsKept)
EOF
}

swift="$(git -C "$root" grep -h -o -E 'func test[A-Za-z0-9_]+' "$spec" -- 'OvenlightTests/*.swift' 'OvenlightUITests/*.swift' | sed 's/^func //' | sort -u)"
[ -n "$swift" ] || { echo "no iPhone tests at $spec" >&2; exit 1; }
kotlin="$(find "$root/android/app/src" \( -path '*/src/test/*' -o -path '*/src/androidTest/*' \) -name '*.kt' -print0 |
  xargs -0 grep -h -o -E 'fun test[A-Za-z0-9_]+' 2>/dev/null | sed 's/^fun //' | sort -u || true)"

missing="$(comm -23 <(printf '%s\n' "$swift") <(printf '%s\n' "$kotlin") | comm -23 - <(excluded | sort -u))"
stale="$(comm -12 <(excluded | sort -u) <(printf '%s\n' "$kotlin"))"
unknown="$(comm -23 <(excluded | sort -u) <(printf '%s\n' "$swift"))"

status=0
if [ -n "$missing" ]; then
  echo "iPhone tests with no Android twin:"
  printf '  %s\n' $missing
  status=1
fi
if [ -n "$stale" ]; then
  echo "excluded, but ported now (take them off the list):"
  printf '  %s\n' $stale
  status=1
fi
if [ -n "$unknown" ]; then
  echo "excluded, but no iPhone test has this name (take it off the list):"
  printf '  %s\n' $unknown
  status=1
fi
[ "$status" = 0 ] && echo "every iPhone test at $spec has an Android twin ($(printf '%s\n' "$swift" | wc -l | tr -d ' ') tests, $(excluded | wc -l | tr -d ' ') excluded)"
exit "$status"
