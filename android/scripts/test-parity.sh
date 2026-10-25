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
testAWaitOnANodeEndsAtTheFirstOfTwoChanges      # Combine only: objectWillChange read as an async sequence traps on a second change
testASessionHeldAcrossAStopStillTakesRequests   # URLSession only: a request on an invalidated session ends the app; Android never invalidates its OkHttp clients
testOnlyTheAppsOwnPagesPopUpAPost               # Android opens no popups: setSupportMultipleWindows(false)
testAPageCantAnswerForItsViewport               # WebView has no script world apart from the page's: PageLook checks what comes back instead
testAnEndlessAddressGoesNowhere                 # Chromium loads no address past 2 MB, and Android hands on none past 64 KB (testAnOversizedAddressLeavesOvenlightRunning)
testBlocksLoopbackAndLocalAddressesOnly         # iOS only: WebKit loads loopback and the phone's own address past the proxy; Android's proxy refuses them (proxy_test.go)
testTheRulesCompile                             # iOS only, as above: WebKit's content rule list
testPagesAndTheirFramesHaveNoWebTransport       # iOS only: WebKit sends WebTransport past the proxy on iOS 26, Chromium refuses it behind one
testRedirectsToAddressesComeBackAndNamesFollow  # iOS only, as above: a redirect could take URLSession to them past the proxy
testSkipsLinksAndIconsOnOtherHosts              # iOS only, as above: a page's link or icon off its own host could name them
testATakenBackDownloadHoldsItsPlaceForHalfAMinute  # iOS only: WebKit leaks a process assertion for each download a later navigation replaced; Android's DownloadListener holds none
testPlainHTTPToATailnetNameIsRefused            # iPhone only: the App Transport Security exception for ts.net that Keep Warm needs; Android's proxy refuses plain HTTP (405, TestOnlyAConnectIsChallenged)
testParsesARequestHead                          # iPhone only: WebView hands a copy its requests parsed, and Android has no HTTP parser
testACertificateForTheHostOnly                  # iPhone only: Android's copy needs no certificate, since shouldInterceptRequest serves it
testTheKeychainServesIt                         # iPhone only, as above
testEachIdentityWithTheCertificateItServes      # iPhone only, as above
testOnlyTheCopyServersCertificateForTheAppsHost # iPhone only, as above
testTheRuleListsOfAppsGoneAreSwept              # iPhone only: Android keeps no rule list, since its interceptor fences the copy (testCopyContentRulesLetOnlyTheAppsAddressThrough)
testTheCopyIsRefusedWithoutItsTrust             # iPhone only: Android has no trust step, and a view serves only its own session's copy (testOnlyTheAppsOwnHost)
testOnlyTLSGoesThrough                          # iPhone only: the front proxy. Android's proxy takes CONNECT only, and a page's http:// gets 405 (TestOnlyAConnectIsChallenged)
testTheFrontProxyWantsItsCredential             # iPhone only: no front proxy. The one proxy's credential: ProxyAuthTests.kt, TestOnlyAConnectIsChallenged
testANewListenerTakesANewCredential             # iPhone only: Android's listener never restarts, and the process ends (TestTheProcessEndsWhenTheListenerStops)
testTheCopyServerServesOnlyItsFrontProxy        # iPhone only: no copy server or port, since the copy is answered inside the app's own web view
testAClaimGivesTheStarterAppItsNames           # starter copies: the Android Pilot Light plan's phase 4b
testAStarterAppIsSavedWhere10SkipsIt           # phase 4b, as above
testAClaimEndsTheStarter                       # phase 4b, as above
testAStarterWaitsOnItsInvitesClaim             # phase 4b, as above
testAStarterFindsItsClaimAfter10SavesTheMemberships  # phase 4b, as above
testAStarterAnotherInviteClaimedKeepsItsCopy   # phase 4b, as above
testRemovingAStarterWithdrawsItsInvite         # phase 4b, as above
testOnlyAStateWithNoLoginRegistersWithTheKey   # phase 4b, as above: whether a starter may open
testAStarterOpensOnlyWithTheConnectorsSignature  # phase 4b, as above. android/core's TestOpensTheMailboxVectors opens the starter vectors
testTheInviteLinkCarriesTheSigningKey          # phase 4b, as above
testOpensAStarterOnlyWhenSigned                # phase 4b, as above
testOpensWhatTheConnectorSealed                # Android seals with the Go core, whose library loads only on a phone: android/core's TestOpensTheMailboxVectors and TestOpensThePushVectors open the same vectors through the same functions
testAppMessagesShowUnderTheAppAndComeQuietlyWhenOld  # notifications: the Android Pilot Light plan's phase 2 (FCM)
testTheSleepAlertNamesTheComputerAndItsApps    # phase 2, as above
testRenderingOpensReplacesAndRemembers         # phase 2, as above
testATapOpensOnlyWhatAKeyOpens                 # phase 2, as above
testAMessageOpensOnlyAsTheAppWhoseKeyOpensIt   # phase 2, as above
testSeenForgetsAfterADay                       # phase 2, as above
testANotificationsPageStaysOnItsApp            # phase 2, as above
testAClaimSaysHowLongItWaited                  # Pilot Light's counts for the owner (claim waits, missing copies) aren't on Android yet
testMissesRideWithTheRegistration              # as above: a registration carries no misses until Android counts them
testTheTestOpensOnlyWithTheSelfKey             # the purchase and its status: Play Billing, the Android Pilot Light plan's phase 5
testAConnectorWithoutPilotLightIsTooOld        # phase 5, as above
testTheCardSaysWhatWasMissed                   # phase 5, as above
testAShortWaitIsLessThanAMinute                # phase 5, as above
testTheTrialReminderAutoRenewAndExpiry         # StoreKit only: Play Billing's tests come with phase 5
testTheStoreKitFileOffersWhatTheAppAsksFor     # StoreKit only, as above
testAnotherAppsViewReachesTheHostLiveWhileItsCopyShows  # iPhone only: no front proxy. Android routes per view by interception (shouldInterceptRequest)
testOpeningFindsACopyNotReadYet                 # iPhone only: Android's openCopy reads the copy itself, and asks no stamp first
testARefusedWriteOverTheLimitGetsItsAnswer      # iPhone only: WebView never hands a copy a request's body, which the copy server reads and drops
testALockedPageNeitherChecksNorLooks            # iPhone only: on Android the lock takes the page out of composition, which ends both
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
EOF
}

