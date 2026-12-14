# Architecture

## Entry point

`src/main/java/com/macekill/addon/MaceKillAddon.java`

- `extends MeteorAddon`, `LOG = "Qazr-Addons"`.
- `onRegisterCategories()` registers `CATEGORY = new Category("Qazr1234")`.
- `onInitialize()` adds 23 registered modules via `Modules.get().add(new X())` grouped by comments
  (重锤战斗 / 长矛战斗 / 移动辅助 / 自动化 / 聊天/信息); `AdvancedNoFall` alone remains on disk
  with its registration commented out (`MaceKillAddon.java`), so it cannot be enabled in-game.
  (The bundled `MaceMissLite`, `XinTpMace`, `TpMace`, `MaceDMG`, `AntiAirMiss`, `MaceAura`,
  `AutoRise`, `AutoTotemToHotbar` and `NearestPlayerHUD` modules were removed; `MaceAttect` was
  renamed `Smasher` on 2026-11-25.)
- `getPackage()` returns `"com.macekill.addon"` — Meteor uses it to scan settings/commands.
- Logs module count via `Modules.get().getGroup(CATEGORY).size()`.

To add a module: create class under `modules/`, then add one `Modules.get().add(...)` line here.
To add a HUD element: it must extend Meteor's `HudElement`, not `Module`.

## Shared `macekill/*` helpers

| File | Type | Responsibility |
|------|------|----------------|
| `macekill/Config.java` | `record` | `(moveDistance, swingHand, autoTotem, syncClientPos, enableArmorDestroy, ignoreArmorValue, destroyHeights, killHeights)` — passed to `Combat.executeAttack` |
| `macekill/Combat.java` | static util | `executeAttack`, `findVclipHole`, `vclipSafe`, `needsArmorDestroy`, `parseHeights`, `getVclipClearance`, `worldTop`, `totemBypassHeights`, dead `BypassRunner` |
| `macekill/BurstHeights.java` | static util | Damage-aware single-burst planner `SPREAD/LIST/INCREMENTAL` (`plan`): target profile, mace/armor/Protection/Resistance math, minimum height per damage delta, 2 pops + kill cap, cave/pocket limits |
| `macekill/Movement.java` | static util | `doTpTo`, `sendMovePacket`, `sendRotations`, `sendSlotPacket`, `attackEntity` |
| `macekill/Inventory.java` | static util + static `lastMaceSwapSlot` | `switchToMace`, `switchBack`, `findTotemSlot`, `ensureTotem`, public `get/setSelectedSlot` access |
| `macekill/Targeting.java` | static util | `findBestTarget(mc, range, filter, priority)`, `predictPosition`, `isSafeBlock` |
| `macekill/TargetFilter.java` | `record` | `(players, hostiles, animals, others)` + `accepts(LivingEntity)` |
| `macekill/SortPriority.java` | `enum` | `DISTANCE / ANGLE / HEALTH` |
| `utils/CreativeGiveUtil.java` | static util | `give(stack)` (empty-slot + `CreativeInventoryActionC2SPacket`), `warn/info/resetError` |
| `utils/Attack.java` | static util | `attack(target, useMace, attackHeight, autoEquipMace)` — teleport in, optional up/down mace path, attack packet, teleport back (brew-addon port) |
| `utils/Movement.java` | static util | `teleport` / `execute` / `calculatePackets` / `sendPackets` — `PositionAndOnGround` packet teleports, 10 blocks per filler packet (brew-addon port) |
| `utils/HitResults.java` | static util | `getCrosshairTarget(entity, range, ignoreBlocks, filter)` — camera raycast with custom reach (brew-addon port) |

### Canonical combat flow (MaceKillModule)

```
TickEvent.Pre → find target (Targeting / inline loop)
             → Targeting.predictPosition (XZ velocity × predictTicks)
             → Movement.doTpTo(predicted)
             → for each height h:
                   Combat.findVclipHole(playerX/Y/Z, h) → Vec3d.ofBottomCenter(hole)
                   Movement.doTpTo(vclipPos)
                   Movement.sendMovePacket(targetX, targetY+0.5, targetZ)
                   Movement.sendMovePacket(basePos)   // fake return so fall accrues
                   swing? + Movement.attackEntity(target)
             → Inventory.switchBack
             → Movement.doTpTo(originalPos)
```

