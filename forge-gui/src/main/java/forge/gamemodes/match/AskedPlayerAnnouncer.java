package forge.gamemodes.match;

import forge.gamemodes.match.input.InputQueue;
import forge.gamemodes.net.ProtocolGuiGame;
import forge.gui.FThreads;
import forge.gui.interfaces.IGuiGame;
import forge.player.PlayerControllerHuman;
import forge.util.IHasForgeLog;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Observable;
import java.util.Observer;
import java.util.Set;

/**
 * Tells the other people's screens when a person is asked something, so that their waiting prompts can name that
 * person, whoever holds priority: a block, a choice as a spell resolves, a dialog.
 *
 * <p>A person is asked in one of three ways, and each is watched: an input opens in their input queue; their
 * remote screen is sent a question and the host waits for the reply ({@link ProtocolGuiGame}); or the host's own
 * screen shows them a dialog, which {@link #announcing} wraps. A screen the person shares with someone else (hot
 * seat) is told nothing, and with nobody else at a screen of their own nothing is set up at all.
 */
public final class AskedPlayerAnnouncer implements Observer, IHasForgeLog {

    /**
     * What a screen shows its person in a dialog while the game waits: the questions of {@link IGuiGame}, and the
     * three things it shows for them to read and dismiss, which return no answer.
     */
    static final Set<String> DIALOGS = Set.of(
            "getAbilityToPlay", "assignCombatDamage", "assignGenericAmount", "showPlanarDiceResult",
            "showConfirmDialog", "showOptionDialog", "showInputDialog", "confirm", "confirmWithCards",
            "getChoices", "getInteger", "oneOrNone", "one", "many", "order", "insertInList", "sideboard",
            "chooseSingleEntityForEffect", "chooseEntitiesForEffect", "manipulateCardList",
            "reveal", "message", "showErrorDialog");

    private final int playerId;
    private final InputQueue queue;
    private final List<IGuiGame> otherScreens;
    private boolean inputOpen;
    private int dialogsOpen;
    private boolean announced;

    private AskedPlayerAnnouncer(final int playerId, final InputQueue queue, final List<IGuiGame> otherScreens) {
        this.playerId = playerId;
        this.queue = queue;
        this.otherScreens = otherScreens;
    }

    /** Starts the announcements of one game: one announcer for each person whom another screen can be told about. */
    public static void watch(final List<PlayerControllerHuman> people) {
        // The screens as they are now: a seat's screen is replaced below, and a shared one must still be recognised
        final List<IGuiGame> screens = new ArrayList<>();
        for (final PlayerControllerHuman person : people) {
            screens.add(person.getGui());
        }
        for (int i = 0; i < people.size(); i++) {
            final PlayerControllerHuman person = people.get(i);
            final IGuiGame ownScreen = screens.get(i);
            final List<IGuiGame> otherScreens = new ArrayList<>();
            for (final IGuiGame screen : screens) {
                if (screen != null && screen != ownScreen && otherScreens.stream().noneMatch(s -> s == screen)) {
                    otherScreens.add(screen);
                }
            }
            final AskedPlayerAnnouncer announcer = otherScreens.isEmpty() ? null
                    : new AskedPlayerAnnouncer(person.getPlayer().getId(), person.getInputQueue(), otherScreens);
            if (ownScreen instanceof ProtocolGuiGame remote) {
                remote.setAskedAnnouncer(announcer); // also null: the screen object outlives a game
            } else if (announcer != null && ownScreen != null) {
                person.setGui(announcing(ownScreen, announcer));
            }
            if (announcer != null) {
                person.getInputQueue().addObserver(announcer);
            }
        }
    }

    /**
     * The host's own screen as its person's seat sees it: the same screen, except that a dialog the game waits on is
     * announced. A dialog the person opened themselves, on the GUI thread, is not: the game is not waiting for it.
     */
    private static IGuiGame announcing(final IGuiGame screen, final AskedPlayerAnnouncer announcer) {
        return (IGuiGame) Proxy.newProxyInstance(IGuiGame.class.getClassLoader(), new Class<?>[] {IGuiGame.class},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "equals" -> proxy == args[0];
                            case "hashCode" -> System.identityHashCode(proxy);
                            default -> screen.toString();
                        };
                    }
                    final boolean dialog = DIALOGS.contains(method.getName()) && !FThreads.isGuiThread();
                    if (dialog) {
                        announcer.dialog(true);
                    }
                    try {
                        return method.invoke(screen, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    } finally {
                        if (dialog) {
                            announcer.dialog(false);
                        }
                    }
                });
    }

    /** A question to this person that opens no input: a dialog on their screen. Closed as often as opened. */
    public synchronized void dialog(final boolean open) {
        dialogsOpen += open ? 1 : -1;
        settle();
    }

    /** An input opened or closed in the person's queue. */
    @Override
    public synchronized void update(final Observable inputQueue, final Object arg) {
        inputOpen = queue.getInput() != null;
        settle();
    }

    private void settle() {
        final boolean asked = inputOpen || dialogsOpen > 0;
        if (asked == announced) {
            return;
        }
        announced = asked;
        for (final IGuiGame screen : otherScreens) {
            try {
                screen.setDecidingPlayer(asked ? playerId : -1);
            } catch (final RuntimeException e) {
                netLog.warn(e, "[Waiting] a screen could not be told who is asked");
            }
        }
    }
}
