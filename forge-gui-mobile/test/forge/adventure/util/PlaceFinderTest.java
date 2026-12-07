package forge.adventure.util;

import org.testng.annotations.Test;

import java.util.Random;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class PlaceFinderTest {
    private static final int SIZE = 100;
    private static final int TILE = 16;
    private static final int WASTE = 1;

    /** A world whose middle (tiles 30 to 69 both ways) is the waste, biome 1, inside biome 0. */
    private static int biomeAt(final int x, final int y) {
        return x >= 30 && x < 70 && y >= 30 && y < 70 ? WASTE : 0;
    }

    private static float[] findInWaste(final PlaceFinder finder, final long seed) {
        return finder.find(new Random(seed), WASTE, 0.5f, 0.5f, 0.85f, 0.85f, 0.6f, 0f, 0f);
    }

    @Test
    public void findsASpotInsideThePlacesOwnBiome() {
        for (long seed = 0; seed < 200; seed++) {
            final float[] spot = findInWaste(new PlaceFinder(SIZE, SIZE, TILE, PlaceFinderTest::biomeAt), seed);

            assertNotNull(spot, "seed " + seed);
            assertEquals(biomeAt((int) (spot[0] / TILE), (int) (spot[1] / TILE)), WASTE, "seed " + seed);
        }
    }

    @Test
    public void staysFourTilesClearOfThePlacesAlreadyThere() {
        for (long seed = 0; seed < 200; seed++) {
            final PlaceFinder finder = new PlaceFinder(SIZE, SIZE, TILE, PlaceFinderTest::biomeAt);
            for (int x = 30; x < 70; x += 6)
                for (int y = 30; y < 70; y += 6)
                    if (x != 48 || y != 48) // one gap in a field of places
                        finder.take(x * TILE, y * TILE);

            final float[] spot = findInWaste(finder, seed);

            if (spot == null)
                continue; // no free spot found in the tries it has: allowed, a taken one is not
            for (int x = 30; x < 70; x += 6)
                for (int y = 30; y < 70; y += 6)
                    if (x != 48 || y != 48)
                        assertTrue(Math.abs(spot[0] - x * TILE) > 4 * TILE || Math.abs(spot[1] - y * TILE) > 4 * TILE,
                                "seed " + seed + ": " + spot[0] + "," + spot[1] + " is within four tiles of the place at tile " + x + "," + y);
        }
    }

    @Test
    public void findsTheGapInAFieldOfPlaces() {
        int found = 0;
        for (long seed = 0; seed < 50; seed++) {
            final PlaceFinder finder = new PlaceFinder(SIZE, SIZE, TILE, PlaceFinderTest::biomeAt);
            for (int x = 30; x < 70; x += 6)
                for (int y = 30; y < 70; y += 6)
                    if (x != 48 || y != 48)
                        finder.take(x * TILE, y * TILE);
            if (findInWaste(finder, seed) != null)
                found++;
        }
        assertTrue(found > 0, "no seed of 50 found the gap");
    }

    @Test
    public void findsNothingWhenTheWorldHasNoSuchBiome() {
        final PlaceFinder finder = new PlaceFinder(SIZE, SIZE, TILE, (x, y) -> 0);

        assertNull(findInWaste(finder, 1));
    }

    @Test
    public void findsNothingWhenTheBiomeIsFull() {
        final PlaceFinder finder = new PlaceFinder(SIZE, SIZE, TILE, PlaceFinderTest::biomeAt);
        for (int x = 28; x < 72; x += 4)
            for (int y = 28; y < 72; y += 4)
                finder.take(x * TILE, y * TILE);

        assertNull(findInWaste(finder, 1));
    }

    @Test
    public void givesTheSameSpotForTheSameSeed() {
        final float[] first = findInWaste(new PlaceFinder(SIZE, SIZE, TILE, PlaceFinderTest::biomeAt), 42);
        final float[] second = findInWaste(new PlaceFinder(SIZE, SIZE, TILE, PlaceFinderTest::biomeAt), 42);

        assertEquals(second[0], first[0]);
        assertEquals(second[1], first[1]);
    }

    @Test
    public void shiftsTheSpotByThePlacesOffset() {
        // an offset of a quarter of the biome's width moves every try a quarter of 85 tiles to the right
        final PlaceFinder finder = new PlaceFinder(SIZE, SIZE, TILE, (x, y) -> WASTE);
        final float[] plain = finder.find(new Random(7), WASTE, 0.5f, 0.5f, 0.85f, 0.85f, 0.1f, 0f, 0f);
        final float[] shifted = finder.find(new Random(7), WASTE, 0.5f, 0.5f, 0.85f, 0.85f, 0.1f, 0.25f, 0f);

        assertEquals(shifted[0] - plain[0], 0.25f * 0.85f * SIZE * TILE, 0.01f);
        assertEquals(shifted[1], plain[1], 0.01f);
    }

    @Test
    public void shiftsTheSpotUpByThePlacesOffset() {
        final PlaceFinder finder = new PlaceFinder(SIZE, SIZE, TILE, (x, y) -> WASTE);
        final float[] plain = finder.find(new Random(7), WASTE, 0.5f, 0.5f, 0.85f, 0.85f, 0.1f, 0f, 0f);
        final float[] shifted = finder.find(new Random(7), WASTE, 0.5f, 0.5f, 0.85f, 0.85f, 0.1f, 0f, 0.25f);

        assertEquals(shifted[1] - plain[1], 0.25f * 0.85f * SIZE * TILE, 0.01f);
        assertEquals(shifted[0], plain[0], 0.01f);
    }

    // world data gives a biome's middle from the left and from the top, while tiles count from the bottom
    @Test
    public void measuresABiomesMiddleFromTheLeftAndFromTheTop() {
        final PlaceFinder finder = new PlaceFinder(SIZE, SIZE, TILE, (x, y) -> WASTE);
        for (long seed = 0; seed < 50; seed++) {
            // a hair of a radius: the spot is within a tile of the biome's middle, 30% from the left, 20% from the top
            final float[] spot = finder.find(new Random(seed), WASTE, 0.3f, 0.2f, 0.85f, 0.85f, 0.001f, 0f, 0f);

            assertEquals(spot[0] / TILE, 30f, 1f, "seed " + seed);
            assertEquals(spot[1] / TILE, 80f, 1f, "seed " + seed);
        }
    }
}
