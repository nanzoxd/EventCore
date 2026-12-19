package com.eventcore.event;

import com.eventcore.EventCorePlugin;
import com.eventcore.event.EventManager.ActiveEvent;
import com.eventcore.util.Util;

import java.util.Comparator;
import java.util.Locale;

/**
 * PlaceholderAPI values for the running event, called from the single "eventcore" expansion (QuestPapi).
 *
 *   %eventcore_event%         [ɢᴏʟᴅᴇɴ ᴛʀᴇᴇ][12:30]  while an event runs (the one that started first)
 *                             [ʀᴀɴᴅᴏᴍ ᴇᴠᴇɴᴛꜱ][ɪɴ 50:00]  when none runs and the auto roulette is on
 *   %eventcore_event_name%    ɢᴏʟᴅᴇɴ ᴛʀᴇᴇ | ʀᴀɴᴅᴏᴍ ᴇᴠᴇɴᴛꜱ
 *   %eventcore_event_time%    12:30 (time left) | 50:00 (time until the roulette)
 *   %eventcore_event_status%  running | rolling | scheduled | idle
 *   %eventcore_event_count%   number of running events
 * Formats live in config.yml under placeholders.
 */
public final class EventPlaceholders {
    private EventPlaceholders() { }

    /** Null = not an event placeholder. */
    public static String resolve(EventCorePlugin pl, String params) {
        return switch (params.toLowerCase(Locale.ROOT)) {
            case "event" -> full(pl);
            case "event_name" -> pl.text.sc(name(pl));
            case "event_time" -> time(pl);
            case "event_status" -> status(pl);
            case "event_count" -> String.valueOf(pl.events.actives().size());
            default -> null;
        };
    }

    private static ActiveEvent current(EventCorePlugin pl) {
        return pl.events.actives().stream().min(Comparator.comparingLong(a -> a.start)).orElse(null);
    }

    private static String status(EventCorePlugin pl) {
        if (current(pl) != null) return "running";
        if (pl.roulette != null && pl.roulette.enabled()) return pl.roulette.spinning() ? "rolling" : "scheduled";
        return "idle";
    }

    private static String name(EventCorePlugin pl) {
        ActiveEvent ae = current(pl);
        if (ae != null) return Util.title(ae.ev.displayName());
        return status(pl).equals("idle") ? "" : pl.cfg.config().getString("placeholders.random-name", "random events");
    }

    private static String time(EventCorePlugin pl) {
        ActiveEvent ae = current(pl);
        if (ae != null) return fmt(ae.secondsLeft());
        return switch (status(pl)) {
            case "rolling" -> "00:00";
            case "scheduled" -> fmt(pl.roulette.secondsUntilNext());
            default -> "";
        };
    }

    private static String full(EventCorePlugin pl) {
        String st = status(pl);
        if (st.equals("idle")) return pl.text.sc(pl.cfg.config().getString("placeholders.idle", ""));
        String path = switch (st) { case "running" -> "placeholders.running"; case "rolling" -> "placeholders.rolling"; default -> "placeholders.scheduled"; };
        String def = switch (st) { case "running" -> "[{event}][{time}]"; case "rolling" -> "[{event}][rolling]"; default -> "[{event}][in {time}]"; };
        String out = pl.cfg.config().getString(path, def).replace("{event}", name(pl)).replace("{time}", time(pl));
        return pl.text.sc(out);
    }

    /** 50:00 under an hour, 1:59:59 from an hour up. */
    public static String fmt(int sec) {
        if (sec >= 3600) return String.format("%d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60);
        return Util.mmss(sec);
    }
}
