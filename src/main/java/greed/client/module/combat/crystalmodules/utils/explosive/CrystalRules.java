package greed.client.module.combat.crystalmodules.utils.explosive;

public final class CrystalRules {
    public static final int LOOT_RADIUS = 15;

    private CrystalRules() {}

    public static boolean baseHeight(int baseY, int feetY) {
        return baseY == feetY - 1;
    }

    public static boolean switchToCloser(int idleTicks, double currentDistance, double otherDistance) {
        return idleTicks >= 5 && otherDistance + 1.0 <= currentDistance;
    }

    /** Speeds in blocks per tick. Ignore small corrections and sideways movement. */
    public static boolean movingAway(double dx, double dz, double vx, double vy, double vz) {
        double distance = Math.hypot(dx, dz);
        return vy >= .12 || (distance > .001 && dx * vx + dz * vz >= .18 * distance);
    }

    /** Height breaks ties with Anchor Aura. Grounded targets still allow placement. */
    public static boolean preferCrystal(boolean onGround, double heightDifference) {
        return !onGround || heightDifference >= 1.0;
    }

    public static boolean protectDrop(double distanceSquared, String id, boolean enchanted) {
        if (distanceSquared > LOOT_RADIUS * LOOT_RADIUS) return false;
        return enchanted || id.startsWith("diamond_") || id.startsWith("netherite_")
                || id.endsWith("_shulker_box") || switch (id) {
                    case "diamond", "ancient_debris", "emerald", "emerald_block", "gold_ingot",
                            "gold_block", "raw_gold", "raw_gold_block", "iron_ingot", "iron_block",
                            "raw_iron", "raw_iron_block", "totem_of_undying", "elytra", "trident",
                            "mace", "golden_apple", "enchanted_golden_apple", "nether_star",
                            "shulker_box", "enchanted_book", "dragon_egg", "heavy_core" -> true;
                    default -> false;
                };
    }

    public static double obsidianScore(double score, double reach, double betweenHits) {
        return score / (1 + .05 * reach + .1 * betweenHits);
    }
}
