#!/bin/zsh
# Renews SimBridge on your own iPhone before its free-Apple-ID signature (7 days) runs out.
# Builds a copy of the iPhone app's source and installs it over Wi-Fi or cable; the app's data stays.
#
#   scripts/renew-iphone.sh --install  copy the source and this script out of the Desktop and put it in launchd
#                                      (every 4 hours it looks); --uninstall takes it out
#   scripts/renew-iphone.sh --update   copy the committed source again, for a newer iPhone version, and renew now
#   renew-iphone.sh [--now]            renew if the last renewal is 3 days old or older (--now: at once)
#
# Which iPhone: SIMBRIDGE_IPHONE=<its identifier> (xcrun devicectl list devices) the first time; it is remembered.
#
# macOS lets no background job read the Desktop, so the job uses only the copy in ~/Library/Application Support/SimBridge.
# Needs: Xcode signed in with your Apple ID, the iPhone paired with this Mac once by cable,
# and both on the same Wi-Fi (or the cable). Nothing is installed while the iPhone cannot be reached.

set -u
SELF=${0:A}
STATE="$HOME/Library/Application Support/SimBridge"
LOG="$HOME/Library/Logs/SimBridge/renew.log"
LABEL=dev.simbridge.renew-iphone
PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
DAYS=3
export PATH=/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin

mkdir -p "$STATE" "${LOG:h}"
log() { print -r -- "$(date '+%Y-%m-%d %H:%M:%S') $*" >> "$LOG"; }

# The iPhone: given once, then kept beside the source copy.
if [[ -n ${SIMBRIDGE_IPHONE:-} ]]; then print -r -- "$SIMBRIDGE_IPHONE" > "$STATE/iphone"; fi
UDID=$(cat "$STATE/iphone" 2>/dev/null)
if [[ -z $UDID && ${1:-} != --uninstall ]]; then
  print "Which iPhone? Run once with SIMBRIDGE_IPHONE=<identifier> (see: xcrun devicectl list devices)."
  log "no iPhone chosen"
  exit 1
fi

# The committed iPhone source (ios and the Swift protocol) and this script, out of the Desktop.
copy_out() {
  local repo=${SELF:h:h}
  git -C "$repo" rev-parse --git-dir >/dev/null 2>&1 || { print "Run --install or --update from the repository's scripts folder."; exit 1; }
  rm -rf "$STATE/src.new" && mkdir -p "$STATE/src.new" || exit 1
  git -C "$repo" archive HEAD ios protocol/swift | tar -x -C "$STATE/src.new" || exit 1
  rm -rf "$STATE/src" && mv "$STATE/src.new" "$STATE/src"
  cp "$SELF" "$STATE/renew-iphone.sh" && chmod +x "$STATE/renew-iphone.sh"
  log "source copied from $(git -C "$repo" rev-parse --short HEAD)"
  print "Copied the iPhone source of $(git -C "$repo" rev-parse --short HEAD)."
}

case ${1:-} in
--update)
  copy_out
  exec "$STATE/renew-iphone.sh" --now ;;
--install)
  copy_out
  cat > "$PLIST" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>$LABEL</string>
  <key>ProgramArguments</key><array><string>/bin/zsh</string><string>$STATE/renew-iphone.sh</string></array>
  <key>StartInterval</key><integer>14400</integer>
  <key>RunAtLoad</key><true/>
  <key>LowPriorityIO</key><true/>
  <key>Nice</key><integer>10</integer>
  <key>StandardErrorPath</key><string>$LOG</string>
</dict></plist>
EOF
  launchctl bootout "gui/$(id -u)/$LABEL" 2>/dev/null
  launchctl bootstrap "gui/$(id -u)" "$PLIST" && print "Installed: it looks every 4 hours. Log: $LOG"
  exit ;;
--uninstall)
  launchctl bootout "gui/$(id -u)/$LABEL" 2>/dev/null
  rm -f "$PLIST" && print "Removed."
  exit ;;
esac

# One at a time.
LOCK="$STATE/renew.lock"
if ! mkdir "$LOCK" 2>/dev/null; then
  # A lock older than 2 hours was left by a run that died.
  if [[ -n $(find "$LOCK" -maxdepth 0 -mmin +120 2>/dev/null) ]]; then rmdir "$LOCK"; mkdir "$LOCK" || exit 0; else exit 0; fi
fi
trap 'rmdir "$LOCK" 2>/dev/null' EXIT

LAST="$STATE/last-renewal"
if [[ ${1:-} != --now && -f $LAST ]] && [[ -z $(find "$LAST" -mtime +$((DAYS - 1)) 2>/dev/null) ]]; then
  exit 0 # renewed less than $DAYS days ago
fi

# Reachable now? devicectl answers within seconds when it is; otherwise try again later.
if ! xcrun devicectl device info apps --device "$UDID" --bundle-id dev.simbridge.ios --timeout 30 >/dev/null 2>&1; then
  log "iPhone not reachable; trying again later"
  exit 0
fi

log "renewing"
cd "$STATE/src/ios" || { log "no source copy: run --install from the repository"; exit 1; }
TEAM=$(security find-certificate -c "Apple Development" -p 2>/dev/null | openssl x509 -noout -subject 2>/dev/null | sed -n 's/.*OU *= *\([A-Z0-9]*\).*/\1/p' | head -1)
if [[ -z $TEAM ]]; then log "no Apple Development certificate in the keychain"; exit 1; fi
DERIVED="$STATE/build"
BUILD=$(date +%y%m%d%H)

if ! xcodegen generate --quiet >> "$LOG" 2>&1; then log "xcodegen failed"; exit 1; fi
if ! xcodebuild -project SimBridge.xcodeproj -scheme SimBridge -configuration Debug -destination "id=$UDID" \
    -derivedDataPath "$DERIVED" -jobs 2 -allowProvisioningUpdates DEVELOPMENT_TEAM=$TEAM CURRENT_PROJECT_VERSION=$BUILD \
    -quiet build >> "$LOG" 2>&1; then
  log "build failed (see above)"
  exit 1
fi
if ! xcrun devicectl device install app --device "$UDID" --timeout 300 "$DERIVED/Build/Products/Debug-iphoneos/SimBridge.app" >> "$LOG" 2>&1; then
  log "install failed; trying again later"
  exit 1
fi
touch "$LAST"
log "renewed, build $BUILD"
