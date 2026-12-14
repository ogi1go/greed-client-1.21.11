package greed.client.module.combat.crystalmodules.utils.explosive;

import greed.client.RotationAngles;
import greed.client.GreedClient;
import greed.client.util.InventoryActionQueue;
import greed.client.RotationManager;
import greed.client.event.*;
import greed.client.event.EventListener;
import greed.client.module.combat.AttackAuraModule;
import greed.client.module.combat.AutoTotemModule;
import greed.client.module.combat.crystalmodules.AnchorAura;
import greed.client.module.combat.crystalmodules.CrystalAura;
import greed.client.module.combat.crystalmodules.utils.CrystalDamage;
import greed.client.module.combat.crystalmodules.utils.math.TaskPriority;
import greed.client.storage.FriendStore;
import greed.client.util.player.placement.BlockPlacement;
import greed.client.util.player.placement.PlacementGeometry;
import net.minecraft.block.*;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.AttributeModifiersComponent;
import net.minecraft.entity.*;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.*;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.util.Hand;
import net.minecraft.text.Text;
import net.minecraft.util.hit.*;
import net.minecraft.util.math.*;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.attribute.EnvironmentAttributes;
import greed.client.module.combat.crystalmodules.utils.explosive.ExplosiveCycle.Step;

import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Predicate;

/** Shared fast sequences, native entity confirmations and a common self-damage budget. */
public final class ExplosiveCoordinator {
    private static final ExplosiveCoordinator INSTANCE = new ExplosiveCoordinator();
    private static boolean registered;
    private final MinecraftClient mc = MinecraftClient.getInstance();
    private final BlockPlacement placement = new BlockPlacement();
    private final ExplosivePackets packets = new ExplosivePackets();
    private Action transmitted;
    private boolean createdAnchor, waitingCreatedAnchor;
    private Object detonationKey;
    private double detonationRisk;
    private final ExplosiveMining mining = new ExplosiveMining();
    private record ClearanceGoal(CrystalAura module, BlockPos base, Set<BlockPos> removed) {}
    private ClearanceGoal clearanceGoal;
    private PlayerEntity clearanceVictim;
    private Action clearanceAction;
    private final Map<BlockPos, Integer> miningBackoff = new HashMap<>();

    private record Action(
            ExplosiveCycle.Step step,
            ExplosiveModule module,
            BlockPos block,
            BlockHitResult hit,
            EndCrystalEntity crystal,
            Vec3d point,
            double enemy,
            double self,
            double priority,
            int expectedCharge) {
        Vec3d pointForBlast() {
            return crystal != null
                    ? crystal.getEntityPos()
                    : step == Step.CRYSTAL_PLACE || step == Step.OBSIDIAN_PLACE
                            ? new Vec3d(block.getX() + .5, block.getY() + 1, block.getZ() + .5)
                            : Vec3d.ofCenter(block);
        }

        Object explosionKey() {
            return crystal != null
                    ? crystal.getUuid()
                    : step.name().startsWith("ANCHOR")
                            ? INSTANCE.anchorKey(block, step == Step.ANCHOR_PLACE)
                            : "future:" + block;
        }

        String retryKey() {
            return step + ":" + (crystal == null ? block : crystal.getUuid());
        }

        boolean explosive() {
            return step == Step.CRYSTAL_BREAK || step == Step.ANCHOR_BREAK;
        }
    }

    private record Envelope(ClientWorld world, Packet<?> packet) {}

    private record Attempt(int count, int blockedUntil) {}

    private final ConcurrentLinkedQueue<Envelope> inbox = new ConcurrentLinkedQueue<>();
    private final Map<BlockPos, BlockState> confirmedAnchors = new HashMap<>();
    private final Map<String, Attempt> retries = new HashMap<>();
    private final MotionPrediction motion = new MotionPrediction();
    private final CrystalHotbar crystalHotbar = new CrystalHotbar();
    private BlockPos crystalFocus, anchorFocus;
    private UUID crystalVictim;
    private Step crystalNext;
    private int crystalFocusUntil, anchorFocusUntil;
    private int observedSpawnId = -1;
    private boolean placementGone, anchorSeen, obsidianSeen;
    private final ExplosionRules budget = new ExplosionRules();
    private ClientWorld world;
    private PlayerEntity victim;
    private PlayerEntity localPlayer;

    private record AnchorKey(BlockPos position, int generation) {}

    private final Map<BlockPos, Integer> anchorGenerations = new HashMap<>();

    private Object anchorKey(BlockPos pos, boolean future) {
        return new AnchorKey(pos, anchorGenerations.getOrDefault(pos, 0) + (future ? 1 : 0));
    }

    private Action planned, pending, lastAim;

    private ExplosiveModule focus;
    private int focusSince;
    private final ExplosiveAim aimMotion = new ExplosiveAim();
    private AngleConstructor rotationPlan;
    private ExplosiveModule rotationOwner;

    private record DamageKey(
            Vec3d source,
            int player,
            boolean anchor,
            BlockPos ignored,
            boolean conservative,
            BlockPos ghost,
            Vec3d offset) {}

    private final Map<DamageKey, Double> damageCache = new HashMap<>();

    private record ForecastKey(UUID player, double ticks, BlockPos ghost) {}

    private final Map<ForecastKey, Vec3d> forecasts = new HashMap<>();
    private int sentTick, nextTick, ownedTick = -1, urgentId = -1, lastPlanned = -1;
    private String state = "Idle";
    private String crystalReason;
    private int lastReport = -1;
    private int lastHint = -1;
    private double rejectedScore;
    private volatile boolean active;
    private int idleTicks;
    private int closerTargetUntil;

    private void hint(String message) {
        if (!CrystalAura.getInstance().showStatus.getValue() || !CrystalAura.getInstance().isEnabled()) return;
        int age = mc.player.age;
        if (lastHint >= 0 && age >= lastHint && age - lastHint < 15) return;
        lastHint = age;
        mc.player.sendMessage(Text.literal("CrystalAura · " + message), true);
    }

    private void reportCrystal(String reason) {
        if (mc.player == null || !CrystalAura.getInstance().isEnabled()) return;
        int tick = mc.player.age;
        if (lastReport >= 0 && tick >= lastReport && tick - lastReport < 60) return;
        lastReport = tick;
        GreedClient.logger().info("[CrystalAura] {}", reason);
    }

    public static void ensureRegistered() {
        if (!registered) {
            registered = true;
            EventBus.getInstance().subscribe(INSTANCE);
        }
    }

    public static PlayerEntity target() {
        return INSTANCE.victim;
    }

    public static boolean ownsTick() {
        return INSTANCE.mc.player != null && INSTANCE.ownedTick == INSTANCE.mc.player.age;
    }

    public static boolean hasAim() {
        return INSTANCE.enabled(INSTANCE.rotationOwner)
                && INSTANCE.mc.player == INSTANCE.localPlayer && INSTANCE.world == INSTANCE.mc.world
                && (INSTANCE.planned != null || INSTANCE.pending != null);
    }

    public record MiningView(BlockPos position, float progress) {}
    public static MiningView miningView() {
        return INSTANCE.mining.active() ? new MiningView(INSTANCE.mining.block(), INSTANCE.mining.fraction()) : null;
    }

    public static String status() {
        return INSTANCE.state;
    }

    public static void cancelPreview() {
        INSTANCE.restoreCrystalSlot(true);
        INSTANCE.planned = null;
        INSTANCE.stopMining();
        INSTANCE.release();
    }

    private final RotateConstructor smooth =
            new RotateConstructor("ExplosiveSilent") {
                @Override
                public Angle limitAngleChange(
                        Angle current, Angle desired, Vec3d point, Entity entity) {
                    if (rotationOwner == null) return current;
                    ExplosiveAim.Rotation next = aimMotion.step(
                            current.getYaw(), current.getPitch(), desired.getYaw(), desired.getPitch(),
                            rotationOwner.rotationSpeed.getValue(), rotationOwner.rotationSmoothness.getValue());
                    return new Angle(next.yaw(), next.pitch());
                }

                @Override
                public Vec3d randomValue() {
                    return Vec3d.ZERO;
                }
            };

    private void release() {
        if (rotationOwner != null) AngleConnection.INSTANCE.release(rotationOwner, rotationPlan);
        rotationPlan = null;
        rotationOwner = null;
        lastAim = null;
        aimMotion.reset();
    }

    private boolean enabled(ExplosiveModule m) {
        return m != null && m.isState();
    }

    private void reset() {
        idleTicks = 0;
        closerTargetUntil = 0;
        lastHint = -1;
        crystalVictim = null;
        crystalNext = null;
        damageCache.clear();
        forecasts.clear();
        crystalHotbar.clear();
        lastReport = -1;
        stopMining();
        miningBackoff.clear();
        release();
        victim = null;
        planned = pending = null;
        transmitted = null;
        waitingCreatedAnchor = createdAnchor = false;
        if (mc.world != world || mc.player != localPlayer || mc.player == null || lastPlanned > mc.player.age)
            budget.clear();
        inbox.clear();
        confirmedAnchors.clear();
        anchorGenerations.clear();
        retries.clear();
        motion.clear();
        observedSpawnId = -1;
        placementGone = anchorSeen = obsidianSeen = false;
        crystalFocus = anchorFocus = null;
        nextTick = 0;
        ownedTick = -1;
        urgentId = -1;
        lastPlanned = -1;
        focus = null;
        focusSince = 0;
        state = "Idle";
    }




