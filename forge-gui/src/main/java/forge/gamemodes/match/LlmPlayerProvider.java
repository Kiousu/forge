package forge.gamemodes.match;

import java.util.Iterator;
import java.util.ServiceLoader;

import forge.LobbyPlayer;

/**
 * Creates lobby players whose decisions a language model makes. Forge itself has no implementation; an optional
 * module (forge-llm) registers one through {@link ServiceLoader}, and the lobby offers the {@link LobbySlotType#LLM}
 * seat only when one is found.
 */
public interface LlmPlayerProvider {

    /** @return the seat's lobby player, or null if it cannot start (the provider has told the user why) */
    LobbyPlayer createPlayer(String name, int avatarIndex, int sleeveIndex);

    /** The registered provider, or null if none is on the classpath. */
    static LlmPlayerProvider find() {
        return Holder.PROVIDER;
    }

    /** True if the lobby can offer an LLM seat. */
    static boolean isAvailable() {
        return find() != null;
    }

    final class Holder {
        private static final LlmPlayerProvider PROVIDER = load();

        private Holder() {
        }

        private static LlmPlayerProvider load() {
            try {
                final Iterator<LlmPlayerProvider> it = ServiceLoader.load(LlmPlayerProvider.class).iterator();
                return it.hasNext() ? it.next() : null;
            } catch (RuntimeException | LinkageError e) {
                return null;
            }
        }
    }
}
