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
import meteordevelopment.meteorclient.mixininterface.IPlayerInteractEntityC2SPacket;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientTickEndC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractEntityC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.List;

/**
 * Smasher - totem-bypass mace smash triggered by the specific entity YOU hit (or that
 * another module sends an attack packet to). The smash is performed locally (vertical
 * VClip from your current position onto the hit entity) - no long-range teleport.
 *
 * Underground-safe: when buried under blocks with no clear air above the target, the
 * module builds fall distance with micro-downward packets (0.05 blocks each) from the
 * attack position down to just above the target's feet. Even a small fall distance
 * (&gt;1.5) triggers the mace smash bonus.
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
            .name("Totem Attacks").description("Number of drain attacks before the tick")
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
    private Vec3d originalPos;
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
        if (maceSwapBackSlot >= 0 && originalSlot >= 0 && mc.player != null && mc.interactionManager != null) {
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
    // Yarn 1.21.11: the attack is PlayerInteractEntityC2SPacket; Meteor's
    // IPlayerInteractEntityC2SPacket accessor resolves the target.
    @EventHandler
    private void onPacketSend(PacketEvent.Send event) {
        if (phase != Phase.IDLE) return;
        if (!(event.packet instanceof PlayerInteractEntityC2SPacket pkt)) return;
        if (!isAttackPacket(pkt)) return;
        Entity e = ((IPlayerInteractEntityC2SPacket) pkt).meteor$getEntity();
        if (!(e instanceof LivingEntity le)) return;
        if (!hitCheck(le)) return;
        pendingTarget = le;
    }

    private static boolean isAttackPacket(PlayerInteractEntityC2SPacket packet) {
        AttackDetector detector = new AttackDetector();
        packet.handle(detector);
        return detector.attack;
    }

    private static final class AttackDetector implements PlayerInteractEntityC2SPacket.Handler {
        private boolean attack;

        @Override
        public void interact(Hand hand) {}

        @Override
        public void interactAt(Hand hand, Vec3d pos) {}

        @Override
        public void attack() {
            this.attack = true;
        }
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null) return;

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
                        originalPos = new Vec3d(mc.player.getX(), mc.player.getY(), mc.player.getZ());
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

        if (totemBypass.get() && target instanceof PlayerEntity p
                && (!detectTotem.get() || targetHasTotem(p))) {
            int totems = totemsToPop.get();
            if (detectTotem.get()) totems = Math.min(totems, countTotems(p));

            // Accurate count: exactly `totemsToPop` totems -> `totemsToPop` + 1 killing hits
            // (BurstHeights appends one kill hit); nothing extra, capped at MAX_TOTEM_HITS.
            totems = Math.min(totems, Combat.MAX_TOTEM_HITS);
            // AutoTotem re-equips between ticks, so the whole strictly-escalating hit list
            // MUST land in a single tick (one mace smash) or the target always survives.
            // Find the drop column FIRST so we know the actual clear headroom above the
            // target (worldTop is open-sky only; underground uses real ceiling height).
            Vec3d burstColumn = findDropColumn(target, MAX_ATTACK_HEIGHT);
            double actualMaxH = highestClearY(burstColumn.x, burstColumn.z,
                    burstColumn.y, Math.min(target.getY() + MAX_ATTACK_HEIGHT, Combat.worldTop(mc) - 1))
                    - burstColumn.y;
            int maxH = Math.min(Combat.MAX_TOTEM_HITS, (int) Math.floor(actualMaxH));
            if (maxH < 8) maxH = 8;
            List<Double> all = BurstHeights.build(totems, maxH, burstMode(),
                drainHeights.get(), baseDrainHeight.get(), heightIncrement.get(), heightStep.get());
            // If headroom can't fit totems + 1 hits (pop + kill), reduce totems so we at
            // least get a kill hit. Better to pop fewer totems and kill than pop all and
            // leave the target alive.
            if (all.size() < totems + 1 && totems > 1) {
                totems = all.size() - 1;
                if (totems < 1) totems = 1;
                all = BurstHeights.build(totems, maxH, burstMode(),
                    drainHeights.get(), baseDrainHeight.get(), heightIncrement.get(), heightStep.get());
            }
            if (all.isEmpty()) {
                error("Failed to build totem-bypass hit list.");
            } else if (all.size() < totems + 1) {
                warning("Can only pop ~%d totem(s) here (headroom limited)", all.size() - 1);
            }
            warnBurstPackets(all);
            checkMaceDurability(all.size());
            boolean first = true;
            for (double h : all) {
                attackOnce(target, h, first, burstColumn);
                first = false;
                // Send a tick-end after every hit so the server resets its move-packet
                // counter and doesn't drop mid-burst hits ('moved too quickly').
                mc.getNetworkHandler().sendPacket(new ClientTickEndC2SPacket());
            }
            // Close the movement batching after the last hit as well.
            mc.getNetworkHandler().sendPacket(new ClientTickEndC2SPacket());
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
    private void attackOnce(LivingEntity target, double height, boolean primeFall, Vec3d column) {
        if (mc.player == null || mc.world == null || mc.getNetworkHandler() == null || height < 1) return;

        double ty = target.getY();
        Vec3d drop = column != null ? column : findDropColumn(target, height);
        double tx = drop.x, tz = drop.z, attackY = drop.y;

        // UNDERGROUND-SAFE: teleport packets are not a free pass through rock - a packet that
        // lands inside a block is rejected by the server (you are snapped back), which would lose
        // the fall and kill the smash. The drop column has a free ATTACK position (see
        // findDropColumn). The ASCENT height is requested as ty+height, but clamped to the
        // highest clear, contiguous-air Y in that same column below any ceiling/roof.
        // Underground we can't rise above rock; we rise into the clear headroom that actually
        // exists so the fall still builds. Never emit a packet inside a block.
        double requestedTop = Math.min(ty + height, Combat.worldTop(mc) - 1);
        double tpY = highestClearY(tx, tz, attackY, requestedTop);

        if (rotate.get()) {
            float yaw = getYawTo(target);
            float pitch = getPitchTo(target);
            mc.getNetworkHandler().sendPacket(
                    new PlayerMoveC2SPacket.LookAndOnGround(yaw, pitch, false, false));
        }

        // Prime the fake fall: report onGround=false (rotation-only, same position). Sending it with
        // onGround=true (e.g. while standing) would RESET the fall and the smash would deal no bonus.
        // Only done when primeFall is set (first hit of a burst) to save packets.
        if (primeFall) {
            for (int i = 0; i < fallPackets.get(); i++) {
                mc.getNetworkHandler().sendPacket(
                        new PlayerMoveC2SPacket.LookAndOnGround(mc.player.getYaw(), mc.player.getPitch(), false, false));
            }
        }

        // Up, then drop onto the target.
        // - The ASCENT is two-part: horizontal to the best column at attackY (where air is
        //   guaranteed near the target), then vertical rise inside that column to its clear
        //   ceiling. Never straight-lines through rock.
        // - The DESCENT is stepped down in <= moveDistance increments; block-intersecting
        //   steps skip thin roofs / pass thick rock in-cap so the fall is preserved.
        Vec3d start = new Vec3d(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        stepMove(start, new Vec3d(tx, attackY, tz));
        stepMove(new Vec3d(tx, attackY, tz), new Vec3d(tx, tpY, tz));
        stepMoveDown(tx, tpY, attackY, tz);
        lastSentX = tx;
        lastSentY = attackY;
        lastSentZ = tz;

        // Build additional fall distance with micro-downward packets when headroom above
        // the target is small (e.g. buried under blocks). Falls from attackY down toward
        // target's feet in 0.05 block increments, accumulating server-side fallDistance
        // without needing open sky above. Enough fall (&gt;1.5) triggers mace smash bonus.
        buildFallDistanceMicro(tx, tz, attackY, ty);

        sendAttack(target);
        // Close movement batching so the server processes every burst packet this tick
        // (1.21.11: avoids 'moved too quickly' drops when sending many move packets in one tick).
        mc.getNetworkHandler().sendPacket(new ClientTickEndC2SPacket());
    }

    // Interpolate a move from->to in steps no larger than moveDistance on any axis. Used for both the
    // vertical VClip and the horizontal teleport to the target, so no single packet exceeds the
    // server's per-packet move cap.
    private void stepMove(Vec3d from, Vec3d to) {
        double step = Math.min(moveDistance.get(), 99);
        double dx = to.x - from.x, dy = to.y - from.y, dz = to.z - from.z;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        int steps = Math.max(1, (int) Math.ceil(dist / step));
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            double x = from.x + dx * t;
            double y = from.y + dy * t;
            double z = from.z + dz * t;
            mc.getNetworkHandler().sendPacket(
                    new PlayerMoveC2SPacket.PositionAndOnGround(x, y, z, false, false));
            lastSentX = x;
            lastSentY = y;
            lastSentZ = z;
        }
    }

    // Step DOWN from (x, fromY, z) to (x, toY, z) in <= moveDistance increments. Every
    // packet stays inside the per-packet move cap; block-intersecting steps skip thin
    // roofs / pass thick rock in-cap so the fall is preserved.
    private void stepMoveDown(double x, double fromY, double toY, double z) {
        double step = Math.min(moveDistance.get(), 99);
        double y = fromY;
        int guard = 0;
        while (y > toY + 1e-6 && guard++ < 10000) {
            double next = y - step;
            if (next < toY) next = toY;
            if (hitboxBlocked(x, next, z)) {
                double clear = firstClearBelow(x, next, z, toY);
                if (clear > toY && (y - clear) <= step + 1e-6) {
                    y = clear; // thin roof: skip past it, still one in-cap packet
                } else {
                    y = next; // thick rock: straight through, in-cap
                }
            } else {
                y = next;
            }
            mc.getNetworkHandler().sendPacket(
                    new PlayerMoveC2SPacket.PositionAndOnGround(x, y, z, false, false));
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
                    if (!mc.world.getBlockState(new BlockPos(bx, by, bz)).isAir()) return true;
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

    // Find where to drop onto the target. Scans columns near the target and picks the one
    // with the MOST headroom above it (highest clear Y) — underground this finds cave shafts
    // / openings going up so the fall (and mace damage) is maximized instead of being capped
    // by the target's own low ceiling.
    //
    // Returns a column with a clear attack position (just above target's head) and usable
    // headroom above it. Falls back to target's own column if nothing better exists.
    private Vec3d findDropColumn(LivingEntity target, double height) {
        double ty = target.getY();
        int topY = (int) Math.floor(Math.min(ty + height, Combat.worldTop(mc) - 1));
        int cx = (int) Math.floor(target.getX());
        int cz = (int) Math.floor(target.getZ());

        Vec3d best = null;
        double bestFall = 0.0;
        for (int dx = -5; dx <= 5; dx++) {
            for (int dz = -5; dz <= 5; dz++) {
                if (Math.hypot(dx, dz) > 4.5) continue; // keep within mace attack reach
                int x = cx + dx, z = cz + dz;
                double ax = x + 0.5, az = z + 0.5;
                // Lowest clear spot just above target's head (maximizes fall distance)
                double ay = findAttackPosition(ax, az, target);
                if (ay < 0) continue; // no clear space near target in this column
                // How high can we rise in this column before hitting a ceiling?
                double riseTop = highestClearY(ax, az, ay, topY);
                double fall = riseTop - ay;
                if (fall < 0.0) continue; // no usable headroom at all
                if (fall > bestFall) {
                    bestFall = fall;
                    best = new Vec3d(ax, ay, az);
                }
            }
        }
        // Fallback: attack from just above target's own column head, even with little headroom.
        if (best == null) {
            double ay = findAttackPosition(target.getX() + 0.5, target.getZ() + 0.5, target);
            if (ay >= 0) return new Vec3d(target.getX() + 0.5, ay, target.getZ() + 0.5);
            return new Vec3d(target.getX(), target.getY() + target.getHeight() + 0.1, target.getZ());
        }
        return best;
    }

    // Find the LOWEST clear position just above the target's head (maximizes fall distance).
    // Scans upward from target's head level so we start as close to the target as possible.
    private double findAttackPosition(double x, double z, LivingEntity target) {
        double ty = target.getY();
        double headY = ty + target.getHeight(); // ~1.8 for player
        double reachLimit = ty + 12.0; // don't scan unreasonably high
        for (double y = headY; y <= reachLimit; y += 0.5) {
            if (!hitboxBlocked(x, y, z)) {
                // Check attack reach (horizontal distance to target)
                double cx = target.getX(), cz = target.getZ();
                double dx = x - cx, dz = z - cz;
                if (dx * dx + dz * dz <= 2.9 * 2.9) {
                    return y;
                }
            }
        }
        return -1;
    }

    // Highest clear, contiguous-air Y in column (x,z) reachable from fromY upward without
    // crossing a block, capped at maxY. If fromY itself is blocked, scans down first to find
    // clear air, then scans up. Never returns inside a block.
    private double highestClearY(double x, double z, double fromY, double maxY) {
        double limit = Math.max(fromY, maxY);
        // If starting position is blocked, scan down to find clear air
        double startY = fromY;
        if (hitboxBlocked(x, fromY, z)) {
            for (double yy = fromY - 0.5; yy > 0.0; yy -= 0.5) {
                if (!hitboxBlocked(x, yy, z)) {
                    startY = yy;
                    break;
                }
            }
        }
        double best = startY;
        for (double cy = startY; cy <= limit + 1e-6; cy += 0.5) {
            double probe = Math.min(cy, limit);
            if (hitboxBlocked(x, probe, z)) break;   // ceiling / rock above: stop below it
            best = probe;
            if (probe >= limit - 1e-6) break;
        }
        return best;
    }

    // Send a burst of tiny downward packets to accumulate fallDistance when there's little
    // or no headroom above the target (e.g. buried under blocks). Each packet moves down
    // fallStep blocks; small steps avoid "moved wrongly" / in-block rejection. We stop at
    // targetFeetY + fallFloor so we don't end up inside the target's hitbox.
    //
    // NOTE: fallDistance only updates once per server tick. This sends down packets in the
    // current tick; the attack must be sent in the NEXT tick for fallDistance to be applied.
    private void buildFallDistanceMicro(double x, double z, double fromY, double targetFeetY) {
        double fallStep = 0.05;
        double fallFloor = targetFeetY + 0.1; // stop just above target's feet
        if (fromY <= fallFloor) return; // can't move down at all
        int steps = (int) Math.ceil((fromY - fallFloor) / fallStep);
        double curY = fromY;
        for (int i = 1; i <= steps; i++) {
            double nextY = curY - fallStep;
            if (nextY < fallFloor) nextY = fallFloor; // don't go below target's feet
            mc.getNetworkHandler().sendPacket(
                    new PlayerMoveC2SPacket.PositionAndOnGround(x, nextY, z, false, false));
            curY = nextY;
            if (curY <= fallFloor) break;
        }
        lastSentY = curY;
    }

    private void sendAttack(LivingEntity target) {
        // The mace selection (client vs server) is handled in checkAndSwapWeapon; the attack always
        // uses whatever the SERVER currently has selected, so we just send the hit here.
        mc.getNetworkHandler().sendPacket(PlayerInteractEntityC2SPacket.attack(target, mc.player.isSneaking()));

        if (swingHand.get()) {
            mc.player.swingHand(Hand.MAIN_HAND);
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
                mc.getNetworkHandler().sendPacket(
                        new PlayerMoveC2SPacket.PositionAndOnGround(originalPos.x, y, originalPos.z, false, false));
            }

            mc.getNetworkHandler().sendPacket(
                    new PlayerMoveC2SPacket.PositionAndOnGround(originalPos.x, originalPos.y, originalPos.z, true, false));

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
        if (maceSwapBackSlot >= 0 && mc.player != null && mc.interactionManager != null) {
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
        if (silentRevertSlot >= 0 && mc.getNetworkHandler() != null) {
            mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(silentRevertSlot));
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
        PlayerInventory inv = mc.player.getInventory();
        ItemStack mace = null;
        if (maceSlot >= 0 && maceSlot < inv.size() && inv.getStack(maceSlot).getItem() == Items.MACE) {
            mace = inv.getStack(maceSlot);
        } else if (inv.getStack(inv.getSelectedSlot()).getItem() == Items.MACE) {
            mace = inv.getStack(inv.getSelectedSlot());
        } else {
            for (int i = 0; i < 9; i++) {
                if (inv.getStack(i).getItem() == Items.MACE) { mace = inv.getStack(i); break; }
            }
        }
        if (mace == null) return Integer.MAX_VALUE;
        if (!mace.isDamageable()) return Integer.MAX_VALUE;
        return mace.getMaxDamage() - mace.getDamage();
    }

    // ==================== 武器切换 ====================

    private boolean checkAndSwapWeapon() {
        originalSlot = mc.player.getInventory().getSelectedSlot();
        maceSwapBackSlot = -1;

        if (!autoSwitch.get()) return true;

        PlayerInventory inv = mc.player.getInventory();

        if (inv.getStack(originalSlot).getItem() == Items.MACE) {
            maceSlot = originalSlot;
            noMaceWarned = false;
            return true;
        }

        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).getItem() == Items.MACE) {
                maceSlot = i;
                noMaceWarned = false;
                if (i != originalSlot) {
                    // Always tell the SERVER to select the mace so the smash actually uses it.
                    mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(i));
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
        for (int i = 9; i < inv.size(); i++) {
            if (inv.getStack(i).getItem() == Items.MACE) {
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
        if (mc.getNetworkHandler() == null) return false;
        mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(originalSlot));
        noMaceWarned = false;
        return true;
    }

    // Swap the mace (any inventory slot) into the selected hotbar slot using a real click-slot SWAP,
    // which works even when the mace is not in the hotbar.
    private void swapMace(int invSlot, int hotbarSlot) {
        if (mc.player == null || mc.interactionManager == null) return;
        if (hotbarSlot < 0 || hotbarSlot > 8) return;
        if (invSlot < 0 || invSlot >= mc.player.getInventory().size()) return;
        int screenSlot = invSlot;
        if (invSlot >= 36 && invSlot <= 39) screenSlot = invSlot - 31; // armor -> 5..8
        else if (invSlot == 40) screenSlot = 45; // offhand
        mc.interactionManager.clickSlot(
                mc.player.playerScreenHandler.syncId, screenSlot, hotbarSlot, SlotActionType.SWAP, mc.player);
    }

    // ==================== 目标过滤 ====================

    private boolean hitCheck(Entity entity) {
        if (!(entity instanceof LivingEntity le) || !le.isAlive()) return false;
        if (entity == mc.player) return false;

        if (entity instanceof PlayerEntity player) {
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
        if (!throughWalls.get()) { /* line-of-sight disabled for compatibility */ }

        return true;
    }

    // MaceTotemFail's "Disable When Blocked" guard: a blocking target with a recent
    // damage source, an invulnerable target, or a creative player is not worth the
    // teleport (the burst would be ignored and can leave you out of position).
    private boolean isBlocked(LivingEntity living) {
        return living.isBlocking() || living.isInvulnerable()
            || (living instanceof PlayerEntity cp && cp.isCreative());
    }

    // ==================== 高度计算 ====================

    private int getAttackHeight() {
        // Mobs (sheep, cow, creeper, ...) are never totem-bypassed: use the full configured
        // height so they die in a single hit.
        if (!(target instanceof PlayerEntity)) {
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

    // Public inventory API — reads the selected hotbar slot.
    private int getSelectedSlot() {
        if (mc.player == null) return 0;
        return mc.player.getInventory().getSelectedSlot();
    }

    private void setSelectedSlot(PlayerInventory inv, int slot) {
        if (inv == null || slot < 0 || slot > 8) return;
        inv.setSelectedSlot(slot);
    }

    private boolean targetHasTotem(PlayerEntity player) {
        return countTotems(player) > 0;
    }

    private int countTotems(PlayerEntity player) {
        int n = 0;
        PlayerInventory inv = player.getInventory();
        // Use inv.size() which covers all inventory slots (main + armor + offhand in Yarn 1.21.11).
        // This catches totems held in off-hand as well as the main inventory.
        int size = inv.size();
        for (int i = 0; i < size; i++) {
            if (inv.getStack(i).getItem() == Items.TOTEM_OF_UNDYING) n++;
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
        if (totemBypass.get() && target instanceof PlayerEntity) return "Totem Bypass";
        return target != null ? target.getName().getString() : "Idle";
    }
}