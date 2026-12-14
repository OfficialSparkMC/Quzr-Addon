package com.macekill.addon.modules.macekill;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Damage-aware single-burst totem planner.
 *
 * <p>A mace burst only defeats AutoTotem when every hit lands in one server tick. The
 * server keeps the player in the "hurt resistant" branch for 20 ticks, applying only
 * the <em>difference</em> between consecutive raw damage values:
 * {@code applyDamage(raw - lastRaw); lastRaw = raw}. Armor and Protection are applied
 * to that difference, so a burst must escalate by a raw amount large enough that each
 * post-mitigation chunk beats a totem pop (8 absorption + 1 HP) - and the first chunk
 * must beat the target's remaining health + absorption.
 *
 * <p>The old planner only ensured strictly increasing heights. Its INCREMENTAL seed
 * {@code base + i*inc} (e.g. 4/8/12/16 at the default 4/4) was then clamped up to a
 * fixed 60-block "lethal" floor, collapsing a five-hit burst onto 60/61/62/63/64.
 * Against any armor that pops one totem and leaves the target alive at 1 HP; against
 * unarmored targets it still cannot kill after the pop.
 *
 * <p>This planner estimates the real damage of a hit (mace fall bonus, armor,
 * Protection, Resistance) and places each hit at the lowest fall height that still
 * produces the required chunk. User heights (LIST/INCREMENTAL) are lower bounds only:
 * when they are too small to beat the target's mitigation they are raised, and the
 * caller can warn about it. SPREAD uses the remaining headroom after the required
 * hits are placed.
 *
 * <p>No Minecraft classes are referenced here so both build branches share the file.
 */
public final class BurstHeights {
    private BurstHeights() {}

    public enum Mode {
        /** Required hits first, then the remaining headroom is spread over them. */
        SPREAD,
        /** Start from the custom height list, raised to the required damage. */
        LIST,
        /** base + i * increment, raised to the required damage. */
        INCREMENTAL
    }

    /** A mace only gets its fall bonus above this fall distance. */
    public static final double MIN_BONUS_FALL = 1.5;

    /**
     * Base attack damage of a burst hit. The mace has 6 attack damage and every burst
     * hit is at a nearly empty cooldown ({@code 0.2 + g^2*0.8}), so ~1.2. Ignoring
     * Strength/Sharpness/Density/Breach here only makes the plan stronger than needed.
     */
    public static final double BURST_BASE_DAMAGE = 1.2;

    /** Health + absorption a totem restores: 1 HP and 8 absorption, so the next hit needs > 9. */
    public static final double TOTEM_EHP = 9.0;

    /**
     * Conservative raw damage of the hit that opened the hurt-resistant window. A normal
     * full-charge weapon is 6-10 raw; 20 covers Sharpness, an axe critical and the
     * difference between the client's weapon and the mace. If the trigger was already a
     * mace smash, the caller adds its fall bonus on top.
     */
    public static final double TRIGGER_RAW_FLOOR = 20.0;

    /** Safety margin on every required effective-damage value. */
    private static final double SAFETY = 1.10;

    /**
     * Target state used by the damage estimate.
     *
     * @param health           current health (without absorption)
     * @param absorption       current absorption
     * @param armor            armor value (0-30)
     * @param toughness        armor toughness
     * @param protection       Protection EPF (0-20); caller should pass the worst case it expects
     * @param resistance       damage multiplier from Resistance (1.0 = none, 0.8 = level I)
     * @param lastRaw          raw damage of the hit that opened the window
     */
    public record Profile(double health, double absorption, double armor, double toughness,
                          double protection, double resistance, double lastRaw) {}

    /**
     * @param maxFall  usable fall distance (already capped by headroom and packet limits)
     * @param minFall  lowest allowed first fall (normally 0)
     * @param minStep  user's minimum separation (Height Step)
     * @param mode     height shape preference
     * @param list     raw custom list (LIST mode), may be null
     * @param base     first height (INCREMENTAL mode)
     * @param increment added height per hit (INCREMENTAL/LIST extension)
     */
    public record Limits(double maxFall, double minFall, double minStep, Mode mode,
                         List<String> list, double base, double increment) {}

    /**
     * @param heights  planned falls in blocks, strictly increasing
     * @param pops     totems the simulation expects to pop
     * @param kill     whether the simulation expects the last hit to kill
     * @param escalated whether the user's heights had to be raised to meet the damage math
     * @param wanted   totems requested (after the caller's hand/one-tick cap)
     */
    public record Plan(List<Double> heights, int pops, boolean kill, boolean escalated, int wanted) {}

