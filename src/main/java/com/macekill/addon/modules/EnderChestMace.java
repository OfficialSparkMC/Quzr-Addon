
package com.macekill.addon.modules;

import com.macekill.addon.MaceKillAddon;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.friends.Friends;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

public class EnderChestMace extends Module {
    private enum State {
        IDLE,
        OPENING_TAKE,
        HOLDING,
        OPENING_RETURN
    }

    public enum OpenMode {
        LINKED,
        BLOCK,
        COMMAND
    }

    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<OpenMode> openMode = sg.add(
        new EnumSetting.Builder<OpenMode>()
            .name("Open method")
            .description("LINKED: link a chest once. BLOCK: open a placed chest each time. COMMAND: use a server command.")
            .defaultValue(OpenMode.LINKED)
            .build()
    );

    private final Setting<String> command = sg.add(
        new StringSetting.Builder()
            .name("Command")
            .description("Command used to open your ender chest, without the slash.")
            .defaultValue("ec")
            .visible(() -> openMode.get() == OpenMode.COMMAND)
            .build()
    );

    private final Setting<Double> reach = sg.add(
        new DoubleSetting.Builder()
            .name("Chest reach")
            .description("Maximum distance to the ender chest.")
            .defaultValue(4.0)
            .min(1.0)
            .max(4.5)
            .visible(() -> openMode.get() == OpenMode.BLOCK)
            .build()
    );

    private final Setting<Integer> hotbarSlot = sg.add(
        new IntSetting.Builder()
            .name("Hotbar slot")
            .description("Hotbar slot (1-9) used for the mace.")
            .defaultValue(1)
            .min(1)
            .max(9)
            .build()
    );

    private final Setting<Double> triggerRange = sg.add(
        new DoubleSetting.Builder()
            .name("Trigger range")
            .description("Range used to detect nearby non-friend players.")
            .defaultValue(10.0)
            .min(2.0)
            .max(40.0)
            .build()
    );

    private final Setting<Integer> returnDelay = sg.add(
        new IntSetting.Builder()
            .name("Return delay")
            .description("Ticks after the last attack before returning the mace.")
            .defaultValue(4)
            .min(0)
            .max(40)
            .build()
    );

    private final Setting<Integer> maxHold = sg.add(
        new IntSetting.Builder()
            .name("Max hold")
            .description("Maximum ticks to keep the mace out.")
            .defaultValue(100)
            .min(10)
            .max(600)
            .build()
    );

    private final Setting<Integer> cooldown = sg.add(
        new IntSetting.Builder()
            .name("Cooldown")
            .description("Ticks to wait after a swap.")
            .defaultValue(10)
            .min(0)
            .max(100)
            .build()
    );

    private final Setting<Boolean> chatInfo = sg.add(
        new BoolSetting.Builder()
            .name("Chat info")
            .description("Print module status messages.")
            .defaultValue(true)
            .build()
    );

    private State state = State.IDLE;
    private int timer;
    private int wait;
    private int ticksSinceAttack = -1;
    private int enderSlot = -1;
    private int hotbarIdx = -1;
    private int linkedId = -1;
    private BlockPos linkedChestPos;
    private int relinkCooldown;
    private boolean announcedLink;
    private boolean announcedRelinking;
    private boolean externallyHeld;
    private boolean announcedWrongMenu;
    private boolean announcedWaitingModule;
    private boolean announcedWaitingMace;
    private boolean announcedWaitingEnemy;
    private boolean announcedRightClick;

    private BlockPos pendingChestClick;
    private int pendingChestClickTtl;
    private int pendingOpenContainerId = -1;

    public EnderChestMace() {
        super(
            MaceKillAddon.CATEGORY,
            "EnderChestMace",
            "Manages the mace stored in an ender chest."
        );
    }

    @Override
    public void onActivate() {
        reset();

        if (openMode.get() == OpenMode.LINKED) {
            say("Right-click an ender chest once to link it.");
        }
    }

