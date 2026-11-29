// SPDX-License-Identifier: Apache-2.0
package kiosk.nightlight;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import me.jxl.kiosk.plugins.PluginHost;

/** Runs the plugin against a fake host whose Shizuku shell keeps the four secure settings in a map. */
public final class NightLightTest {
    private static int failures;

    public static void main(String[] args) throws Exception {
        scheduleTurnsOnAndOff();
        windowAcrossMidnight();
        changeByHandHoldsUntilNextAutomaticChange();
        quickSettingsChangeIsNotFoughtBack();
        clockNightModeTrigger();
        extraDimOnlyOnAndroid12();
        homeAssistantSwitchAndNumbers();
        extraDimSwitch();
        sunsetToSunrise();
        idleReadsEveryTwoMinutes();
        noReadsWhileScreenOff();
        quickSettingsExtraDimIsNotFoughtBack();
        stopTurnsItOff();
        noShizukuReportsStatus();
        invalidTimes();
        manualKeepsWhatIsOn();
        if (failures > 0) throw new AssertionError(failures + " check(s) failed");
        System.out.println("NightLightTest passed");
    }

    // ---- Tests ----

    static void scheduleTurnsOnAndOff() {
        Rig rig = new Rig(31, "23:00");
        rig.start(settings());
        rig.sync();
        check("on at 23:00", "1".equals(rig.host.secure.get("night_display_activated")));
        check("temperature written", "2850".equals(rig.host.secure.get("night_display_color_temperature")));
        check("switch confirmed on", Boolean.TRUE.equals(rig.host.switches.get("night_light")));
        check("extra dim untouched when off in settings", !rig.host.secure.containsKey("reduce_bright_colors_activated"));
        rig.now = LocalTime.parse("07:30");
        rig.sync();
        check("off at 07:30", "0".equals(rig.host.secure.get("night_display_activated")));
        check("switch confirmed off", Boolean.FALSE.equals(rig.host.switches.get("night_light")));
    }

    static void windowAcrossMidnight() {
        check("22-07 at 23:00", NightLightPlugin.inWindow(23 * 60, 22 * 60, 7 * 60));
        check("22-07 at 03:00", NightLightPlugin.inWindow(3 * 60, 22 * 60, 7 * 60));
        check("22-07 not at 12:00", !NightLightPlugin.inWindow(12 * 60, 22 * 60, 7 * 60));
        check("22-07 ends at 07:00", !NightLightPlugin.inWindow(7 * 60, 22 * 60, 7 * 60));
        check("13-15 at 14:00", NightLightPlugin.inWindow(14 * 60, 13 * 60, 15 * 60));
        check("equal times never", !NightLightPlugin.inWindow(14 * 60, 14 * 60, 14 * 60));
    }

    static void changeByHandHoldsUntilNextAutomaticChange() throws Exception {
        Rig rig = new Rig(31, "12:00");
        rig.start(settings());
        rig.sync();
        check("off by day", !"1".equals(rig.host.secure.get("night_display_activated")));
        rig.plugin.execute("turnOn", new HashMap<>());
        rig.sync();
        check("turned on by hand", "1".equals(rig.host.secure.get("night_display_activated")));
        rig.now = LocalTime.parse("21:00");
        rig.sync();
        check("still on by hand later that day", "1".equals(rig.host.secure.get("night_display_activated")));
        rig.now = LocalTime.parse("22:00");
        rig.sync();
        check("on at the schedule start", "1".equals(rig.host.secure.get("night_display_activated")));
        rig.plugin.execute("toggle", new HashMap<>());
        rig.sync();
        check("toggled off at night", "0".equals(rig.host.secure.get("night_display_activated")));
        rig.now = LocalTime.parse("07:00");
        rig.sync();
        rig.now = LocalTime.parse("22:00");
        rig.sync();
        check("schedule takes over again the next night", "1".equals(rig.host.secure.get("night_display_activated")));
    }

    static void quickSettingsChangeIsNotFoughtBack() {
        Rig rig = new Rig(31, "23:00");
        rig.start(settings());
        rig.sync();
        rig.host.secure.put("night_display_activated", "0");
        rig.sync();
        check("Quick Settings off is kept", "0".equals(rig.host.secure.get("night_display_activated")));
        check("switch follows Quick Settings", Boolean.FALSE.equals(rig.host.switches.get("night_light")));
    }

