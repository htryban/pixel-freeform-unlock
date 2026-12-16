#!/system/bin/sh
# Applies the Settings.Global values from the config. Sourced by service.sh and action.sh.
CONF=/data/adb/pixel_freeform_unlock.conf
ORIG=/data/adb/pixel_freeform_unlock.orig

# apply_setting <key> <config value>
apply_setting() {
    key=$1
    val=$2
    # Save the original value once, before the first change.
    if ! grep -q "^$key=" "$ORIG" 2>/dev/null; then
        cur=$(settings get global "$key" </dev/null 2>/dev/null)
        [ -n "$cur" ] || cur=null
        echo "$key=$cur" >> "$ORIG"
    fi
    if [ "$val" = 0 ]; then
        old=$(sed -n "s/^$key=//p" "$ORIG" | head -n 1)
        if [ -z "$old" ] || [ "$old" = null ]; then
            settings delete global "$key" </dev/null >/dev/null 2>&1
        else
            settings put global "$key" "$old" </dev/null >/dev/null 2>&1
        fi
        echo "- $key restored to ${old:-null}"
    else
        settings put global "$key" 1 </dev/null >/dev/null 2>&1
        echo "- $key = 1"
    fi
}

apply_all() {
    FORCE_RESIZABLE=1
    NON_RESIZABLE_MULTIWINDOW=1
    [ -f "$CONF" ] && . "$CONF"
    apply_setting force_resizable_activities "${FORCE_RESIZABLE:-1}"
    apply_setting enable_non_resizable_multi_window "${NON_RESIZABLE_MULTIWINDOW:-1}"
}
