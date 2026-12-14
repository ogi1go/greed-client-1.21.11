package greed.client.module.combat.crystalmodules;

import greed.client.module.ModuleCategory;
import greed.client.module.ModuleInfo;
import greed.client.module.combat.crystalmodules.utils.explosive.ExplosiveModule;
import greed.client.module.combat.crystalmodules.utils.explosive.CrystalRules;
import greed.client.setting.BooleanSetting;
import greed.client.setting.NumberSetting;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;

/** Settings and loot protection for Crystal Aura. */
@ModuleInfo(
        name = "CrystalAura",
        description = "Автоматическая установка и подрыв кристаллов Энда.",
        category = ModuleCategory.COMBAT)
public final class CrystalAura extends ExplosiveModule {
    private static CrystalAura instance;

    public final NumberSetting attackRange =
            this.addSetting(
                    new NumberSetting("Дальность атаки", "Радиус удара по кристаллу")
                            .withRange(1f, 6f)
                            .setValue(4.5f));

    public final NumberSetting searchRadius =
            this.addSetting(
                    new NumberSetting("Радиус поиска", "Радиус поиска основания для кристалла")
                            .withIntegerRange(1, 5)
                            .setValue(4f));

    public final BooleanSetting placeObsidian =
            this.addSetting(
                    new BooleanSetting(
                                    "Ставить обсидиан",
                                    "Разрешить установку обсидиана под кристалл")
                            .setValue(true));

    public final BooleanSetting saveLoot = this.addSetting(
            new BooleanSetting("Сохранять лут",
                    "Выключить ауру при ценном выпавшем предмете в 15 блоках от вас")
                    .setValue(false));

    public final BooleanSetting showStatus = this.addSetting(
            new BooleanSetting("Статус ауры",
                    "Показывать действие или причину паузы над хотбаром", false));

    public boolean disableForLoot(MinecraftClient client) {
        if (!isEnabled() || !saveLoot.getValue() || client.player == null || client.world == null)
            return false;
        var player = client.player;
        var drops = client.world.getEntitiesByClass(ItemEntity.class, player.getBoundingBox().expand(CrystalRules.LOOT_RADIUS),
                drop -> drop.isAlive() && valuable(drop.getStack(), drop.squaredDistanceTo(player)));
        if (drops.isEmpty()) return false;
        ItemStack loot = drops.getFirst().getStack();
        setEnabled(false);
        player.sendMessage(Text.literal("CrystalAura выключена для сохранения лута — ").append(loot.getName()), true);
        greed.client.GreedClient.logger().info("[CrystalAura] Disabled for loot: {}", Registries.ITEM.getId(loot.getItem()));
        return true;
    }

    private static boolean valuable(ItemStack stack, double distanceSquared) {
        return !stack.isEmpty() && CrystalRules.protectDrop(distanceSquared,
                Registries.ITEM.getId(stack.getItem()).getPath(), stack.hasEnchantments());
    }

    private CrystalAura() {
        super("CrystalAura", "Автоматическая установка и подрыв кристаллов Энда.");
    }

    public static CrystalAura getInstance() {
        if (instance == null) {
            instance = new CrystalAura();
        }
        return instance;
    }
}