`Smasher` does **not** use this flow — it has its own
`stepMove` / `stepMoveDown` / `findDropColumn` copies (~400 duplicated lines).
`MaceMissLite`, `XinTpMace` and `TpMace` shared this fate and were removed 2026-11-18.
See `problems.md` § duplication.

### Totem-bypass theory (as coded)

`Combat.totemBypassHeights(totemCount, maxHeight)` builds `totemCount+1` strictly-increasing
integer heights spread over `[6, avail]` (`Combat.java:160-181`). Rationale in comments:
each successive mace hit must deal strictly more damage to beat `hurtResistantTime`
invuln, and the whole list must fire in **one tick / one smash** to beat enemy AutoTotem
re-equip. Callers add `+3` margin (`Math.min(totems+3, MAX_TOTEM_HITS=198)`).

`Smasher`'s totem-bypass path no longer uses the legacy integer list. Because the server's
hurt-resistance branch applies only the difference between consecutive raw damage values,
armor and Protection are applied to each *delta*: every burst hit must be a large enough raw
jump that its post-mitigation chunk beats the next requirement (health + absorption for the
opener, 1 HP + 8 absorption per totem afterwards). `BurstHeights.plan` estimates the target's
armor, toughness, Protection EPF and Resistance, finds the lowest fall for each required delta,
and limits the burst to 2 hand totems + 1 kill (3 hits) because AutoTotem cannot refill inside
one tick. `Smasher` uses one fixed base Y for all hits, disables the low-headroom landing
extension during the burst, and plans against two disjoint intervals: contiguous cave headroom
`[0, caveFall]` and, with Pierce Roofs, the first clear pocket `[pocketFall, pocketMax]`.
Heights below the lethal opener are treated as minimums and raised with a chat notice; if the
available raw span cannot fit the requested pops + kill, it warns with the predicted result
instead of firing a collapsed list. The ascent still pierces any roof (world top is the only
limit) when the pocket interval is chosen.

### Inventory switching (all mace modules)

1. If selected hotbar slot already holds the mace → keep.
2. Else if hotbar holds a mace → reflection `selectedSlot = i` + `UpdateSelectedSlotC2SPacket(i)`
   (or silent variant: send packet but keep client slot, revert later).
3. Else `InvUtils.find(MACE)` + `InvUtils.move().from(src).to(cur)` (async inventory click!),
   remember `maceSwapBackSlot` and move back on finish.

Reflection target was `PlayerInventory.selectedSlot` (`Inventory.java:103-108`), duplicated
in `Smasher`, `AutoMineModule`, `AutoShulkerBox`, `SpearKill`
(the `TpMace` and `MaceDMG` copies were removed with those modules 2026-11-18).
FIXED 2026-09-25: all copies now use the public `getSelectedSlot()/setSelectedSlot()` API —
the Yarn-name reflection never resolved at runtime (intermediary), silently breaking slot
reverts (root cause of the silent-swap bug, see `problems.md` §3).

### Packet primitives used

- `ServerboundMovePlayerPacket.Pos(x,y,z,onGround=false,horizontalCollision)` — teleport + fake fall.
- `ServerboundMovePlayerPacket.Rot(yaw,pitch,onGround,horizontalCollision)` — rotation / fall-prime.
- `ServerboundMovePlayerPacket.PosRot` / `Pos` / `Rot` / `StatusOnly` — AntiPop
  rebuilds the same subtype with `onGround=false` (movement packet fields are `final`, so no accessor mixin).
- `ServerboundAttackPacket(entityId)` — server-side hit (26.x split attacks into their own packet).
- `ServerboundUseItemPacket(hand, sequence, yaw, pitch)` — bow/trident use (ArrowKiller re-sends it at the teleported position).
- `ServerboundPlayerActionPacket(RELEASE_USE_ITEM)` — bow release (ArrowKiller cancels/replays it at the target).
- `ServerboundMoveVehiclePacket.fromVehicle(entity)` — ArrowKiller's movement/teleport packet when riding.
- `ServerboundSetCarriedItemPacket(slot)` — server slot sync.
- `ServerboundSetCreativeModeSlotPacket(slot, stack)` — creative give.
- `ServerboundPlayerActionPacket(START/STOP_DESTROY_BLOCK)` + `ServerboundUseItemOnPacket` — miner/shulker.
- `handleContainerInput(syncId, slot, button, ContainerInput.SWAP, player)` — inventory moves.
- `sendChatMessage / sendChatCommand` — chat modules.

