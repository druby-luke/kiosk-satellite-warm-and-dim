// SPDX-License-Identifier: Apache-2.0
package kiosk.nightlight;

import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Turns Android's own Night Light and Extra dim on and off through Kiosk Satellite's Shizuku connection.
 *
 * <p>The plugin decides whether the night light should be on (schedule, Clock Night mode, screensaver or by
 * hand), reads the four secure settings, and writes only the ones that differ. A change made outside the
 * plugin, such as the Quick Settings tile, is taken as a manual choice that holds until the next automatic
 * change, so the plugin never fights the user.
 */
public final class NightLightPlugin implements KioskPlugin {
    static final String SCHEDULE = "On a schedule";
    static final String CLOCK_NIGHT = "With the Clock's Night mode";
    static final String SCREENSAVER = "While the screensaver shows";
    static final String MANUAL = "Only by hand";
    static final String SUN = "From sunset to sunrise";
    /** Home Assistant's sun entity. It knows the home location set in Home Assistant. */
    static final String SUN_EVENT = "ha.entity.sun.sun";

    static final String NIGHT_ACTIVE = "night_display_activated";
    static final String NIGHT_TEMP = "night_display_color_temperature";
    static final String DIM_ACTIVE = "reduce_bright_colors_activated";
    static final String DIM_LEVEL = "reduce_bright_colors_level";

    /** Android 12, the first release with Extra dim. */
    static final int EXTRA_DIM_SDK = 31;
    private static final long TICK_SECONDS = 15;
    private static final long SPACING_MS = 300;
    private static final int TIMEOUT_MS = 4000;

    private final Supplier<LocalTime> clock;
    private final IntSupplier sdkSupplier;
    private final LongSupplier nanos;
    /** Runs a task after a delay in milliseconds. Null uses the plugin's own scheduler. */
    private final BiConsumer<Long, Runnable> later;

    private PluginHost host;
    private ScheduledExecutorService scheduler;
    private boolean tickQueued;
    private int sdk;

    // Settings.
    private String trigger = SCHEDULE;
    private int start = 22 * 60;
    private int end = 7 * 60;
    private boolean scheduleValid = true;
    private boolean useNight = true;
    private int temperature = 2850;
    private boolean useDim;
    private int dimLevel = 40;
    private boolean restoreOnStop = true;
    private int sunsetOffset;
    private int sunriseOffset;

    // Inputs from Kiosk Satellite.
    private boolean screensaverActive;
    private boolean clockNight;
    /** Local sunset and sunrise in minutes after midnight from sun.sun, or -1 before Home Assistant sends them. */
    private int sunset = -1;
    private int sunrise = -1;
    private String sunProblem;
    private boolean sunSubscribed;
    /** The time zone sun.sun's UTC times are shown in. Tests set their own. */
    ZoneId zone = ZoneId.systemDefault();

    // Decision state.
    private Boolean override;
    private Boolean lastAuto;
    /** The night light state as last confirmed on the device, or null before the first read. */
    private Boolean confirmed;
    private boolean managedNight;
    private boolean managedDim;
    private boolean pending;
    private long lastRequest;
    private long session;

    public NightLightPlugin() {
        this(LocalTime::now, () -> android.os.Build.VERSION.SDK_INT, System::nanoTime, null);
    }

    NightLightPlugin(Supplier<LocalTime> clock, IntSupplier sdk, LongSupplier nanos, BiConsumer<Long, Runnable> later) {
        this.clock = clock;
        this.sdkSupplier = sdk;
        this.nanos = nanos;
        this.later = later;
    }