    static void clockNightModeTrigger() throws Exception {
        Rig rig = new Rig(31, "12:00");
        Map<String, Object> settings = settings();
        settings.put("trigger", NightLightPlugin.CLOCK_NIGHT);
        rig.start(settings);
        rig.sync();
        check("off without Night mode", !"1".equals(rig.host.secure.get("night_display_activated")));
        Map<String, Object> appearance = new HashMap<>();
        appearance.put("view", "clock");
        appearance.put("night", true);
        rig.plugin.onEvent("ks.screensaver.appearance", appearance);
        rig.sync();
        check("on with Night mode", "1".equals(rig.host.secure.get("night_display_activated")));
        appearance.put("night", false);
        rig.plugin.onEvent("ks.screensaver.appearance", appearance);
        rig.sync();
        check("off when Night mode ends", "0".equals(rig.host.secure.get("night_display_activated")));
        check("subscribed to appearance", rig.host.subscriptions.contains("screensaver.appearance"));
    }

    static void extraDimOnlyOnAndroid12() {
        Map<String, Object> settings = settings();
        settings.put("extraDim", true);
        settings.put("extraDimLevel", 60);
        Rig android11 = new Rig(30, "23:00");
        android11.start(settings);
        android11.sync();
        check("no Extra dim on Android 11", !android11.host.secure.containsKey("reduce_bright_colors_activated"));
        check("no Extra dim number on Android 11", !android11.host.numbers.containsKey("extra_dim_level"));
        check("status explains Android 12", android11.host.lastStatus.contains("Android 12"));
        Rig android12 = new Rig(31, "23:00");
        android12.start(settings);
        android12.sync();
        check("Extra dim on", "1".equals(android12.host.secure.get("reduce_bright_colors_activated")));
        check("Extra dim level", "60".equals(android12.host.secure.get("reduce_bright_colors_level")));
    }

    static void homeAssistantSwitchAndNumbers() throws Exception {
        Rig rig = new Rig(31, "12:00");
        rig.start(settings());
        rig.sync();
        Map<String, Object> on = new HashMap<>();
        on.put("on", true);
        rig.plugin.onEvent("switch.night_light", on);
        rig.sync();
        check("Home Assistant switch turns it on", "1".equals(rig.host.secure.get("night_display_activated")));
        Map<String, Object> value = new HashMap<>();
        value.put("value", 3333.0);
        rig.plugin.onEvent("number.temperature", value);
        rig.sync();
        check("temperature rounded to the step", "3350".equals(rig.host.secure.get("night_display_color_temperature")));
        check("temperature saved", Integer.valueOf(3350).equals(rig.host.saved.get("temperature")));
        check("number republished", Double.valueOf(3350).equals(rig.host.numbers.get("temperature")));
    }

    static void extraDimSwitch() throws Exception {
        Rig rig = new Rig(31, "23:00");
        rig.start(settings());
        rig.sync();
        check("Extra dim switch published off", Boolean.FALSE.equals(rig.host.switches.get("extra_dim")));
        check("night light on at night", "1".equals(rig.host.secure.get("night_display_activated")));
        Map<String, Object> on = new HashMap<>();
        on.put("on", true);
        rig.plugin.onEvent("switch.extra_dim", on);
        rig.sync();
        check("Extra dim switch turns Extra dim on", "1".equals(rig.host.secure.get("reduce_bright_colors_activated")));
        check("Extra dim level written", "40".equals(rig.host.secure.get("reduce_bright_colors_level")));
        check("Extra dim setting saved", Boolean.TRUE.equals(rig.host.saved.get("extraDim")));
        check("Extra dim switch republished on", Boolean.TRUE.equals(rig.host.switches.get("extra_dim")));
        check("night light stays on", "1".equals(rig.host.secure.get("night_display_activated")));
        check("not taken as a change by hand", Boolean.TRUE.equals(rig.host.switches.get("night_light")));
        Map<String, Object> off = new HashMap<>();
        off.put("on", false);
        rig.plugin.onEvent("switch.extra_dim", off);
        rig.sync();
        check("Extra dim switch turns Extra dim off", "0".equals(rig.host.secure.get("reduce_bright_colors_activated")));
        check("night light still on", "1".equals(rig.host.secure.get("night_display_activated")));
        check("Extra dim off saved", Boolean.FALSE.equals(rig.host.saved.get("extraDim")));
        rig.now = LocalTime.parse("07:30");
        rig.sync();
        check("Extra dim not turned back on by day", "0".equals(rig.host.secure.get("reduce_bright_colors_activated")));
        Rig android11 = new Rig(30, "23:00");
        android11.start(settings());
        check("no Extra dim switch on Android 11", !android11.host.switches.containsKey("extra_dim"));
    }

