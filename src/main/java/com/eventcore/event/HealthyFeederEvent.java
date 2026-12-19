package com.eventcore.event;

import com.eventcore.EventCorePlugin;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerItemConsumeEvent;

import java.util.Locale;
import java.util.Map;

/**
 * Healthy Feeder: a golden apple gives 4 absorption hearts (8 hp) instead of the vanilla 2 hearts (4 hp).
 * The vanilla effects are applied first; one tick later the absorption is topped up to the configured amount.
 * Enchanted golden apples are left alone unless settings.include-enchanted is true.
 */
public final class HealthyFeederEvent extends GameEvent {

    public HealthyFeederEvent(EventCorePlugin pl) { super(pl, "healthy_feeder"); }

    private double hearts() { return Math.max(0.5, settings().getDouble("absorption-hearts", 4.0)); }

    @Override public Map<String, Object> extra(EventManager.ActiveEvent ae) {
        double h = hearts();
        return Map.of("hearts", h == Math.rint(h) ? String.valueOf((long) h) : String.format(Locale.ROOT, "%.1f", h));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEat(PlayerItemConsumeEvent e) {
        if (!active()) return;
        Material m = e.getItem().getType();
        boolean ok = m == Material.GOLDEN_APPLE || (m == Material.ENCHANTED_GOLDEN_APPLE && settings().getBoolean("include-enchanted", false));
        if (!ok) return;
        Player p = e.getPlayer();
        // The vanilla effects are applied right AFTER this event, so wait two ticks and then top up.
        pl.sched.entityLater(p, () -> topUp(p), 2);
    }

    /**
     * Why the old version did nothing: absorption is capped by the player's max absorption, and vanilla golden apples only
     * raise that cap to 4 hp (Absorption I). setAbsorptionAmount(8) was silently clamped back to 4.
     * Fix: raise the Absorption effect itself to the level that gives the configured hearts (the cap rises with it),
     * keep the remaining duration, then set the amount. When the effect ends, vanilla removes the same amount again.
     */
    private void topUp(Player p) {
        if (!p.isOnline() || !active()) return;
        double target = hearts() * 2.0;
        int needAmp = (int) Math.ceil(target / 4.0) - 1;
        PotionEffect cur = p.getPotionEffect(PotionEffectType.ABSORPTION);
        if (cur == null) cur = new PotionEffect(PotionEffectType.ABSORPTION, 2400, 0);   // vanilla length, in case the effect was filtered out
        if (cur.getAmplifier() < needAmp)
            p.addPotionEffect(new PotionEffect(PotionEffectType.ABSORPTION, cur.getDuration(), needAmp, cur.isAmbient(), cur.hasParticles(), cur.hasIcon()));
        if (p.getAbsorptionAmount() < target) p.setAbsorptionAmount(target);
    }
}
