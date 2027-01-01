#!/usr/bin/env bash
set -euo pipefail
case "$1" in
  before) expected=false ;;
  after) expected=true ;;
  *) exit 2 ;;
esac
apk_dir=source/apps/android/app/build/outputs/apk
revision=$(git -C source rev-parse HEAD)
image='system-images;android-36;google_apis;x86_64'
x_url='https://www.w3.org/People/mimasa/test/xhtml/media-types/test.xhtml'
h_url='https://example.com/'
mkdir -p proof
export ANDROID_USER_HOME="$RUNNER_TEMP/preview-user"
export ANDROID_EMULATOR_HOME="$ANDROID_USER_HOME"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
mkdir -p "$ANDROID_AVD_HOME"
printf 'Revision: %s\n' "$revision"
for page in "$x_url" "$h_url"; do
  curl -sSL --max-time 15 -A 'okhttp/5.5.1' -H 'Accept: text/html, application/xhtml+xml;q=0.9' \
    -w '%{response_code} %{content_type} %{url_effective}\n' -o /dev/null "$page" || true
done
df -h "$ANDROID_AVD_HOME"
test -c /dev/kvm
sudo chown "$(id -u):kvm" /dev/kvm
sudo chmod 660 /dev/kvm
sdkmanager --install emulator "$image" </dev/null
emulator -accel-check
avdmanager create avd --name preview --package "$image" --device pixel_6 --path "$ANDROID_AVD_HOME/preview.avd" <<<no
avdmanager list avd
if [[ ! -s "$ANDROID_AVD_HOME/preview.ini" && -s "$ANDROID_AVD_HOME/preview.avd/config.ini" ]]; then
  printf 'avd.ini.encoding=UTF-8\npath=%s\ntarget=android-36\n' "$ANDROID_AVD_HOME/preview.avd" >"$ANDROID_AVD_HOME/preview.ini"
fi
test -s "$ANDROID_AVD_HOME/preview.avd/config.ini"
emulator -list-avds | tee "$RUNNER_TEMP/avds.txt"
grep -Fxq preview "$RUNNER_TEMP/avds.txt"
export ANDROID_SERIAL=emulator-5554
adb start-server
emulator -avd preview -port 5554 -no-window -no-audio -no-boot-anim -no-snapshot -partition-size 4096 \
  -gpu swiftshader -cores 2 -memory 2560 -camera-back none -camera-front none \
  >"$RUNNER_TEMP/emulator.log" 2>&1 &
emulator_pid=$!
finish() {
  if (( $? != 0 )); then
    adb devices -l
    tail -50 "$RUNNER_TEMP/emulator.log"
  fi
  timeout 10 adb emu kill >/dev/null 2>&1 || true
}
trap finish EXIT
for i in {1..150}; do
  if ! kill -0 "$emulator_pid"; then tail -60 "$RUNNER_TEMP/emulator.log"; exit 1; fi
  if [[ "$(timeout 10 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; then break; fi
  sleep 2
done
test "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell wm size 1080x2160
adb shell wm density 400
adb shell cmd uimode night no
for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb shell settings put global "$setting" 0
done
adb install -r -t "$apk_dir"/play/debug/*.apk
adb install -r -t "$apk_dir"/androidTest/play/debug/*.apk
python3 verifier/probe/run.py --revision "$revision" --expected-xhtml "$expected" --out proof \
  --x-url "$x_url" --x-title 'Sample XHTML 1.0 document' --h-url "$h_url" --h-title 'Example Domain'