    private final EventListener<PacketEvent> swapSlotClickListener = event -> {
        if (event.isOutgoing() || mc.world == null || !active) return;
        Packet<?> p = event.getPacket();
        if (p instanceof EntitySpawnS2CPacket
                || p instanceof EntitiesDestroyS2CPacket
                || p instanceof ExplosionS2CPacket
                || p instanceof BlockUpdateS2CPacket
                || p instanceof ChunkDeltaUpdateS2CPacket) {
            if (inbox.size() > 2048) inbox.clear();
            inbox.add(new Envelope(mc.world, p));
        }
    };


    private boolean protectLoot() {
        CrystalAura crystal = CrystalAura.getInstance();
        if (!crystal.disableForLoot(mc)) return false;
        if (pending != null && pending.module == crystal) abandonPending();
        crystalFocus = null;
        urgentId = -1;
        return true;
    }

    private final EventListener<MovementInputEvent> crystalMovement = event -> {
        if (mc.player == null || !(rotationOwner instanceof CrystalAura crystal)
                || !crystal.isEnabled() || !crystal.silentAim.isChecked()
                || !RotationManager.getRotationManager().isRotating()) return;
        AttackAuraModule attack = AttackAuraModule.getInstance();
        if (attack.isEnabled() && (attack.freeMovementCorrection.isChecked() || attack.getTarget() != null))
            return;
        RotationManager.correctMovementStraight(event, RotationAngles.getCameraYaw());
    };

    private void restoreCrystalSlot(boolean stopped) {
        if (mc.player == null || mc.player != localPlayer || mc.world != world) {
            crystalHotbar.clear();
            return;
        }
        var inventory = mc.player.getInventory();
        int slot = crystalHotbar.restore(inventory.getSelectedSlot(), mc.player.age, stopped);
        if (slot >= 0) inventory.setSelectedSlot(slot);
    }

    // Reserve the rotation before AttackAura chooses its own target angle for this tick.
    @EventPriority(10)
    private final EventListener<PlayerTickEvent> playerTickEventEventListener = event -> {
        if (mc.player == null || mc.world == null) return;
        CrystalAura crystal = CrystalAura.getInstance();
        AnchorAura anchor = AnchorAura.getInstance();
        if (enabled(crystal)) protectLoot();
        if (!enabled(crystal) && !enabled(anchor)) {
            if (active) {
                restoreCrystalSlot(true);
                reset();
                active = false;
            }
            return;
        }
        active = true;
        restoreCrystalSlot(!enabled(crystal) || !valid(victim, crystal.targetRange.getValue()));
        String reason = pauseReason();
        if (reason != null) {
            if (enabled(crystal)) reportCrystal("Paused: " + reason);
            hint("Пауза · " + reason);
            cancelPreview();
            return;
        }
        if (lastPlanned == mc.player.age) return;
        EventBus.getInstance().post(new RotationUpdateEvent());
    };

    private final EventListener<RotationUpdateEvent> rotationUpdateEventEventListener = event ->{
        if (event.isPost() || !active) return;
        if (world != mc.world) {
            reset();
            world = mc.world;
        }
        if (mc.player == null || world == null || mc.interactionManager == null) return;
        if (localPlayer != mc.player || lastPlanned > mc.player.age) {
            reset();
            localPlayer = mc.player;
        }
        int tick = mc.player.age;
        if (lastPlanned == tick) return;
        BlockPos previousMine = mining.block();
        mining.observe();
        if (previousMine != null && !mining.active()) {
            if (!world.getBlockState(previousMine).isAir()) miningBackoff.put(previousMine, tick + 40);
            clearanceGoal = null;
            clearanceAction = null;
        }
        miningBackoff.entrySet().removeIf(e -> tick >= e.getValue());
        lastPlanned = tick;
        damageCache.clear();
        forecasts.clear();
        budget.observe(hp(mc.player), tick);
        for (PlayerEntity player : world.getPlayers())
            motion.observe(player.getUuid(), player.getEntityPos(), tick, player.isOnGround(),
                    player.hasNoGravity() || player.isTouchingWater() || player.isClimbing() ? 0
                            : player.hasStatusEffect(StatusEffects.SLOW_FALLING) ? .01 : .08);
        drain();
        reconcile();
        retries.entrySet().removeIf(entry -> tick > entry.getValue().blockedUntil + 100);
        if (tick >= crystalFocusUntil || !enabled(CrystalAura.getInstance())) crystalFocus = null;
        if (tick >= anchorFocusUntil || !enabled(AnchorAura.getInstance())
                || anchorFocus != null && !world.getBlockState(anchorFocus).isOf(Blocks.RESPAWN_ANCHOR))
            anchorFocus = null;
        ownedTick = -1;
        planned = null;
        if (pending != null && (!enabled(pending.module)
                || victim == null || !valid(victim, pending.module.targetRange.getValue())))
            abandonPending();
        if (pending != null) {
            // Wait for the world to confirm the stage before retrying it.
            if (tick - sentTick < timeout()) {
                state = "Await " + pending.step;
                if (enabled(pending.module) && !paused()) requestAim(pending);
                else release();
                return;
            }
            String key = pending.retryKey();
            Attempt old = retries.get(key);
            int count = old == null ? 1 : old.count + 1;
            retries.put(key, new Attempt(count,
                    tick + (count >= 3 ? 40 : Math.min(4, Math.max(1, pingTicks())))));
            abandonPending();
            state = "Tempo";
        }
        CrystalAura crystal = CrystalAura.getInstance();
        AnchorAura anchor = AnchorAura.getInstance();
        if ((!enabled(crystal) && !enabled(anchor)) || paused()) {
            state = "Paused";
            stopMining();
            victim = null;
            release();
            return;
        }
        double targetRange =
                Math.max(
                        enabled(crystal) ? crystal.targetRange.getValue() : 0,
                        enabled(anchor) ? anchor.targetRange.getValue() : 0);
        PlayerEntity previousVictim = victim;
        victim = selectTarget(targetRange);
        if (previousVictim != victim) {
            idleTicks = 0;
            anchorFocus = null;
        }
        if (victim == null || previousVictim != victim) restoreCrystalSlot(true);
        if (victim == null || !victim.getUuid().equals(crystalVictim)) crystalFocus = null;
        if (victim == null) {
            state = "No target";
            hint("Нет цели в радиусе поиска");
            reportCrystal(state);
            stopMining();
            release();
            return;
        }
        boolean roof =
                !world.getBlockState(victim.getBlockPos().up(2))
                        .getCollisionShape(world, victim.getBlockPos().up(2))
                        .isEmpty();
        List<Action> candidates = new ArrayList<>();
        boolean anchorReady = enabled(anchor) && valid(victim, anchor.targetRange.getValue());
        if (anchorReady && anchorFocus != null) {
            Action next = anchorAction(anchor, anchorFocus, roof);
            if (next != null && next.step != Step.ANCHOR_PLACE) {
                if (mining.active()) stopMining();
                restoreCrystalSlot(true);
                planned = next;
                state = "Aim " + next.step;
                requestAim(next);
                return;
            }
            anchorFocus = null;
        }
        rejectedScore = Double.NEGATIVE_INFINITY;
        crystalReason = "Цель вне радиуса поиска";
        boolean crystalReady = enabled(crystal) && valid(victim, crystal.targetRange.getValue())
                && crystalAttackSlot() >= 0;
        if (crystalReady) {
            crystalBreaks(crystal, candidates, !roof);
            candidates.removeIf(this::waitingForRetry);
            Action urgent = candidates.stream().filter(this::urgentBreak)
                    .max(Comparator.comparingDouble(Action::priority)).orElse(null);
            if (urgent != null) {
                if (mining.active()) stopMining();
                planned = urgent;
                state = "Aim moving target";
                requestAim(urgent);
                return;
            }
        } else if (enabled(crystal) && valid(victim, crystal.targetRange.getValue())) {
            crystalReason = available(Items.END_CRYSTAL) ? "Слабость или ожидание обновления слота"
                    : "Нет кристаллов в хотбаре";
        }
        if (mining.active()) {
            BlockHitResult miningHit = clearanceGoal == null ? null
                    : placement.interactionHit(mining.block(), clearanceGoal.module.range.getValue(), false);
            if (clearanceGoal == null || clearanceAction == null || victim != clearanceVictim
                    || !enabled(clearanceGoal.module) || !clearanceGoal.module.clearBlocks.getValue()
                    || !clearanceValid(clearanceGoal) || !clearanceSafe(clearanceGoal)
                    || miningHit == null) {
                stopMining();
            } else {
                clearanceAction = new Action(Step.BLOCK_CLEAR, clearanceGoal.module, mining.block(),
                        miningHit, null, miningHit.getPos(), 0, 0, clearanceAction.priority, 0);
                planned = clearanceAction;
                ownedTick = tick;
                state = "Clear " + mining.block().toShortString();
                requestAim(planned);
                return;
            }
        }
        // Plan and rotate during cooldown; normal pre-movement ordering gates interaction dispatch.
        if (crystalReady) crystalPlacements(crystal, candidates, !roof);
        if (anchorReady) anchors(anchor, candidates, roof);
        candidates.removeIf(this::waitingForRetry);
        Action followUp = candidates.stream().filter(this::crystalFollowUp).findFirst().orElse(null);
        if (followUp != null) {
            planned = followUp;
            state = "Aim " + planned.step;
            requestAim(planned);
            return;
        }
        if (crystalOpening() && focus != crystal
                && candidates.stream().anyMatch(a -> a.module == crystal)
                && candidates.stream().noneMatch(a -> a.module == anchor && a.block.equals(anchorFocus)
                        && a.step != Step.ANCHOR_PLACE)) {
            focus = crystal;
            focusSince = tick;
        }
        // Fair rotation when neither aura has a confirmed crystal step to finish.
        if (focus != crystal && focus != anchor) {
            focus = crystal;
            focusSince = tick;
        }
        if (focus != null && !enabled(focus)) {
            focus = focus == crystal ? anchor : crystal;
            focusSince = tick;
        }
        if (focus != null && !enabled(focus)) focus = null;
        ExplosiveModule other = focus == crystal ? anchor : crystal;
        Action focusBest = bestFor(focus, candidates);
        Action otherBest = bestFor(other, candidates);
        Action best;
        if (focusBest == null) {
            best = otherBest;
        } else if (otherBest != null
                && (otherBest.explosive() && !focusBest.explosive()
                        || otherBest.module == anchor
                                && (otherBest.step == Step.ANCHOR_CHARGE
                                        || otherBest.step == Step.ANCHOR_BREAK)
                                && otherBest.block.equals(anchorFocus)
                                && !focusBest.explosive()
                        || otherBest.module == crystal
                                && (otherBest.step == Step.CRYSTAL_PLACE
                                        || otherBest.step == Step.CRYSTAL_BREAK)
                                && otherBest.block.equals(crystalFocus)
                                && !focusBest.explosive()
                        || tick - focusSince > 40)) {
            // Finish the anchor or crystal we already placed, and never make a ready explosion
            // wait behind a preparation from the other module.
            focus = other;
            focusSince = tick;
            best = otherBest;
        } else {
            best = focusBest;
        }
        if (best == null && crystalReady) best = planClearance(crystal);
        if (best == null) {
            state = "No safe action";
            if (enabled(crystal)) idleTicks = Math.min(5, idleTicks + 1);
            hint(crystalReason);
            restoreCrystalSlot(true);
            reportCrystal(crystalReason);
            release();
            return;
        }
        if (best.module != crystal || best.step == Step.BLOCK_CLEAR) restoreCrystalSlot(true);
        planned = best;
        ownedTick = tick;
        state = "Aim " + best.step;
        requestAim(best);
    };

