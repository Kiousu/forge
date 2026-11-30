package forge.adventure.util;

import org.testng.Assert;
import org.testng.annotations.Test;

public class ItemSaleTest {
    private static final int NO_LIMIT = Integer.MAX_VALUE;

    @Test
    public void itemSellsForTheDifficultyShareOfItsShopPrice() {
        Assert.assertEquals(ItemSale.price(1000, false, false, 0.5f, 1f, NO_LIMIT), 500);
        Assert.assertEquals(ItemSale.price(2500, false, false, 0.25f, 1f, NO_LIMIT), 625);
        Assert.assertEquals(ItemSale.price(25000, false, false, 0.05f, 1f, NO_LIMIT), 1250);
    }

    @Test
    public void questItemsAndWorthlessItemsCannotBeSold() {
        Assert.assertEquals(ItemSale.price(5000, true, false, 0.5f, 1f, NO_LIMIT), 0);
        Assert.assertEquals(ItemSale.price(0, false, false, 0.5f, 1f, NO_LIMIT), 0);
        Assert.assertEquals(ItemSale.price(-100, false, false, 0.5f, 1f, NO_LIMIT), 0);
    }

    @Test
    public void crackedItemIsWorthHalf() {
        Assert.assertEquals(ItemSale.price(1000, false, true, 0.5f, 1f, NO_LIMIT), 250);
    }

    @Test
    public void townReputationMovesThePriceTheSameWayAsForCards() {
        // best reputation: shops charge 90%, and pay 110%
        Assert.assertEquals(ItemSale.price(1000, false, false, 0.5f, 0.9f, NO_LIMIT), 550);
        // worst reputation: shops charge 110%, and pay 90%
        Assert.assertEquals(ItemSale.price(1000, false, false, 0.5f, 1.1f, NO_LIMIT), 450);
    }

    @Test
    public void sellingNeverPaysMoreThanBuyingCosts() {
        // most generous case: easiest difficulty (60%) with the best reputation (shop price 90%)
        int shopPrice = (int) (10000 * 0.9f);
        Assert.assertTrue(ItemSale.price(10000, false, false, 0.6f, 0.9f, NO_LIMIT) < shopPrice);
    }

    @Test
    public void priceIsLimitedToTheGoldThePlayerCanStillCarry() {
        Assert.assertEquals(ItemSale.price(1000, false, false, 0.5f, 1f, 120), 120);
        Assert.assertEquals(ItemSale.price(1000, false, false, 0.5f, 1f, 0), 0);
    }
}
