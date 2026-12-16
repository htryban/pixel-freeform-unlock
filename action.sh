#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/settings.sh"
apply_all

PKG=com.trydent.pixelfreeform
VER=$(dumpsys package $PKG 2>/dev/null | sed -n 's/.*versionName=//p' | head -n 1)
echo "- Hook app: ${VER:-not installed}"
echo "- force_resizable_activities: $(settings get global force_resizable_activities </dev/null)"
echo "- enable_non_resizable_multi_window: $(settings get global enable_non_resizable_multi_window </dev/null)"
echo "- desktop_max_task_limit: $(getprop persist.wm.debug.desktop_max_task_limit)"
echo "- Reboot (or restart SystemUI) for MAX_WINDOWS and hook changes to take effect."
