#!/bin/zsh
# Captures every screen for docs/design/review (half size). Needs a booted simulator with the
# Debug app installed. Restores appearance, text size and contrast at the end. Keep other
# simulators shut down: several at once can exhaust the user's process limit.
#   ios/scripts/screenshots.sh <simulator-udid> [output-folder]            everything
#   ios/scripts/screenshots.sh <simulator-udid> [output-folder] <prefix>   a short set for
#       another device size, saved as <prefix>-<screen>-...
#   ios/scripts/screenshots.sh <ipad-udid> [output-folder] ipad-landscape  the set of an iPad, as it is turned now: ipad-portrait or
#       ipad-landscape. `ui-tests.sh <ipad-udid> shape-landscape` turns it. Narrow windows: SB_PICTURES=<folder> ui-tests.sh <ipad-udid> ipad test5Narrow
#   ONLY='inCall|failed' ios/scripts/screenshots.sh ...                    matching names only
#   COMBOS='en-light fa-dark' ios/scripts/screenshots.sh ...               these languages and looks only
set -u
D=${1:?simulator udid}
O=${2:-${0:A:h}/../../docs/design/review}
PREFIX=${3:-}
mkdir -p $O
MODE=$(xcrun simctl ui $D appearance)
TEXT=$(xcrun simctl ui $D content_size)
CONTRAST=$(xcrun simctl ui $D increase_contrast)
FAILED=0

# shot <name> <lang> <light|dark> [launch arguments]: waits until three frames look alike
# (a busy Mac can take over 10 seconds to launch, or show a sheet late).
shot() {
  [[ -n ${ONLY:-} && ! $1 =~ $ONLY ]] && return
  [[ -n ${COMBOS:-} && " $COMBOS " != *" $2-$3 "* ]] && return
  local f=$O/$1-$2-$3.png loc=en_US num=4155550132 size prev=0 diff same=0
  [[ $2 == fa ]] && { loc=fa_IR; num=09125550132 }
  [[ $(xcrun simctl ui $D appearance) == $3 ]] || { xcrun simctl ui $D appearance $3; sleep 1; }
  xcrun simctl terminate $D dev.simbridge.ios >/dev/null 2>&1
  xcrun simctl launch $D dev.simbridge.ios -AppleLanguages "($2)" -AppleLocale $loc -SBNumber $num "${@:4}" >/dev/null || { echo "launch failed: $f"; FAILED=1; return; }
  sleep 2
  for i in {1..30}; do
    xcrun simctl io $D screenshot $f >/dev/null 2>&1
    size=$(stat -f %z $f)
    diff=$(( size > prev ? size - prev : prev - size ))
    (( size > ${MIN:-100000} && diff * 100 < size )) && (( ++same )) || same=0
    if (( same >= 2 )); then
      sips -Z 1311 -s format jpeg -s formatOptions 85 $f --out ${f:r}.jpg >/dev/null && rm $f; return
    fi
    prev=$size; sleep 1
  done
  echo "unstable: $f"; FAILED=1
}

xcrun simctl status_bar $D override --time 9:41 --batteryState charged --batteryLevel 100 --wifiBars 3 --cellularBars 4
xcrun simctl ui $D content_size large
xcrun simctl ui $D increase_contrast disabled

if [[ $PREFIX == ipad-* ]]; then
  PAGES=(messages conversation calls contacts contact dialer inCall settings controls)
  for pair in "en light" "fa dark"; do
    for n in onboarding pairing $PAGES newMessage inCallKeypad ringing; do shot $PREFIX-$n ${=pair} -SBScreen $n; done
    shot $PREFIX-call ${=pair} -SBScreen calls -SBDetail YES
    shot $PREFIX-ringing-in-app ${=pair} -SBScreen ringing -SBRingsInApp YES
    shot $PREFIX-disconnected ${=pair} -SBScreen messages -SBConnection disconnected
  done
  for n in howItWorks permissions paired group connection notifications files sharing backup inCallTwo inCallWaiting inCallHeadset newContact sendLater dialLink; do
    shot $PREFIX-$n en light -SBScreen $n
  done
  for pair in "fa light" "en dark"; do for n in $PAGES; do shot $PREFIX-$n ${=pair} -SBScreen $n; done; done
  xcrun simctl ui $D content_size accessibility-extra-large
  for n in messages conversation contact dialer inCall settings; do shot $PREFIX-xl-$n en light -SBScreen $n; shot $PREFIX-xl-$n fa dark -SBScreen $n; done
