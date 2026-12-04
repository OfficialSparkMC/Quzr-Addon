package com.macekill.addon.modules;

import com.macekill.addon.MaceKillAddon;
import com.macekill.addon.modules.macekill.BurstHeights;
import com.macekill.addon.modules.macekill.Combat;
import meteordevelopment.meteorclient.events.entity.player.AttackEntityEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.friends.Friends;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.InteractionHand;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Smasher - totem-bypass mace smash triggered by the specific entity YOU hit (or that
 * another module sends an attack packet to). The smash is performed locally (vertical
 * VClip from your current position onto the hit entity) - no long-range teleport.
 */
public class Smasher extends Module {
    // ==================== 设置组 ====================
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgExploit = settings.createGroup("Attack");
    private final SettingGroup sgTotem = settings.createGroup("Totem Bypass");
    private final SettingGroup sgTarget = settings.createGroup("Target");

    // ---- 通用 ----
    private final Setting<Double> moveDistance = sgGeneral.add(new DoubleSetting.Builder()
            .name("Move Step").description("Max distance per movement packet")
            .defaultValue(8).min(1).max(128).sliderRange(1, 128).build()
    );

    private final Setting<Boolean> autoSwitch = sgGeneral.add(new BoolSetting.Builder()
            .name("Auto Switch").description("Auto-switch to mace").defaultValue(true).build()
    );

    private final Setting<Boolean> rotate = sgGeneral.add(new BoolSetting.Builder()
            .name("Rotate").description("Face target when attacking").defaultValue(true).build()
    );

    private final Setting<Boolean> swingHand = sgGeneral.add(new BoolSetting.Builder()
            .name("Swing Hand").description("Swing hand client-side on attack").defaultValue(false).build()
    );

    private final Setting<Boolean> returnPos = sgGeneral.add(new BoolSetting.Builder()
            .name("Return to Start").description("Return to where you were standing when you hit")
            .defaultValue(true).build()
    );

    private final Setting<Boolean> disableWhenBlocked = sgGeneral.add(new BoolSetting.Builder()
            .name("Disable When Blocked").description("Skip the smash if the target is blocking with a recent damage source, invulnerable, or in creative mode (MaceTotemFail guard; prevents pointless death)")
            .defaultValue(true).build()
    );

    // ---- 攻击 ----
    private final Setting<Boolean> maxPower = sgExploit.add(new BoolSetting.Builder()
            .name("Max Damage").description("Use max safe height (300) when on, set height when off")
            .defaultValue(true).build()
    );

    private final Setting<Integer> fallHeight = sgExploit.add(new IntSetting.Builder()
            .name("Attack Height").description("Fall height (mace damage) used for the attack")
            .defaultValue(170).min(1).max(MAX_ATTACK_HEIGHT).sliderRange(1, MAX_ATTACK_HEIGHT)
            .visible(() -> !maxPower.get()).build()
    );

    private final Setting<Boolean> silentSwap = sgExploit.add(new BoolSetting.Builder()
            .name("Silent Swap").description("Swap to mace without sending a slot packet").defaultValue(false).build()
    );

    private final Setting<Integer> fallPackets = sgExploit.add(new IntSetting.Builder()
            .name("Fall Packets").description("Rotation-only packets (onGround=false) sent before each hit to prime the fake fall distance. Required to fake large falls on vanilla/strict servers; harmless on Paper. 0 = off.")
            .defaultValue(4).min(0).max(17).sliderMax(17).build()
    );

    // ---- 图腾绕过 ----
    private final Setting<Boolean> totemBypass = sgTotem.add(new BoolSetting.Builder()
            .name("Totem Bypass").description("Drain totems with multi-height hits, then kill at full height")
            .defaultValue(false).build()
    );

    private final Setting<Boolean> detectTotem = sgTotem.add(new BoolSetting.Builder()
            .name("Detect Totem").description("Only drain if the target is actually holding a totem")
            .defaultValue(true).visible(totemBypass::get).build()
    );

    private final Setting<DrainMode> drainMode = sgTotem.add(new EnumSetting.Builder<DrainMode>()
            .name("Drain Mode").description("Spread: even heights to pop N totems | List: custom list, extended upward | Incremental: base + step per hit")
            .defaultValue(DrainMode.SPREAD).visible(totemBypass::get).build()
    );

    private final Setting<List<String>> drainHeights = sgTotem.add(new StringListSetting.Builder()
            .name("Drain Heights").description("Heights used to drain totems before the kill")
            .defaultValue("4", "8", "12", "16")
            .visible(() -> totemBypass.get() && drainMode.get() == DrainMode.LIST).build()
    );

    private final Setting<Integer> baseDrainHeight = sgTotem.add(new IntSetting.Builder()
            .name("Base Drain Height").description("Starting height for incremental drain attacks")
            .defaultValue(4).min(1).max(50).sliderMax(50)
            .visible(() -> totemBypass.get() && drainMode.get() == DrainMode.INCREMENTAL).build()
    );