    /** Hands the next turn to the other aura so both keep acting. */
    private void handOverTurn(ExplosiveModule module) {
        focus = module == CrystalAura.getInstance()
                ? AnchorAura.getInstance()
                : CrystalAura.getInstance();
        focusSince = mc.player.age;
    }

    /**
     * Ranks candidates inside a single module. Crystal and anchor used to share one ranking, so
     * whichever module had the higher fixed step rank starved the other one completely.
     */
    private Action bestFor(ExplosiveModule module, List<Action> candidates) {
        if (module == null) return null;
        List<Action> own = new ArrayList<>();
        for (Action candidate : candidates)
            if (candidate.module == module) own.add(candidate);
        if (own.isEmpty()) return null;
        Object previous = lastAim != null && lastAim.module == module ? lastAim.retryKey() : null;
        return ExplosiveCycle.select(
                own,
                action -> ExplosiveCycle.rank(action.step),
                Action::priority,
                Action::retryKey,
                previous);
    }

    private void requestAim(Action action) {
        idleTicks = 0;
        if (action.module instanceof CrystalAura) {
            hint(switch (action.step) {
                case BLOCK_CLEAR -> "Расчистка";
                case OBSIDIAN_PLACE -> "Установка обсидиана";
                case CRYSTAL_PLACE -> "Установка кристалла";
                case CRYSTAL_BREAK -> "Подрыв кристалла";
                default -> "Наведение";
            });
        }
        if (rotationOwner != null && rotationOwner != action.module) {
            // Transfer ownership without discarding the current smoothed angle/velocity.
            Angle current = AngleConnection.INSTANCE.getRotation();
            AngleConnection.INSTANCE.release(rotationOwner, rotationPlan);
            AngleConnection.INSTANCE.setRotation(current);
        }
        rotationOwner = action.module;
        lastAim = action;
        ownedTick = mc.player.age;
        Vec3d eye = mc.player.getEyePos();
        Vec3d d = previewPoint(action).subtract(eye);
        if (action.crystal != null && action.crystal.getBoundingBox().contains(eye)) d = Vec3d.ZERO;
        Angle current = AngleConnection.INSTANCE.getRotation();
        float yaw =
                d.lengthSquared() < 1e-8
                        ? current.getYaw()
                        : (float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90;
        float pitch =
                d.lengthSquared() < 1e-8
                        ? current.getPitch()
                        : (float) -Math.toDegrees(Math.atan2(d.y, Math.hypot(d.x, d.z)));
        rotationPlan =
                new AngleConfig(smooth, true, true)
                        .createRotationPlan(new Angle(yaw, pitch), Vec3d.ZERO, action.crystal, 1);
        AngleConnection.INSTANCE.rotateTo(
                rotationPlan, TaskPriority.HIGH_IMPORTANCE_3, rotationOwner);
    }

    private Vec3d previewPoint(Action action) {
        if (pending != action)
            return action.point;
        Vec3d eye = mc.player.getEyePos();
        // Aim preparation only: the world and interaction stage remain server-authoritative.
        if (action.step == Step.CRYSTAL_PLACE) {
            Vec3d source = action.pointForBlast();
            return inside(
                    new Box(
                            source.x - 1,
                            source.y,
                            source.z - 1,
                            source.x + 1,
                            source.y + 2,
                            source.z + 1),
                    eye);
        }
        if (action.step == Step.CRYSTAL_BREAK) {
            BlockHitResult next = face(action.block, action.module);
            return next == null ? action.point : next.getPos();
        }
        if (action.step != Step.OBSIDIAN_PLACE && action.step != Step.ANCHOR_PLACE)
            return action.point;
        Box box = new Box(action.block);
        Vec3d best = action.point;
        double distance = Double.POSITIVE_INFINITY;
        if (box.contains(eye)) return best;
        for (Direction side : Direction.values()) {
            Vec3d point = PlacementGeometry.facePoint(box, side, eye);
            BlockHitResult entry =
                    VoxelShapes.fullCube()
                            .raycast(
                                    eye,
                                    point.add(point.subtract(eye).normalize().multiply(.001)),
                                    action.block);
            if (entry == null || entry.isInsideBlock() || entry.getSide() != side) continue;
            double cost = eye.squaredDistanceTo(point);
            if (cost < distance) {
                distance = cost;
                best = point;
            }
        }
        return best;
    }

    public static void beforeMovement() {
        if (registered && INSTANCE.planned != null) INSTANCE.dispatch();
    }

    /** Called only after native packet handlers have applied their authoritative world changes. */
    public static void onWorldPacketApplied() {
        if (!registered) return;
        var self=INSTANCE;
        if (self.mc.player==null || self.mc.world!=self.world || !self.mc.isOnThread()
                || self.pending==null || self.packets.isBusy()) return;
        self.drain();
        self.reconcile();
    }

    private void dispatch() {
        if (planned == null
                || mc.player == null
                || mc.world != world
                || mc.player != localPlayer
                || paused()) return;
        if (AngleConnection.INSTANCE.getLastRotationPlan() != rotationPlan
                || !greed.client.util.player.placement.InteractionGate.available()) {
            reportCrystal("Busy: " + planned.step);
            return;
        }
        if (!ExplosiveTempo.ready(mc.player.age, nextTick, pending != null)) return;
        Action a = planned;
        if (a.module instanceof CrystalAura && protectLoot()) return;
        damageCache.clear();
        forecasts.clear();
        if (a.step == Step.BLOCK_CLEAR) {
            if (clearanceGoal != null && enabled(a.module) && a.module.clearBlocks.getValue()
                    && victim != null && victim.isAlive() && aimed(a)
                    && visible(a.hit.getPos(), a.block)
                    && clearanceValid(clearanceGoal) && clearanceSafe(clearanceGoal)) {
                mining.work(a.hit);
            }
            return;
        }
        if (!enabled(a.module)
                || victim == null
                || !victim.isAlive()
                || !safe(
                        a.module,
                        a.pointForBlast(),
                        a.step.name().startsWith("ANCHOR"),
                        a.explosionKey(),
                        a.step == Step.OBSIDIAN_PLACE ? a.block : null,
                        preparation(a),
                        !(a.step.name().startsWith("ANCHOR") && sheltered(a.block)))) {
            reportCrystal("Target or damage check changed: " + a.step);
            return;
        }
        if (!validate(a)) {
            reportCrystal("Position changed: " + a.step);
            return;
        }
        if (!aimed(a)) {
            reportCrystal("Rotating: " + a.step);
            return;
        }
        if (send(a)) markSent(a);
        else reportCrystal("Interaction rejected locally: " + a.step);
    }

    private void markSent(Action a) {
        handOverTurn(a.module);
        planned = null;
        pending = transmitted == null ? a : transmitted;
        waitingCreatedAnchor = createdAnchor;
        observedSpawnId = -1;
        placementGone = false;
        anchorSeen =
                a.step.name().startsWith("ANCHOR")
                        && world.getBlockState(a.block).isOf(Blocks.RESPAWN_ANCHOR);
        obsidianSeen =
                a.step == Step.OBSIDIAN_PLACE
                        && world.getBlockState(a.block).isOf(Blocks.OBSIDIAN);
        sentTick = mc.player.age;
        nextTick = sentTick + ExplosiveTempo.ACTION_INTERVAL;
        if (a.step == Step.CRYSTAL_BREAK) {
            crystalFocus = null;
            urgentId = -1;
        }
        if (a.step == Step.ANCHOR_BREAK) anchorFocus = null;
        if (detonationKey != null)
            budget.spend(detonationKey, detonationRisk, sentTick, Math.max(6, pingTicks() + 3));
        state = "Await " + pending.step;
        if (a.module instanceof CrystalAura) reportCrystal(state);
    }

    private boolean paused() {
        return pauseReason() != null;
    }

    private String pauseReason() {
        if (mc.player == null || !mc.player.isAlive() || mc.interactionManager == null) return "Нет игрока";
        if (crystalHotbar.manualOverride(mc.player.age)) return "Ручная смена слота";
        if (AutoTotemModule.getInstance().isTotemActive()
                && InventoryActionQueue.getInstance().hasPendingActions()) return "Смена тотема";
        if (mc.player.hasVehicle() || mc.getCameraEntity() != mc.player) return "Камера или транспорт";
        if (mc.player.isUsingItem()) return "Использование предмета";
        if (mc.player.isSneaking()) return "Приседание";
        if (mc.currentScreen != null || mc.player.currentScreenHandler != mc.player.playerScreenHandler
                || !mc.player.currentScreenHandler.getCursorStack().isEmpty()) return "Открыто меню";
        if (mc.interactionManager.isBreakingBlock()) return "Добыча блока";
        return null;
    }

    private PlayerEntity selectTarget(double range) {
        if (valid(victim, range) && (mc.player.age < closerTargetUntil
                || anchorFocus != null && nearTarget(anchorFocus)
                || crystalFocus != null && victim.getUuid().equals(crystalVictim))) return victim;
        LivingEntity attackTarget = AttackAuraModule.getInstance().getTarget();
        PlayerEntity preferred = attackTarget instanceof PlayerEntity player && valid(player, range)
                ? player : valid(victim, range) ? victim : null;
        if (preferred != null && idleTicks < 5) return preferred;
        PlayerEntity nearest = world.getPlayers().stream()
                .filter(p -> valid(p, range))
                .min(Comparator.comparingDouble(mc.player::squaredDistanceTo))
                .orElse(null);
        if (preferred == null) return nearest;
        if (nearest != null && CrystalRules.switchToCloser(idleTicks,
                mc.player.distanceTo(preferred), mc.player.distanceTo(nearest))) {
            closerTargetUntil = mc.player.age + 12;
            return nearest;
        }
        return preferred;
    }

    private boolean valid(Entity e, double range) {
        return e instanceof PlayerEntity p
                && p != mc.player
                && p.isAlive()
                && !p.isRemoved()
                && !p.isCreative()
                && !p.isSpectator()
                && !FriendStore.isFriend(p.getGameProfile().name())
                && p.getEntityWorld() == world
                && mc.player.squaredDistanceTo(p) <= range * range;
    }

    private void stopMining() {
        mining.cancel();
        clearanceGoal = null;
        clearanceVictim = null;
        clearanceAction = null;
    }

    /** Only the chosen placement column and its blast obstruction are cleared, never a whole sphere. */
    private Action planClearance(CrystalAura crystal) {
        if (!crystal.clearBlocks.getValue()) return null;
        boolean allowObsidian = crystal.placeObsidian.getValue() && available(Items.OBSIDIAN);
        List<ClearanceGoal> goals = new ArrayList<>();
        BlockPos center = victim.getBlockPos();
        for (int x = -4; x <= 4; x++)
            for (int y = -3; y <= 2; y++)
                for (int z = -4; z <= 4; z++) {
                    BlockPos base = center.add(x, y, z);
                    if (base.getSquaredDistance(center) > 16
                            || mc.player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(base)) > 30.25) continue;
                    BlockState state = world.getBlockState(base);
                    boolean foundation = state.isOf(Blocks.OBSIDIAN) || state.isOf(Blocks.BEDROCK);
                    if ((foundation || allowObsidian && CrystalRules.baseHeight(base.getY(), center.getY()))
                            && base.getSquaredDistance(center) <= square(crystal.searchRadius.getValue())
                            && world.getOtherEntities(null, new Box(base.up()).stretch(0, 1, 0),
                                    e -> e.isAlive() && !e.isSpectator()).isEmpty()
                            && (foundation || world.getOtherEntities(null, new Box(base),
                                    e -> e.isAlive() && !e.isSpectator()).isEmpty())) {
                        Set<BlockPos> removed = new HashSet<>();
                        if (!foundation && !state.isReplaceable()) removed.add(base);
                        if (!world.getBlockState(base.up()).isAir()) removed.add(base.up());
                        addBlastObstruction(base, removed);
                        if (!removed.isEmpty() && removed.size() <= 4)
                            goals.add(new ClearanceGoal(crystal, base, Set.copyOf(removed)));
                    }
                }
        goals.sort(Comparator.comparingDouble(g -> victim.squaredDistanceTo(Vec3d.ofCenter(g.base))
                + g.removed.size() * 2));
        ClearanceGoal best = null;
        BlockHitResult bestHit = null;
        double bestScore = -Double.MAX_VALUE;
        int evaluated = 0;
        for (ClearanceGoal goal : goals) {
            if (!clearanceValid(goal)) continue;
            BlockHitResult hit = null;
            for (BlockPos block : goal.removed) {
                if (miningBackoff.containsKey(block)) continue;
                // Mining uses an actually visible face even when hidden placements are enabled.
                BlockHitResult candidate = placement.interactionHit(block, goal.module.range.getValue(), false);
                if (candidate != null && (hit == null || mc.player.getEyePos().squaredDistanceTo(candidate.getPos())
                        < mc.player.getEyePos().squaredDistanceTo(hit.getPos()))) hit = candidate;
            }
            if (hit == null) continue;
            if (++evaluated > 24) break;
            if (!clearanceSafe(goal)) continue;
            double score = clearedDamage(goal, victim, false) - 1.5 * clearedDamage(goal, mc.player, true)
                    - goal.removed.size() * .5;
            if (score > bestScore) { best = goal; bestHit = hit; bestScore = score; }
        }
        if (best == null) return null;
        clearanceGoal = best;
        clearanceVictim = victim;
        clearanceAction = new Action(Step.BLOCK_CLEAR, best.module, bestHit.getBlockPos(), bestHit,
                null, bestHit.getPos(), 0, 0, bestScore, 0);
        return clearanceAction;
    }

