#!/system/bin/sh
# Runs before zygote: raise the desktop windowing window cap (in-memory property only).
CONF=/data/adb/pixel_freeform_unlock.conf
MAX_WINDOWS=
[ -f "$CONF" ] && . "$CONF"

RP=$(command -v resetprop)
[ -n "$RP" ] || for p in /data/adb/ksu/bin/resetprop /data/adb/magisk/resetprop; do
    [ -x "$p" ] && RP=$p && break
done

case "$MAX_WINDOWS" in
    ''|*[!0-9]*|0) ;;
    *) [ -n "$RP" ] && "$RP" persist.wm.debug.desktop_max_task_limit "$MAX_WINDOWS" ;;
esac
