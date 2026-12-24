package forge.agent;

import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import org.testng.annotations.Test;

/** The copilot's options, which {@link MatchHost} reads before it loads Forge. Nothing here loads Forge either. */
public class CopilotOptionsTest {

    @Test
    public void theOptionsMakeACopilot() {
        assertNotNull(Copilot.fromArgs(new String[] {"--copilot", "Ada", "--copilot-port", "0", "--copilot-session", "target/copilot.json"}));
        assertNull(Copilot.fromArgs(new String[] {"--copilot-port", "0"}), "no copilot without --copilot");
    }

    @Test
    public void aPortThatIsNoNumberIsRefusedByItsOption() {
        final IllegalArgumentException e = expectThrows(IllegalArgumentException.class,
                () -> Copilot.fromArgs(new String[] {"--copilot", "Ada", "--copilot-port", "abc"}));
        assertTrue(e.getMessage().contains("--copilot-port") && e.getMessage().contains("abc"), e.getMessage());
    }

    @Test
    public void aPortOutOfRangeIsRefused() {
        final IllegalArgumentException e = expectThrows(IllegalArgumentException.class,
                () -> Copilot.fromArgs(new String[] {"--copilot", "Ada", "--copilot-port", "70000"}));
        assertTrue(e.getMessage().contains("--copilot-port") && e.getMessage().contains("70000"), e.getMessage());
    }

    @Test
    public void aSessionPathTheFileSystemRefusesIsRefusedByItsOption() {
        final IllegalArgumentException e = expectThrows(IllegalArgumentException.class,
                () -> Copilot.fromArgs(new String[] {"--copilot", "Ada", "--copilot-session", "copilot\0.json"}));
        assertTrue(e.getMessage().contains("--copilot-session"), e.getMessage());
    }
}