## Per-module event wiring

| Module | Listens to | Does on event |
|--------|------------|---------------|
| MaceKillModule | `TickEvent.Pre`, phases IDLE/START_DELAY/RETURN_DELAY | TP → delay → smash → return |
| Smasher | `AttackEntityEvent`, `PacketEvent.Send` (`ServerboundAttackPacket.entityId()`), `TickEvent.Pre` | `pendingTarget` → SMASH (pierce burst) → RETURN_DELAY |
| MaceBreakerPro | `AttackEntityEvent` | cancel → axe hit → mace hit → restore |
| UltraAura | `TickEvent.Pre` (target list), `TickEvent.Post` (attack timer) | closest-angle target → packet TP in → attack → TP back |
| Blacklist | `TickEvent.Post` (attack timer) | `.blacklist` names in `Scan Distance` → `UltraAura.smash(player)` (shared code, UltraAura may be off) |
| ArrowKiller | `TickEvent.Pre`/`Post`, `PacketEvent.Send` (priority 200), `Render3DEvent` | predict target / charge bow; intercept use/release → TP to target → replay → TP back; optional boxes |
| InfiniteReach | `TickEvent.Post`, `Render3DEvent` + attack/use key edges | entity raycast (if `entities`) → attack; else block raycast (if `blocks`) → interact/break; hover box for far blocks; break loop drives vanilla cracks via `ClientLevel.destroyBlockProgress` |
| AntiPop | `PacketEvent.Send` (move packets) | rebuild packet with `onGround=false` and resend |
| SpearKill Blink | `TickEvent.Pre` + `PacketEvent.Send` (move pkts) | queue moves → flush on charge |
| SpearKill Lunge | `TickEvent.Pre` | VClip above → charge → release |
| AutoMineModule | `TickEvent.Post` + `Render3DEvent` | scan → A* plan → WALK_XZ/FLY_UP/DIG_DOWN/MINE_ORE/RETURN |
| AutoShulkerBox | `TickEvent.Pre` | air → place; shulker → insta-mine |
| ItemGiver/PotionGiver | `onActivate` + `TickEvent.Post` (if continuous) | build stack → `CreativeGiveUtil.give` |
| Hitback | `PacketEvent.Receive(EntityDamageS2C)` + `TickEvent.Pre` (cd) | `Rotations.rotate` → attack pkt |
| AutoGG | `TickEvent.Post` (scan+delay), `PacketEvent.Send/Receive` | death-msg match → delayed GG |
| AutoMsg | `TickEvent.Post`, `PacketEvent.Receive(GameMessageS2C)` | interval/msg-count trigger → chat/cmd |
| MassTpa | `TickEvent.Pre` | one `tpa <name>` per `Delay` ticks |
| FreecamTp | `MouseClickEvent` (right) | teleport to `Freecam.pos` |
| Rise/Speed | `TickEvent.Pre` | packet bursts (see modules-other) |
| b-anti-creeper | `TickEvent.Post` (OnExplode), `EntityAddedEvent` (OnSpawn) | in-range creeper → `Attack.attack(creeper, mace, 10, equip)` |
| PlayerTp | one-shot `onActivate` | nearest player → `Movement.doTpTo` → auto-disable |
| AdvancedNoFall *(unregistered)* | `TickEvent.Pre` | client-fall trigger → `onGround=true` spoof |
| TpCommand (`.tp`) | Brigadier execute (client thread) | `PlayerTp.teleportTo()` (module need not be active) |
| BlacklistCommand (`.blacklist`) | Brigadier execute (client thread) | settings-only mutations on the `Blacklist` module (add/remove/dis/list) |

## Resources

- `src/main/resources/fabric.mod.json` — id/version/entrypoint/mixins/deps.
- `src/main/resources/qazr-addons.mixins.json` — empty (`"client": []`, no mixins). Declared but does nothing.
- `src/main/resources/macekill.accesswidener` — single-line `accessWidener v2 named`, no rules.
- `src/main/resources/assets/macekill/icon.png` — mod icon.
