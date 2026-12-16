#!/system/bin/sh
ORIG=/data/adb/pixel_freeform_unlock.orig
if [ -f "$ORIG" ]; then
    while IFS='=' read -r key val; do
        [ -n "$key" ] || continue
        if [ -z "$val" ] || [ "$val" = null ]; then
            settings delete global "$key" </dev/null >/dev/null 2>&1
        else
            settings put global "$key" "$val" </dev/null >/dev/null 2>&1
        fi
    done < "$ORIG"
    rm -f "$ORIG"
fi
pm uninstall com.trydent.pixelfreeform </dev/null >/dev/null 2>&1
