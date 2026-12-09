package com.macekill.addon.modules;

import com.macekill.addon.MaceKillAddon;
import com.macekill.addon.modules.macekill.BurstHeights;
import com.macekill.addon.modules.macekill.Combat;
import meteordevelopment.meteorclient.events.entity.player.AttackEntityEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.mixininterface.IPlayerMoveC2SPacket;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.friends.Friends;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.s2c.play.PlayerPositionLookS2CPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractEntityC2SPacket;
import meteordevelopment.meteorclient.mixininterface.IPlayerInteractEntityC2SPacket;
import net.minecraft.network.packet.c2s.play.ClientTickEndC2SPacket;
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

    private final Setting<Boolean> pierceRoofs = sgExploit.add(new BoolSetting.Builder()
            .name("Pierce Roofs").description("Teleport to a verified air pocket above the cave roof. The server validates the destination box, so this works on Paper/Spigot when the landing spot is clear; strict movement checks may reject it and the hit falls back to the cave headroom.")
            .defaultValue(true).build()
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

    // One client tick can move at most 180 blocks of fall on Paper. The per-packet
    // speed cap grows with the packet index (10 blocks * i), but the server accepts at
    // most ~20 move packets per tick and the final down packet must land at index <= 19
    // (allowedPlayerTicks is 19 after the up packet). 180 is the safe ceiling.
    private static final double MAX_ONE_TICK_FALL = 180.0;
    // A burst hit costs 3 move packets (reset, up, down). Five hits (4 totems + kill)
    // fit in 19 packets; more hits would force the first hit below the lethal range.
    private static final int MAX_ONE_TICK_HITS = 5;
    // A mace hit below ~60 blocks of fall is not reliably lethal through full armour,
    // so it cannot be trusted to pop the first totem.
    private static final double LETHAL_FIRST_HIT = 60.0;
    private static final int MOVE_TAG = 1338;

    private int tickPackets;
    private float lastYaw, lastPitch;
    private boolean suppressMovement;
    private boolean serverCorrected;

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
        suppressMovement = false;
        serverCorrected = false;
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
    @EventHandler
    private void onPacketSend(PacketEvent.Send event) {
        if (phase != Phase.IDLE) return;
        if (!(event.packet instanceof PlayerInteractEntityC2SPacket pkt)) return;
        if (!isAttackPacket(pkt)) return;
        if (mc.world == null) return;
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

    // While the smash drives the server position, cancel the vanilla client's own move
    // packets (they would drag the server back to the real position and reset fall
    // distance). Our packets are tagged so they pass through.
    @EventHandler
    private void onMovementSend(PacketEvent.Send event) {
        if (!suppressMovement) return;
        if (!(event.packet instanceof PlayerMoveC2SPacket p)) return;
        if (((IPlayerMoveC2SPacket) p).meteor$getTag() == MOVE_TAG) return;
        event.setCancelled(true);
    }

    // The server rejected one of our moves and snapped us back. Stop sending more and
    // let the return phase start from the position vanilla just applied to the client.
    @EventHandler
    private void onPositionCorrection(PacketEvent.Receive event) {
        if (phase == Phase.IDLE) return;
        if (!(event.packet instanceof PlayerPositionLookS2CPacket)) return;
        serverCorrected = true;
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
                        lastSentX = originalPos.x;
                        lastSentY = originalPos.y;
                        lastSentZ = originalPos.z;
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

        // Take over movement. The vanilla client's own move packets are suppressed until
        // the smash ends; ours carry MOVE_TAG and pass through the handler.
        tickPackets = 0;
        suppressMovement = true;
        serverCorrected = false;
        lastYaw = mc.player.getYaw();
        lastPitch = mc.player.getPitch();

        if (disableWhenBlocked.get() && isBlocked(target)) {
            info("Target is blocking/invulnerable/creative — smash skipped.");
            revertSilentSwap();
            finishAttack();
            return;
        }

        // Aim once: the rotation is sent as the first filler packet inside the burst so
        // it is counted against the same server tick's packet budget.
        if (rotate.get()) {
            lastYaw = getYawTo(target);
            lastPitch = getPitchTo(target);
        }

        if (totemBypass.get() && target instanceof PlayerEntity p
                && (!detectTotem.get() || targetHasTotem(p))) {
            int totems = totemsToPop.get();

            // Detect Totem is only a gate (does the target hold one?), NOT a count:
            // other players' inventories are not synced to the client, so using the
            // visible count would under-count (usually 0/1) and skip/weaken the burst.
            totems = Math.min(totems, Combat.MAX_TOTEM_HITS);

            // A totem burst MUST land in one server tick: AutoTotem re-equips between
            // ticks, so a hit that slips into the next tick hits a fresh totem.
            // One tick fits MAX_ONE_TICK_HITS hits (3 move packets each: reset, up,
            // down); cap the requested totems to what can actually land.
            int fit = MAX_ONE_TICK_HITS - 1;
            if (totems > fit) {
                warning("Can only pop %d totem(s) in one tick here (requested %d); AutoTotem would re-equip between ticks.", fit, totems);
                totems = fit;
            }

            // The usable fall is the player's own column: clear cave headroom plus,
            // when Pierce Roofs is on, an endpoint-verified air pocket above the roof.
            // Cap it to what one tick's move-packet budget can reach.
            double maxFall = Math.min(maxFallHeight(lastSentY), MAX_ONE_TICK_FALL);
            if (maxFall < 6.0) {
                warning("Only %.1f blocks of headroom here - not enough for a totem burst. Doing a single smash.", maxFall);
                attackOnce(target, Math.max(1.0, maxFall));
                finishAttack();
                return;
            }

            // Packet plan for H hits: fillers, then per hit reset + up + down.
            //   hit 1 up at filler+2, hit k up at filler+3k-1, last down at filler+3H.
            // The last down must be <= 19, so filler <= 19 - 3H. The per-hit speed
            // cap is 10 * packetIndex, hence the first/last caps below.
            int hits = totems + 1;
            int fillers = Math.max(0, 19 - 3 * hits);
            int lastCap = 10 * (fillers + 3 * hits - 1);
            // Start as high as possible (up to the 60-block lethal opener) while still
            // fitting all hits below the real headroom. Starting at maxFall when the
            // headroom is short would collapse every hit onto one height (a single hit
            // pops at most one totem).
            double floor = Math.min(LETHAL_FIRST_HIT,
                Math.max(BurstHeights.MIN_LETHAL, maxFall - (hits - 1) * heightStep.get()));
            double avail = Math.min(lastCap, maxFall);

            List<Double> all = BurstHeights.build(totems, avail, burstMode(),
                drainHeights.get(), baseDrainHeight.get(), heightIncrement.get(), heightStep.get(), floor);
            // If headroom can't fit totems + 1 hits (pop + kill), reduce totems so we at
            // least get a kill hit. Better to pop fewer totems and kill than pop all and
            // leave the target alive.
            if (all.size() < totems + 1 && totems > 1) {
                totems = all.size() - 1;
                if (totems < 1) totems = 1;
                all = BurstHeights.build(totems, avail, burstMode(),
                    drainHeights.get(), baseDrainHeight.get(), heightIncrement.get(), heightStep.get(), floor);
            }
            if (all.isEmpty()) {
                error("Failed to build totem-bypass hit list.");
            } else if (all.size() < totems + 1) {
                warning("Can only pop ~%d totem(s) here (headroom limited)", all.size() - 1);
            } else if (all.get(0) < LETHAL_FIRST_HIT) {
                warning("First hit only %.1f blocks of fall - it may not pop a totem against full armour. Need more headroom or Pierce Roofs.", all.get(0));
            }
            checkMaceDurability(all.size());
            int sent = 0;
            for (double h : all) {
                if (tickPackets >= 19) break;
                if (!attackOnce(target, h)) break;
                sent++;
            }
            if (sent < all.size()) {
                warning("Only %d of %d burst hits fit in one tick; reduce Totems To Pop or Height Step.", sent, all.size());
            }
            // A successful mace hit resets fall distance, but a rejected hit would not.
            // Nudge upward inside the same burst so the server never lands us with the
            // accumulated fall distance.
            resetFallNudge();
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
            resetFallNudge();
            finishAttack();
        } else {
            delayTicks = 0;
            phase = Phase.RETURN_DELAY;
        }
    }

    private boolean attackOnce(LivingEntity target, double height) {
        if (mc.player == null || mc.world == null || mc.getNetworkHandler() == null || height < 1) return false;
        if (serverCorrected || tickPackets >= 19) return false;

        // Attack from the player's own column: they already hit the target from here,
        // so it is within reach and needs no horizontal move through cave walls.
        double x = lastSentX, z = lastSentZ;
        double attackY = lastSentY;
        double worldTop = Combat.worldTop(mc) - 1;
        double requestedTop = Math.min(Math.min(attackY + height, worldTop), attackY + MAX_ONE_TICK_FALL);
        if (requestedTop <= attackY + 0.01) return false;

        // Highest clear, contiguous-air Y in this column (just below the first ceiling).
        double caveCeiling = highestClearY(x, z, attackY, worldTop);
        boolean roofed = caveCeiling < worldTop - 0.01;
        double top;

        if (roofed && pierceRoofs.get()) {
            // First clear player position above the roof. The server validates the
            // destination box, not the straight path, so a vertical clipped move is
            // accepted when the destination is clear (Paper's moved-wrongly check only
            // fails on horizontal clipping).
            double aboveRoof = firstClearAbove(x, z, caveCeiling + 0.5, worldTop);
            if (aboveRoof <= caveCeiling + 0.01 || aboveRoof > attackY + MAX_ONE_TICK_FALL) {
                // Solid to the build limit, or the first air pocket is beyond this
                // tick's packet reach: stay inside the cave.
                roofed = false;
                top = Math.min(requestedTop, caveCeiling);
            } else {
                // Never fall less than the first clear pocket above the roof; then climb
                // only through contiguous clear air so the destination is verified.
                top = highestClearY(x, z, aboveRoof, Math.min(requestedTop, worldTop));
                if (top <= aboveRoof + 0.01) top = aboveRoof;
            }
        } else {
            roofed = false;
            top = Math.min(requestedTop, caveCeiling);
        }

        double fall = top - attackY;
        double landY = attackY;
        // Low headroom (common in caves / 1-block roofs): extend the fall by landing lower
        // than the start position when there is clear air below and we stay in attack reach.
        if (fall < 30.0) {
            double extraFloor = Math.max(target.getY() - 3.0, attackY - 12.0);
            double probe = attackY;
            while (probe - 0.5 >= extraFloor) {
                double next = probe - 0.5;
                if (hitboxBlocked(x, next, z)) break;
                if (Math.abs(next - target.getY()) > 6.0 && next < target.getY()) break;
                probe = next;
            }
            if (probe < landY) {
                landY = probe;
                fall = top - landY;
            }
        }
        if (fall < 1.5) {
            // No headroom at all (buried / 2-high tunnel): salvage a few blocks of fall
            // with tiny down packets toward/around the target.
            buildFallDistanceMicro(x, z, attackY, target.getY());
            sendAttack(target);
            return true;
        }

        // Packet plan on Paper: the per-packet speed cap is 10 blocks * i, where i is
        // the move packet index within the server tick. The reset (zero-delta
        // StatusOnly) restores allowedPlayerTicks to 20 and passes at any index. The
        // up must be at index >= ceil(fall/10); the down at up+1 must be <= 19 because
        // the up decrements the allowed budget. Fillers raise the index for free
        // (rotation packets do not move, so d7 = 0).
        int needUp = (int) Math.ceil(fall / 10.0);
        int resetIndex = Math.max(tickPackets + 1, needUp - 1);
        // Always send the aim rotation first when the burst starts, even for a short
        // fall (filler packets are free: they do not move, so d7 = 0).
        if (tickPackets == 0 && rotate.get()) resetIndex = Math.max(resetIndex, 2);
        if (resetIndex + 2 > 19) return false; // no packet budget left for this hit
        int filler = resetIndex - tickPackets - 1;
        for (int k = 0; k < filler; k++) sendRot(lastYaw, lastPitch);

        sendStay();             // index resetIndex: refresh the tick budget
        sendPos(x, top, z);     // index resetIndex + 1: up, cap 10*(resetIndex+1)
        sendPos(x, landY, z);   // index resetIndex + 2: down, adds fall distance
        sendAttack(target);
        return true;
    }

    // Reset the server's fall distance: a tiny upward move makes movedUpwards=true,
    // which clears fallDistance. Critical when a hit didn't land as a mace smash (or
    // the burst used the full packet budget) so we don't take the accumulated fall.
    private void resetFallNudge() {
        if (mc.getNetworkHandler() == null || serverCorrected) return;
        // sendPos() closes the client tick, so this is safe even as the last move.
        sendPos(lastSentX, lastSentY + 0.1, lastSentZ);
    }

    private void sendPos(double x, double y, double z) {
        if (mc.getNetworkHandler() == null) return;
        PlayerMoveC2SPacket.PositionAndOnGround p = new PlayerMoveC2SPacket.PositionAndOnGround(x, y, z, false, false);
        ((IPlayerMoveC2SPacket) p).meteor$setTag(MOVE_TAG);
        mc.getNetworkHandler().sendPacket(p);
        // 26.3 allows only one position packet per server tick unless the client tick
        // is closed; the smash sends several, so close every one.
        mc.getNetworkHandler().sendPacket(new ClientTickEndC2SPacket());
        lastSentX = x;
        lastSentY = y;
        lastSentZ = z;
        tickPackets++;
    }

    private void sendRot(float yaw, float pitch) {
        if (mc.getNetworkHandler() == null) return;
        PlayerMoveC2SPacket.LookAndOnGround p =
                new PlayerMoveC2SPacket.LookAndOnGround(yaw, pitch, false, false);
        ((IPlayerMoveC2SPacket) p).meteor$setTag(MOVE_TAG);
        mc.getNetworkHandler().sendPacket(p);
        lastYaw = yaw;
        lastPitch = pitch;
        tickPackets++;
    }

    // Zero-delta packet: on Paper this resets allowedPlayerTicks to 20 without moving,
    // which lets a long burst keep sending moves without hitting the packet cliff.
    private void sendStay() {
        if (mc.getNetworkHandler() == null) return;
        PlayerMoveC2SPacket.OnGroundOnly p =
                new PlayerMoveC2SPacket.OnGroundOnly(false, false);
        ((IPlayerMoveC2SPacket) p).meteor$setTag(MOVE_TAG);
        mc.getNetworkHandler().sendPacket(p);
        tickPackets++;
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

    // The maximum fall distance this column can offer: the full requested height when the
    // column is open or has a clear air pocket above the roof, otherwise the contiguous
    // cave headroom (when Pierce Roofs is off or no pocket exists).
    private double maxFallHeight(double attackY) {
        if (mc.player == null || mc.world == null) return 0;
        double x = lastSentX, z = lastSentZ;
        double worldTop = Combat.worldTop(mc) - 1;
        double requestedTop = Math.min(Math.min(attackY + MAX_ATTACK_HEIGHT, worldTop), attackY + MAX_ONE_TICK_FALL);
        if (requestedTop <= attackY + 0.01) return 0;
        double caveTop = highestClearY(x, z, attackY, worldTop);
        if (caveTop >= worldTop - 0.01) return requestedTop - attackY;
        if (!pierceRoofs.get()) return Math.max(0, Math.min(caveTop, requestedTop) - attackY);
        double aboveRoof = firstClearAbove(x, z, caveTop + 0.5, worldTop);
        if (aboveRoof > caveTop + 0.01 && aboveRoof <= attackY + MAX_ONE_TICK_FALL) {
            double top = highestClearY(x, z, aboveRoof, Math.min(requestedTop, worldTop));
            if (top <= aboveRoof + 0.01) top = aboveRoof;
            return Math.max(0, top - attackY);
        }
        return Math.max(0, Math.min(caveTop, requestedTop) - attackY);
    }

    // First clear player position at or above fromY (used to find the air pocket just
    // above a cave roof). Returns fromY - 1 when the column is solid to the build limit.
    private double firstClearAbove(double x, double z, double fromY, double maxY) {
        double limit = Math.min(maxY, Combat.worldTop(mc) - 1);
        for (double y = fromY; y <= limit + 1e-6; y += 0.5) {
            if (!hitboxBlocked(x, y, z)) return y;
        }
        return fromY - 1.0;
    }

    // Send a burst of tiny downward packets to accumulate fallDistance when there's little
    // or no headroom above the target (e.g. buried under blocks). Each packet moves down
    // fallStep blocks; small steps avoid "moved wrongly" / in-block rejection. We go as low
    // as safely possible (clear air, still within attack reach of the target) to maximise fall.
    private void buildFallDistanceMicro(double x, double z, double fromY, double targetFeetY) {
        // 0.5-block steps: clear-air down moves are not clipped, so this is safe and
        // needs far fewer packets than the old 0.05 steps (which could blow the tick).
        double fallStep = 0.5;
        // Allow dropping below the target a bit to build more fall, but stay within rough
        // attack reach and don't go absurdly far. Also never go below clear air.
        double fallFloor = Math.max(targetFeetY - 3.0, fromY - 12.0);
        if (fromY <= fallFloor) return; // can't move down at all
        int steps = (int) Math.ceil((fromY - fallFloor) / fallStep);
        if (steps > 20) steps = 20;
        double curY = fromY;
        for (int i = 1; i <= steps; i++) {
            if (tickPackets >= 18) break; // leave room for attack/cleanup packets
            double nextY = curY - fallStep;
            if (nextY < fallFloor) nextY = fallFloor;
            if (hitboxBlocked(x, nextY, z)) break; // don't move into blocks
            // Keep within rough entity interaction reach of the target (vertical component matters).
            if (Math.abs(nextY - targetFeetY) > 6.0 && nextY < targetFeetY) break;
            sendPos(x, nextY, z);
            curY = nextY;
            if (curY <= fallFloor + 1e-6) break;
        }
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
            // After the smash we are already at attackY (+ a small nudge). Return to the
            // exact start without accumulating fall: up (clear fall) -> origin -> land.
            if (serverCorrected && mc.player != null) {
                // Server snapped us somewhere else; re-sync to original without a big drop.
                sendPos(originalPos.x, originalPos.y + 0.1, originalPos.z);
                sendPos(originalPos.x, originalPos.y, originalPos.z);
            } else {
                // Normal path: nudge up from current pos to clear any leftover fall distance.
                sendPos(lastSentX, lastSentY + 0.1, lastSentZ);
                if (Math.abs(lastSentX - originalPos.x) > 0.01
                    || Math.abs(lastSentY - originalPos.y) > 0.01
                    || Math.abs(lastSentZ - originalPos.z) > 0.01) {
                    sendPos(originalPos.x, originalPos.y + 0.1, originalPos.z);
                    sendPos(originalPos.x, originalPos.y, originalPos.z);
                }
            }
            // Clear fall again before onGround landing (the 0.1 down would be harmless,
            // but be explicit).
            sendPos(originalPos.x, originalPos.y + 0.1, originalPos.z);
            sendPosOnGround(originalPos.x, originalPos.y, originalPos.z);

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

    private void sendPosOnGround(double x, double y, double z) {
        if (mc.getNetworkHandler() == null) return;
        PlayerMoveC2SPacket.PositionAndOnGround p =
                new PlayerMoveC2SPacket.PositionAndOnGround(x, y, z, true, false);
        ((IPlayerMoveC2SPacket) p).meteor$setTag(MOVE_TAG);
        mc.getNetworkHandler().sendPacket(p);
        mc.getNetworkHandler().sendPacket(new ClientTickEndC2SPacket());
        lastSentX = x;
        lastSentY = y;
        lastSentZ = z;
        tickPackets++;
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
        tickPackets = 0;
        suppressMovement = false;
        serverCorrected = false;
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

    // A landed hit costs 1 mace durability (vanilla) — a long burst eats one per hit.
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
        if (maceSlot >= 0 && maceSlot < inv.size() && inv.getStack(maceSlot).isOf(Items.MACE)) {
            mace = inv.getStack(maceSlot);
        } else if (inv.getStack(inv.getSelectedSlot()).isOf(Items.MACE)) {
            mace = inv.getStack(inv.getSelectedSlot());
        } else {
            for (int i = 0; i < 9; i++) {
                if (inv.getStack(i).isOf(Items.MACE)) { mace = inv.getStack(i); break; }
            }
        }
        if (mace == null || !mace.isDamageable()) return Integer.MAX_VALUE;
        return mace.getMaxDamage() - mace.getDamage();
    }

    // ==================== 武器切换 ====================

    private boolean checkAndSwapWeapon() {
        originalSlot = getSelectedSlot();
        maceSwapBackSlot = -1;

        if (!autoSwitch.get()) return true;

        PlayerInventory inv = mc.player.getInventory();

        if (inv.getStack(originalSlot).isOf(Items.MACE)) {
            maceSlot = originalSlot;
            noMaceWarned = false;
            return true;
        }

        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).isOf(Items.MACE)) {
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
            if (inv.getStack(i).isOf(Items.MACE)) {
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
        if (!throughWalls.get() && !mc.player.canSee(entity)) return false;

        return true;
    }

    // MaceTotemFail's "Disable When Blocked" guard: a blocking target with a recent
    // damage source, an invulnerable target, or a creative player is not worth the
    // teleport (the burst would be ignored and can leave you out of position).
    private boolean isBlocked(LivingEntity living) {
        return (living.isBlocking() && living.getRecentDamageSource() != null)
            || living.isInvulnerable()
            || (living instanceof PlayerEntity cp && cp.isCreative());
    }

    // ==================== 高度计算 ====================

    private int getAttackHeight() {
        // Mobs (sheep, cow, creeper, ...) are never totem-bypassed: pierce any roof and use the
        // full configured height so they die in a single hit, even in a cave.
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

    // Public inventory API — the old getDeclaredField("selectedSlot") reflection used the
    // Yarn name, which does not exist at runtime (intermediary), so reads returned 0 and
    // silent-swap reverts sent the wrong slot. See macekill.PlayerInventory.
    private int getSelectedSlot() {
        if (mc.player == null) return 0;
        return mc.player.getInventory().getSelectedSlot();
    }

    private void setSelectedSlot(PlayerInventory inv, int slot) {
        if (inv == null || slot < 0 || slot > 8) return;
        inv.setSelectedSlot(slot);
    }

    private boolean targetHasTotem(PlayerEntity player) {
        // Other players' inventories are not synced to the client (only equipment is),
        // so PlayerInventory is empty for them. A totem in either hand is the only
        // reliable signal; AutoTotem users normally hold one in the offhand.
        return player.getMainHandStack().isOf(Items.TOTEM_OF_UNDYING)
            || player.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING);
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