elif [[ -n $PREFIX ]]; then
  for pair in "en light" "fa dark"; do
    for n in onboarding howItWorks permissions paired messages conversation calls dialer inCall inCallKeypad contacts contact settings connection; do
      shot $PREFIX-$n ${=pair} -SBScreen $n
    done
    shot $PREFIX-messages-disconnected ${=pair} -SBScreen messages -SBConnection disconnected
    shot $PREFIX-connection-disconnected ${=pair} -SBScreen connection -SBConnection disconnected
  done
  xcrun simctl ui $D content_size accessibility-extra-large
  for n in onboarding messages dialer inCall; do shot $PREFIX-xl-$n en light -SBScreen $n; shot $PREFIX-xl-$n fa dark -SBScreen $n; done
else
  for mode in light dark; do for lang in en fa; do
    for n in onboarding howItWorks permissions pairing paired messages conversation newMessage calls dialer dialerMatches inCall inCallKeypad contacts contact settings notifications connection backup files sharing scheduled mirror blocked privacy checkup controls group newContact number inCallAway rejectTexts ringing sendLater ring serviceCode inCallTwo inCallWaiting inCallHeadset dialLink dialText; do
      shot $n $lang $mode -SBScreen $n
    done
    for n in messages calls contacts; do shot $n-empty $lang $mode -SBScreen $n -SBEmpty YES; done
    shot messages-loading $lang $mode -SBScreen messages -SBLoading YES
    shot messages-disconnected $lang $mode -SBScreen messages -SBConnection disconnected
    shot messages-reconnecting $lang $mode -SBScreen messages -SBConnection reconnecting
    shot calls-bluetooth-off $lang $mode -SBScreen calls -SBConnection bluetoothOff
    shot connection-disconnected $lang $mode -SBScreen connection -SBConnection disconnected
    shot controls-off $lang $mode -SBScreen controls -SBControls off
    shot controls-no-helper $lang $mode -SBScreen controls -SBControls helper
    shot controls-restart $lang $mode -SBScreen controls -SBAsking YES
    shot messages-airplane $lang $mode -SBScreen messages -SBAirplane YES
    shot calls-airplane $lang $mode -SBScreen calls -SBAirplane YES
    shot conversation-sims $lang $mode -SBScreen conversation -SBThread 1
    shot conversation-code $lang $mode -SBScreen conversation -SBThread 3
    shot conversation-failed $lang $mode -SBScreen conversation -SBThread 4 -SBConnection reconnecting
    shot dialer-empty $lang $mode -SBScreen dialer -SBNumber ""
    shot inCall-dialing $lang $mode -SBScreen inCall -SBDialing YES
  done; done
  xcrun simctl ui $D content_size accessibility-extra-large
  for n in onboarding howItWorks paired pairing messages conversation calls dialer inCall inCallKeypad contacts contact settings connection; do
    shot xl-$n en light -SBScreen $n
    shot xl-$n fa dark -SBScreen $n
  done
  xcrun simctl ui $D content_size large
  xcrun simctl ui $D increase_contrast enabled
  for mode in light dark; do for n in messages conversation calls contacts dialer settings connection; do shot contrast-$n en $mode -SBScreen $n; done; done
fi

xcrun simctl ui $D content_size $TEXT
xcrun simctl ui $D increase_contrast $CONTRAST
xcrun simctl ui $D appearance $MODE
xcrun simctl status_bar $D clear
xcrun simctl terminate $D dev.simbridge.ios >/dev/null 2>&1
exit $FAILED