    static Map<String, Object> sunPayload(String status, String setting, String rising) {
        Map<String, Object> attributes = new HashMap<>();
        if (setting != null) attributes.put("next_setting", setting);
        if (rising != null) attributes.put("next_rising", rising);
        Map<String, Object> payload = new HashMap<>();
        payload.put("status", status);
        payload.put("state", "below_horizon");
        payload.put("attributes", attributes);
        return payload;
    }

    static void sunsetToSunrise() throws Exception {
        Map<String, Object> settings = settings();
        settings.put("trigger", NightLightPlugin.SUN);
        Rig rig = new Rig(31, "18:00");
        rig.plugin.zone = java.time.ZoneId.of("Europe/Amsterdam");
        rig.host.secure.put("night_display_activated", "1");
        rig.start(settings);
        check("follows sun.sun", rig.host.subscriptions.contains("ha.entity.sun.sun"));
        rig.sync();
        check("leaves the screen alone before Home Assistant answers", "1".equals(rig.host.secure.get("night_display_activated")));
        // Amsterdam in winter is UTC+1: sunset 16:30, sunrise 08:40.
        rig.plugin.onEvent("ks.ha.entity.sun.sun",
            sunPayload("available", "2026-11-30T15:30:12.123456+00:00", "2026-11-30T07:40:00+00:00"));
        rig.sync();
        check("on after sunset", "1".equals(rig.host.secure.get("night_display_activated")));
        check("status names the sun times", rig.host.lastStatus.contains("16:30 to 08:40"));
        rig.now = LocalTime.parse("09:00");
        rig.sync();
        check("off after sunrise", "0".equals(rig.host.secure.get("night_display_activated")));
        rig.now = LocalTime.parse("16:20");
        rig.sync();
        check("still off just before sunset", "0".equals(rig.host.secure.get("night_display_activated")));
        settings.put("sunsetOffset", -15);
        rig.plugin.configure(settings);
        rig.sync();
        check("offset starts it 15 minutes before sunset", "1".equals(rig.host.secure.get("night_display_activated")));
        rig.plugin.onEvent("ks.ha.entity.sun.sun", sunPayload("disconnected", null, null));
        rig.sync();
        check("keeps the last times while Home Assistant is away", "1".equals(rig.host.secure.get("night_display_activated")));
        settings.put("trigger", NightLightPlugin.SCHEDULE);
        rig.plugin.configure(settings);
        check("stops following sun.sun for another trigger", !rig.host.subscriptions.contains("ha.entity.sun.sun"));

        Rig missing = new Rig(31, "23:00");
        Map<String, Object> sun = settings();
        sun.put("trigger", NightLightPlugin.SUN);
        missing.start(sun);
        missing.plugin.onEvent("ks.ha.entity.sun.sun", sunPayload("missing", null, null));
        missing.sync();
        check("explains a missing sun.sun", missing.host.lastStatus.contains("Sun integration"));
        check("does not touch the screen without sun times", !missing.host.secure.containsKey("night_display_activated"));
    }

    static void idleReadsEveryTwoMinutes() {
        Rig rig = new Rig(31, "12:00");
        rig.start(settings());
        rig.sync();
        rig.host.shells = 0;
        rig.idle(10 * 60);
        check("one read every two minutes while idle with the screen on",
            rig.host.shells >= 4 && rig.host.shells <= 6);
        rig.host.secure.put("night_display_activated", "1");
        rig.idle(120);
        check("a change from Quick Settings shows within two minutes", Boolean.TRUE.equals(rig.host.switches.get("night_light")));
        check("and is kept", "1".equals(rig.host.secure.get("night_display_activated")));
    }

