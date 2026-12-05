#!/bin/zsh
# Makes what a friend installs: an unsigned-for-anybody IPA (they sign it with their own Apple ID), an APK, checksums, a
# source for SideStore and AltStore, and an install page. Nothing is uploaded.
#   scripts/package.sh <build-number> [base-url]     base-url: where the files will lie (https://...); without it the source has a placeholder
#   FILES_URL=https://github.com/<owner>/<repo>/releases/download/<tag> scripts/package.sh ...   the files lie on a release, not beside the page
#   ANDROID=release scripts/package.sh ...           signed with SIMBRIDGE_KEYSTORE, SIMBRIDGE_KEYSTORE_PASS, SIMBRIDGE_KEY_ALIAS; else the debug build
set -eu
BUILD=${1:?build number}
BASE=${2:-https://example.invalid/simbridge}
ROOT=${0:A:h:h}
WORK=$(mktemp -d)
OUT=$ROOT/dist/$BUILD
ANDROID=${ANDROID:-debug}
trap 'rm -rf "${WORK:?}"' EXIT
[[ -e $OUT ]] && { echo "$OUT is there already: take another build number"; exit 1; }
mkdir -p $OUT

# The iPhone: Release, without any account. Paths of this Mac stay out of it.
cd $ROOT/ios
xcodegen generate >/dev/null
xcodebuild -project SimBridge.xcodeproj -scheme SimBridge -configuration Release -destination generic/platform=iOS -derivedDataPath $WORK/dd \
  CODE_SIGNING_ALLOWED=NO CURRENT_PROJECT_VERSION=$BUILD OTHER_CFLAGS="\$(inherited) -ffile-prefix-map=$ROOT=." \
  OTHER_SWIFT_FLAGS="\$(inherited) -file-prefix-map $ROOT=." build > $WORK/ios.log 2>&1 || { tail -20 $WORK/ios.log; exit 1; }
APP=$WORK/Payload/SimBridge.app
mkdir -p $WORK/Payload
ditto $WORK/dd/Build/Products/Release-iphoneos/SimBridge.app $APP
for binary in $APP/SimBridge $APP/PlugIns/SimBridgeShare.appex/SimBridgeShare $APP/PlugIns/SimBridgeWidgets.appex/SimBridgeWidgets; do strip -S -x $binary; done
codesign -f -s - --entitlements SimBridgeShare/SimBridgeShare.entitlements $APP/PlugIns/SimBridgeShare.appex 2>/dev/null
codesign -f -s - --entitlements SimBridgeWidgets/SimBridgeWidgets.entitlements $APP/PlugIns/SimBridgeWidgets.appex 2>/dev/null
codesign -f -s - --entitlements SimBridge/SimBridge.entitlements $APP 2>/dev/null
codesign --verify --deep --strict $APP
[[ -z $(find $APP -name '*.mobileprovision') ]] || { echo "a provisioning profile is in it"; exit 1; }
VERSION=$(plutil -extract CFBundleShortVersionString raw $APP/Info.plist)
(cd $WORK && zip -qry -X $OUT/SimBridge-$VERSION-$BUILD.ipa Payload)

# Android.
cd $ROOT/android
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home} ANDROID_HOME=${ANDROID_HOME:-$HOME/Library/Android/sdk}
if [[ $ANDROID == release ]]; then
  ./gradlew --offline --max-workers=2 -q :app:assembleRelease
  TOOLS=$(ls -d $ANDROID_HOME/build-tools/* | sort -V | tail -1)
  $TOOLS/zipalign -f 4 app/build/outputs/apk/release/app-release-unsigned.apk $WORK/aligned.apk
  $TOOLS/apksigner sign --ks ${SIMBRIDGE_KEYSTORE:?} --ks-pass env:SIMBRIDGE_KEYSTORE_PASS --ks-key-alias ${SIMBRIDGE_KEY_ALIAS:?} --out $OUT/SimBridge-android-$BUILD.apk $WORK/aligned.apk
else
  ./gradlew --offline --max-workers=2 -q :app:assembleDebug
  cp app/build/outputs/apk/debug/app-debug.apk $OUT/SimBridge-android-$BUILD.apk
fi

# Nothing of this Mac or of an account may be in what the iPhone gets.
MAIL=$(git -C $ROOT config user.email || true)
if strings -a $APP/SimBridge $APP/PlugIns/*/SimBridge* | grep -qF -e "$HOME" ${MAIL:+-e "$MAIL"}; then echo "traces of this Mac are in the IPA:"; strings -a $APP/SimBridge | grep -F "$HOME" | head -3; exit 1; fi

cp $APP/AppIcon60x60@2x.png $OUT/icon.png
python3 -I $ROOT/scripts/install-page.py $OUT $BASE $VERSION $BUILD ${FILES_URL:-$BASE}
(cd $OUT && shasum -a 256 *.ipa *.apk > SHA256SUMS.txt)
ls -la $OUT