    private final Setting<Integer> heightIncrement = sgTotem.add(new IntSetting.Builder()
            .name("Height Increment").description("Added height per drain attack")
            .defaultValue(4).min(1).max(20).sliderMax(20)
            .visible(() -> totemBypass.get() && drainMode.get() == DrainMode.INCREMENTAL).build()
    );

    private final Setting<Integer> totemAttacks = sgTotem.add(new IntSetting.Builder()
            .name("Totem Attacks").description("Number of drain attacks before the kill")
            .defaultValue(4).min(1).max(15).sliderMax(15)
            .visible(totemBypass::get).build()
    );

    private final Setting<Integer> totemsToPop = sgTotem.add(new IntSetting.Builder()
            .name("Totems To Pop").description("How many totems to pop (1-198)")
            .defaultValue(24).min(1).max(198).sliderMax(198)
            .visible(totemBypass::get).build()
    );

    private final Setting<Double> heightStep = sgTotem.add(new DoubleSetting.Builder()
            .name("Height Step").description("Minimum separation between burst heights in blocks. 1.0 = classic 1-block steps; 0.5/0.25 packs big bursts with far fewer packets")
            .defaultValue(1.0).min(0.25).max(2.0).sliderRange(0.25, 2.0)
            .visible(totemBypass::get).build()
    );

    private final Setting<Boolean> singleTick = sgTotem.add(new BoolSetting.Builder()
            .name("Single Tick").description("Totem bypass always fires the whole hit list in one mace smash (required to beat AutoTotem)")
            .defaultValue(true).visible(() -> false).build()
    );

    private final Setting<Integer> bypassHitsPerTick = sgTotem.add(new IntSetting.Builder()
            .name("Hits Per Tick").description("Unused - totem bypass is always a single smash")
            .defaultValue(1).min(1).max(20).sliderMax(20)
            .visible(() -> false).build()
    );

    // ---- 目标过滤 ----
    private final Setting<Boolean> players = sgTarget.add(new BoolSetting.Builder()
            .name("Players").description("Smash players").defaultValue(true).build()
    );
    private final Setting<Boolean> entities = sgTarget.add(new BoolSetting.Builder()
            .name("Entities").description("Smash living entities").defaultValue(false).build()
    );
    private final Setting<Boolean> throughWalls = sgTarget.add(new BoolSetting.Builder()
            .name("Through Walls").description("Require line of sight to smash").defaultValue(false).build()
    );
    private final Setting<Boolean> ignoreNamed = sgTarget.add(new BoolSetting.Builder()
            .name("Ignore Named").description("Ignore entities with custom names").defaultValue(false).build()
    );
    private final Setting<ListMode> listMode = sgTarget.add(new EnumSetting.Builder<ListMode>()
            .name("List Mode").description("Whitelist or blacklist").defaultValue(ListMode.Off).build()
    );
    private final Setting<String> playerList = sgTarget.add(new StringSetting.Builder()
            .name("Player List").description("Comma separated").defaultValue("")
            .visible(() -> listMode.get() != ListMode.Off).build()
    );

    // ==================== 状态 ====================
    private enum Phase { IDLE, SMASH, RETURN_DELAY }
    private enum ListMode { Off, Whitelist, Blacklist }
    private enum DrainMode { SPREAD, LIST, INCREMENTAL }

    private Phase phase = Phase.IDLE;
    private int delayTicks;
    private int attackCount;
    private Vec3 originalPos;
    private double lastSentX, lastSentY, lastSentZ;
    private LivingEntity target;
    private LivingEntity pendingTarget;
    private float preHealth;
    private int freeCooldown = 0;
    private int originalSlot = -1;
    private int maceSlot = -1;
    private int maceSwapBackSlot = -1;
    private int silentRevertSlot = -1;
    private boolean noMaceWarned = false;

    public static final int MAX_ATTACK_HEIGHT = 300;

    public Smasher() {
        super(MaceKillAddon.CATEGORY, "Smasher", "Mace totem-bypass smash triggered by your hit / an attack packet on a specific entity (no auto-TP)");
    }

    @Override
    public void onDeactivate() {
        // Restore a swapped-in mace before clearing state, otherwise the inventory is left rearranged.
        if (maceSwapBackSlot >= 0 && originalSlot >= 0 && mc.player != null && mc.gameMode != null) {
            InvUtils.move().from(originalSlot).to(maceSwapBackSlot);
            maceSwapBackSlot = -1;
        }
        // Revert a pending silent-swap server selection so the slot stays in sync.
        revertSilentSwap();
        phase = Phase.IDLE;
        target = null;
        pendingTarget = null;
        originalPos = null;
        originalSlot = -1;
        maceSlot = -1;
        silentRevertSlot = -1;
        lastSentX = 0;
        lastSentY = 0;
        lastSentZ = 0;
        preHealth = 0;
        freeCooldown = 0;
        attackCount = 0;
    }

