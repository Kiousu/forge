package forge.llm;

import forge.GuiDesktop;
import forge.gui.GuiBase;
import forge.model.FModel;

/** Loads Forge's cards and settings once for all the test classes that play with the real engine. */
final class ForgeForTests {
    private static boolean done;

    private ForgeForTests() {
    }

    static synchronized void initialize() {
        if (done) {
            return;
        }
        System.setProperty("java.awt.headless", "true");
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, null);
        done = true;
    }
}