    @Override
    public void onDeactivate() {
        if (mc.player != null && linkedId != -1 && linkValid()) {
            ChestMenu menu = (ChestMenu) mc.player.containerMenu;

            if (state == State.HOLDING) {
                swapMaceOut(menu);
            }

            if (remote() == null) {
                mc.player.closeContainer();
            }
        }

        reset();
    }

    private void reset() {
        state = State.IDLE;
        timer = 0;
        wait = 0;
        ticksSinceAttack = -1;
        enderSlot = -1;
        hotbarIdx = -1;
        linkedId = -1;
        linkedChestPos = null;
        relinkCooldown = 0;
        announcedLink = false;
        announcedRelinking = false;
        pendingChestClick = null;
        pendingChestClickTtl = 0;
        pendingOpenContainerId = -1;
        announcedWrongMenu = false;
        announcedWaitingModule = false;
        announcedWaitingMace = false;
        announcedWaitingEnemy = false;
        announcedRightClick = false;
        externallyHeld = false;
    }

    @EventHandler
    private void onSend(PacketEvent.Send event) {
        if (event.packet instanceof ServerboundAttackPacket && state == State.HOLDING) {
            ticksSinceAttack = 0;
        }

        if (openMode.get() != OpenMode.LINKED || linkedId != -1 || remote() != null) {
            return;
        }

        if (event.packet instanceof ServerboundUseItemOnPacket packet
            && packet.hand() == InteractionHand.MAIN_HAND) {

            BlockPos pos = packet.hitResult().getBlockPos();

            if (mc.level != null && mc.level.getBlockState(pos).is(Blocks.ENDER_CHEST)) {
                pendingChestClick = pos;
                pendingChestClickTtl = 10;
                linkedChestPos = pos;

                if (!announcedRightClick) {
                    say("Ender chest click detected. Waiting for the server...");
                }

                announcedRightClick = true;
            }
        }
    }

    @EventHandler
    private void onReceive(PacketEvent.Receive event) {
        if (openMode.get() != OpenMode.LINKED || linkedId != -1 || remote() != null) {
            return;
        }

        if (!(event.packet instanceof ClientboundOpenScreenPacket packet)) {
            return;
        }

        if (pendingChestClick == null || pendingChestClickTtl <= 0) {
            return;
        }

        if (packet.getType() != MenuType.GENERIC_9x3) {
            if (!announcedWrongMenu) {
                say("The opened menu is not a standard 27-slot chest. Try BLOCK or COMMAND mode.");
            }

            announcedWrongMenu = true;
            pendingChestClick = null;
            pendingChestClickTtl = 0;
            return;
        }

        pendingOpenContainerId = packet.getContainerId();
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            reset();
            return;
        }

        if (wait > 0) wait--;
        if (ticksSinceAttack >= 0) ticksSinceAttack++;
        timer++;

        if (pendingChestClickTtl > 0 && --pendingChestClickTtl == 0) {
            pendingChestClick = null;
        }

        if (relinkCooldown > 0) {
            relinkCooldown--;
        }

        if (openMode.get() == OpenMode.LINKED) {
            tickLinked();
            return;
        }