    /**
     * An anchor in a hole or trench is surrounded by real cover. The conservative self-damage
     * model treats every normal block as air, which rejected exactly the sheltered spots this
     * aura is supposed to use; count the actual cover for these positions instead.
     */
    private boolean sheltered(BlockPos pos) {
        if (world.getBlockState(pos.down()).getCollisionShape(world, pos.down()).isEmpty())
            return false;
        int walls = 0;
        if (!world.getBlockState(pos.north()).getCollisionShape(world, pos.north()).isEmpty())
            walls++;
        if (!world.getBlockState(pos.south()).getCollisionShape(world, pos.south()).isEmpty())
            walls++;
        if (!world.getBlockState(pos.west()).getCollisionShape(world, pos.west()).isEmpty())
            walls++;
        if (!world.getBlockState(pos.east()).getCollisionShape(world, pos.east()).isEmpty())
            walls++;
        return walls >= 2;
    }

    private void addBlastObstruction(BlockPos base, Set<BlockPos> removed) {
        Vec3d source = Vec3d.ofBottomCenter(base.up());
        BlockHitResult hit = world.raycast(new RaycastContext(source, victim.getBoundingBox().getCenter(),
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, mc.player));
        if (hit.getType() == HitResult.Type.BLOCK && !hit.getBlockPos().equals(base))
            removed.add(hit.getBlockPos().toImmutable());
    }

    private boolean clearanceValid(ClearanceGoal goal) {
        if (victim == null || !valid(victim, goal.module.targetRange.getValue())
                || !world.isInBuildLimit(goal.base) || !world.getWorldBorder().contains(goal.base)
                || !available(Items.END_CRYSTAL)
                || goal.base.getSquaredDistance(victim.getBlockPos()) > 16) return false;
        for (BlockPos block : goal.removed)
            if (!world.getBlockState(block).isAir()
                    && (block.getSquaredDistance(victim.getBlockPos()) > 16 || !mining.mineable(block))) return false;
        // A real adjacent support must survive the clearance.
        boolean support = false;
        boolean foundation = world.getBlockState(goal.base).isOf(Blocks.OBSIDIAN)
                || world.getBlockState(goal.base).isOf(Blocks.BEDROCK);
        if (!foundation) {
            if (!CrystalRules.baseHeight(goal.base.getY(), victim.getBlockY())
                    || !goal.module.placeObsidian.getValue() || !available(Items.OBSIDIAN)) return false;
            if (!world.getOtherEntities(null, new Box(goal.base),
                    e -> e.isAlive() && !e.isSpectator()).isEmpty()) return false;
            for (Direction side : Direction.values()) {
                BlockPos pos = goal.base.offset(side);
                if (!goal.removed.contains(pos) && !world.getBlockState(pos).isReplaceable()
                        && !world.getBlockState(pos).getOutlineShape(world, pos).isEmpty()) support = true;
            }
            if (!support) return false;
        }
        if (!world.getOtherEntities(null, new Box(goal.base.up()).stretch(0, 1, 0),
                e -> e.isAlive() && !e.isSpectator()).isEmpty()) return false;
        Vec3d eye = mc.player.getEyePos();
        Vec3d source = new Vec3d(goal.base.getX()+.5, goal.base.getY()+1, goal.base.getZ()+.5);
        Box box = new Box(source.x-1, source.y, source.z-1, source.x+1, source.y+2, source.z+1);
        if (eye.squaredDistanceTo(closest(box, eye)) > square(Math.min(
                goal.module.attackRange.getValue(), mc.player.getEntityInteractionRange()))) return false;
        return true;
    }

