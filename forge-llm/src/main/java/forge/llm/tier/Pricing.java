package forge.llm.tier;

import java.util.Locale;

/**
 * List prices in US dollars per million tokens, used only to estimate what a game cost. They are the published
 * prices as of December 2026 and will drift: treat the result as an estimate, and check the providers' pricing
 * pages for anything that matters.
 *
 * @param input       uncached input
 * @param output      output (thinking included)
 * @param cacheRead   input read from the prompt cache
 * @param cacheWrite  input written to the prompt cache (five-minute cache, 1.25 times input)
 */
public record Pricing(double input, double output, double cacheRead, double cacheWrite) {

    /** The price of a model, or null if it is not known here. */
    public static Pricing of(String model) {
        if (model == null) {
            return null;
        }
        final String m = model.toLowerCase(Locale.ROOT);
        if (m.startsWith("claude-opus-5-5")) {
            return new Pricing(4.00, 20.00, 0.20, 5.00);
        }
        if (m.startsWith("claude-sonnet-5-5")) {
            return new Pricing(2.00, 10.00, 0.10, 2.50);
        }
        if (m.startsWith("claude-haiku-5-5")) {
            // Prompts up to 100K tokens; the cache-read price is assumed at a tenth of input.
            return new Pricing(0.10, 0.50, 0.01, 0.125);
        }
        if (m.contains("jev")) {
            // Jev is billed on input; its answers are typed picks with no text.
            return new Pricing(0.042, 0, 0, 0);
        }
        return null;
    }

    /** Dollars for these token counts. */
    public double cost(long input, long output, long cacheRead, long cacheWrite) {
        return (input * this.input + output * this.output + cacheRead * this.cacheRead + cacheWrite * this.cacheWrite) / 1_000_000d;
    }
}
