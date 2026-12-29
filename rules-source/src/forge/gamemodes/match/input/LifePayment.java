package forge.gamemodes.match.input;

import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.player.Player;

/** Read the outstanding cost from Forge's prompt. Forge itself reserves and spends the life. */
public record LifePayment(int reserved, boolean symbol, boolean available) {
    public static LifePayment read(Input input) {
        if (!(input instanceof InputPayManaOfCostPayment pay)) return null;
        boolean symbol = pay.manaCost.containsPhyrexianMana()
                || pay.manaCost.getUnpaidShards(ManaCostShard.BLACK) > 0 && pay.player.hasKeyword("PayLifeInsteadOf:B");
        if (!symbol && pay.phyLifeToLose == 0) return null;
        return new LifePayment(pay.phyLifeToLose, symbol,
                symbol && pay.player.canPayLife(pay.phyLifeToLose + 2, pay.effect, pay.saPaidFor));
    }

    public static boolean hasAlternative(ManaCost cost, Player player) {
        return cost != null && (cost.hasPhyrexian()
                || cost.getShardCount(ManaCostShard.BLACK) > 0 && player.hasKeyword("PayLifeInsteadOf:B"));
    }

    /** Forge 2.0.16 caches even a failed auto-tap plan across life and pool clicks.
     * Clear it before the click so showMessage rechecks the reduced cost. */
    public static void refreshPlan(Input input) {
        if (read(input) == null) return;
        try {
            var invalidate = InputPayMana.class.getDeclaredMethod("invalidateAutoPayManaSources");
            invalidate.setAccessible(true);
            invalidate.invoke(input);
        } catch (ReflectiveOperationException e) {
            // Manual mana and life selections still work without the preview.
        }
    }
}