    private double clearedDamage(ClearanceGoal goal, PlayerEntity player, boolean conservative) {
        Set<BlockPos> removed = new HashSet<>(goal.removed);
        removed.remove(goal.base);
        return CrystalDamage.sampleCleared(Vec3d.ofBottomCenter(goal.base.up()), player, goal.base, null,
                false, conservative, Vec3d.ZERO, removed);
    }

    private boolean clearanceSafe(ClearanceGoal goal) {
        double enemy = clearedDamage(goal, victim, false), own = clearedDamage(goal, mc.player, true);
        if (!budget.safe(enemy, own, hp(victim), hp(mc.player), goal.module.minimum.getValue(),
                goal.module.maximum.getValue(), goal.module.reserve.getValue(), "clear:" + goal.base)
                || enemy - 1.5 * own <= 0 && enemy < hp(victim)) return false;
        if (goal.module.friends.getValue())
            for (PlayerEntity friend : world.getPlayers())
                if (FriendStore.isFriend(friend.getGameProfile().name())) {
                    double hurt = clearedDamage(goal, friend, true);
                    if (hurt > goal.module.maximum.getValue()
                            || hp(friend) - hurt - .5 < goal.module.reserve.getValue()) return false;
                }
        return true;
    }

    private boolean waitingForRetry(Action action) {
        Attempt retry = retries.get(action.retryKey());
        return retry != null && mc.player.age < retry.blockedUntil;
    }

    private boolean crystalOpening() {
        return CrystalRules.preferCrystal(victim.isOnGround(), victim.getY() - mc.player.getY());
    }

    private boolean urgentBreak(Action action) {
        if (action.step != Step.CRYSTAL_BREAK) return false;
        Vec3d delta = victim.getEntityPos().subtract(action.pointForBlast());
        Vec3d v = motion.velocity(victim.getUuid());
        return CrystalRules.movingAway(delta.x, delta.z, v.x, v.y, v.z);
    }

    private boolean crystalFollowUp(Action action) {
        return action.step == crystalNext && action.block.equals(crystalFocus)
                && victim.getUuid().equals(crystalVictim);
    }

    private void crystalBreaks(CrystalAura module, List<Action> result, boolean preferred) {
        crystalReason = "Ожидание повторной попытки";
        List<EndCrystalEntity> entities =
                world.getEntitiesByClass(
                        EndCrystalEntity.class,
                        mc.player.getBoundingBox().expand(module.attackRange.getValue() + 2),
                        c -> c.isAlive() && !c.isRemoved());
        entities.sort(
                Comparator.<EndCrystalEntity>comparingInt(
                                c ->
                                        c.getId() == urgentId
                                                ? 0
                                                : crystalFocus != null
                                                                && c.getBlockPos()
                                                                        .down()
                                                                        .equals(crystalFocus)
                                                        ? 1
                                                        : 2)
                        .thenComparingDouble(c -> c.squaredDistanceTo(victim)));
        int evaluated = 0;
        for (EndCrystalEntity c : entities) {
            if (evaluated >= 24) break;
            double reach =
                    Math.min(module.attackRange.getValue(), mc.player.getEntityInteractionRange());
            Vec3d aim = crystalAim(c.getBoundingBox(), module, reach);
            if (aim == null) continue;
            evaluated++;
            Vec3d source = c.getEntityPos();
            if (safe(module, source, false, c.getUuid()))
                result.add(
                        new Action(
                                Step.CRYSTAL_BREAK,
                                module,
                                c.getBlockPos().down(),
                                null,
                                c,
                                aim,
                                damage(source, victim, false, null),
                                selfDamage(source, false, null),
                                score(module, source, false, 0, preferred)
                                        + (c.getId() == urgentId ? .25 : 0),
                                0));
        }
    }