# Swift test files with no Kotlin twins, each with its reason: every test in them is excluded.
excluded_files() {
  sed 's/#.*//' <<'EOF' | awk 'NF { print $1 }'
EOF
}

skip=()
for file in $(excluded_files); do skip+=(":(exclude)$file"); done
# macOS's bash 3.2 takes an empty array under set -u as unset.
swift="$(git -C "$root" grep -h -o -E 'func test[A-Za-z0-9_]+' "$spec" -- 'OvenlightTests/*.swift' ${skip[@]+"${skip[@]}"} | sed 's/^func //' | sort -u)"
[ -n "$swift" ] || { echo "no iPhone tests at $spec" >&2; exit 1; }
kotlin="$(find "$root/android/app/src" \( -path '*/src/test/*' -o -path '*/src/androidTest/*' \) -name '*.kt' -print0 |
  xargs -0 grep -h -o -E 'fun test[A-Za-z0-9_]+' 2>/dev/null | sed 's/^fun //' | sort -u || true)"

missing="$(comm -23 <(printf '%s\n' "$swift") <(printf '%s\n' "$kotlin") | comm -23 - <(excluded | sort -u))"
stale="$(comm -12 <(excluded | sort -u) <(printf '%s\n' "$kotlin"))"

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
[ "$status" = 0 ] && echo "every iPhone test at $spec has an Android twin ($(printf '%s\n' "$swift" | wc -l | tr -d ' ') tests, $(excluded | wc -l | tr -d ' ') excluded, and $(excluded_files | wc -l | tr -d ' ') whole files)"
exit "$status"
