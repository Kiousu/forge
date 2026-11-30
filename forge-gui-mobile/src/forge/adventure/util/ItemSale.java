package forge.adventure.util;

/**
 * What an item from the inventory sells for.
 */
public final class ItemSale {
    private ItemSale() {
    }

    /**
     * Mirrors the price rule for cards: the difficulty's share of the shop price, adjusted by the reputation in the
     * current town and limited to the gold the player can still carry. A cracked item is worth half.
     *
     * @param cost              shop price of the item
     * @param sellFactor        the difficulty's share of the shop price that is paid for sold goods
     * @param townPriceModifier price modifier of the current town (below 1 with a good reputation), 1 when there is none
     * @param goldRoom          gold the player can still carry
     * @return the gold paid for the item, 0 if it cannot be sold
     */
    public static int price(int cost, boolean questItem, boolean cracked, float sellFactor, float townPriceModifier, int goldRoom) {
        if (questItem || cost <= 0)
            return 0;
        int basePrice = (int) (cost * sellFactor);
        if (cracked)
            basePrice /= 2;
        return Math.max(0, Math.min((int) (basePrice * (2.0f - townPriceModifier)), goldRoom));
    }
}
