# Warm & Dim for Kiosk Satellite

A [Kiosk Satellite](https://github.com/jxlarrea/kiosk-satellite) plugin that turns Android's own **Night Light** and **Extra dim** on and off by itself, for a kiosk next to the bed.

Night Light works at the display level, so it covers everything on screen: the dashboard, settings, timers, Now Playing, notification cards and the voice overlay. It costs no performance.

## What it does

- **Turns on by itself:** on a schedule (22:00 to 07:00 by default), from sunset to sunrise where you live, with the Clock screensaver's Night mode, or while the screensaver shows. You can also set it to only turn on by hand.
- **Night Light:** Android's warm colour filter, with a colour temperature slider.
- **Extra dim (Android 12 and newer):** dims the screen below its lowest brightness, with an intensity slider.
- **By hand:** Turn on, Turn off and Toggle actions for gestures, the drawer and Home Assistant buttons. A change by hand holds until the next automatic change, the same way Android's own Night Light schedule works. A change from a Quick Settings tile counts as a change by hand, for Night Light and Extra dim each, so the plugin never switches it straight back.
- **Home Assistant:** with ESPHome and plugin entities on, you get a **Night light** switch, a **Night light temperature** number, an **Extra dim** switch and an **Extra dim intensity** number. The Extra dim switch is the same as **Use Extra dim** in the settings: it chooses whether the night light also dims the screen.
- **Clean up:** turns Night Light and Extra dim off when the plugin is disabled, updated or removed. You can switch this off.

## Requirements

- Kiosk Satellite 2026.11.16 or newer.
- Android 8 or newer for Night Light, Android 12 or newer for Extra dim.
- For **From sunset to sunrise**: Kiosk Satellite connected to Home Assistant, with Home Assistant's Sun integration (`sun.sun`, on by default). It uses the home location set in Home Assistant, so you never type in coordinates.
- [Shizuku](https://shizuku.rikka.app/guide/setup/) running, with Kiosk Satellite allowed under **Settings > Device > Shizuku**. The plugin uses it to run `settings put secure ...`. It never asks for permissions itself.
- A display that supports Android's colour transform. Some GPU drivers ignore it. To check, run `adb shell settings put secure night_display_activated 1`. If the screen doesn't turn warm, this plugin can't help on that device.

## Settings

| Setting | Default | What it does |
| --- | --- | --- |
| Turn on | On a schedule | On a schedule, From sunset to sunrise, With the Clock's Night mode, While the screensaver shows or Only by hand |
| From / Until | 22:00 / 07:00 | The schedule, in 24-hour time. An Until before From runs past midnight |
| Start after sunset / End after sunrise | 0 / 0 min | Move the sunset to sunrise window, from 180 minutes earlier to 180 minutes later. A negative number is earlier |
| Use Night Light | On | Android's warm colour filter |
| Colour temperature | 2850 K | Lower is warmer. Android keeps it within what the display supports |
| Use Extra dim | Off | Android 12 and newer |
| Extra dim intensity | 40% | Higher is darker |
| Turn off when the plugin stops | On | Turns both off when the plugin is disabled, updated or removed |

## Data and permissions

The plugin sends no data anywhere and makes no network requests. It declares:

- `shizuku` to read and write Android's Night Light and Extra dim settings, listed below.
- `entities` for the Home Assistant switches and numbers.
- `host.read` to follow the screensaver and the Clock's Night mode, and to read the sunset and sunrise times of Home Assistant's `sun.sun` for **From sunset to sunrise**. It reads `sun.sun` only while that is chosen.

It reads nothing else from the kiosk.

## Commands run through Shizuku

The plugin only reads and writes these four secure settings. Only fixed names and whole numbers go into the command line:

```
settings get secure night_display_activated
settings get secure night_display_color_temperature
settings get secure reduce_bright_colors_activated
settings get secure reduce_bright_colors_level
settings put secure <one of the above> <number>
```

It reads them right after anything that can change the decision, such as the start or end of the schedule, a screensaver change or a setting. The clock itself is checked once a minute without running a command. While the screen is on it also reads them every two minutes, to notice a change from Quick Settings. While the screen is off it reads nothing until the next scheduled change. It only writes what differs.

## Installation

### Community Plugins (Recommended)

Warm & Dim is listed in [Community Plugins](https://kiosksatellite.com/plugins/). Use the button below to open it in your Kiosk Satellite and install it.

[![Install in Kiosk Satellite](https://kiosksatellite.com/img/badges/plugin-add.svg)](https://kiosksatellite.com/redirect/plugin/?repository=druby-luke/kiosk-satellite-warm-and-dim)

Or search for `Warm & Dim` in **Settings > Plugin Manager > Browse plugins** in Kiosk Satellite.

### Manual

1. Open **Settings > Plugin Manager** in Kiosk Satellite and turn on **Enable Plugins**.
2. Choose **Add plugin**, paste `https://github.com/druby-luke/kiosk-satellite-warm-and-dim` and choose **Preview**.
3. Review the plugin and choose **Trust and install**.

## Build

Needs Python 3, JDK 17 or newer and an Android SDK with build-tools.

```sh
python3 tools/test.py
python3 tools/build.py
```

For testing, install `dist/warm-and-dim-<version>.zip` through **Plugin Manager > Developer Tools > Install from ZIP**.

## License

Apache-2.0. This plugin was written with the help of an AI assistant (Claude).