        switch (state) {
            case IDLE -> tickIdle();
            case OPENING_TAKE -> tickTake();
            case HOLDING -> tickHolding();
            case OPENING_RETURN -> tickReturn();
        }
    }

    private void tryAutoRelink() {
        if (linkedChestPos == null) {
            tryLink();
            return;
        }

        if (relinkCooldown > 0) return;

        if (!mc.level.getBlockState(linkedChestPos).is(Blocks.ENDER_CHEST)) {
            say("The linked ender chest is no longer there. Link another chest.");
            linkedChestPos = null;
            announcedRelinking = false;
            return;
        }

        double range = Math.min(reach.get(), mc.player.blockInteractionRange() - 0.3);

        if (Vec3.atCenterOf(linkedChestPos).distanceToSqr(mc.player.getEyePosition()) > range * range) {
            if (!announcedRelinking) {
                say("Walk back within reach of the linked chest to reconnect.");
            }

            announcedRelinking = true;
            return;
        }

        if (!announcedRelinking) {
            say("Attempting to reconnect to the ender chest...");
        }

        announcedRelinking = true;
        openChest(linkedChestPos);
        relinkCooldown = 10;
        tryLink();
    }

    private RemoteEnderChest remote() {
        RemoteEnderChest module = Modules.get().get(RemoteEnderChest.class);
        return module != null && module.isActive() ? module : null;
    }

    private void tickLinked() {
        RemoteEnderChest remoteModule = remote();

        if (remoteModule != null) {
            int id = remoteModule.getLinkedContainerId();

            if (id == -1) {
                if (linkedId != -1) {
                    linkedId = -1;
                    state = State.IDLE;
                    enderSlot = -1;
                    hotbarIdx = -1;
                }

                if (!announcedLink) {
                    say("RemoteEnderChest is active. Right-click an ender chest to link it.");
                    announcedLink = true;
                }

                return;
            }

            if (linkedId != id) {
                linkedId = id;
                say("Using the RemoteEnderChest link.");
            }
        } else if (linkedId == -1) {
            tryAutoRelink();
            return;
        }

        if (!linkValid()) {
            linkedId = -1;
            announcedLink = false;
            state = State.IDLE;
            enderSlot = -1;
            hotbarIdx = -1;

            if (remoteModule == null) {
                tryAutoRelink();
            }

            return;
        }

        ChestMenu menu = (ChestMenu) mc.player.containerMenu;

        if (state == State.HOLDING) {
            if (!mc.player.getInventory().getItem(hotbarIdx).is(Items.MACE)) {
                say("Mace is no longer in the selected hotbar slot.");
                state = State.IDLE;
                wait = cooldown.get();
                return;
            }

            boolean attackedAndDone = ticksSinceAttack >= returnDelay.get();

            if (attackedAndDone || timer >= maxHold.get()) {
                if (swapMaceOut(menu)) {
                    say("Mace returned to the ender chest.");
                } else {
                    say("Could not return the mace.");
                }

                state = State.IDLE;
                wait = cooldown.get();
                enderSlot = -1;
                hotbarIdx = -1;
            }

            return;
        }

        if (externallyHeld || wait > 0 || explainNotFetching()) {
            return;
        }

        if (swapMaceIn(menu)) {
            say("Mace moved to hotbar slot " + (hotbarIdx + 1) + ".");
        } else {
            say("No mace found in the ender chest.");
            wait = 40;
        }
    }

    private void tryLink() {
        if (pendingOpenContainerId == -1) return;

        AbstractContainerMenu menu = mc.player.containerMenu;

        if (menu == mc.player.inventoryMenu || menu.containerId != pendingOpenContainerId) {
            return;
        }

        linkedId = pendingOpenContainerId;
        pendingOpenContainerId = -1;
        pendingChestClick = null;

        mc.gui.setScreen(null);

        if (!announcedLink) {
            say("Ender chest linked.");
        }

        announcedLink = true;
        announcedRelinking = false;
        state = State.IDLE;
        timer = 0;
    }

    private boolean linkValid() {
        AbstractContainerMenu menu = mc.player.containerMenu;

        return menu != mc.player.inventoryMenu
            && menu instanceof ChestMenu
            && menu.containerId == linkedId;
    }

    private void tickIdle() {
        if (externallyHeld || wait > 0 || explainNotFetching()) {
            return;
        }

        BlockPos chest = null;

        if (openMode.get() == OpenMode.BLOCK) {
            chest = findChest();
            if (chest == null) return;
        }

        if (!openChest(chest)) return;

        state = State.OPENING_TAKE;
        timer = 0;
        say("Opening ender chest.");
    }

    private void tickTake() {
        if (timer > 20) {
            abort("The ender chest did not open.");
            return;
        }

        ChestMenu menu = openChestMenu();
        if (menu == null) return;

        if (!swapMaceIn(menu)) {
            mc.player.closeContainer();
            abort("No mace found in the ender chest.");
            wait = 40;
            return;
        }

        mc.player.closeContainer();
        say("Mace moved to hotbar slot " + (hotbarIdx + 1) + ".");
    }

    private void tickHolding() {
        if (!mc.player.getInventory().getItem(hotbarIdx).is(Items.MACE)) {
            say("Mace is no longer in the selected hotbar slot.");
            state = State.IDLE;
            wait = cooldown.get();
            return;
        }

        boolean attackedAndDone = ticksSinceAttack >= returnDelay.get();

        if (!attackedAndDone && timer < maxHold.get()) {
            return;
        }

        BlockPos chest = null;

        if (openMode.get() == OpenMode.BLOCK) {
            chest = findChest();
            if (chest == null) return;
        }

        if (!openChest(chest)) return;

        state = State.OPENING_RETURN;
        timer = 0;
        say("Opening ender chest to return the mace.");
    }

    private void tickReturn() {
        if (timer > 20) {
            state = State.HOLDING;
            timer = maxHold.get();
            return;
        }

        ChestMenu menu = openChestMenu();
        if (menu == null) return;

        if (swapMaceOut(menu)) {
            say("Mace returned to the ender chest.");
        } else {
            say("Could not return the mace.");
        }

        mc.player.closeContainer();
        state = State.IDLE;
        wait = cooldown.get();
        enderSlot = -1;
        hotbarIdx = -1;
    }

    private boolean swapMaceIn(ChestMenu menu) {
        int chestSlots = menu.slots.size() - 36;
        int found = -1;

        for (int i = 0; i < chestSlots; i++) {
            if (menu.getSlot(i).getItem().is(Items.MACE)) {
                found = i;
                break;
            }
        }

        if (found == -1) return false;

        int hb = hotbarSlot.get() - 1;

        mc.gameMode.handleContainerInput(
            menu.containerId,
            found,
            hb,
            ContainerInput.SWAP,
            mc.player
        );

        enderSlot = found;
        hotbarIdx = hb;
        state = State.HOLDING;
        timer = 0;
        ticksSinceAttack = -1;

        return true;
    }

    private boolean swapMaceOut(ChestMenu menu) {
        int chestSlots = menu.slots.size() - 36;

        boolean valid = hotbarIdx >= 0
            && enderSlot >= 0
            && enderSlot < chestSlots
            && mc.player.getInventory().getItem(hotbarIdx).is(Items.MACE)
            && !menu.getSlot(enderSlot).getItem().is(Items.MACE);

        if (valid) {
            mc.gameMode.handleContainerInput(
                menu.containerId,
                enderSlot,
                hotbarIdx,
                ContainerInput.SWAP,
                mc.player
            );
        }

        return valid;
    }

    private void abort(String reason) {
        say(reason);
        state = State.IDLE;

        if (wait < cooldown.get()) {
            wait = cooldown.get();
        }
    }

    private ChestMenu activeLinkMenu() {
        RemoteEnderChest remoteModule = remote();

        if (remoteModule != null) {
            int id = remoteModule.getLinkedContainerId();

            if (id != -1
                && mc.player != null
                && mc.player.containerMenu instanceof ChestMenu menu
                && menu.containerId == id) {
                return menu;
            }

            return null;
        }

        if (openMode.get() == OpenMode.LINKED && linkValid()) {
            return (ChestMenu) mc.player.containerMenu;
        }

        return null;
    }

    public boolean pullMaceNow() {
        if (mc.player == null) return false;

        int hb = hotbarSlot.get() - 1;

        if (mc.player.getInventory().getItem(hb).is(Items.MACE)) {
            return true;
        }

        ChestMenu menu = activeLinkMenu();
        if (menu == null) return false;

        boolean success = swapMaceIn(menu);

        if (success) {
            externallyHeld = true;
            state = State.HOLDING;
        }

        return success;
    }

    public void returnMaceNow() {
        if (!externallyHeld) return;

        ChestMenu menu = activeLinkMenu();

        if (menu != null && !swapMaceOut(menu)) {
            say("Could not return the mace to its original slot.");
        }

        externallyHeld = false;
        state = State.IDLE;
        timer = 0;
        enderSlot = -1;
        hotbarIdx = -1;
        ticksSinceAttack = -1;
    }

    private ChestMenu openChestMenu() {
        AbstractContainerMenu menu = mc.player.containerMenu;

        if (menu == mc.player.inventoryMenu || !(menu instanceof ChestMenu chestMenu)) {
            return null;
        }

        return chestMenu;
    }

    private boolean explainNotFetching() {
        if (!maceModuleActive()) {
            if (!announcedWaitingModule) {
                say("Waiting: activate Smasher, MaceKillModule, Blacklist, or Hitback.");
            }

            announcedWaitingModule = true;
            return true;
        }

        announcedWaitingModule = false;

        if (hasMace()) {
            if (!announcedWaitingMace) {
                say("Waiting: a mace is already in your inventory.");
            }

            announcedWaitingMace = true;
            return true;
        }

        announcedWaitingMace = false;

        if (!enemyNearby()) {
            if (!announcedWaitingEnemy) {
                say("Waiting: no valid target detected in Trigger Range.");
            }

            announcedWaitingEnemy = true;
            return true;
        }

        announcedWaitingEnemy = false;
        return false;
    }

    private boolean maceModuleActive() {
        Modules modules = Modules.get();

        Class<?>[] classes = {
            Smasher.class,
            MaceKillModule.class,
            Blacklist.class,
            Hitback.class
        };

        boolean instant = activeLinkMenu() != null;

        for (Class<?> type : classes) {
            if (instant && type == MaceKillModule.class) {
                continue;
            }

            @SuppressWarnings("unchecked")
            Module module = modules.get((Class<? extends Module>) type);

            if (module != null && module.isActive()) {
                return true;
            }
        }

        return false;
    }

    private boolean hasMace() {
        Inventory inventory = mc.player.getInventory();

        for (int i = 0; i < inventory.getContainerSize(); i++) {
            if (inventory.getItem(i).is(Items.MACE)) {
                return true;
            }
        }

        return false;
    }

    private boolean enemyNearby() {
        Blacklist blacklist = Modules.get().get(Blacklist.class);

        if (blacklist != null
            && blacklist.isActive()
            && blacklist.hasTargetInRange()) {
            return true;
        }

        Hitback hitback = Modules.get().get(Hitback.class);

        if (hitback != null
            && hitback.isActive()
            && hitback.hasActiveAttacker()) {
            return true;
        }

        double rangeSquared = triggerRange.get() * triggerRange.get();

        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof LivingEntity living)) continue;
            if (living == mc.player || !living.isAlive()) continue;

            if (living instanceof Player player) {
                if (player.isSpectator() || Friends.get().isFriend(player)) {
                    continue;
                }
            }

            if (mc.player.distanceToSqr(living) <= rangeSquared) {
                return true;
            }
        }

        return false;
    }

    private BlockPos findChest() {
        double range = Math.min(
            reach.get(),
            mc.player.blockInteractionRange() - 0.3
        );

        int radius = (int) Math.ceil(range);
        BlockPos base = mc.player.blockPosition();
        Vec3 eye = mc.player.getEyePosition();

        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos pos = base.offset(dx, dy, dz);

                    if (!mc.level.getBlockState(pos).is(Blocks.ENDER_CHEST)) {
                        continue;
                    }

                    if (mc.level.getBlockState(pos.above())
                        .isRedstoneConductor(mc.level, pos.above())) {
                        continue;
                    }

                    double distance = Vec3.atCenterOf(pos).distanceToSqr(eye);

                    if (distance > range * range) continue;

                    if (distance < bestDistance) {
                        bestDistance = distance;
                        best = pos;
                    }
                }
            }
        }

        return best;
    }

    private boolean openChest(BlockPos pos) {
        if (openMode.get() == OpenMode.COMMAND) {
            String value = command.get().trim();

            if (value.startsWith("/")) {
                value = value.substring(1);
            }

            if (value.isEmpty() || mc.getConnection() == null) {
                return false;
            }

            mc.getConnection().sendCommand(value);
            return true;
        }

        if (pos == null) return false;

        BlockHitResult hit = new BlockHitResult(
            Vec3.atCenterOf(pos),
            Direction.UP,
            pos,
            false
        );

        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
        return true;
    }

    private void say(String message) {
        if (chatInfo.get()) {
            info(message);
        }
    }
}
