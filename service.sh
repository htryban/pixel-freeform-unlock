#!/system/bin/sh
MODDIR=${0%/*}
LOG=$MODDIR/last_run.log

until [ "$(getprop sys.boot_completed)" = 1 ]; do
    sleep 5
done

# Install or update the bundled LSPosed hook app (user 0 only).
sh "$MODDIR/install_app.sh" > "$LOG" 2>&1

# Settings.Global is available once the system is up; give it a moment.
sleep 5
. "$MODDIR/settings.sh"
apply_all >> "$LOG" 2>&1
