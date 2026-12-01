#!/system/bin/sh
# Binder layout verified on the Lenovo TB522FU SDK 37 firmware.
journal="$1"
mode="$2"
package=com.nebula.karing
component="$package/io.nebula.vpn_service.VpnServiceImpl"
[ "$(getprop ro.build.fingerprint)" = Lenovo/TB522FU_PRC/TB522FU:17/CQ2A.260712.001/10.067.261026C:user/release-keys ] &&
    [ "$(am get-current-user)" = 0 ] || { echo unsupported; exit 1; }

set_always_on() {
    app="$1"
    lockdown="$2"
    allowlist="$3"
    if [ "$app" = null ]; then
        set -- i32 -1
    else
        set -- s16 "$app"
    fi
    set -- "$@" i32 "$lockdown"
    count=0
    old_ifs="$IFS"
    IFS=,
    for item in $allowlist; do count=$((count + 1)); done
    set -- "$@" i32 "$count"
    for item in $allowlist; do set -- "$@" s16 "$item"; done
    IFS="$old_ifs"
    service call vpn_management 15 i32 0 "$@" | grep -q '00000000 00000001'
}

active() {
    dumpsys vpn_management | grep -q "Active package name: $package"
}

wait_for() {
    wanted="$1"
    n=0
    while [ "$n" -lt 20 ]; do
        if active; then state=on; else state=off; fi
        [ "$state" = "$wanted" ] && return 0
        sleep .25
        n=$((n + 1))
    done
    return 1
}

read_state() {
    original_app="$(settings get secure always_on_vpn_app)"
    original_lock="$(settings get secure always_on_vpn_lockdown)"
    original_allow="$(settings get secure always_on_vpn_lockdown_whitelist)"
    [ "$original_allow" != null ] || original_allow=
    case "$original_lock" in 0|1) ;; null) original_lock=0 ;; *) return 1 ;; esac
    case "$original_allow" in *[!A-Za-z0-9._,]*) return 1 ;; esac
    case "$original_app" in "$package"|null) ;; *) return 1 ;; esac
}

restore() {
    [ -f "$journal" ] || return 0
    {
        IFS= read -r original_app
        IFS= read -r original_lock
        IFS= read -r original_allow
    } < "$journal"
    if [ "$original_app" = "$package" ]; then
        set_always_on "$original_app" "$original_lock" "$original_allow" || { echo restore_config_failed; return 1; }
    elif ! active; then
        am start-foreground-service --user 0 -a vpn.service.START -n "$component" >/dev/null ||
            { echo restore_service_failed; return 1; }
    fi
    if wait_for on && [ "$(settings get secure always_on_vpn_app)" = "$original_app" ] &&
        [ "$(settings get secure always_on_vpn_lockdown)" = "$original_lock" ]; then
        rm -f "$journal"
        printf 'restored\t%s\t%s\n' "$original_app" "$original_lock"
    else
        echo restore_tunnel_failed
        return 1
    fi
}

if [ "$mode" = recover ]; then
    restore
    exit $?
fi
[ ! -f "$journal" ] || { echo recovery_pending; exit 1; }
active || { echo inactive; exit 0; }
read_state || { echo unsupported_configuration; exit 1; }
umask 077
printf '%s\n%s\n%s\n' "$original_app" "$original_lock" "$original_allow" > "$journal.tmp" &&
    chmod 600 "$journal.tmp" && mv "$journal.tmp" "$journal" || { echo journal_failed; exit 1; }
trap restore EXIT
trap 'exit 1' HUP INT TERM
if [ "$original_app" != null ]; then
    set_always_on null 0 "" || { echo pause_config_failed; exit 1; }
fi
am force-stop --user 0 "$package" || { echo pause_service_failed; exit 1; }
wait_for off || { echo pause_tunnel_failed; exit 1; }
printf 'paused\tnull\t0\n'
# EOF also ends the lease if Android closes the owning app's file descriptors.
IFS= read -r release
exit 0