    /**
     * Plans a burst.
     *
     * @param totemsWanted totems to pop (>= 1)
     * @param maxHits      hard cap on hits (one-tick packet budget; the caller passes 3)
     */
    public static Plan plan(int totemsWanted, int maxHits, Limits limits, Profile target) {
        int wanted = Math.max(1, Math.min(totemsWanted, Math.max(1, maxHits - 1)));
        Plan best = null;
        for (int hits = Math.min(maxHits, wanted + 1); hits >= 1; hits--) {
            List<Double> heights = build(hits, limits, target);
            if (heights == null) continue;
            Outcome outcome = simulate(heights, target, wanted);
            Plan candidate = new Plan(List.copyOf(heights), outcome.pops, outcome.kill,
                escalated(heights, limits), wanted);
            // A shorter burst can exist while a longer one still kills through the last
            // totem; keep the best instead of returning the first buildable shape.
            if (best == null || better(candidate, best)) best = candidate;
            if (candidate.kill() && candidate.pops() >= wanted) return candidate;
        }
        if (best != null) return best;

        // Even the first required hit does not fit: still return one max-height smash so
        // the caller can deal some damage, and let the simulation report what it achieves.
        double fall = Math.max(0, limits.maxFall());
        List<Double> heights = fall >= MIN_BONUS_FALL ? List.of(fall) : List.of();
        Outcome outcome = simulate(heights, target, wanted);
        return new Plan(heights, outcome.pops, outcome.kill, false, wanted);
    }

    /** Raw mace damage at a given fall distance (base + fall bonus). */
    public static double rawDamage(double fall, double baseDamage) {
        return baseDamage + maceBonus(fall);
    }

    /** Vanilla mace fall bonus (before Density), including the >1.5 gate. */
    public static double maceBonus(double fall) {
        if (fall <= MIN_BONUS_FALL) return 0;
        if (fall <= 3.0) return 4.0 * fall;
        if (fall <= 8.0) return 12.0 + 2.0 * (fall - 3.0);
        return 22.0 + (fall - 8.0);
    }

    /** Post-armor, post-Resistance, post-Protection damage of a raw chunk. */
    public static double effectiveDamage(double rawChunk, Profile target) {
        if (rawChunk <= 0) return 0;
        double f = 2.0 + target.toughness() / 4.0;
        double armorNow = clamp(target.armor() - rawChunk / f, target.armor() * 0.2, 20.0);
        double armorFactor = 1.0 - clamp(armorNow / 25.0, 0.0, 1.0);
        double afterArmor = rawChunk * armorFactor;
        double afterResistance = afterArmor * clamp(target.resistance(), 0.0, 1.0);
        return afterResistance * (1.0 - clamp(target.protection(), 0.0, 20.0) / 25.0);
    }

    private static List<Double> build(int hits, Limits limits, Profile target) {
        double maxFall = Math.max(0, limits.maxFall());
        if (maxFall < MIN_BONUS_FALL) return null;

        double[] desired = desiredHeights(hits, limits);
        List<Double> out = new ArrayList<>(hits);
        double prevRaw = target.lastRaw();
        // Required effective damage: the opener must kill from the current health pool,
        // every later hit must kill through a fresh totem (1 HP + 8 absorption). The pop
        // consumes all absorption before health is reset, so every post-pop hit sees
        // exactly 8 absorption regardless of the pre-fight absorption value.
        double openerNeed = Math.max(1.0, target.health() + target.absorption());
        double followNeed = TOTEM_EHP;

        for (int i = 0; i < hits; i++) {
            double need = (i == 0 ? openerNeed : followNeed) * SAFETY;
            double height = heightForEffective(prevRaw, need, target, maxFall);
            if (Double.isNaN(height)) return null;
            if (desired != null && i < desired.length) height = Math.max(height, desired[i]);
            if (i == 0) {
                height = Math.max(height, limits.minFall());
            } else {
                height = Math.max(height, out.get(i - 1) + Math.max(0.05, limits.minStep()));
            }
            if (height > maxFall + 1e-9) return null;
            out.add(height);
            prevRaw = rawDamage(height, BURST_BASE_DAMAGE);
        }

        if (limits.mode() == Mode.SPREAD && hits > 1) {
            // The required hits are placed; use whatever headroom is left on the later
            // hits. They already beat the totem, so extra damage is only upside.
            double extra = maxFall - out.get(hits - 1);
            if (extra > 1e-9) {
                for (int i = 1; i < hits; i++) {
                    out.set(i, Math.min(maxFall, out.get(i) + extra * i / (hits - 1)));
                }
            }
        }

        // Strictly increasing is what makes the server's delta branch accept every hit.
        for (int i = 1; i < hits; i++) {
            if (out.get(i) <= out.get(i - 1) + 1e-9) return null;
        }
        return out;
    }