    static void noReadsWhileScreenOff() {
        Rig rig = new Rig(31, "21:00");
        rig.start(settings());
        rig.sync();
        Map<String, Object> off = new HashMap<>();
        off.put("on", false);
        rig.plugin.onEvent("ks.screen.state", off);
        rig.host.shells = 0;
        rig.idle(30 * 60);
        check("no commands while the screen is off and nothing changes", rig.host.shells == 0);
        rig.now = LocalTime.parse("22:00");
        rig.idle(60);
        check("the schedule still starts on time with the screen off", "1".equals(rig.host.secure.get("night_display_activated")));
        check("with one read and one write", rig.host.shells == 2);
        rig.now = LocalTime.parse("22:30");
        rig.host.shells = 0;
        rig.idle(30 * 60);
        check("quiet again afterwards", rig.host.shells == 0);
        Map<String, Object> on = new HashMap<>();
        on.put("on", true);
        rig.plugin.onEvent("ks.screen.state", on);
        rig.idle(60);
        check("reads again once the screen is on", rig.host.shells == 1);
    }

    static void quickSettingsExtraDimIsNotFoughtBack() {
        Map<String, Object> settings = settings();
        settings.put("extraDim", true);
        Rig rig = new Rig(31, "23:00");
        rig.start(settings);
        rig.sync();
        check("both on at night", "1".equals(rig.host.secure.get("night_display_activated"))
            && "1".equals(rig.host.secure.get("reduce_bright_colors_activated")));
        rig.host.secure.put("reduce_bright_colors_activated", "0");
        rig.idle(2 * 60);
        check("Extra dim switched off in Quick Settings stays off", "0".equals(rig.host.secure.get("reduce_bright_colors_activated")));
        check("Night Light stays on", "1".equals(rig.host.secure.get("night_display_activated")));
        check("the night light switch still shows on", Boolean.TRUE.equals(rig.host.switches.get("night_light")));
        rig.now = LocalTime.parse("07:30");
        rig.idle(60);
        check("both off in the morning", "0".equals(rig.host.secure.get("night_display_activated"))
            && "0".equals(rig.host.secure.get("reduce_bright_colors_activated")));
        rig.now = LocalTime.parse("22:30");
        rig.idle(60);
        check("both on again the next night", "1".equals(rig.host.secure.get("night_display_activated"))
            && "1".equals(rig.host.secure.get("reduce_bright_colors_activated")));
    }

    static void stopTurnsItOff() throws Exception {
        Rig rig = new Rig(31, "23:00");
        rig.start(settings());
        rig.sync();
        rig.plugin.stop();
        check("off after stop", "0".equals(rig.host.secure.get("night_display_activated")));

        Rig keep = new Rig(31, "23:00");
        Map<String, Object> settings = settings();
        settings.put("restoreOnStop", false);
        keep.start(settings);
        keep.sync();
        keep.plugin.stop();
        check("left on when asked", "1".equals(keep.host.secure.get("night_display_activated")));
    }

    static void noShizukuReportsStatus() {
        Rig rig = new Rig(31, "23:00");
        rig.host.granted = false;
        rig.start(settings());
        rig.sync();
        check("nothing written without Shizuku", rig.host.secure.isEmpty());
        check("status asks for Shizuku", rig.host.lastStatus.contains("Shizuku") && rig.host.lastStatusError);
    }

    static void invalidTimes() {
        check("22:00", NightLightPlugin.parseTime("22:00") == 22 * 60);
        check("7:05", NightLightPlugin.parseTime("7:05") == 7 * 60 + 5);
        check("24:00 invalid", NightLightPlugin.parseTime("24:00") == -1);
        check("10pm invalid", NightLightPlugin.parseTime("10pm") == -1);
        Rig rig = new Rig(31, "23:00");
        Map<String, Object> settings = settings();
        settings.put("startTime", "late");
        rig.start(settings);
        rig.sync();
        check("invalid schedule stays off", !"1".equals(rig.host.secure.get("night_display_activated")));
        check("invalid schedule is an error", rig.host.lastStatusError);
    }

    static void manualKeepsWhatIsOn() throws Exception {
        Rig rig = new Rig(31, "12:00");
        rig.host.secure.put("night_display_activated", "1");
        Map<String, Object> settings = settings();
        settings.put("trigger", NightLightPlugin.MANUAL);
        rig.start(settings);
        rig.sync();
        check("manual keeps an existing Night Light on", "1".equals(rig.host.secure.get("night_display_activated")));
        rig.plugin.execute("turnOff", new HashMap<>());
        rig.sync();
        check("manual turns off by hand", "0".equals(rig.host.secure.get("night_display_activated")));
    }

    // ---- Rig ----

