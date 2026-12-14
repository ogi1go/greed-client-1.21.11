package greed;

import greed.client.event.EventBus;
import greed.client.event.EventListener;
import greed.client.event.EventPriority;
import greed.client.module.combat.crystalmodules.utils.explosive.CrystalRules;
import greed.client.module.combat.crystalmodules.utils.explosive.CrystalHotbar;
import greed.client.module.combat.crystalmodules.utils.explosive.ExplosionRules;
import greed.client.module.combat.crystalmodules.utils.explosive.ExplosionRules.Decision;
import greed.client.module.combat.crystalmodules.utils.explosive.MotionPrediction;
import net.minecraft.util.math.Vec3d;
import greed.client.module.combat.crystalmodules.utils.explosive.ExplosiveCycle;
import greed.client.module.combat.crystalmodules.utils.explosive.ExplosiveCycle.Step;
import greed.client.setting.BooleanSetting;
import greed.client.setting.MultiChoiceSetting;
import greed.client.setting.NumberSetting;
import greed.client.setting.SingleChoiceSetting;
import greed.client.util.Animation;
import greed.client.util.Easings;
import ru.dreamix.protection.api.impl.profile.ProfileAPI;
import ru.dreamix.protection.api.impl.profile.objects.RoleObject;

/** Run with assertions enabled; covers reconstructed settings, animations and dispatch. */
public final class RecoveryChecks {
    private static final class Subscribers {
        final StringBuilder order = new StringBuilder();
        @EventPriority(10) final EventListener<String> first = event -> order.append('A');
        final EventListener<String> second = event -> order.append('B');
    }

