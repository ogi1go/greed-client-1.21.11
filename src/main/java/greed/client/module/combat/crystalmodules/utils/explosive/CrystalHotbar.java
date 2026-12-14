package greed.client.module.combat.crystalmodules.utils.explosive;

/** Remembers the slot before the first action, including across obsidian -> crystal. */
public final class CrystalHotbar {
    private int original = -1;
    private int selected = -1;
    private int lastAction;
    private int manualUntil = -1;

    public void used(int before, int after, int tick) {
        if (before != selected) original = before;
        selected = after;
        lastAction = tick;
    }

    public int restore(int current, int tick, boolean stopped) {
        if (tick < lastAction) clear();
        if (selected >= 0 && current != selected) {
            clear();
            manualUntil = tick + 5;
        }
        if (original < 0 || (!stopped && tick - lastAction < 6)) return -1;
        int result = original;
        clear();
        return result == current ? -1 : result;
    }

    public void clear() {
        original = selected = -1;
        lastAction = manualUntil = -1;
    }

    public boolean manualOverride(int tick) {
        return tick < manualUntil;
    }
}
