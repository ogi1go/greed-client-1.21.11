package greed.mixin;

import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.network.PendingUpdateManager;
import net.minecraft.client.world.ClientWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(ClientWorld.class)
public interface ClientWorldAccessor {
    @Accessor("pendingUpdateManager")
    PendingUpdateManager greed$getPendingUpdateManager();

    @Accessor("players")
    List<AbstractClientPlayerEntity> greed$getPlayers();
}