    public static void main(String[] args) {
        assert ExplosiveCycle.nearAnchor(2, 0, 0);
        assert ExplosiveCycle.nearAnchor(-1, -1, 1);
        assert !ExplosiveCycle.nearAnchor(2, 0, 1);
        assert !ExplosiveCycle.nearAnchor(0, 2, 0);
        assert ExplosiveCycle.anchorStep(false, 0) == Step.ANCHOR_PLACE;
        assert ExplosiveCycle.anchorStep(true, 0) == Step.ANCHOR_CHARGE;
        assert ExplosiveCycle.anchorStep(true, 1) == Step.ANCHOR_BREAK;
        assert ExplosiveCycle.anchorStep(true, 4) == Step.ANCHOR_BREAK;
        assert ExplosiveCycle.rank(Step.ANCHOR_CHARGE) > ExplosiveCycle.rank(Step.ANCHOR_PLACE);
        var emptyAnchor = new ExplosiveCycle.Observation(false, false, true, 0);
        var chargedAnchor = new ExplosiveCycle.Observation(false, false, true, 1);
        assert ExplosiveCycle.confirmed(Step.ANCHOR_PLACE, 0, emptyAnchor);
        assert !ExplosiveCycle.confirmed(Step.ANCHOR_CHARGE, 1, emptyAnchor);
        assert ExplosiveCycle.confirmed(Step.ANCHOR_CHARGE, 1, chargedAnchor);
        assert !ExplosiveCycle.confirmed(Step.ANCHOR_BREAK, 0, chargedAnchor);
        assert ExplosiveCycle.confirmed(Step.ANCHOR_BREAK, 0,
                new ExplosiveCycle.Observation(false, false, false, 0));
        CrystalHotbar hotbar = new CrystalHotbar();
        hotbar.used(4, 2, 10);
        hotbar.used(2, 7, 12);
        assert hotbar.restore(7, 13, false) == -1;
        assert hotbar.restore(7, 14, true) == 4;
        assert hotbar.restore(7, 15, true) == -1;
        hotbar.used(3, 2, 20);
        assert hotbar.restore(2, 26, false) == 3;
        hotbar.used(3, 2, 30);
        assert hotbar.restore(8, 31, true) == -1;
        assert hotbar.restore(2, 32, true) == -1;
        assert hotbar.manualOverride(35);
        assert !hotbar.manualOverride(36);
        hotbar.used(4, 7, 40);
        assert hotbar.restore(7, 1, true) == -1;
        assert !hotbar.manualOverride(1);
        assert !CrystalRules.switchToCloser(4, 6, 2);
        assert !CrystalRules.switchToCloser(5, 3, 2.5);
        assert CrystalRules.switchToCloser(5, 6, 3);
        ExplosionRules budget = new ExplosionRules();
        assert budget.check(5, 3, 20, 20, 4, 6, 4, "test") == Decision.ALLOW;
        assert budget.check(2, 0, 20, 20, 4, 6, 4, "test") == Decision.TOO_LITTLE_DAMAGE;
        assert budget.check(5, 7, 20, 20, 4, 6, 4, "test") == Decision.SELF_DAMAGE;
        assert budget.check(5, 5, 20, 8, 4, 6, 4, "test") == Decision.RESERVE;
        assert budget.check(5, 5, 20, 5, 4, 6, 4, "test") == Decision.SURVIVAL;
        budget.observe(10, 1);
        budget.spend("first", 4, 1, 6);
        assert !budget.safe(8, 3, 20, 10, 4, 6, 4, "second");
        assert budget.safe(8, 3, 20, 10, 4, 6, 4, "first");
        budget.observe(10, 7);
        assert budget.safe(8, 3, 20, 10, 4, 6, 4, "second");
        var motion = new MotionPrediction();
        var target = new java.util.UUID(1, 2);
        motion.observe(target, Vec3d.ZERO, 1);
        motion.observe(target, new Vec3d(.3, .2, 0), 2);
        assert motion.velocity(target).y > .1;
        motion.observe(target, new Vec3d(30, .2, 0), 3);
        assert motion.velocity(target).lengthSquared() == 0;
        assert CrystalRules.baseHeight(63, 64);
        assert CrystalRules.baseHeight(-4, -3);
        assert !CrystalRules.baseHeight(64, 64);
        assert !CrystalRules.baseHeight(62, 64);
        assert CrystalRules.movingAway(1, 0, .3, 0, 0);
        assert CrystalRules.movingAway(0, 0, 0, .2, 0);
        assert !CrystalRules.movingAway(1, 0, -.3, 0, 0);
        assert !CrystalRules.movingAway(1, 0, 0, 0, .3);
        assert CrystalRules.preferCrystal(false, .2);
        assert CrystalRules.preferCrystal(true, 1);
        assert CrystalRules.preferCrystal(true, 2.5);
        assert !CrystalRules.preferCrystal(true, .99);
        assert !CrystalRules.preferCrystal(true, 0);
        assert !ExplosiveCycle.confirmed(Step.OBSIDIAN_PLACE, 0,
                new ExplosiveCycle.Observation(false, false, false, 0));
        assert ExplosiveCycle.nextCrystalStep(Step.OBSIDIAN_PLACE) == Step.CRYSTAL_PLACE;
        assert ExplosiveCycle.nextCrystalStep(Step.CRYSTAL_PLACE) == Step.CRYSTAL_BREAK;
        assert ExplosiveCycle.nextCrystalStep(Step.CRYSTAL_BREAK) == null;
        assert CrystalRules.protectDrop(225, "diamond", false);
        assert !CrystalRules.protectDrop(225.01, "diamond", true);
        assert !CrystalRules.protectDrop(14 * 14 + 14 * 14, "emerald", false);
        assert CrystalRules.protectDrop(1, "netherite_chestplate", false);
        assert CrystalRules.protectDrop(1, "bow", true);
        assert !CrystalRules.protectDrop(1, "dirt", false);
        assert CrystalRules.obsidianScore(10, 2, .5) > CrystalRules.obsidianScore(10, 4, 1);
        assert CrystalRules.obsidianScore(10, 4, 1) > CrystalRules.obsidianScore(4, 2, .5);

        NumberSetting number = new NumberSetting("number", "").withRange(0, 2).withStep(0.25f);
        number.setValue(0.61f);
        assert number.getValue() == 0.5f;
        number.setValue(9);
        assert number.floatValue() == 2.0f && number.doubleValue() == 2.0;

        BooleanSetting flag = new BooleanSetting("flag", "", true);
        flag.toggleValue();
        assert !flag.isChecked() && flag.getDefaultValue();

        SingleChoiceSetting choice = new SingleChoiceSetting("choice", "").withOptions("one", "two");
        choice.selectIndex(99);
        assert choice.isSelected("two");
        choice.cycle();
        assert choice.isSelected("one");

        MultiChoiceSetting choices = new MultiChoiceSetting("choices", "").withOptions("one", "two").withSelection("one").withMinimumSelection(1);
        choices.toggleOption("one");
        assert choices.isSelected("one");
        choices.toggleOption("two");
        assert choices.getSelectedCount() == 2;

        Animation animation = new Animation();
        animation.resetTo(0.25);
        assert animation.floatValue() == 0.25f;
        animation.animateTo(1, 0, Easings.LINEAR);
        animation.update();
        assert animation.isFinished() && animation.floatValue() == 1.0f;

        Subscribers subscribers = new Subscribers();
        EventBus.getInstance().subscribe(subscribers);
        EventBus.getInstance().post("check");
        assert subscribers.order.toString().equals("AB") : subscribers.order;
        EventBus.getInstance().unsubscribe(subscribers);
        EventBus.getInstance().post("check");
        assert subscribers.order.toString().equals("AB");

        ProfileAPI.create("development", 1, RoleObject.DEFAULT);
        assert ProfileAPI.get().getModel().getName().equals("development");
        System.out.println("Recovery checks passed including Crystal Aura, settings, animation, events and profile.");
    }
}
