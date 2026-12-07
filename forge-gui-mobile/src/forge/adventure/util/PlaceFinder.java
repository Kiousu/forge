package forge.adventure.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Finds a free spot for a place the way world generation does: a random point around the middle of the place's
 * biome, on a tile of that biome, clear of the places already there.
 */
public final class PlaceFinder {
    /** Which biome a tile of the world belongs to. */
    public interface BiomeLookup {
        int biomeAt(int tileX, int tileY);
    }

    private static final int TRIES = 500;
    /** Nothing is placed within this many tiles, each way, of a place that is already there. */
    private static final int CLEARANCE = 4;

    private final int width;
    private final int height;
    private final int tileSize;
    private final BiomeLookup biomes;
    private final List<float[]> taken = new ArrayList<>();

    /** @param width  the world's width in tiles
     *  @param height the world's height in tiles */
    public PlaceFinder(final int width, final int height, final int tileSize, final BiomeLookup biomes) {
        this.width = width;
        this.height = height;
        this.tileSize = tileSize;
        this.biomes = biomes;
    }

    /** A place stands at this world position. */
    public void take(final float x, final float y) {
        taken.add(new float[]{x, y});
    }

    /**
     * @param biome        the biome the place belongs in, as {@link BiomeLookup} numbers it
     * @param biomeStartX  the biome's middle, as a share of the world's width (and so on for the three after it)
     * @param radiusFactor how far from the biome's middle the place may be
     * @param offsetX      the place's shift from the biome's middle, as a share of the biome's width
     * @return a world position {x, y}, or null when no free spot turned up
     */
    public float[] find(final Random random, final int biome, final float biomeStartX, final float biomeStartY,
                        final float biomeWidth, final float biomeHeight, final float radiusFactor,
                        final float offsetX, final float offsetY) {
        for (int counter = 0; counter < TRIES; counter++) {
            final float radius = (float) Math.sqrt(random.nextDouble() / 2 * radiusFactor);
            final float theta = (float) (random.nextDouble() * 2 * Math.PI);
            float x = (float) (radius * Math.cos(theta));
            x *= biomeWidth * width / 2;
            x += biomeStartX * width;
            float y = (float) (radius * Math.sin(theta));
            y *= biomeHeight * height / 2;
            y += height - biomeStartY * height;
            y += offsetY * (biomeHeight * height);
            x += offsetX * (biomeWidth * width);

            if ((int) x < 0 || (int) y <= 0 || (int) y >= height || (int) x >= width
                    || biomes.biomeAt((int) x, (int) y) != biome)
                continue;

            x *= tileSize;
            y *= tileSize;
            if (isFree(x, y))
                return new float[]{x, y};
        }
        return null;
    }

    private boolean isFree(final float x, final float y) {
        final float clearance = CLEARANCE * tileSize;
        for (final float[] place : taken)
            if (Math.abs(x - place[0]) <= clearance && Math.abs(y - place[1]) <= clearance)
                return false;
        return true;
    }
}
