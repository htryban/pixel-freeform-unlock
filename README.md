<img src="docs/icon.png" width="128" alt="Pixel Freeform Unlock icon">

# Pixel Freeform Unlock

A KernelSU / Magisk module with an LSPosed hook app that brings floating app
**bubbles** back to the Pixel Tablet while desktop windowing is available. It
also raises the desktop window limit and turns on freeform for every app.

## Why bubbles are missing

AOSP's `BubbleFeatureConfigImpl.areAppBubblesSupported()` returns false on any
display that supports desktop windowing (flag
`disable_bubble_anything_desktop_windowing`). That one check hides the
**Bubble** entry in the launcher and taskbar long-press menus, hides the
floating button in the app-handle pill, disables drag-to-bubble, and stops
SystemUI from creating the bubble root task. The hook app (**Pixel Freeform
Unlock**) makes it return true in System UI and the Pixel Launcher.

## Using it

- **Bubble from an icon:** long-press an app icon in the taskbar, on the home
  screen or in All apps, then tap **Bubble**. The app opens as a floating
  window over whatever is on screen, including a split-screen pair, so three
  apps are visible at once. Collapse it with Back; it stays in the bubble bar
  at the bottom right. Several apps can be bubbled; one is expanded at a time.
- **Drag and hold to float (v1.2):** drag an app icon from the taskbar toward
  the middle of the screen and hold it there for about half a second. A card
  says "Release to open in a floating window"; let go and the app opens as a
  bubble. Dragging to either side without holding still makes a split, as
  before. This works for recent-app icons too (the stock drop needs a
  shortcut or PendingIntent, which those icons don't carry).
- **Desktop windowing:** tap the app handle, then **Desktop**. Up to
  `MAX_WINDOWS` windows can be visible at once (stock is 4).

Not available on this build: the floating button in the app-handle menu and
dragging the app handle into a bubble. Both also need the read-only flag
`enable_bubble_to_fullscreen`, which is off, so that code is compiled out of
SystemUI and a hook can't bring it back.

## Tile windows side by side

The app adds two Quick Settings tiles. Edit Quick Settings, then drag
**Tile windows** and **Rotate windows** into the panel.

- **Tile windows:** puts up to three windows in equal columns across the
  screen, with no gaps, above the taskbar. With two or more freeform windows
  open, the top three are tiled and keep their left-to-right order. With fewer,
  the most recent apps are moved into the desktop first, newest on the left.
  With fewer than two apps, a toast says to open more. The window that was on
  top keeps focus.
- **Rotate windows:** shifts the tiled windows one column to the right, and the
  last one wraps to the left. It needs two or three visible freeform windows.
  The window on top keeps focus.

Tiled apps stay in desktop mode; use a window's maximize button or app handle
to take one back to fullscreen.

The tiling logic is hot-reloaded. Each tap runs the code from the currently
installed app, so `pm install -r` changes the behavior without restarting
System UI. The hook that receives the taps only loads at System UI start, so
restart System UI (or reboot) once after first installing v1.1.

Test from a root shell. Root passes the permission check:

```sh
am broadcast -a com.trydent.pixelfreeform.action.TILE_WINDOWS -p com.android.systemui
am broadcast -a com.trydent.pixelfreeform.action.ROTATE_WINDOWS -p com.android.systemui --ei direction -1
```

Results are logged under the `PixelFreeform` logcat tag.

## Floating window controls (v1.2)

- **Pinned:** while a bubble is open, taps outside it go to the app behind,
  and the bubble stays open. Collapse it with Back or its bubble-bar icon.
- **Resize:** drag the arc at the bubble's top corner (the one facing the
  middle of the screen). An outline shows the new size; release to apply. The
  size is saved per app and used the next time it opens. Double-tap the arc to
  reset to the default size. Minimum 240 dp.
- The shell drops the TaskView's own bounds updates while the launcher hasn't
  confirmed the bubble bar position, which never happens for bubbles opened
  from SystemUI. The module pushes the bounds itself after a resize or expand.

Like tiling, the floating-window code is hot-reloaded from the installed app.

## Config

`/data/adb/pixel_freeform_unlock.conf` is created on install with defaults and
never overwritten:

```sh
MAX_WINDOWS=8                 # visible desktop windows; 0 or empty = stock
FORCE_RESIZABLE=1             # Settings.Global force_resizable_activities
NON_RESIZABLE_MULTIWINDOW=1   # Settings.Global enable_non_resizable_multi_window
```

`MAX_WINDOWS` is set with `resetprop persist.wm.debug.desktop_max_task_limit`
early in boot, as an in-memory property, so it disappears when the module is
removed. For the two settings, setting a value to 0 puts the original back. The
originals are saved in `/data/adb/pixel_freeform_unlock.orig`. The action
button re-applies the settings and shows the status. Reboot after changing the
config.

## Install

Flash `pixel-freeform-unlock-v1.2.zip` from the KernelSU or Magisk manager.
Enable **Pixel Freeform Unlock** in LSPosed (scope: System UI and Pixel
Launcher), then reboot.

## Uninstall

Removing the module restores the two settings to their saved originals and
uninstalls the hook app. The config file is left in place.

## Build

No Gradle. You need JDK 17+, `aapt` (v1), `d8` (from `r8.jar`), `zipalign`,
`apksigner`, `zip`, and a platform `android.jar` (API 34+):

```sh
./build.sh
```

`ANDROID_JAR`, `AAPT_JAR`, `D8_JAR` and `KEYSTORE` override the defaults (see
the top of `build.sh`). `AAPT_JAR` should be an older `android.jar` (Android 11,
API 30, here), since aapt v1 can't read newer resource tables. The APK is signed with
`~/.android/pixelfreeform.jks`, created on the first build. Keep that key,
because updates must use the same one.

The libxposed API sources under `app/libxposed-api` are compile-only. LSPosed
provides them at runtime.

## Caveats

- Restarting System UI (needed once after enabling the hook, unless you reboot)
  locks the tablet.
- Google turns app bubbles off on desktop-capable tablets on purpose, so expect
  rough edges.
- Only one bubble can be expanded at a time.
- Tested on a Pixel Tablet, Android 17 (CP3A.261005.002.A1): Bubble from the
  home screen and taskbar, a bubble over a split pair, two bubbles at once, and
  six desktop windows visible with MAX_WINDOWS=8. v1.1: Tile from fullscreen
  apps, Tile of scrambled desktop windows, Tile of two windows (halves), and
  Rotate in both directions, from the Quick Settings tiles and root broadcasts.
  v1.2: drag-and-hold of a recent-app taskbar icon, pass-through taps, resize,
  saved size on re-expand and on a new bubble, double-tap reset, dismiss from
  the bubble menu, and split drop to a side. Not yet tested: pinned taskbar
  icons and the stock corner drop.

## License

Copyright (C) 2026 Henry Tryban

Pixel Freeform Unlock is free software: you can redistribute it and/or modify
it under the terms of the [GNU General Public License, version 3](LICENSE).
Anyone who shares this module or a version of it must share its full source
under the same license.

`app/libxposed-api` is from [libxposed](https://github.com/libxposed/api), under
the Apache License 2.0. It keeps its own license file.

### Name and icon

The license covers the code, not the Pixel Freeform Unlock name, icon or module
ID. Use them only to refer to this module or in unmodified builds of it. If you
publish a modified version, give it a different name, icon and module ID so it isn't
mistaken for this one.
