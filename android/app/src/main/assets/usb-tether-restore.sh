#!/system/bin/sh
functions="$(svc usb getFunctions)"
case ",$functions," in *,rndis,*|*,ncm,*) exit 0 ;; esac
[ "$(cat /sys/class/udc/a600000.dwc3/state)" = configured ] || exit 3

# Android retains the ADB function when enabled, but the USB connection re-enumerates.
# If USB ADB is in use, require an established ADB connection on the Wi-Fi interface.
if [ "$(settings get global adb_enabled)" != 0 ]; then
    port="$(dumpsys adb | sed -n 's/^ *tls_port=\([0-9][0-9]*\)$/\1/p' | head -1)"
    addresses="$(ip -o addr show dev wlan0 | awk '{split($4, addr, "/"); print addr[1]}')"
    if [ -z "$port" ] || ! ss -Htn state established "sport = :$port" | awk -v addresses="$addresses" '
        BEGIN { count = split(addresses, items); for (i = 1; i <= count; ++i) address[items[i]] = 1 }
        {
            localAddr = $3
            sub(/:[0-9]+$/, "", localAddr)
            sub(/^\[::ffff:/, "", localAddr)
            sub(/^\[/, "", localAddr)
            sub(/\]$/, "", localAddr)
            if (localAddr in address) found = 1
        }
        END { exit !found }
    '; then
        echo 'USB ADB has no active Wi-Fi ADB connection'
        exit 2
    fi
fi
svc usb setFunctions rndis