    static Map<String, Object> settings() {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("trigger", NightLightPlugin.SCHEDULE);
        settings.put("startTime", "22:00");
        settings.put("endTime", "07:00");
        settings.put("nightLight", true);
        settings.put("temperature", 2850);
        settings.put("extraDim", false);
        settings.put("extraDimLevel", 40);
        settings.put("restoreOnStop", true);
        return settings;
    }

    static final class Rig {
        final FakeHost host = new FakeHost();
        final List<Runnable> queued = new ArrayList<>();
        long nanos;
        LocalTime now;
        final NightLightPlugin plugin;

        Rig(int sdk, String time) {
            now = LocalTime.parse(time);
            plugin = new NightLightPlugin(() -> now, () -> sdk, () -> nanos, (delay, task) -> queued.add(task));
        }

        void start(Map<String, Object> settings) {
            plugin.start(host, settings);
        }

        /** Let the given seconds pass in one minute steps, the way the plugin's own scheduler calls check(). */
        void idle(int seconds) {
            for (int passed = 0; passed < seconds; passed += 60) {
                nanos += 60_000_000_000L;
                plugin.check();
                drain();
            }
        }

        void drain() {
            for (int round = 0; round < 20 && !queued.isEmpty(); round++) {
                nanos += 1_000_000_000L;
                List<Runnable> batch = new ArrayList<>(queued);
                queued.clear();
                for (Runnable task : batch) task.run();
            }
        }

        /** Advance time past the command spacing and run ticks and queued tasks until nothing is left. */
        void sync() {
            for (int round = 0; round < 20; round++) {
                nanos += 1_000_000_000L;
                if (queued.isEmpty()) {
                    plugin.tick();
                    if (queued.isEmpty()) return;
                }
                List<Runnable> batch = new ArrayList<>(queued);
                queued.clear();
                for (Runnable task : batch) task.run();
            }
        }
    }

    static final class FakeHost implements PluginHost {
        final Map<String, String> secure = new HashMap<>();
        final Map<String, Boolean> switches = new HashMap<>();
        final Map<String, Double> numbers = new HashMap<>();
        final Map<String, Object> saved = new HashMap<>();
        final List<String> subscriptions = new ArrayList<>();
        boolean granted = true;
        int shells;
        String lastStatus = "";
        boolean lastStatusError;

        @Override public void showWindow(String title, String message, String buttonLabel) {}
        @Override public void hideWindow() {}
        @Override public void log(String message) {}
        @Override public void status(String message, boolean error) { lastStatus = message; lastStatusError = error; }
        @Override public void subscribe(String event) { subscriptions.add(event); }
        @Override public void unsubscribe(String event) { subscriptions.remove(event); }
        @Override public void executeCommand(String command, Map<String, Object> arguments, CommandCallback callback) {
            callback.onResult(false, null, "not in tests");
        }
        @Override public void publishSwitch(String key, String name, boolean state) { switches.put(key, state); }
        @Override public void publishNumber(String key, String name, Map<String, Object> metadata, Double state) { numbers.put(key, state); }
        @Override public void updateSettings(Map<String, Object> values) { saved.putAll(values); }

        @Override public Map<String, Object> shizukuState() {
            Map<String, Object> state = new HashMap<>();
            state.put("granted", granted);
            state.put("status", granted ? "ready" : "unavailable");
            return state;
        }

        private static final Pattern PUT = Pattern.compile("settings put secure ([a-z_]+) (-?\\d+)");
        private static final Pattern GET = Pattern.compile("settings get secure ([a-z_]+)");

        @Override public void executeShizuku(String[] command, int timeoutMs, CommandCallback callback) {
            if (!granted) throw new IllegalStateException("no access");
            shells++;
            check("runs through sh -c", command.length == 3 && "/system/bin/sh".equals(command[0]) && "-c".equals(command[1]));
            StringBuilder out = new StringBuilder();
            Matcher put = PUT.matcher(command[2]);
            while (put.find()) secure.put(put.group(1), put.group(2));
            Matcher get = GET.matcher(command[2]);
            while (get.find()) out.append(secure.containsKey(get.group(1)) ? secure.get(get.group(1)) : "null").append('\n');
            Map<String, Object> result = new HashMap<>();
            result.put("exitCode", 0);
            result.put("stdout", out.toString());
            result.put("stderr", "");
            result.put("timedOut", false);
            result.put("truncated", false);
            callback.onResult(true, result, null);
        }
    }

    static void check(String name, boolean ok) {
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }
}
