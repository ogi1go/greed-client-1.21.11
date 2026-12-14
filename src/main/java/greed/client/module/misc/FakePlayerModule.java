package greed.client.module.misc;

import com.mojang.authlib.GameProfile;
import greed.client.event.AttackEvent;
import greed.client.event.ClientTickEvent;
import greed.client.event.EventListener;
import greed.client.event.PlayerTickEvent;
import greed.client.module.Module;
import greed.client.module.ModuleCategory;
import greed.client.module.ModuleInfo;
import greed.mixin.ClientWorldAccessor;
import net.minecraft.client.network.OtherClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.util.math.Vec3d;

import java.util.UUID;

@ModuleInfo(
   name = "FakePlayer",
   description = "Создаёт фейкового игрока для тестов: по нему можно бить.",
   category = ModuleCategory.MISC
)
public final class FakePlayerModule extends Module {
   private static FakePlayerModule instance;
   private static OtherClientPlayerEntity fakePlayer;

   private final EventListener<ClientTickEvent> clientTickListener = clientTickEvent -> {
      if (mc.world == null) {
         fakePlayer = null;
         return;
      }

      if (mc.player == null) {
         return;
      }

      if (fakePlayer == null || fakePlayer.isRemoved() || fakePlayer.getEntityWorld() != mc.world) {
         this.spawn();
      } else if (mc.world instanceof ClientWorldAccessor accessor && !accessor.greed$getPlayers().contains(fakePlayer)) {
         accessor.greed$getPlayers().add(fakePlayer);
      }
   };

   private final EventListener<PlayerTickEvent> playerTickListener = playerTickEvent -> {
      if (mc.world == null || fakePlayer == null) {
         return;
      }

      if (fakePlayer.getHealth() < fakePlayer.getMaxHealth()) {
         fakePlayer.setHealth(fakePlayer.getMaxHealth());
         fakePlayer.deathTime = 0;
      }
   };

   private final EventListener<AttackEvent> attackListener = attackEvent -> {
      if (mc.player == null || mc.world == null || fakePlayer == null) {
         return;
      }

      if (attackEvent.getTarget() != fakePlayer) {
         return;
      }

      DamageSource source = mc.world.getDamageSources().playerAttack(mc.player);
      fakePlayer.onDamaged(source);

      mc.world.playSound(
         mc.player,
         fakePlayer.getX(), fakePlayer.getY(), fakePlayer.getZ(),
         SoundEvents.ENTITY_PLAYER_ATTACK_CRIT,
         SoundCategory.PLAYERS,
         1.0F,
         1.0F
      );
   };

   private FakePlayerModule() {
   }

   public static FakePlayerModule getInstance() {
      if (instance == null) {
         instance = new FakePlayerModule();
      }

      return instance;
   }

   public static OtherClientPlayerEntity getFakePlayer() {
      return fakePlayer;
   }

   public static boolean isFakePlayer(Entity entity) {
      return entity != null && entity == fakePlayer;
   }

   @Override
   protected void onEnable() {
      this.spawn();
   }

   @Override
   protected void onDisable() {
      this.despawn();
   }

   public void spawn() {
      if (mc.player == null || mc.world == null) {
         return;
      }

      this.despawn();

      GameProfile selfProfile = mc.player.getGameProfile();
      GameProfile profile = new GameProfile(UUID.randomUUID(), selfProfile.name(), selfProfile.properties());

      fakePlayer = new OtherClientPlayerEntity(mc.world, profile);
      fakePlayer.copyFrom(mc.player);
      fakePlayer.setUuid(profile.id());
      fakePlayer.getInventory().clone(mc.player.getInventory());

      fakePlayer.refreshPositionAndAngles(
         mc.player.getX(), mc.player.getY(), mc.player.getZ(),
         mc.player.getYaw(), mc.player.getPitch()
      );
      fakePlayer.lastX = fakePlayer.getX();
      fakePlayer.lastY = fakePlayer.getY();
      fakePlayer.lastZ = fakePlayer.getZ();
      fakePlayer.lastYaw = fakePlayer.getYaw();
      fakePlayer.lastPitch = fakePlayer.getPitch();
      fakePlayer.setHeadYaw(fakePlayer.getYaw());
      fakePlayer.setBodyYaw(fakePlayer.getYaw());
      fakePlayer.setVelocity(Vec3d.ZERO);

      mc.world.addEntity(fakePlayer);

      if (mc.world instanceof ClientWorldAccessor accessor && !accessor.greed$getPlayers().contains(fakePlayer)) {
         accessor.greed$getPlayers().add(fakePlayer);
      }
   }

   public void despawn() {
      OtherClientPlayerEntity old = fakePlayer;
      fakePlayer = null;

      if (old == null) {
         return;
      }

      if (old.getEntityWorld() instanceof ClientWorld world) {
         if (world instanceof ClientWorldAccessor accessor) {
            accessor.greed$getPlayers().remove(old);
         }

         world.removeEntity(old.getId(), Entity.RemovalReason.DISCARDED);
      }
   }
}