    private void crystalPlacements(CrystalAura module, List<Action> result, boolean preferred) {
        if (result.stream().anyMatch(this::crystalFollowUp)) return;
        boolean finishBase = crystalFocus != null && crystalNext == Step.CRYSTAL_PLACE;
        boolean onlyFocus = !result.isEmpty();
        if (onlyFocus && !finishBase) return;
        List<BlockPos> bases = new ArrayList<>();
        Vec3d targetPoint = victim.getEntityPos().add(forecast(victim,horizon(module,1),null));
        BlockPos center = victim.getBlockPos();
        int radius = module.searchRadius.getInt();
        boolean canPlaceObsidian = module.placeObsidian.getValue() && available(Items.OBSIDIAN);
        if (rejectedScore == Double.NEGATIVE_INFINITY)
            crystalReason = canPlaceObsidian ? "Нет доступного основания или кристалла"
                    : module.placeObsidian.getValue() ? "Нет обсидиана и готового основания"
                    : "Нет основания · установка обсидиана выключена";
        int scan = onlyFocus ? 0 : radius;
        for (int x = -scan; x <= scan; x++)
            for (int y = -scan; y <= scan; y++)
                for (int z = -scan; z <= scan; z++) {
                    BlockPos b = onlyFocus ? crystalFocus : center.add(x, y, z);
                    if (b.getSquaredDistance(center) > radius * radius) continue;
                    BlockState state = world.getBlockState(b);
                    boolean foundation = state.isOf(Blocks.OBSIDIAN) || state.isOf(Blocks.BEDROCK);
                    if (!foundation && (onlyFocus || !CrystalRules.baseHeight(b.getY(), center.getY()))) continue;
                    if ((!foundation && (!canPlaceObsidian || !placeable(b)))
                            || !world.getBlockState(b.up()).isAir()) continue;
                    if (!world.getOtherEntities(
                                    null,
                                    new Box(b.up()).stretch(0, 1, 0),
                                    e -> e.isAlive() && !e.isSpectator())
                            .isEmpty()) continue;
                    if (mc.player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(b))
                            > square(module.range.getValue() + 1)) continue;
                    bases.add(b);
                }
        bases.sort(
                Comparator.<BlockPos>comparingInt(b -> b.equals(crystalFocus) ? 0 : 1)
                        .thenComparingDouble(b -> targetPoint.squaredDistanceTo(Vec3d.ofBottomCenter(b.up()))
                                + .25 * mc.player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(b))));
        int existing = 0, prepared = 0;
        for (BlockPos b : bases) {
            BlockState state = world.getBlockState(b);
            boolean foundation = state.isOf(Blocks.OBSIDIAN) || state.isOf(Blocks.BEDROCK);
            if (foundation ? existing >= 24 : prepared >= 24) continue;
            BlockHitResult hit = foundation ? face(b, module) : support(b, module);
            if (hit == null) continue;
            hit = stableCrystalHit(hit, module);
            BlockHitResult crystalHit = foundation ? hit : futureHit(b, module);
            if (crystalHit == null) continue;
            BlockPos ghost = foundation ? null : b;
            Vec3d source = new Vec3d(b.getX() + .5, b.getY() + 1, b.getZ() + .5);
            Box futureCrystal =
                    new Box(
                            source.x - 1,
                            source.y,
                            source.z - 1,
                            source.x + 1,
                            source.y + 2,
                            source.z + 1);
            if (mc.player
                            .getEyePos()
                            .squaredDistanceTo(closest(futureCrystal, mc.player.getEyePos()))
                    > square(
                            Math.min(
                                    module.attackRange.getValue(),
                                    mc.player.getEntityInteractionRange()))) continue;
            if (crystalAim(
                            futureCrystal,
                            module,
                            Math.min(
                                    module.attackRange.getValue(),
                                    mc.player.getEntityInteractionRange()))
                    == null) continue;
            int preparation = foundation ? 1 : 2;
            if (safe(module, source, false, "future:" + b, ghost, preparation)) {
                if (foundation) existing++;
                else prepared++;
                double enemy = benefit(module, source, false, null, ghost, preparation),
                        own = risk(module, source, false, null, ghost, preparation);
                // Prefer shorter reaches and smaller changes of aim for comparable damage.
                double priority = ExplosionRules.score(enemy, own, preparation, preferred);
                if (!foundation) priority = CrystalRules.obsidianScore(priority,
                        mc.player.getEyePos().distanceTo(hit.getPos()), hit.getPos().distanceTo(crystalHit.getPos()));
                result.add(
                        new Action(
                                foundation ? Step.CRYSTAL_PLACE : Step.OBSIDIAN_PLACE,
                                module,
                                b,
                                hit,
                                null,
                                hit.getPos(),
                                enemy,
                                own,
                                priority,
                                0));
            }
        }
    }

    private boolean nearTarget(BlockPos pos) {
        return victim != null && ExplosiveCycle.nearAnchor(pos.getX() + .5 - victim.getX(),
                pos.getY() - victim.getBlockY(), pos.getZ() + .5 - victim.getZ());
    }

    private void anchors(AnchorAura module, List<Action> result, boolean preferred) {
        Action best = null;
        BlockPos feet = victim.getBlockPos();
        for (BlockPos cursor : BlockPos.iterate(feet.add(-2, -1, -2), feet.add(2, 1, 2))) {
            Action candidate = anchorAction(module, cursor.toImmutable(), preferred);
            if (candidate == null) continue;
            if (best == null || ExplosiveCycle.rank(candidate.step) > ExplosiveCycle.rank(best.step)
                    || candidate.step == best.step && candidate.priority > best.priority) best = candidate;
        }
        if (best != null) result.add(best);
    }

    private Action anchorAction(AnchorAura module, BlockPos pos, boolean preferred) {
        if (!nearTarget(pos) || !world.isInBuildLimit(pos)
                || !world.getWorldBorder().contains(pos)) return null;
        BlockState block = world.getBlockState(pos);
        boolean exists = block.isOf(Blocks.RESPAWN_ANCHOR);
        int charges = exists ? block.get(RespawnAnchorBlock.CHARGES) : 0;
        Step step = ExplosiveCycle.anchorStep(exists, charges);
        if (!exists && (!block.isReplaceable() || !available(Items.RESPAWN_ANCHOR))) return null;
        if (charges == 0 && !available(Items.GLOWSTONE)) return null;
        if (charges > 0 && neutralSlot() < 0 && mc.player.getOffHandStack().isOf(Items.GLOWSTONE)) return null;
        Vec3d source = Vec3d.ofCenter(pos);
        if (mc.player.getEyePos().squaredDistanceTo(source) > square(module.range.getValue() + 1)
                || world.getEnvironmentAttributes().getAttributeValue(
                        EnvironmentAttributes.RESPAWN_ANCHOR_WORKS_GAMEPLAY, source)) return null;
        if (!exists && (!placeable(pos) || futureHit(pos, module) == null)) return null;
        BlockHitResult hit = exists ? face(pos, module) : support(pos, module);
        if (hit == null) return null;
        int remaining = exists ? (charges > 0 ? 0 : 1) : 2;
        boolean conservative = !sheltered(pos);
        if (!safe(module, source, true, anchorKey(pos, !exists), null, remaining, conservative)) return null;
        double enemy = benefit(module, source, true, pos, null, remaining);
        double own = risk(module, source, true, pos, null, remaining, conservative);
        double priority = ExplosionRules.score(enemy, own, remaining, preferred)
                - source.squaredDistanceTo(victim.getEntityPos()) * .25;
        Action candidate = new Action(step, module, pos, hit, null, hit.getPos(), enemy, own,
                priority, charges + 1);
        return waitingForRetry(candidate) ? null : candidate;
    }

    private int preparation(Action action) {
        return switch (action.step) {
            case BLOCK_CLEAR -> 3;
            case CRYSTAL_BREAK, ANCHOR_BREAK -> 0;
            case OBSIDIAN_PLACE, ANCHOR_PLACE -> 2;
            case CRYSTAL_PLACE, ANCHOR_CHARGE -> 1;
        };
    }

    private double horizon(ExplosiveModule module, int steps) {
        var entry=mc.getNetworkHandler()==null?null:mc.getNetworkHandler().getPlayerListEntry(mc.player.getUuid());
        int latency=entry==null?75:entry.getLatency();
        return ExplosiveSequence.horizon(module.predictionTicks.getValue(),latency,module instanceof AnchorAura,steps);
    }

    private Vec3d forecast(PlayerEntity player, double ticks, BlockPos ghost) {
        if (ticks <= 0) return Vec3d.ZERO;
        return forecasts.computeIfAbsent(
                new ForecastKey(player.getUuid(), ticks, ghost),
                key ->
                        motion.offset(
                                player.getUuid(),
                                player.getBoundingBox(),
                                ticks,
                                box ->
                                        (ghost == null || !box.intersects(new Box(ghost)))
                                                && world.isSpaceEmpty(player, box)));
    }

    private double sample(
            Vec3d source,
            PlayerEntity player,
            boolean anchor,
            BlockPos ignored,
            BlockPos ghost,
            boolean conservative,
            Vec3d offset) {
        return damageCache.computeIfAbsent(
                new DamageKey(source, player.getId(), anchor, ignored, conservative, ghost, offset),
                key ->
                        (double)
                                CrystalDamage.sample(
                                        source,
                                        player,
                                        ghost,
                                        ignored,
                                        anchor,
                                        conservative,
                                        offset));
    }

    private double damage(Vec3d source, PlayerEntity player, boolean anchor, BlockPos ignored) {
        return damage(source, player, anchor, ignored, null);
    }

    private double damage(
            Vec3d source, PlayerEntity player, boolean anchor, BlockPos ignored, BlockPos ghost) {
        return sample(source, player, anchor, ignored, ghost, false, Vec3d.ZERO);
    }

    private double selfDamage(Vec3d source, boolean anchor, BlockPos ignored) {
        return selfDamage(source, anchor, ignored, null, true);
    }

    private double selfDamage(Vec3d source, boolean anchor, BlockPos ignored, BlockPos ghost) {
        return selfDamage(source, anchor, ignored, ghost, true);
    }

    private double selfDamage(
            Vec3d source,
            boolean anchor,
            BlockPos ignored,
            BlockPos ghost,
            boolean conservativeSelf) {
        return sample(
                source,
                mc.player,
                anchor,
                anchor ? ignored : null,
                ghost,
                conservativeSelf,
                Vec3d.ZERO);
    }

    private double benefit(
            ExplosiveModule module,
            Vec3d source,
            boolean anchor,
            BlockPos ignored,
            BlockPos ghost,
            int steps) {
        double current=damage(source,victim,anchor,ignored,ghost);
        double predicted=sample(source,victim,anchor,ignored,ghost,false,
                forecast(victim,horizon(module,steps),ghost));
        // Detonate if useful now OR at packet arrival; preparation prefers the arrival forecast.
        return steps<=0 ? Math.max(current,predicted*.9) : predicted*.85+current*.15;
    }

    private double risk(
            ExplosiveModule module,
            Vec3d source,
            boolean anchor,
            BlockPos ignored,
            BlockPos ghost,
            int steps) {
        return risk(module, source, anchor, ignored, ghost, steps, true);
    }

    private double risk(
            ExplosiveModule module,
            Vec3d source,
            boolean anchor,
            BlockPos ignored,
            BlockPos ghost,
            int steps,
            boolean conservativeSelf) {
        double current = selfDamage(source, anchor, ignored, ghost, conservativeSelf);
        double predicted =
                sample(
                        source,
                        mc.player,
                        anchor,
                        ignored,
                        ghost,
                        conservativeSelf,
                        forecast(mc.player, horizon(module, steps), ghost));
        return Math.max(current, predicted);
    }

    private double score(
            ExplosiveModule module, Vec3d source, boolean anchor, int steps, boolean preferred) {
        return score(module, source, anchor, steps, preferred, true);
    }

    private double score(
            ExplosiveModule module,
            Vec3d source,
            boolean anchor,
            int steps,
            boolean preferred,
            boolean conservativeSelf) {
        BlockPos ignored = anchor ? BlockPos.ofFloored(source) : null;
        return ExplosionRules.score(
                benefit(module, source, anchor, ignored, null, steps),
                risk(module, source, anchor, ignored, null, steps, conservativeSelf),
                steps,
                preferred);
    }

    private boolean safe(ExplosiveModule module, Vec3d source, boolean anchor, Object key) {
        return safe(module, source, anchor, key, null, 0, true);
    }

    private boolean safe(
            ExplosiveModule module,
            Vec3d source,
            boolean anchor,
            Object key,
            BlockPos ghost,
            int steps) {
        return safe(module, source, anchor, key, ghost, steps, true);
    }

    private boolean safe(
            ExplosiveModule module,
            Vec3d source,
            boolean anchor,
            Object key,
            BlockPos ghost,
            int steps,
            boolean conservativeSelf) {
        BlockPos ignored = anchor ? BlockPos.ofFloored(source) : null;
        double enemy = benefit(module, source, anchor, ignored, ghost, steps),
                own = risk(module, source, anchor, ignored, ghost, steps, conservativeSelf);
        ExplosionRules.Decision decision = budget.check(
                enemy,
                own,
                hp(victim),
                hp(mc.player),
                module.minimum.getValue(),
                module.maximum.getValue(),
                module.reserve.getValue(),
                key);
        if (decision != ExplosionRules.Decision.ALLOW) {
            if (!anchor) recordRejection(enemy, own, switch (decision) {
                case TOO_LITTLE_DAMAGE -> "Мало урона цели";
                case SELF_DAMAGE -> "Превышен урон себе";
                case SURVIVAL -> "Не хватит здоровья";
                case RESERVE -> "Нарушен запас здоровья";
                default -> "Не удалось оценить урон";
            });
            return false;
        }
        if (!anchor && enemy < hp(victim) && enemy <= 1.5 * own) {
            recordRejection(enemy, own, "Невыгодный обмен уроном");
            return false;
        }
        if (module.friends.getValue())
            for (PlayerEntity friend : world.getPlayers())
                if (FriendStore.isFriend(friend.getGameProfile().name())) {
                    double hurt =
                            Math.max(
                                    damage(source, friend, anchor, ignored, ghost),
                                    sample(
                                            source,
                                            friend,
                                            anchor,
                                            ignored,
                                            ghost,
                                            false,
                                            forecast(friend, horizon(module, steps), ghost)));
                    if (hurt > module.maximum.getValue()
                            || hp(friend) - hurt - .5 < module.reserve.getValue()) {
                        if (!anchor) recordRejection(enemy, own, "Рядом друг");
                        return false;
                    }
                }
        return true;
    }

    private void recordRejection(double enemy, double own, String reason) {
        double score = enemy - 1.5 * own;
        if (score <= rejectedScore) return;
        rejectedScore = score;
        crystalReason = reason;
    }

    private boolean aimed(Action a) {
        Vec3d localEye = mc.player.getEyePos();
        Vec3d serverEye = greed.client.util.player.placement.InteractionGate.serverEye();
        return aimed(a, AngleConnection.INSTANCE.getRotation(), localEye)
                && aimed(a, AngleConnection.INSTANCE.getServerAngle(), serverEye);
    }

    private boolean aimed(Action a, Angle rotation, Vec3d eye) {
        double reach = a.crystal == null
                ? Math.min(a.module.range.getValue(), mc.player.getBlockInteractionRange())
                : Math.min(((CrystalAura)a.module).attackRange.getValue(), mc.player.getEntityInteractionRange());
        Vec3d end = eye.add(Vec3d.fromPolar(rotation.getPitch(),rotation.getYaw()).multiply(reach));
        if (a.crystal != null) {
            Vec3d entry = a.crystal.getBoundingBox().contains(eye) ? eye
                    : a.crystal.getBoundingBox().raycast(eye,end).orElse(null);
            return entry != null && (a.module.walls.getValue() || visible(eye,entry,null));
        }
        BlockHitResult hit = world.getBlockState(a.hit.getBlockPos())
                .getOutlineShape(world,a.hit.getBlockPos()).raycast(eye,end,a.hit.getBlockPos());
        return hit != null && !hit.isInsideBlock() && hit.getSide()==a.hit.getSide()
                && (a.module.walls.getValue() || visible(eye,hit.getPos(),hit.getBlockPos()));
    }

    private boolean validate(Action a) {
        if (a.crystal != null)
            return a.crystal.isAlive()
                    && !a.crystal.isRemoved()
                    && mc.player
                                    .getEyePos()
                                    .squaredDistanceTo(
                                            closest(
                                                    a.crystal.getBoundingBox(),
                                                    mc.player.getEyePos()))
                            <= square(
                                    Math.min(
                                            ((CrystalAura) a.module).attackRange.getValue(),
                                            mc.player.getEntityInteractionRange()));
        if (mc.player.getEyePos().squaredDistanceTo(a.hit.getPos())
                > square(a.module.range.getValue())) return false;
        if (a.step == Step.OBSIDIAN_PLACE) {
            return CrystalRules.baseHeight(a.block.getY(), victim.getBlockY())
                    && ((CrystalAura) a.module).placeObsidian.getValue()
                    && placeable(a.block)
                    && a.hit.getBlockPos().offset(a.hit.getSide()).equals(a.block)
                    && world.getBlockState(a.block.up()).isAir()
                    && world.getOtherEntities(
                                    null, new Box(a.block.up()).stretch(0, 1, 0), Entity::isAlive)
                            .isEmpty();
        }
        if (a.step == Step.CRYSTAL_PLACE) {
            BlockState b = world.getBlockState(a.block);
            return (b.isOf(Blocks.OBSIDIAN) || b.isOf(Blocks.BEDROCK))
                    && world.getBlockState(a.block.up()).isAir()
                    && world.getOtherEntities(
                                    null, new Box(a.block.up()).stretch(0, 1, 0), Entity::isAlive)
                            .isEmpty();
        }
        if (!valid(victim, a.module.targetRange.getValue()) || !nearTarget(a.block)) return false;
        if (world.getEnvironmentAttributes()
                .getAttributeValue(
                        EnvironmentAttributes.RESPAWN_ANCHOR_WORKS_GAMEPLAY,
                        Vec3d.ofCenter(a.block))) return false;
        BlockState s = world.getBlockState(a.block);
        if (a.step == Step.ANCHOR_PLACE)
            return !s.isOf(Blocks.RESPAWN_ANCHOR) && placeable(a.block);
        if (!s.isOf(Blocks.RESPAWN_ANCHOR)) return false;
        return a.step == ExplosiveCycle.anchorStep(true, s.get(RespawnAnchorBlock.CHARGES));
    }

    private boolean send(Action a) {
        transmitted = null; createdAnchor = false; detonationKey = null; detonationRisk = 0;
        obsidianSeen = false;
        List<ExplosivePackets.Command> commands = new ArrayList<>();
        int[] spent = new int[10];
        Object key = a.explosionKey();
        boolean hidden = a.module.walls.getValue();
        ExplosivePackets.Command command;
        switch (a.step) {
            case ANCHOR_PLACE -> {
                command = use(Items.RESPAWN_ANCHOR, a.hit, a.block, hidden, spent);
                createdAnchor = true;
            }
            case ANCHOR_CHARGE -> {
                command = use(Items.GLOWSTONE, a.hit, null, hidden, spent);
                // Wait for this charge before choosing the next stage.
                int expected = world.getBlockState(a.block).get(RespawnAnchorBlock.CHARGES) + 1;
                transmitted = new Action(a.step, a.module, a.block, a.hit, null, a.point,
                        a.enemy, a.self, a.priority, expected);
            }
            case ANCHOR_BREAK -> {
                int slot = neutralSlot();
                Hand hand = slot >= 0 ? Hand.MAIN_HAND : Hand.OFF_HAND;
                if (slot < 0 && mc.player.getOffHandStack().isOf(Items.GLOWSTONE)) return false;
                command = new ExplosivePackets.Command(hand,
                        slot >= 0 ? slot : mc.player.getInventory().getSelectedSlot(),
                        a.hit, null, null, hidden);
            }
            case CRYSTAL_BREAK -> {
                int slot = crystalAttackSlot();
                if (slot < 0) return false;
                command = new ExplosivePackets.Command(Hand.MAIN_HAND, slot, null, null,
                        a.crystal, hidden, a.point);
            }
            case OBSIDIAN_PLACE, CRYSTAL_PLACE -> command = use(
                    a.step == Step.OBSIDIAN_PLACE ? Items.OBSIDIAN : Items.END_CRYSTAL,
                    a.hit, a.step == Step.OBSIDIAN_PLACE ? a.block : null, hidden, spent);
            default -> { return false; }
        }
        if (command == null) return false;
        commands.add(command);
        int before = mc.player.getInventory().getSelectedSlot();
        if (!packets.execute(commands, a.step != Step.ANCHOR_BREAK)) return false;
        if (a.module instanceof CrystalAura)
            crystalHotbar.used(before, command.slot(), mc.player.age);
        if (createdAnchor) {
            confirmedAnchors.putIfAbsent(a.block,world.getBlockState(a.block));
            anchorGenerations.merge(a.block.toImmutable(),1,Integer::sum);
        }
        Action finalAction = transmitted == null ? a : transmitted;
        if (a.explosive() || finalAction.explosive()) {
            detonationKey = key;
            detonationRisk = risk(a.module,a.pointForBlast(),finalAction.step==Step.ANCHOR_BREAK,
                    finalAction.step==Step.ANCHOR_BREAK ? a.block : null,null,0,
                    !(finalAction.step==Step.ANCHOR_BREAK && sheltered(a.block)));
        }
        return true;
    }

    private ExplosivePackets.Command use(Item item, BlockHitResult hit, BlockPos creates, boolean hidden,int[] spent) {
        int original=mc.player.getInventory().getSelectedSlot();
        int[] counts=new int[10];
        for(int i=0;i<9;i++) {
            ItemStack stack=mc.player.getInventory().getStack(i);
            counts[i]=stack.isOf(item)?packets.availableCount(i,stack):0;
        }
        int selected=ExplosiveSequence.takeSlot(original,counts,spent);
        return selected < 0 ? null : new ExplosivePackets.Command(
                Hand.MAIN_HAND, selected, hit, creates, null, hidden);
    }

    // Aiming at the nearest corner can lose the face as soon as the player moves.
    // Keep the original sample for partial blocks, obstructions and maximum reach.
    private BlockHitResult stableCrystalHit(BlockHitResult hit, CrystalAura module) {
        BlockPos block = hit.getBlockPos();
        Direction side = hit.getSide();
        Vec3d eye = mc.player.getEyePos();
        Vec3d center = Vec3d.ofCenter(block).offset(side, .5);
        double limit = square(Math.min(module.range.getValue(), mc.player.getBlockInteractionRange()));
        if (eye.squaredDistanceTo(center) > limit
                || greed.client.util.player.placement.InteractionGate.serverEye().squaredDistanceTo(center) > limit)
            return hit;
        var actual = world.raycast(new RaycastContext(eye,
                center.add(center.subtract(eye).normalize().multiply(.001)),
                RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, mc.player));
        return actual.getType() == HitResult.Type.BLOCK && actual.getBlockPos().equals(block)
                && actual.getSide() == side && !actual.isInsideBlock()
                && actual.getPos().squaredDistanceTo(center) < 1e-6
                ? new BlockHitResult(center, side, block, false) : hit;
    }

    private BlockHitResult futureHit(BlockPos block,ExplosiveModule module) {
        double reach=module.range.getValue();
        Vec3d eye=mc.player.getEyePos(); BlockHitResult best=null; double cost=Double.POSITIVE_INFINITY;
        for (Direction side : Direction.values()) {
            Vec3d point = PlacementGeometry.facePoint(new Box(block),side,eye);
            if (eye.squaredDistanceTo(point)>square(Math.min(reach,mc.player.getBlockInteractionRange()))
                    || !module.walls.getValue()&&!visible(eye,point,block)) continue;
            var hit=VoxelShapes.fullCube().raycast(eye,point.add(point.subtract(eye).normalize().multiply(.001)),block);
            if (hit!=null&&!hit.isInsideBlock()&&hit.getSide()==side&&eye.squaredDistanceTo(point)<cost) {
                best=new BlockHitResult(point,side,block,false);cost=eye.squaredDistanceTo(point);
            }
        }
        return best;
    }

    private int find(Predicate<ItemStack> predicate) {
        int current=mc.player.getInventory().getSelectedSlot();
        if (predicate.test(mc.player.getInventory().getStack(current))) return current;
        for (int i = 0; i < 9; i++)
            if (predicate.test(mc.player.getInventory().getStack(i))) return i;
        return -1;
    }

    private boolean available(Item item) {
        return find(s -> s.isOf(item)) >= 0;
    }

    private int neutralSlot() {
        int selected = mc.player.getInventory().getSelectedSlot();
        if (!mc.player.getMainHandStack().isOf(Items.GLOWSTONE)) return selected;
        return find(s -> !s.isOf(Items.GLOWSTONE));
    }

    private int crystalAttackSlot() {
        var inventory = mc.player.getInventory();
        int selected = inventory.getSelectedSlot();
        for (int offset = 0; offset < 9; offset++) {
            int slot = (selected + offset) % 9;
            ItemStack stack = inventory.getStack(slot);
            if (!stack.isOf(Items.END_CRYSTAL) || packets.availableCount(slot, stack) <= 0) continue;
            if (mc.player.hasStatusEffect(StatusEffects.WEAKNESS) && attackDamage(stack) <= 0) continue;
            return slot;
        }
        return -1;
    }

    private Vec3d crystalAim(Box box, CrystalAura module, double reach) {
        Angle angle = AngleConnection.INSTANCE.getServerAngle();
        return CrystalAimPoints.find(
                box,
                mc.player.getEyePos(),
                Vec3d.fromPolar(angle.getPitch(), angle.getYaw()),
                reach,
                point -> module.walls.getValue() || visible(point, null));
    }

    private double attackDamage(ItemStack s) {
        double damage =
                s.getOrDefault(
                                DataComponentTypes.ATTRIBUTE_MODIFIERS,
                                AttributeModifiersComponent.DEFAULT)
                        .applyOperations(EntityAttributes.ATTACK_DAMAGE, 1, EquipmentSlot.MAINHAND);
        var w = mc.player.getStatusEffect(StatusEffects.WEAKNESS);
        var b = mc.player.getStatusEffect(StatusEffects.STRENGTH);
        return damage
                - (w == null ? 0 : 4 * (w.getAmplifier() + 1))
                + (b == null ? 0 : 3 * (b.getAmplifier() + 1));
    }

    private boolean placeable(BlockPos p) {
        return world.isInBuildLimit(p)
                && world.getWorldBorder().contains(p)
                && world.getBlockState(p).isReplaceable()
                && world.getOtherEntities(null, new Box(p), e -> e.isAlive() && !e.isSpectator())
                        .isEmpty();
    }

    private BlockHitResult support(BlockPos target, ExplosiveModule module) {
        return placement.placementHit(target, module.range.getValue(), module.walls.getValue());
    }

    private BlockHitResult face(BlockPos block, ExplosiveModule module) {
        return placement.interactionHit(block, module.range.getValue(), module.walls.getValue());
    }

    private boolean visible(Vec3d p, BlockPos target) {
        return visible(mc.player.getEyePos(), p, target);
    }

    private boolean visible(Vec3d eye, Vec3d p, BlockPos target) {
        BlockHitResult hit =
                world.raycast(
                        new RaycastContext(
                                eye,
                                p,
                                RaycastContext.ShapeType.OUTLINE,
                                RaycastContext.FluidHandling.NONE,
                                mc.player));
        return hit.getType() == HitResult.Type.MISS
                || target != null && hit.getBlockPos().equals(target);
    }

    private int pingTicks() {
        var p =
                mc.getNetworkHandler() == null
                        ? null
                        : mc.getNetworkHandler().getPlayerListEntry(mc.player.getUuid());
        return p == null ? 0 : MathHelper.clamp((p.getLatency() + 49) / 50, 0, 20);
    }

    private int timeout() {
        return MathHelper.clamp(pingTicks() + 3, 4, 24);
    }

    private static double hp(PlayerEntity p) {
        return p == null ? 0 : p.getHealth() + p.getAbsorptionAmount();
    }

    private static double square(double v) {
        return v * v;
    }

    private static Vec3d closest(Box b, Vec3d p) {
        return new Vec3d(
                MathHelper.clamp(p.x, b.minX, b.maxX),
                MathHelper.clamp(p.y, b.minY, b.maxY),
                MathHelper.clamp(p.z, b.minZ, b.maxZ));
    }

    private static Vec3d inside(Box b, Vec3d p) {
        return closest(b.contract(.05), p);
    }

    private void abandonPending() {
        pending = null;
        waitingCreatedAnchor = false;
        observedSpawnId = -1;
        placementGone = anchorSeen = obsidianSeen = false;
        // Real explosion attempts retain their health-budget debit until observation/expiry.
    }

    private void confirmed() {
        if (pending == null) return;
        retries.remove(pending.retryKey());
        pending = null;
        waitingCreatedAnchor = false;
        observedSpawnId = -1;
        placementGone = anchorSeen = obsidianSeen = false;
    }

    private void blockUpdate(BlockPos pos, BlockState state) {
        if (pending != null
                && pending.block.equals(pos)
                && (pending.step.name().startsWith("ANCHOR")
                        || pending.step == Step.OBSIDIAN_PLACE)) {
            if (pending.step == Step.OBSIDIAN_PLACE) {
                if (state.isOf(Blocks.OBSIDIAN)) {
                    obsidianSeen = true;
                } else if (obsidianSeen) {
                    placementGone = true;
                }
            } else if (state.isOf(Blocks.RESPAWN_ANCHOR)) {
                anchorSeen = true;
            } else if (anchorSeen || waitingCreatedAnchor) {
                placementGone = true;
            }
        }
        BlockState previous = confirmedAnchors.get(pos);
        if (state.isOf(Blocks.RESPAWN_ANCHOR)
                && previous != null
                && !previous.isOf(Blocks.RESPAWN_ANCHOR) && !waitingCreatedAnchor)
            anchorGenerations.merge(pos.toImmutable(), 1, Integer::sum);
        if (confirmedAnchors.containsKey(pos) || pending != null && pending.block.equals(pos))
            confirmedAnchors.put(pos.toImmutable(), state);
    }

    /** Our placement path never predicts blocks locally: real world state is a valid fallback. */
    private void reconcile() {
        if (pending == null) return;
        Action action = pending;
        BlockState block = world.getBlockState(action.block);
        if (placementGone) {
            confirmed();
            return;
        }
        if (action.step == Step.ANCHOR_CHARGE && !block.isOf(Blocks.RESPAWN_ANCHOR)) {
            confirmed();
            return;
        }
        EndCrystalEntity crystal = action.crystal;
        if (action.step == Step.CRYSTAL_PLACE) {
            Vec3d source = action.pointForBlast();
            crystal =
                    world
                            .getEntitiesByClass(
                                    EndCrystalEntity.class,
                                    new Box(source, source).expand(.7),
                                    c ->
                                            c.isAlive()
                                                    && !c.isRemoved()
                                                    && c.getEntityPos().squaredDistanceTo(source)
                                                            < .3)
                            .stream()
                            .findFirst()
                            .orElse(null);
            if (crystal != null) urgentId = crystal.getId();
        }
        boolean present =
                crystal != null
                        && crystal.isAlive()
                        && !crystal.isRemoved()
                        && world.getEntityById(crystal.getId()) == crystal;
        boolean anchor = block.isOf(Blocks.RESPAWN_ANCHOR);
        var observation =
                new ExplosiveCycle.Observation(
                        present,
                        block.isOf(Blocks.OBSIDIAN),
                        anchor,
                        anchor ? block.get(RespawnAnchorBlock.CHARGES) : 0);
        if (ExplosiveCycle.confirmed(action.step, action.expectedCharge, observation)) {
            if (action.step == Step.OBSIDIAN_PLACE || action.step == Step.CRYSTAL_PLACE) {
                crystalFocus = action.block;
                crystalVictim = victim.getUuid();
                crystalNext = ExplosiveCycle.nextCrystalStep(action.step);
                crystalFocusUntil = mc.player.age + Math.max(12, timeout() * 2);
            }
            if (action.module instanceof AnchorAura) {
                blockUpdate(action.block, block);
                anchorFocus = anchor ? action.block : null;
                anchorFocusUntil = mc.player.age + Math.max(12, timeout() * 2);
            }
            confirmed();
        }
    }

    private void drain() {
        Envelope envelope;
        while ((envelope = inbox.poll()) != null) {
            if (envelope.world != world) continue;
            Packet<?> packet = envelope.packet;
            if (packet instanceof BlockUpdateS2CPacket block)
                blockUpdate(block.getPos(), block.getState());
            else if (packet instanceof ChunkDeltaUpdateS2CPacket chunk)
                chunk.visitUpdates(this::blockUpdate);
            else if (packet instanceof EntitySpawnS2CPacket spawn
                    && spawn.getEntityType() == EntityType.END_CRYSTAL
                    && pending != null
                    && pending.step == Step.CRYSTAL_PLACE
                    && new Vec3d(spawn.getX(), spawn.getY(), spawn.getZ())
                                    .squaredDistanceTo(pending.pointForBlast())
                            < .3) {
                urgentId = spawn.getEntityId();
                observedSpawnId = spawn.getEntityId();
            } else if (packet instanceof EntitiesDestroyS2CPacket removed) {
                if (observedSpawnId >= 0 && removed.getEntityIds().contains(observedSpawnId))
                    placementGone = true;
                if (removed.getEntityIds().contains(urgentId)) urgentId = -1;
            }
            // Nearby explosion sounds/particles alone do not confirm removal of this entity.
        }
        confirmedAnchors
                .entrySet()
                .removeIf(
                        entry -> mc.player.squaredDistanceTo(Vec3d.ofCenter(entry.getKey())) > 144);
    }
}
