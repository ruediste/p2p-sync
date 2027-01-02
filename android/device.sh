#!/bin/bash
# Lets the user choose a phone or emulator, and installs the debug version of the app.
#
#   device.sh check     choose a device and check whether the app can be installed
#   device.sh install   also build and install the app, keeping its data
#   device.sh run       also start the app
#   device.sh show      also start the app and show its screen with scrcpy
#
# Virtual phones which are not running are offered too, and started if chosen. Set ANDROID_SERIAL
# to use a device without being asked.
cd "$(dirname "$0")" || exit 1
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
ADB="${ADB:-$SDK/platform-tools/adb}"
EMULATOR="${EMULATOR:-$SDK/emulator/emulator}"
SCRCPY="${SCRCPY:-scrcpy}"
MIN_SDK=34
APP=io.github.ruediste.p2psync.debug
ACTIVITY=io.github.ruediste.p2psync.ui.MainActivity
BOOT_TIMEOUT_SECONDS=180

fail() {
    printf '%s\n' "$@" >&2
    exit 1
}

property() {
    "$ADB" -s "$1" shell getprop "$2" 2>/dev/null </dev/null | tr -d '\r'
}

# The name of the virtual phone if the device is an emulator
avd_name() {
    "$ADB" -s "$1" emu avd name 2>/dev/null </dev/null | head -1 | tr -d '\r'
}

# Fills the arrays: "values" with "serial state" or "avd name", and "labels" for the user
find_devices() {
    values=()
    labels=()
    local running=" " serial state rest name
    while read -r serial state rest; do
        [ -n "$serial" ] || continue
        name=
        if [[ "$serial" == emulator-* ]]; then
            name=$(avd_name "$serial")
            running+="$name "
        fi
        values+=("$serial $state")
        if [ "$state" = device ]; then
            labels+=("${name:-$(property "$serial" ro.product.manufacturer) $(property "$serial" ro.product.model)}, Android $(property "$serial" ro.build.version.release) ($serial)")
        else
            labels+=("$serial: not ready ($state)")
        fi
    done < <("$ADB" devices | tail -n +2)
    [ -x "$EMULATOR" ] || return
    while read -r name; do
        # other lines are messages of the emulator
        [[ "$name" =~ ^[A-Za-z0-9._-]+$ && "$running" != *" $name "* ]] || continue
        values+=("avd $name")
        labels+=("$name (virtual phone, has to be started)")
    done < <("$EMULATOR" -list-avds 2>/dev/null)
}

choose() {
    local count=${#values[@]} answer i
    if [ "$count" = 0 ]; then
        fail "No phone is connected, and there is no virtual one." \
            "- Enable USB debugging: tap Settings > About phone > Build number seven times, then open the developer options." \
            "- Use a USB cable which can transfer data, and unlock the phone."
    fi
    choice=0
    [ "$count" -gt 1 ] || return
    [ -t 0 ] || fail "There are several devices. Set ANDROID_SERIAL to choose one:" "${labels[@]}"
    echo "Choose a device:"
    for i in "${!labels[@]}"; do
        echo "  $((i + 1))) ${labels[$i]}"
    done
    while true; do
        read -r -p "Number [1]: " answer || exit 1
        answer=${answer:-1}
        if [[ "$answer" =~ ^[0-9]{1,3}$ ]] && ((10#$answer >= 1 && 10#$answer <= count)); then
            choice=$((10#$answer - 1))
            return
        fi
        echo "Enter a number from 1 to $count."
    done
}

start_emulator() {
    local name=$1 end=$((SECONDS + BOOT_TIMEOUT_SECONDS)) log candidate
    log=$(mktemp)
    echo "Starting $name. This can take a minute."
    # keeps running when the terminal is closed
    setsid nohup "$EMULATOR" -avd "$name" >"$log" 2>&1 </dev/null &
    local pid=$!
    serial=
    while [ $SECONDS -lt $end ]; do
        if [ -z "$serial" ]; then
            for candidate in $("$ADB" devices | awk '$1 ~ /^emulator-/ && $2 == "device" {print $1}'); do
                [ "$(avd_name "$candidate")" = "$name" ] && serial=$candidate
            done
        elif [ "$(property "$serial" sys.boot_completed)" = 1 ]; then
            rm -f "$log"
            return
        fi
        kill -0 "$pid" 2>/dev/null || fail "$name could not be started:" "$(tail -5 "$log")"
        sleep 1
    done
    fail "$name did not start within $BOOT_TIMEOUT_SECONDS seconds. See $log"
}

check_state() {
    case "$2" in
    device) ;;
    unauthorized) fail "The phone $1 does not trust this computer yet." "Unlock it and confirm the question about USB debugging." ;;
    offline) fail "The phone $1 does not respond." "Disconnect and connect it again." ;;
    no) fail "No permission to access the phone $1." "Install the package android-sdk-platform-tools-common, then connect the phone again." ;;
    *) fail "The phone $1 cannot be used, its state is: $2" ;;
    esac
}

case "$1" in
check | install | run | show) ;;
*) fail "Usage: device.sh check|install|run|show" ;;
esac
if [ "$1" = show ]; then
    command -v "$SCRCPY" >/dev/null 2>&1 || fail "scrcpy was not found at $SCRCPY. Install scrcpy and put it on PATH, or set SCRCPY to its executable path."
fi
[ -x "$ADB" ] || fail "adb was not found at $ADB." "Install the Android SDK Platform-Tools, or set ANDROID_HOME."
"$ADB" start-server >/dev/null 2>&1

if [ -n "$ANDROID_SERIAL" ]; then
    serial=$ANDROID_SERIAL
    state=$("$ADB" devices | awk -v serial="$serial" '$1 == serial {print $2}')
    check_state "$serial" "${state:-not connected}"
else
    find_devices
    choose
    read -r first second <<<"${values[$choice]}"
    if [ "$first" = avd ]; then
        start_emulator "$second"
    else
        serial=$first
        check_state "$serial" "$second"
    fi
fi

description="$(property "$serial" ro.product.manufacturer) $(property "$serial" ro.product.model), Android $(property "$serial" ro.build.version.release)"
sdk=$(property "$serial" ro.build.version.sdk)
[ "$sdk" -ge "$MIN_SDK" ] 2>/dev/null || fail "$description is too old. The app requires Android 14."
echo "Using $description ($serial)"
[ "$1" != check ] || exit 0

./gradlew :app:assembleDebug || exit 1
"$ADB" -s "$serial" install -r app/build/outputs/apk/debug/app-debug.apk || exit 1
[ "$1" = run ] || [ "$1" = show ] || exit 0
"$ADB" -s "$serial" shell am start -n "$APP/$ACTIVITY" || exit 1
[ "$1" = show ] || exit 0
exec "$SCRCPY" -s "$serial"