    // ==================== 触发 ====================

    /** Other modules can call this to make Smasher smash an entity. */
    public static void request(LivingEntity target) {
        Smasher m = Modules.get().get(Smasher.class);
        if (m != null && m.isActive() && m.phase == Phase.IDLE) {
            m.pendingTarget = target;
        }
    }

    // Manual hit: Meteor posts AttackEntityEvent whenever the player attacks an entity.
    @EventHandler
    private void onAttackEntity(AttackEntityEvent event) {
        if (phase != Phase.IDLE) return;
        if (!(event.entity instanceof LivingEntity le)) return;
        if (!hitCheck(le)) return;
        pendingTarget = le;
    }

    // Injection: any module that sends an attack packet on an entity triggers the smash too.
    // In 26.x the attack is its own packet (ServerboundAttackPacket) carrying the entity id.
    @EventHandler
    private void onPacketSend(PacketEvent.Send event) {
        if (phase != Phase.IDLE) return;
        if (!(event.packet instanceof ServerboundAttackPacket pkt)) return;
        if (mc.level == null) return;
        Entity e = mc.level.getEntity(pkt.entityId());
        if (!(e instanceof LivingEntity le)) return;
        if (!hitCheck(le)) return;
        pendingTarget = le;
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.level == null) return;

        switch (phase) {
            case IDLE -> {
                // After an unhittable attempt we pause briefly so the player can move freely.
                if (freeCooldown > 0) {
                    freeCooldown--;
                    return;
                }
                if (pendingTarget != null) {
                    LivingEntity t = pendingTarget;
                    pendingTarget = null;
                    if (checkAndSwapWeapon()) {
                        originalPos = new Vec3(mc.player.getX(), mc.player.getY(), mc.player.getZ());
                        lastSentY = originalPos.y;
                        attackCount = 0;
                        preHealth = t.getHealth() + t.getAbsorptionAmount();
                        target = t;
                        phase = Phase.SMASH;
                    }
                }
            }
            case SMASH -> {
                try {
                    runSmash();
                } catch (Exception e) {
                    boolean stuckUp = originalPos != null && lastSentY > originalPos.y + 3;
                    if (originalPos != null && (returnPos.get() || stuckUp)) returnToStart();
                    else resetState();
                }
            }
            case RETURN_DELAY -> tickReturnDelay();
        }
    }

    // ==================== 攻击核心 ====================

    private void runSmash() {
        if (target == null) { resetState(); return; }

        if (disableWhenBlocked.get() && isBlocked(target)) {
            info("Target is blocking/invulnerable/creative — smash skipped.");
            revertSilentSwap();
            finishAttack();
            return;
        }

        if (totemBypass.get() && target instanceof Player p
                && (!detectTotem.get() || targetHasTotem(p))) {
            int totems = totemsToPop.get();
            if (detectTotem.get()) totems = Math.min(totems, countTotems(p));

            // Accurate count: exactly `totemsToPop` totems -> `totemsToPop` + 1 killing hits
            // (BurstHeights appends one kill hit); nothing extra, capped at MAX_TOTEM_HITS.
            totems = Math.min(totems, Combat.MAX_TOTEM_HITS);
            // AutoTotem re-equips between ticks, so the whole strictly-escalating hit list
            // MUST land in a single tick (one mace smash) or the target always survives.
            // We pierce any roof (world top is the only limit), so this works inside caves:
            // the ascent/descent steps jump past ceiling blocks instead of landing in them.
            // Real available headroom (UNDERGROUND-SAFE): in a cave / under a roof the world
            // top says nothing - scan the target's column for clear, contiguous air below the
            // ceiling. Heights that can't actually be reached in clear space would make several
            // burst hits collide with the ceiling, lose fall distance and deal identical damage.
            // Totem burst heights must fit real headroom: worldTop is open-sky only. Underground
            // / under a roof use availableClearance (contiguous clear air scanned above target),
            // so burst heights stay reachable and deal strictly increasing damage instead of
            // collapsing onto the ceiling and popping nothing.
            int maxH = Math.min(Combat.MAX_TOTEM_HITS, availableClearance(target));
            if (maxH < 8) maxH = 8;
            List<Double> all = BurstHeights.build(totems, maxH, burstMode(),
                drainHeights.get(), baseDrainHeight.get(), heightIncrement.get(), heightStep.get());
            if (all.isEmpty()) {
                error("Failed to build totem-bypass hit list.");
            } else if (all.size() < totems + 1) {
                error("Can only pop ~%d totems here", all.size() - 1);
            }
            warnBurstPackets(all);
            checkMaceDurability(all.size());
            // One column scan for the whole burst (per-hit rescans cost ~1M block
            // lookups for a 198-burst and always return the same column mid-tick).
            Vec3 burstColumn = all.isEmpty() ? null
                : findDropColumn(target, all.get(all.size() - 1));
            boolean first = true;
            for (double h : all) {
                attackOnce(target, h, first, burstColumn);
                first = false;
            }
            // Close movement batching so every burst packet is processed this tick (26.3 netcode).
            mc.getConnection().send(net.minecraft.network.protocol.game.ServerboundClientTickEndPacket.INSTANCE);
            // Silent-swap fix: revert the server slot IMMEDIATELY after the burst.
            revertSilentSwap();
            finishAttack();
            return;
        }

        doAttack(target, getAttackHeight(), true);
    }

    private void doAttack(LivingEntity target, int height, boolean isFinal) {
        attackOnce(target, height);
        if (isFinal) {
            finishAttack();
        } else {
            delayTicks = 0;
            phase = Phase.RETURN_DELAY;
        }
    }

    private void attackOnce(LivingEntity target, double height) {
        attackOnce(target, height, true, null);
    }

    // primeFall: when true, send the rotation-only "stay" packets that seed the fake fall distance.
    // Only the FIRST hit of a totem-bypass burst needs this - re-sending it on every hit wastes the
    // per-tick move-packet budget and causes later hits to be dropped (so only the first totem pops).
    private void attackOnce(LivingEntity target, double height, boolean primeFall) {
        attackOnce(target, height, primeFall, null);
    }

    // column: pre-scanned drop column for bursts (null = scan now). The world does not change
    // mid-tick, so one scan serves the whole burst and saves ~1M block lookups on 198-bursts.
    private void attackOnce(LivingEntity target, double height, boolean primeFall, Vec3 column) {
        if (mc.player == null || mc.level == null || mc.getConnection() == null || height < 1) return;

        // The drop runs in a column whose ATTACK position has a free hitbox within reach
        // (see findDropColumn); ascent height is ty+height clamped to world top.
        double ty = target.getY();
        Vec3 drop = column != null ? column : findDropColumn(target, height);
        double tx = drop.x, tz = drop.z, attackY = drop.y;
        // CAVE/UNDERGROUND-SAFE: requested ascent is ty+height, but clamped to the highest
        // clear contiguous-air Y in the attack column below any ceiling/roof (never inside
        // rock, which the server rejects -> lost fall). In open sky this is ty+height.
        double requestedTop = Math.min(ty + height, Combat.worldTop(mc) - 1);
        double tpY = highestClearY(tx, tz, attackY, requestedTop);

        if (rotate.get()) {
            float yaw = getYawTo(target);
            float pitch = getPitchTo(target);
            mc.getConnection().send(
                    new ServerboundMovePlayerPacket.Rot(yaw, pitch, false, false));
        }

        // Prime the fake fall: report onGround=false (rotation-only, same position). Sending it with
        // onGround=true (e.g. while standing) would RESET the fall and the smash would deal no bonus.
        // Only done when primeFall is set (first hit of a burst) to save packets.
        if (primeFall) {
            for (int i = 0; i < fallPackets.get(); i++) {
                mc.getConnection().send(
                        new ServerboundMovePlayerPacket.Rot(mc.player.getYRot(), mc.player.getXRot(), false, false));
            }
        }

        // Up, then drop onto the target.
        // - The ASCENT is interpolated in <= moveDistance steps so it stays inside the server's
        //   anti-teleport cap; tpY is clamped to clear air in the attack column.
        // - The DESCENT is stepped down in <= moveDistance increments through clear contiguous
        //   air in the attack column; no packet lands inside a block (which the server would
        //   reject, resetting the fall) and no single packet exceeds the per-packet move cap.
        //   So the full fall height is preserved under any roof / inside a cave.
        Vec3 start = new Vec3(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        stepMove(start, new Vec3(tx, attackY, tz));
        stepMove(new Vec3(tx, attackY, tz), new Vec3(tx, tpY, tz));
        stepMoveDown(tx, tpY, attackY, tz);
        lastSentX = tx;
        lastSentY = attackY;
        lastSentZ = tz;

        sendAttack(target);
    }

    // Interpolate a move from->to in steps no larger than moveDistance on any axis. Used for both the
    // vertical VClip and the horizontal teleport to the target, so no single packet exceeds the
    // server's per-packet move cap.
    private void stepMove(Vec3 from, Vec3 to) {
        double step = Math.min(moveDistance.get(), 99);
        double dx = to.x - from.x, dy = to.y - from.y, dz = to.z - from.z;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        int steps = Math.max(1, (int) Math.ceil(dist / step));
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            double x = from.x + dx * t;
            double y = from.y + dy * t;
            double z = from.z + dz * t;
            mc.getConnection().send(
                    new ServerboundMovePlayerPacket.Pos(x, y, z, false, false));
            lastSentX = x;
            lastSentY = y;
            lastSentZ = z;
        }
    }

    // Step DOWN from (x, fromY, z) to (x, toY, z) in <= moveDistance increments through
    // CLEAR contiguous air. The span fromY..toY in this column is verified clear (see
    // findAttackY), so no packet is placed inside a block - which vanilla
    // would reject, resetting the fall. Never teleport through rock. Every packet stays
    // inside the per-packet move cap; a single huge down jump would trip "moved too quickly".
    private void stepMoveDown(double x, double fromY, double toY, double z) {
        double step = Math.min(moveDistance.get(), 99);
        double y = fromY;
        int guard = 0;
        while (y > toY + 1e-6 && guard++ < 10000) {
            double next = y - step;
            if (next < toY) next = toY;
            if (hitboxBlocked(x, next, z)) {
                double clear = firstClearBelow(x, next, z, toY);
                if (clear >= toY) next = clear;  // stay in clear air; never emit in-rock
                else break;
            }
            y = next;
            mc.getConnection().send(
                    new ServerboundMovePlayerPacket.Pos(x, y, z, false, false));
            lastSentX = x;
            lastSentY = y;
            lastSentZ = z;
            if (Math.abs(y - toY) < 1e-6) break;
        }
    }

    private boolean hitboxBlocked(double x, double y, double z) {
        int bx0 = (int) Math.floor(x - 0.3);
        int bx1 = (int) Math.floor(x + 0.3);
        int bz0 = (int) Math.floor(z - 0.3);
        int bz1 = (int) Math.floor(z + 0.3);
        int by0 = (int) Math.floor(y);
        int by1 = (int) Math.floor(y + 1.8);
        for (int bx = bx0; bx <= bx1; bx++) {
            for (int by = by0; by <= by1; by++) {
                for (int bz = bz0; bz <= bz1; bz++) {
                    if (!mc.level.getBlockState(new BlockPos(bx, by, bz)).isAir()) return true;
                }
            }
        }
        return false;
    }

    private double firstClearBelow(double x, double y, double z, double floorY) {
        double yy = y;
        while (yy > floorY) {
            if (!hitboxBlocked(x, yy, z)) return yy;
            yy -= 0.5;
        }
        return floorY;
    }

    // Find where to drop onto the target. The returned Y is the ATTACK position, chosen so
    // the final packet never lands inside a block: two-phase search —
    // (1) open sky fast path: nearest fully-clear column (no ceiling skips on the way down);
    // (2) cave path: nearest column with a FREE hitbox position within attack reach (2.9
    // blocks of the target center). Phase 2 is what makes 2-high tunnels work — the old
    // fixed ty+1.1 put the head inside the ceiling, the server reset the fall, and every
    // hit dealt no bonus. Falls back to the target column if nothing is free (best effort).
    private Vec3 findDropColumn(LivingEntity target, double height) {
        double ty = target.getY();
        int topY = (int) Math.floor(Math.min(ty + height, Combat.worldTop(mc) - 1));
        int botY = (int) Math.floor(ty + 1);
        int cx = (int) Math.floor(target.getX());
        int cz = (int) Math.floor(target.getZ());

        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                if (dx == 0 && dz == 0) continue;        // target column checked as fallback
                if (Math.hypot(dx, dz) > 2.5) continue;  // keep within attack reach
                int x = cx + dx, z = cz + dz;
                boolean clear = true;
                for (int y = botY; y <= topY; y++) {
                    if (!mc.level.getBlockState(new BlockPos(x, y, z)).isAir()) {
                        clear = false;
                        break;
                    }
                }
                if (clear) return new Vec3(x + 0.5, findAttackY(x + 0.5, z + 0.5, target), z + 0.5);
            }
        }
        Vec3 best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                if (Math.hypot(dx, dz) > 2.5) continue;
                int x = cx + dx, z = cz + dz;
                double ay = findAttackY(x + 0.5, z + 0.5, target);
                if (ay < 0) continue; // no free in-reach spot in this column
                // Target's own column first, then nearest; higher attack Y wins ties
                // (shorter descent, closer to the drop path).
                double score = Math.hypot(dx, dz) * 10 - ay * 0.001;
                if (score < bestScore) { bestScore = score; best = new Vec3(x + 0.5, ay, z + 0.5); }
            }
        }
        if (best != null) return best;
        return new Vec3(target.getX(), ty + 1.1, target.getZ());
    }

    // Highest free-hitbox Y within attack reach of the target, or -1 if none.
    // Scans top-down so the winner is the highest valid spot (shortest descent).
    private double findAttackY(double x, double z, LivingEntity target) {
        double cx = target.getX(), cy = target.getY() + target.getBbHeight() * 0.5, cz = target.getZ();
        for (double y = target.getY() + 2.5; y >= target.getY() - 1.0; y -= 0.5) {
            if (hitboxBlocked(x, y, z)) continue;
            double dx = x - cx, dy = (y + 0.9) - cy, dz = z - cz;
            if (dx * dx + dy * dy + dz * dz > 2.9 * 2.9) continue;
            return y;
        }
        return -1;
    }

    // Highest clear, contiguous-air Y in column (x,z) reachable from fromY upward without
    // crossing a block, capped at maxY. In a cave/under a roof this is ceiling-minus-headroom;
    // in open sky it is maxY. Never returns inside a block. (Totem BurstHeights relies on
    // tpY=ty+h; in open space highestClearY returns exactly ty+h, unchanged.)
    private double highestClearY(double x, double z, double fromY, double maxY) {
        double limit = Math.max(fromY, maxY);
        double best = fromY;
        for (double cy = fromY; cy <= limit + 1e-6; cy += 0.5) {
            double probe = Math.min(cy, limit);
            if (hitboxBlocked(x, probe, z)) break;   // ceiling / rock above: stop below it
            best = probe;
            if (probe >= limit - 1e-6) break;
        }
        return best;
    }

    // Highest clear, contiguous-air Y in column (x,z) reachable from fromY upward without
    // crossing a block, capped at maxY. In a cave/under a roof this is ceiling-minus-headroom;
    // in open sky it is maxY. Never returns inside a block. (Totem BurstHeights relies on
    // tpY=ty+h; in open space highestClearY returns exactly ty+h, unchanged.)
    private double highestClearY(double x, double z, double fromY, double maxY) {
        double limit = Math.max(fromY, maxY);
        double best = fromY;
        for (double cy = fromY; cy <= limit + 1e-6; cy += 0.5) {
            double probe = Math.min(cy, limit);
            if (hitboxBlocked(x, probe, z)) break;   // ceiling / rock above: stop below it
            best = probe;
            if (probe >= limit - 1e-6) break;
        }
        return best;
    }

    // Clear contiguous vertical headroom above the target in its own column: how high we can
    // rise (and thus fall back from) without piercing a ceiling. Used for totem-burst maxH so
    // burst heights stay reachable underground instead of promising open-sky worldTop.
    private int availableClearance(LivingEntity target) {
        double baseY = target.getY();
        double top = highestClearY(target.getX(), target.getZ(), baseY, Combat.worldTop(mc) - 1);
        return Math.max(0, (int) Math.floor(top - baseY));
    }

    private void sendAttack(LivingEntity target) {
        // The mace selection (client vs server) is handled in checkAndSwapWeapon; the attack always
        // uses whatever the SERVER currently has selected, so we just send the hit here.
        mc.getConnection().send(new ServerboundAttackPacket(target.getId()));

        if (swingHand.get()) {
            mc.player.swing(InteractionHand.MAIN_HAND, mc.player.getMainHandItem().getAttackAnimation(), true);
        }
    }

    private void finishAttack() {
        if (originalPos == null) {
            resetState();
            return;
        }
        // Always pass through the return phase so we can check whether the hit actually landed.
        // If it didn't (unhittable target) we force a return and let the player move freely.
        delayTicks = 0;
        phase = Phase.RETURN_DELAY;
    }

    // Return to the original position by descending in stepped packets (a single huge vertical
    // jump is often ignored by the server, which leaves the player stranded up in the sky).
    private void returnToStart() {
        if (originalPos == null) {
            resetState();
            return;
        }

        // Did the smash actually deal damage? If not, the target was unhittable - get back to the
        // start and pause briefly so the player can move freely instead of being yanked again.
        boolean damaged = false;
        if (target != null) {
            float cur = target.getHealth() + target.getAbsorptionAmount();
            damaged = !target.isAlive() || cur < preHealth - 0.5f;
        }
        boolean doReturn = originalPos != null && (!damaged || returnPos.get());
        if (!damaged) {
            doReturn = originalPos != null;
            freeCooldown = 40; // ~2s of free movement after an unhittable attempt
        }

        if (doReturn) {
            double fromY = lastSentY;
            double step = moveDistance.get();
            double total = originalPos.y - fromY;
            int steps = (int) Math.ceil(Math.abs(total) / step);
            if (steps < 1) steps = 1;

            for (int i = 1; i <= steps; i++) {
                double y = fromY + total * i / steps;
                mc.getConnection().send(
                        new ServerboundMovePlayerPacket.Pos(originalPos.x, y, originalPos.z, false, false));
            }

            mc.getConnection().send(
                    new ServerboundMovePlayerPacket.Pos(originalPos.x, originalPos.y, originalPos.z, true, false));

            if (mc.player != null) {
                mc.player.setPos(originalPos.x, originalPos.y, originalPos.z);
            }
        } else if (mc.player != null) {
            // We did not return (e.g. a successful hit with Return-to-Start off). The position packets
            // moved the SERVER to the smash spot but the client was never updated, so client and server
            // disagree - which makes block break/place (and every interaction) fail. Snap the client to
            // the server's final position so they stay in sync.
            mc.player.setPos(lastSentX, lastSentY, lastSentZ);
        }

        resetState();
    }

    private void tickReturnDelay() {
        delayTicks++;
        if (delayTicks >= 3) {
            returnToStart();
        }
    }

    private void resetState() {
        // Safety net — the burst path already reverts immediately after the last hit.
        revertSilentSwap();
        if (maceSwapBackSlot >= 0 && mc.player != null && mc.gameMode != null) {
            swapMace(maceSwapBackSlot, originalSlot);
            maceSwapBackSlot = -1;
        }
        phase = Phase.IDLE;
        delayTicks = 0;
        attackCount = 0;
        target = null;
        originalPos = null;
        originalSlot = -1;
        maceSlot = -1;
        silentRevertSlot = -1;
        lastSentX = 0;
        lastSentY = 0;
        lastSentZ = 0;
    }

    // Silent-swap revert, extracted so the burst reverts IMMEDIATELY after the last hit
    // instead of waiting for resetState() after the 3-tick RETURN_DELAY.
    private void revertSilentSwap() {
        if (silentRevertSlot >= 0 && mc.getConnection() != null) {
            mc.getConnection().send(new ServerboundSetCarriedItemPacket(silentRevertSlot));
            silentRevertSlot = -1;
        }
    }

    private BurstHeights.Mode burstMode() {
        if (drainMode.get() == DrainMode.LIST) return BurstHeights.Mode.LIST;
        if (drainMode.get() == DrainMode.INCREMENTAL) return BurstHeights.Mode.INCREMENTAL;
        return BurstHeights.Mode.SPREAD;
    }

    // A 198-hit burst is thousands of move packets in ONE tick — only feasible on servers
    // without packet limits. Estimate and warn so users raise Move Step instead of getting kicked.
    private void warnBurstPackets(List<Double> heights) {
        if (heights.size() < 10) return;
        double step = Math.max(1.0, Math.min(moveDistance.get(), 99));
        long total = 0;
        for (double h : heights) total += 2L * (long) Math.ceil(h / step) + 2;
        if (total > 1500) warning("Burst of %d hits ≈ %d packets in one tick — raise Move Step or expect a kick", heights.size(), total);
    }

    // A landed hit costs 1 mace durability (vanilla) — a 198-hit burst eats ~198 of it.
    // Warn before the burst instead of snapping the mace mid-fight (Unbreaking, e.g. via
    // ItemGiver, divides the loss; Detect Totem + a sane Totems To Pop shrinks the burst).
    private void checkMaceDurability(int hits) {
        if (hits < 10) return;
        int left = maceDurabilityLeft();
        if (left == Integer.MAX_VALUE) return;
        if (left < hits) {
            error("Mace has %d durability left but the burst needs ~%d hits — it may break! Lower Totems To Pop / enable Detect Totem, or add Unbreaking via ItemGiver.", left, hits);
        }
    }

    // Remaining durability of the mace we are smashing with (MAX_VALUE if unassessable).
    private int maceDurabilityLeft() {
        if (mc.player == null) return Integer.MAX_VALUE;
        Inventory inv = mc.player.getInventory();
        ItemStack mace = null;
        if (maceSlot >= 0 && maceSlot < inv.getContainerSize() && inv.getItem(maceSlot).is(Items.MACE)) {
            mace = inv.getItem(maceSlot);
        } else if (inv.getItem(inv.getSelectedSlot()).is(Items.MACE)) {
            mace = inv.getItem(inv.getSelectedSlot());
        } else {
            for (int i = 0; i < 9; i++) {
                if (inv.getItem(i).is(Items.MACE)) { mace = inv.getItem(i); break; }
            }
        }
        if (mace == null || !mace.isDamageableItem()) return Integer.MAX_VALUE;
        return mace.getMaxDamage() - mace.getDamageValue();
    }

    // ==================== 武器切换 ====================

    private boolean checkAndSwapWeapon() {
        originalSlot = getSelectedSlot();
        maceSwapBackSlot = -1;

        if (!autoSwitch.get()) return true;

        Inventory inv = mc.player.getInventory();

        if (inv.getItem(originalSlot).is(Items.MACE)) {
            maceSlot = originalSlot;
            noMaceWarned = false;
            return true;
        }

        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(Items.MACE)) {
                maceSlot = i;
                noMaceWarned = false;
                if (i != originalSlot) {
                    // Always tell the SERVER to select the mace so the smash actually uses it.
                    mc.getConnection().send(new ServerboundSetCarriedItemPacket(i));
                    if (silentSwap.get()) {
                        // Silent: keep the CLIENT view on the original slot, and remember to revert
                        // the server selection afterwards so the swap is never visible (and the player's
                        // real selected item stays in sync, so block break/place keeps working).
                        silentRevertSlot = originalSlot;
                    } else {
                        setSelectedSlot(inv, i);
                    }
                }
                return true;
            }
        }

        int src = -1;
        for (int i = 9; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).is(Items.MACE)) {
                src = i;
                break;
            }
        }
        if (src == -1) {
            if (!noMaceWarned) {
                error("No mace found in inventory, attack cancelled.");
                noMaceWarned = true;
            }
            return false;
        }

        swapMace(src, originalSlot);
        maceSlot = originalSlot;
        maceSwapBackSlot = src;
        if (mc.getConnection() == null) return false;
        mc.getConnection().send(new ServerboundSetCarriedItemPacket(originalSlot));
        noMaceWarned = false;
        return true;
    }

    // Swap the mace (any inventory slot) into the selected hotbar slot using a real click-slot SWAP,
    // which works even when the mace is not in the hotbar.
    private void swapMace(int invSlot, int hotbarSlot) {
        if (mc.player == null || mc.gameMode == null) return;
        if (hotbarSlot < 0 || hotbarSlot > 8) return;
        if (invSlot < 0 || invSlot >= mc.player.getInventory().getContainerSize()) return;
        int screenSlot = invSlot;
        if (invSlot >= 36 && invSlot <= 39) screenSlot = invSlot - 31; // armor -> 5..8
        else if (invSlot == 40) screenSlot = 45; // offhand
        mc.gameMode.handleContainerInput(
                mc.player.inventoryMenu.containerId, screenSlot, hotbarSlot, ContainerInput.SWAP, mc.player);
    }

    // ==================== 目标过滤 ====================

    private boolean hitCheck(Entity entity) {
        if (!(entity instanceof LivingEntity le) || le.isDeadOrDying()) return false;
        if (entity == mc.player) return false;

        if (entity instanceof Player player) {
            if (!players.get()) return false;
            if (player.isSpectator()) return false;
            if (Friends.get().isFriend(player)) return false;
            if (!Friends.get().shouldAttack(player)) return false;

            if (listMode.get() != ListMode.Off) {
                List<String> list = parsePlayerList();
                String name = player.getName().getString();
                if (listMode.get() == ListMode.Whitelist && !list.contains(name)) return false;
                if (listMode.get() == ListMode.Blacklist && list.contains(name)) return false;
            }
        } else {
            if (!entities.get()) return false;
        }

        if (ignoreNamed.get() && entity.hasCustomName()) return false;
        if (!throughWalls.get() && !mc.player.hasLineOfSight(entity)) return false;

        return true;
    }

    // MaceTotemFail's "Disable When Blocked" guard: a blocking target with a recent
    // damage source, an invulnerable target, or a creative player is not worth the
    // teleport (the burst would be ignored and can leave you out of position).
    private boolean isBlocked(LivingEntity living) {
        return (living.isBlocking() && living.getLastDamageSource() != null)
            || living.isInvulnerable()
            || (living instanceof net.minecraft.world.entity.player.Player cp && cp.isCreative());
    }

    // ==================== 高度计算 ====================

    private int getAttackHeight() {
        // Mobs (sheep, cow, creeper, ...) are never totem-bypassed: pierce any roof and use the
        // full configured height so they die in a single hit, even in a cave.
        if (!(target instanceof Player)) {
            return maxPower.get() ? MAX_ATTACK_HEIGHT : Math.min(fallHeight.get(), MAX_ATTACK_HEIGHT);
        }
        if (maxPower.get()) return MAX_ATTACK_HEIGHT;
        return Math.min(fallHeight.get(), MAX_ATTACK_HEIGHT);
    }

    // ==================== 旋转 ====================

    private float getYawTo(Entity target) {
        double dx = target.getX() - mc.player.getX();
        double dz = target.getZ() - mc.player.getZ();
        return (float) (Math.toDegrees(Math.atan2(-dx, dz)));
    }

    private float getPitchTo(Entity target) {
        double dx = target.getX() - mc.player.getX();
        double dy = target.getEyeY() - mc.player.getEyeY();
        double dz = target.getZ() - mc.player.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);
        return (float) -Math.toDegrees(Math.atan2(dy, dist));
    }

    // ==================== 反射 ====================

    // Public inventory API — the old getDeclaredField("selectedSlot") reflection used the
    // Yarn name, which does not exist at runtime (intermediary), so reads returned 0 and
    // silent-swap reverts sent the wrong slot. See macekill.Inventory.
    private int getSelectedSlot() {
        if (mc.player == null) return 0;
        return mc.player.getInventory().getSelectedSlot();
    }

    private void setSelectedSlot(Inventory inv, int slot) {
        if (inv == null || slot < 0 || slot > 8) return;
        inv.setSelectedSlot(slot);
    }

    private boolean targetHasTotem(Player player) {
        return countTotems(player) > 0;
    }

    private int countTotems(Player player) {
        int n = 0;
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).is(Items.TOTEM_OF_UNDYING)) n++;
        }
        return n;
    }

    private List<String> parsePlayerList() {
        List<String> list = new ArrayList<>();
        for (String s : playerList.get().split(",")) {
            String trim = s.trim();
            if (!trim.isEmpty()) list.add(trim);
        }
        return list;
    }

    @Override
    public String getInfoString() {
        if (totemBypass.get() && target instanceof Player) return "Totem Bypass";
        return target != null ? target.getName().getString() : "Idle";
    }
}
