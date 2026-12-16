#!/system/bin/sh
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/action.sh" 0 0 0755
set_perm "$MODPATH/settings.sh" 0 0 0755
set_perm "$MODPATH/install_app.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/PixelFreeform.apk" 0 0 0644

CONF=/data/adb/pixel_freeform_unlock.conf
if [ ! -f "$CONF" ]; then
    cat > "$CONF" <<'EOF'
# Pixel Freeform Unlock config (shell syntax). Changes apply after a reboot.
# Desktop windowing visible-window cap (stock is 4); 0 or empty = leave stock
MAX_WINDOWS=8
# Settings.Global force_resizable_activities (0 = restore original)
FORCE_RESIZABLE=1
# Settings.Global enable_non_resizable_multi_window (0 = restore original)
NON_RESIZABLE_MULTIWINDOW=1
EOF
    chmod 644 "$CONF"
    ui_print "- Created default config $CONF"
fi

if [ "$(getprop sys.boot_completed)" = 1 ]; then
    sh "$MODPATH/install_app.sh" | while read -r l; do ui_print "$l"; done
fi
ui_print "- Enable \"Pixel Freeform Unlock\" in LSPosed (scope: System UI"
ui_print "  and Pixel Launcher),"
ui_print "  then reboot."
