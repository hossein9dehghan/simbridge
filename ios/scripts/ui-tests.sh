#!/bin/zsh
# UI tests in a simulator: the smoke tests on a new installation, then the real link over TCP against the Kotlin
# harness of android/link (built before; nothing is built there). Prints the harness's events, never its pairing code.
#   ios/scripts/ui-tests.sh <simulator-udid> smoke|e2e [test...]
#   ios/scripts/ui-tests.sh <ipad-udid> ipad [test...]                              the layout, the keyboard and the turns of an iPad
#   ios/scripts/ui-tests.sh <ipad-udid> shape-portrait|shape-landscape                leaves it turned like that, for screenshots.sh
# Build first: xcodebuild build-for-testing. Exit code: that of xcodebuild.
set -u
D=${1:?simulator udid}; KIND=${2:?smoke, e2e, ipad or shape-…}; shift 2
HERE=${0:A:h}
IOS=$HERE/..
WORK=$(mktemp -d)
trap 'kill $HARNESS $BONJOUR $NUDGE 2>/dev/null; rm -rf $WORK' EXIT
HARNESS=; BONJOUR=; NUDGE=

# No quarantine of old state: a new installation, as after the App Store.
xcrun simctl uninstall $D dev.simbridge.ios
xcrun simctl privacy $D reset all dev.simbridge.ios 2>/dev/null

CODE=
if [[ $KIND == e2e ]]; then
mkfifo $WORK/in
HARNESS_SKIP_BUILD=1 JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home} \
  $IOS/../android/link/harness.sh --echo --sync --contacts-ms 2000 --minutes 30 <$WORK/in >$WORK/out 2>$WORK/err &
HARNESS=$!
exec 3>$WORK/in
for i in {1..60}; do grep -q PAIR_URL $WORK/out && break; sleep 0.5; done
CODE=$(sed -n 's/^PAIR_URL //p' $WORK/out | tail -1)
[[ -n $CODE ]] || { echo "harness did not start"; cat $WORK/err; exit 1 }
$(sed -n 's/^BONJOUR //p' $WORK/out | tail -1) >/dev/null 2>&1 &
BONJOUR=$!
CLASS=EndToEndTests
# From the second launch of the app to the third: texts that arrive in the background.
( while true; do n=$(grep -c 'EVENT opened TCP' $WORK/out); [[ $n -eq 2 ]] && echo "sms Late message" >$WORK/in; sleep 2; done ) &
NUDGE=$!
elif [[ $KIND == smoke ]]; then
CLASS=SmokeTests
else
CLASS=IPadLayoutTests
fi
SHAPE=
[[ $KIND == shape-* ]] && { SHAPE=${KIND#shape-}; set -- testShape }

ONLY=(); for t in $@; do ONLY+=(-only-testing:SimBridgeUITests/$CLASS/$t); done
[[ $# -eq 0 ]] && ONLY=(-only-testing:SimBridgeUITests/$CLASS)
cd $IOS
TEST_RUNNER_SB_SHAPE=$SHAPE TEST_RUNNER_SB_PICTURES=${SB_PICTURES:-} TEST_RUNNER_SB_PAIR_CODE=$CODE TEST_RUNNER_SB_HARNESS_IN=$WORK/in xcodebuild test-without-building -project SimBridge.xcodeproj -scheme SimBridge \
  -destination "platform=iOS Simulator,id=$D" -derivedDataPath build/DerivedData -resultBundlePath ${RESULT:-$WORK/ui.xcresult} \
  -parallel-testing-enabled NO ${ONLY[@]} >${LOG:-$WORK/xcodebuild.log} 2>&1
EXIT=$?
[[ $KIND != e2e ]] && exit $EXIT
echo status >&3; sleep 1
grep -v -E '^(PAIR_URL|TXT|BONJOUR|HELP)' $WORK/out
exit $EXIT