    private static double[] desiredHeights(int hits, Limits limits) {
        if (limits.mode() == Mode.INCREMENTAL) {
            double[] out = new double[hits];
            double step = Math.max(0.05, limits.increment());
            for (int i = 0; i < hits; i++) out[i] = limits.base() + i * step;
            return out;
        }
        if (limits.mode() == Mode.LIST) {
            List<Double> parsed = parseList(limits.list());
            if (parsed.isEmpty()) return null;
            double[] out = new double[hits];
            double step = Math.max(Math.max(0.05, limits.minStep()), Math.max(0.05, limits.increment()));
            for (int i = 0; i < hits; i++) {
                out[i] = i < parsed.size() ? parsed.get(i) : out[i - 1] + step;
            }
            return out;
        }
        return null;
    }

    /**
     * Lowest fall that makes {@code effective(raw(fall) - prevRaw) >= need}. Binary search
     * is safe because both the mace bonus and the post-mitigation damage are monotonic.
     */
    private static double heightForEffective(double prevRaw, double need, Profile target, double maxFall) {
        double lo = MIN_BONUS_FALL;
        double hi = Math.max(lo, maxFall);
        if (rawDamage(hi, BURST_BASE_DAMAGE) - prevRaw <= 0) return Double.NaN;
        if (effectiveDamage(rawDamage(hi, BURST_BASE_DAMAGE) - prevRaw, target) < need) return Double.NaN;
        for (int i = 0; i < 64; i++) {
            double mid = (lo + hi) / 2.0;
            if (effectiveDamage(rawDamage(mid, BURST_BASE_DAMAGE) - prevRaw, target) >= need) hi = mid;
            else lo = mid;
        }
        return hi;
    }

    private static Outcome simulate(List<Double> heights, Profile target, int wanted) {
        double hp = target.health();
        double absorption = target.absorption();
        double lastRaw = target.lastRaw();
        int pops = 0;
        boolean kill = false;

        for (double height : heights) {
            double raw = rawDamage(height, BURST_BASE_DAMAGE);
            double chunk = raw - lastRaw;
            lastRaw = raw;
            if (chunk <= 0) continue;

            double damage = effectiveDamage(chunk, target);
            double absorbed = Math.min(absorption, damage);
            absorption -= absorbed;
            damage -= absorbed;
            hp -= damage;
            if (hp <= 0) {
                if (pops < wanted) {
                    // A totem sets health to 1 and absorption to at least 8; excess damage
                    // from the pop hit is discarded (vanilla calls tryUseDeathProtector
                    // after the health update and clamps back to 1).
                    pops++;
                    hp = 1.0;
                    absorption = Math.max(absorption, 8.0);
                } else {
                    kill = true;
                    break;
                }
            }
        }
        return new Outcome(pops, kill);
    }

    /** Kills first, then drains the most totems; ties keep the earlier (shorter) plan. */
    private static boolean better(Plan candidate, Plan current) {
        if (candidate.heights().isEmpty()) return false;
        if (current.heights().isEmpty()) return true;
        if (candidate.kill() != current.kill()) return candidate.kill();
        return candidate.pops() > current.pops();
    }

    private static boolean escalated(List<Double> chosen, Limits limits) {
        double[] desired = desiredHeights(chosen.size(), limits);
        if (desired == null) return false;
        for (int i = 0; i < chosen.size() && i < desired.length; i++) {
            if (chosen.get(i) > desired[i] + 0.01) return true;
        }
        return false;
    }

    private static List<Double> parseList(List<String> raw) {
        List<Double> list = new ArrayList<>();
        if (raw == null) return list;
        for (String s : raw) {
            if (s == null) continue;
            try {
                double v = Double.parseDouble(s.trim());
                if (v > 0) list.add(v);
            } catch (NumberFormatException ignored) {}
        }
        Collections.sort(list);
        return list;
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private record Outcome(int pops, boolean kill) {}
}