    @Override
    public synchronized void start(PluginHost host, Map<String, Object> settings) {
        this.host = host;
        session++;
        sdk = sdkSupplier.getAsInt();
        override = null;
        lastAuto = null;
        confirmed = null;
        pending = false;
        tickQueued = false;
        lastRequest = 0;
        sunSubscribed = false;
        applySettings(settings);
        followSun();
        publishNumbers();
        try {
            host.subscribe("screensaver.state");
            host.subscribe("screensaver.appearance");
            final long mine = session;
            host.executeCommand("getScreensaverAppearance", Collections.<String, Object>emptyMap(), (ok, data, error) -> {
                synchronized (NightLightPlugin.this) {
                    if (mine != session || !ok || !(data instanceof Map)) return;
                    appearance((Map<?, ?>) data);
                }
            });
        } catch (RuntimeException unavailable) {
            host.log("Screensaver events are unavailable: " + unavailable.getMessage());
        }
        if (later == null) {
            scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "warm-and-dim");
                thread.setDaemon(true);
                return thread;
            });
            scheduler.scheduleWithFixedDelay(this::tick, 1, TICK_SECONDS, TimeUnit.SECONDS);
        }
    }

    @Override
    public synchronized void configure(Map<String, Object> settings) {
        applySettings(settings);
        followSun();
        // What counts as "on" can change with the settings, so the next read must not look like a change by hand.
        confirmed = null;
        publishNumbers();
        tickSoon();
    }

    @Override
    public synchronized void execute(String command, Map<String, Object> arguments) {
        if ("turnOn".equals(command)) {
            setByHand(true);
        } else if ("turnOff".equals(command)) {
            setByHand(false);
        } else if ("toggle".equals(command)) {
            setByHand(!desired());
        }
    }

    @Override
    public synchronized void onEvent(String event, Map<String, Object> payload) {
        if ("ks.screensaver.state".equals(event)) {
            screensaverActive = Boolean.TRUE.equals(payload.get("active"));
            tickSoon();
        } else if ("ks.screensaver.appearance".equals(event)) {
            appearance(payload);
        } else if (("ks." + SUN_EVENT).equals(event)) {
            sun(payload);
            tickSoon();
        } else if ("shizuku.state".equals(event)) {
            confirmed = null;
            tickSoon();
        } else if ("switch.night_light".equals(event)) {
            setByHand(Boolean.TRUE.equals(payload.get("on")));
        } else if ("number.temperature".equals(event)) {
            temperature = clamp(round(payload.get("value"), 50), 2000, 5000);
            save("temperature", temperature);
            publishNumbers();
            tickSoon();
        } else if ("switch.extra_dim".equals(event)) {
            useDim = Boolean.TRUE.equals(payload.get("on"));
            save("extraDim", useDim);
            // What counts as "on" changes with this, so the next read must not look like a change by hand.
            confirmed = null;
            publishNumbers();
            tickSoon();
        } else if ("number.extra_dim_level".equals(event)) {
            dimLevel = clamp(round(payload.get("value"), 5), 0, 100);
            save("extraDimLevel", dimLevel);
            publishNumbers();
            tickSoon();
        }
    }

    @Override
    public void stop() {
        ScheduledExecutorService ownedScheduler;
        PluginHost owner;
        String[] command = null;
        synchronized (this) {
            session++;
            ownedScheduler = scheduler;
            scheduler = null;
            tickQueued = false;
            owner = host;
            host = null;
            if (owner != null && restoreOnStop && (managedNight || managedDim || Boolean.TRUE.equals(confirmed))) {
                StringBuilder script = new StringBuilder();
                if (useNight || managedNight) append(script, NIGHT_ACTIVE, 0);
                if (sdk >= EXTRA_DIM_SDK && (useDim || managedDim)) append(script, DIM_ACTIVE, 0);
                if (script.length() > 0) command = shell(script.toString());
            }
            pending = false;
        }
        if (ownedScheduler != null) ownedScheduler.shutdownNow();
        if (command == null) return;
        // Shizuku stays available while stop() runs, and its callback then runs on KS's Shizuku thread,
        // so waiting here within the three-second deadline is allowed.
        CountDownLatch done = new CountDownLatch(1);
        try {
            owner.executeShizuku(command, 2000, (ok, data, error) -> done.countDown());
            done.await(2500, TimeUnit.MILLISECONDS);
        } catch (RuntimeException | InterruptedException ignored) {
            // Best effort: the plugin is going away either way.
        }
    }

    // ---- Decision ----

    /** Whether the trigger alone wants the night light on right now. */
    synchronized boolean automatic() {
        if (SCHEDULE.equals(trigger)) return scheduleValid && inWindow(minutes(clock.get()), start, end);
        if (CLOCK_NIGHT.equals(trigger)) return clockNight;
        if (SCREENSAVER.equals(trigger)) return screensaverActive;
        if (SUN.equals(trigger)) return sunKnown() && inWindow(minutes(clock.get()), sunStart(), sunEnd());
        return false;
    }

    /** The automatic choice, unless a choice made by hand still holds. */
    synchronized boolean desired() {
        boolean auto = automatic();
        if (lastAuto == null || lastAuto != auto) {
            // An automatic change ends any choice made by hand, like Android's own Night Light schedule.
            override = null;
            lastAuto = auto;
        }
        return override != null ? override : auto;
    }

    static boolean inWindow(int now, int start, int end) {
        if (start == end) return false;
        if (start < end) return now >= start && now < end;
        return now >= start || now < end;
    }

    private void setByHand(boolean on) {
        desired();
        override = on;
        tickSoon();
    }

    private boolean sunKnown() {
        return sunset >= 0 && sunrise >= 0;
    }

    private int sunStart() {
        return Math.floorMod(sunset + sunsetOffset, 24 * 60);
    }

    private int sunEnd() {
        return Math.floorMod(sunrise + sunriseOffset, 24 * 60);
    }

    /** Follow sun.sun only while the sunset trigger is chosen, so other setups never need Home Assistant. */
    private void followSun() {
        boolean want = SUN.equals(trigger);
        if (want == sunSubscribed || host == null) return;
        try {
            if (want) {
                host.subscribe(SUN_EVENT);
            } else {
                host.unsubscribe(SUN_EVENT);
            }
            sunSubscribed = want;
        } catch (RuntimeException unavailable) {
            sunProblem = "Home Assistant's sun.sun is unavailable: " + unavailable.getMessage();
        }
    }

    /** Takes the next sunset and sunrise from sun.sun. Their time of day moves only a minute or two a day. */
    void sun(Map<?, ?> payload) {
        Object status = payload.get("status");
        Object attributes = payload.get("attributes");
        if (!"available".equals(status) || !(attributes instanceof Map)) {
            // Keep the last times, so a short Home Assistant outage changes nothing.
            sunProblem = "missing".equals(status) ? "Home Assistant has no sun.sun entity. Turn on its Sun integration."
                : "not_configured".equals(status) ? "Connect Kiosk Satellite to Home Assistant to follow sunset and sunrise."
                : sunKnown() ? null : "Waiting for sunset and sunrise from Home Assistant.";
            return;
        }
        int setting = localMinutes(((Map<?, ?>) attributes).get("next_setting"));
        int rising = localMinutes(((Map<?, ?>) attributes).get("next_rising"));
        if (setting < 0 || rising < 0) {
            sunProblem = sunKnown() ? null : "Home Assistant's sun.sun has no sunset or sunrise time.";
            return;
        }
        sunset = setting;
        sunrise = rising;
        sunProblem = null;
    }

    private int localMinutes(Object value) {
        if (!(value instanceof String)) return -1;
        try {
            return minutes(OffsetDateTime.parse((String) value).atZoneSameInstant(zone).toLocalTime());
        } catch (DateTimeParseException invalid) {
            return -1;
        }
    }

    private void appearance(Map<?, ?> payload) {
        clockNight = Boolean.TRUE.equals(payload.get("night"));
        if (payload.get("view") != null) screensaverActive = true;
        tickSoon();
    }

    // ---- Sync with the device ----

    /** Read the four settings, then write what differs. Runs on the plugin's scheduler. */
    synchronized void tick() {
        tickQueued = false;
        if (host == null || pending) return;
        if (!useNight && !useDim && !managedNight && !managedDim) {
            host.status("Turn on Night Light or Extra dim below.", false);
            return;
        }
        if (SUN.equals(trigger) && !sunKnown()) {
            // Without sunset and sunrise there is no decision yet: leave the screen as it is.
            host.status(sunProblem != null ? sunProblem : "Waiting for sunset and sunrise from Home Assistant.", sunProblem != null);
            return;
        }
        Map<String, Object> state;
        try {
            state = host.shizukuState();
        } catch (RuntimeException failure) {
            host.status("Shizuku is unavailable. Start Shizuku and allow Kiosk Satellite under Shizuku access.", true);
            return;
        }
        if (!Boolean.TRUE.equals(state.get("granted"))) {
            confirmed = null;
            host.status("permission_required".equals(state.get("status")) || "denied".equals(state.get("status"))
                ? "Allow Kiosk Satellite under Shizuku access to let the plugin change Night Light."
                : "Start Shizuku and allow Kiosk Satellite under Shizuku access.", true);
            return;
        }
        if (!spaced()) {
            tickSoon();
            return;
        }
        final PluginHost owner = host;
        final long mine = session;
        pending = true;
        lastRequest = nanos.getAsLong();
        try {
            owner.executeShizuku(shell("settings get secure " + NIGHT_ACTIVE + "; settings get secure " + NIGHT_TEMP
                + "; settings get secure " + DIM_ACTIVE + "; settings get secure " + DIM_LEVEL), TIMEOUT_MS,
                (ok, data, error) -> {
                    synchronized (NightLightPlugin.this) {
                        if (mine != session) return;
                        pending = false;
                        String output = output(ok, data, error, "read");
                        if (output == null) return;
                        reconcile(Readout.parse(output));
                    }
                });
        } catch (RuntimeException failure) {
            pending = false;
            host.status("Shizuku could not run the command: " + failure.getMessage(), true);
        }
    }

    /** Compare what the device shows with what the plugin wants and write the difference. */
    void reconcile(Readout read) {
        boolean dimAvailable = sdk >= EXTRA_DIM_SDK;
        boolean actual = (useNight && read.nightActive == 1) || (dimAvailable && useDim && read.dimActive == 1);
        if (confirmed == null && MANUAL.equals(trigger) && override == null) {
            // Only by hand: start from what the screen shows instead of switching the user's Night Light off.
            desired();
            override = actual;
        } else if (confirmed != null && actual != confirmed) {
            // Someone switched it outside the plugin, such as from Quick Settings. Keep their choice until the
            // next automatic change instead of switching it straight back.
            desired();
            override = actual;
        }
        boolean want = desired();

        StringBuilder script = new StringBuilder();
        if (useNight) {
            if (want && read.nightTemp != temperature) append(script, NIGHT_TEMP, temperature);
            if (read.nightActive != (want ? 1 : 0)) append(script, NIGHT_ACTIVE, want ? 1 : 0);
        } else if (managedNight && read.nightActive == 1) {
            append(script, NIGHT_ACTIVE, 0);
        }
        if (dimAvailable) {
            if (useDim) {
                if (want && read.dimLevel != dimLevel) append(script, DIM_LEVEL, dimLevel);
                if (read.dimActive != (want ? 1 : 0)) append(script, DIM_ACTIVE, want ? 1 : 0);
            } else if (managedDim && read.dimActive == 1) {
                append(script, DIM_ACTIVE, 0);
            }
        }
        if (script.length() == 0) {
            managedNight = useNight;
            managedDim = dimAvailable && useDim;
            confirm(want);
            return;
        }
        write(script.toString(), want);
    }

    private void write(String script, boolean want) {
        if (host == null) return;
        final long mine = session;
        if (!spaced()) {
            // One Shizuku command at a time, at least 250 ms apart: write once the gap has passed.
            long waited = TimeUnit.NANOSECONDS.toMillis(nanos.getAsLong() - lastRequest);
            pending = true;
            after(Math.max(1, SPACING_MS - waited), () -> {
                synchronized (NightLightPlugin.this) {
                    if (mine != session) return;
                    pending = false;
                    write(script, want);
                }
            });
            return;
        }
        final PluginHost owner = host;
        final boolean night = useNight;
        final boolean dim = sdk >= EXTRA_DIM_SDK && useDim;
        pending = true;
        lastRequest = nanos.getAsLong();
        try {
            owner.executeShizuku(shell(script), TIMEOUT_MS, (ok, data, error) -> {
                synchronized (NightLightPlugin.this) {
                    if (mine != session) return;
                    pending = false;
                    if (output(ok, data, error, "change") == null) return;
                    managedNight = night;
                    managedDim = dim;
                    confirm(want);
                }
            });
        } catch (RuntimeException failure) {
            pending = false;
            tickSoon();
        }
    }

    private void confirm(boolean on) {
        confirmed = on;
        if (host == null) return;
        host.publishSwitch("night_light", "Night light", on);
        String why;
        if (override != null) {
            why = "set by hand until the next automatic change";
        } else if (SCHEDULE.equals(trigger)) {
            why = scheduleValid ? "schedule " + format(start) + " to " + format(end) : "the schedule times are not valid";
        } else if (CLOCK_NIGHT.equals(trigger)) {
            why = "follows the Clock's Night mode";
        } else if (SCREENSAVER.equals(trigger)) {
            why = "follows the screensaver";
        } else if (SUN.equals(trigger)) {
            why = "sunset to sunrise, " + format(sunStart()) + " to " + format(sunEnd());
        } else {
            why = "only by hand";
        }
        String note = useDim && sdk < EXTRA_DIM_SDK ? " Extra dim needs Android 12 or newer." : "";
        if (SUN.equals(trigger) && sunProblem != null) note += " " + sunProblem;
        host.status((on ? "On" : "Off") + ", " + why + "." + note, !scheduleValid && SCHEDULE.equals(trigger));
    }

    private String output(boolean ok, Object data, String error, String what) {
        Map<?, ?> result = data instanceof Map ? (Map<?, ?>) data : null;
        if (!ok || result == null) {
            host.status(error == null ? "Shizuku could not " + what + " the settings." : error, true);
        } else if (Boolean.TRUE.equals(result.get("timedOut"))) {
            host.status("Shizuku timed out while trying to " + what + " the settings.", true);
        } else if (!(result.get("exitCode") instanceof Number) || ((Number) result.get("exitCode")).intValue() != 0) {
            Object stderr = result.get("stderr");
            host.status("Could not " + what + " the settings" + (stderr == null || String.valueOf(stderr).trim().isEmpty()
                ? "." : ": " + String.valueOf(stderr).trim()), true);
        } else {
            Object stdout = result.get("stdout");
            return stdout == null ? "" : String.valueOf(stdout);
        }
        return null;
    }

    private boolean spaced() {
        return lastRequest == 0 || nanos.getAsLong() - lastRequest >= TimeUnit.MILLISECONDS.toNanos(SPACING_MS);
    }

    private void tickSoon() {
        if (host == null || tickQueued) return;
        tickQueued = true;
        after(SPACING_MS, this::tick);
    }

    private void after(long delayMs, Runnable task) {
        if (later != null) {
            later.accept(delayMs, task);
            return;
        }
        ScheduledExecutorService owned = scheduler;
        if (owned == null || owned.isShutdown()) return;
        try {
            owned.schedule(task, delayMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            // The plugin is stopping.
        }
    }

    // ---- Settings and entities ----

    private void applySettings(Map<String, Object> settings) {
        Object value = settings.get("trigger");
        trigger = SCHEDULE.equals(value) || SUN.equals(value) || CLOCK_NIGHT.equals(value) || SCREENSAVER.equals(value)
            || MANUAL.equals(value)
            ? (String) value : SCHEDULE;
        int parsedStart = parseTime(settings.get("startTime"));
        int parsedEnd = parseTime(settings.get("endTime"));
        scheduleValid = parsedStart >= 0 && parsedEnd >= 0;
        if (scheduleValid) {
            start = parsedStart;
            end = parsedEnd;
        }
        useNight = !Boolean.FALSE.equals(settings.get("nightLight"));
        temperature = clamp(round(settings.get("temperature"), 50, 2850), 2000, 5000);
        useDim = Boolean.TRUE.equals(settings.get("extraDim"));
        dimLevel = clamp(round(settings.get("extraDimLevel"), 5, 40), 0, 100);
        restoreOnStop = !Boolean.FALSE.equals(settings.get("restoreOnStop"));
        sunsetOffset = clamp(round(settings.get("sunsetOffset"), 5, 0), -180, 180);
        sunriseOffset = clamp(round(settings.get("sunriseOffset"), 5, 0), -180, 180);
    }

    private void publishNumbers() {
        if (host == null) return;
        try {
            Map<String, Object> kelvin = new LinkedHashMap<>();
            kelvin.put("min", 2000);
            kelvin.put("max", 5000);
            kelvin.put("step", 50);
            kelvin.put("unit", "K");
            kelvin.put("mode", "slider");
            host.publishNumber("temperature", "Night light temperature", kelvin, (double) temperature);
            if (sdk >= EXTRA_DIM_SDK) {
                host.publishSwitch("extra_dim", "Extra dim", useDim);
                Map<String, Object> percent = new LinkedHashMap<>();
                percent.put("min", 0);
                percent.put("max", 100);
                percent.put("step", 5);
                percent.put("unit", "%");
                percent.put("mode", "slider");
                host.publishNumber("extra_dim_level", "Extra dim intensity", percent, (double) dimLevel);
            }
        } catch (UnsupportedOperationException older) {
            host.log("This Kiosk Satellite release has no plugin numbers.");
        }
    }

    private void save(String key, Object value) {
        if (host == null) return;
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(key, value);
        try {
            host.updateSettings(values);
        } catch (RuntimeException failure) {
            host.log("Could not save " + key + ": " + failure.getMessage());
        }
    }

    // ---- Helpers ----

    /** "HH:MM" in 24-hour time to minutes after midnight, or -1. */
    static int parseTime(Object value) {
        if (!(value instanceof String)) return -1;
        String text = ((String) value).trim();
        int colon = text.indexOf(':');
        if (colon < 1 || colon > 2 || text.length() != colon + 3) return -1;
        try {
            int hours = Integer.parseInt(text.substring(0, colon));
            int minutes = Integer.parseInt(text.substring(colon + 1));
            if (hours < 0 || hours > 23 || minutes < 0 || minutes > 59) return -1;
            return hours * 60 + minutes;
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    static String format(int minutes) {
        return String.format(java.util.Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60);
    }

    private static int minutes(LocalTime time) {
        return time.getHour() * 60 + time.getMinute();
    }

    private static int round(Object value, int step) {
        return round(value, step, 0);
    }

    private static int round(Object value, int step, int fallback) {
        if (!(value instanceof Number)) return fallback;
        double number = ((Number) value).doubleValue();
        if (Double.isNaN(number) || Double.isInfinite(number)) return fallback;
        return (int) (Math.round(number / step) * step);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static void append(StringBuilder script, String key, int value) {
        if (script.length() > 0) script.append(" && ");
        // Only fixed keys and integers end up in the command line, never text from settings.
        script.append("settings put secure ").append(key).append(' ').append(value);
    }

    private static String[] shell(String script) {
        return new String[] {"/system/bin/sh", "-c", script};
    }

    /** The four secure settings as read from the device. -1 stands for unset. */
    static final class Readout {
        final int nightActive;
        final int nightTemp;
        final int dimActive;
        final int dimLevel;

        Readout(int nightActive, int nightTemp, int dimActive, int dimLevel) {
            this.nightActive = nightActive;
            this.nightTemp = nightTemp;
            this.dimActive = dimActive;
            this.dimLevel = dimLevel;
        }

        static Readout parse(String output) {
            String[] lines = output.trim().split("\\r?\\n");
            int[] values = {-1, -1, -1, -1};
            for (int i = 0; i < values.length && i < lines.length; i++) {
                try {
                    values[i] = Integer.parseInt(lines[i].trim());
                } catch (NumberFormatException unset) {
                    values[i] = -1;
                }
            }
            return new Readout(values[0], values[1], values[2], values[3]);
        }
    }
}
