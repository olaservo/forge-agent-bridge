package forge.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.testng.annotations.Test;

/** The command line of {@link MatchHost}, which it reads before it loads Forge. Nothing here loads Forge either. */
public class HostOptionsTest {

    private static final List<String> NUMBERS = List.of("--port", "--seats", "--games", "--ai", "--tables", "--pod", "--timer", "--grace", "--copilot-port");

    @Test
    public void theOptionsAreRead() {
        final HostOptions plain = HostOptions.parse(new String[0]);
        assertEquals(plain.port(), 36743);
        assertEquals(plain.seats(), 2);
        assertEquals(plain.games(), 1);
        assertEquals(plain.ai(), 0);
        assertEquals(plain.tables(), 0);
        assertFalse(plain.limited() || plain.exitWithParent());
        assertNull(plain.event());
        assertNull(plain.copilot());
        assertNull(plain.helper());
        assertNotNull(HostOptions.parse(new String[] {"--helper-session", "helper.json"}).helper());
        final HostOptions given = HostOptions.parse(new String[] {"--port", "36800", "--seats", "4", "--games", "3", "--ai", "2",
                "--ai-deck", "one.dck", "--ai-deck", "two.dck", "--copilot", "Ada", "--exit-with-parent"});
        assertEquals(given.port(), 36800);
        assertEquals(given.seats(), 4);
        assertEquals(given.games(), 3);
        assertEquals(given.ai(), 2);
        assertEquals(given.aiDecks(), List.of("one.dck", "two.dck"));
        assertNotNull(given.copilot());
        assertTrue(given.exitWithParent());
        final HostOptions event = HostOptions.parse(new String[] {"--seats", "4", "--draft", "--set", "M11", "--tables", "2"});
        assertTrue(event.event().isDraft());
        assertEquals(event.tables(), 2);
        final HostOptions table = HostOptions.parse(new String[] {"--event-id", "5a04f4f3"});
        assertEquals(table.eventId(), "5a04f4f3");
        assertTrue(table.limited(), "a lobby for an event's decks is a Limited one");
        assertEquals(HostOptions.parse(new String[] {"--seats", "4", "--seats", "3"}).seats(), 3, "an option given twice counts as given last");
    }

    @Test
    public void anUnknownOptionIsRefused() {
        for (final String[] bad : List.of(
                new String[] {"--seat", "4"},
                new String[] {"--verbose", "--port", "36743"},
                new String[] {"seats", "4"},
                new String[] {"--block", "Magic 2011", "--draft", "--set", "M11"})) {
            final String message = refused(bad);
            assertTrue(message.startsWith(bad[0] + " is not an option. The options are: "), message);
            assertTrue(message.contains("--seats") && message.contains("--copilot-session") && message.contains("--exit-with-parent"), message);
        }
        assertTrue(refused("--port", "36743", "--seats", "2", "--Limited").startsWith("--Limited is not an option."), "after options the host has");
    }

    @Test
    public void aNumberThatIsNoneIsRefusedByItsOption() {
        for (final String option : NUMBERS) {
            for (final String text : List.of("x", "", "1.5", "2 ", "99999999999")) {
                assertEquals(refused("--draft", "--set", "M11", option, text), option + " takes a whole number, got " + text);
            }
        }
    }

    @Test
    public void anOptionWithoutItsValueIsRefused() {
        final List<String> withValue = new ArrayList<>(NUMBERS);
        withValue.addAll(List.of("--ai-deck", "--event-id", "--set", "--cube", "--pool", "--choose", "--rules", "--copilot", "--copilot-session"));
        for (final String option : withValue) {
            assertEquals(refused("--seats", "2", option), option + " takes a value");
        }
        final String variant = refused("--draft", "--cube", "Best of Innistrad", "--variant");
        assertTrue(variant.startsWith("--variant takes a name: ") && variant.contains("glimpse"), variant);
    }

    @Test
    public void optionsTheHostCannotRunAreRefused() {
        assertEquals(refused("--seats", "9"), "--seats takes 2 to 8, got 9");
        assertEquals(refused("--seats", "1"), "--seats takes 2 to 8, got 1");
        assertEquals(refused("--games", "2"), "--games takes 1, 3 or 5, got 2");
        assertEquals(refused("--ai", "2"), "--ai takes 0 to 1 with 2 seats, so that one seat is left for a player, got 2");
        assertTrue(refused("--ai", "1", "--limited").startsWith("--ai is not available with --limited"));
        assertEquals(refused("--ai", "1", "--ai-deck", "one.dck", "--ai-deck", "two.dck"), "--ai-deck was given 2 times for 1 AI seats");
        assertEquals(refused("--tables", "5", "--draft", "--set", "M11"), "--tables takes 0 to 4, got 5");
        assertEquals(refused("--tables", "1"), "--tables goes with --draft or --sealed");
        assertTrue(refused("--event-id", "5a04f4f3", "--draft", "--set", "M11").startsWith("--event-id is for a lobby that plays the decks of an event held elsewhere"));
        assertEquals(refused("--seats", "4", "--draft", "--set", "M11", "--pod", "2"), "--pod 2 is smaller than the 4 seats");
        assertEquals(refused("--draft", "--set", "M11", "--timer", "-1"), "--timer and --grace take 0 or more seconds");
        assertEquals(refused("--copilot-port", "-1"), "--copilot-port takes a port number, 0 for any free one, got -1");
    }

    /** The message of the IllegalArgumentException that this command line is refused with. */
    private static String refused(final String... args) {
        return expectThrows(IllegalArgumentException.class, () -> HostOptions.parse(args)).getMessage();
    }

    /** The host itself, in a process of its own: it exits before it loads Forge. */
    @Test(timeOut = 120_000)
    public void theHostExitsWithCode2AndALineThatSaysWhy() throws Exception {
        assertEquals(hostRefuses("--seat", "4"), "[match-host] --seat is not an option. The options are: ", "--seat 4");
        for (final String option : NUMBERS) {
            assertEquals(hostRefuses(option, "x"), "[match-host] " + option + " takes a whole number, got x", option + " x");
        }
    }

    /** Runs the host with those options and returns the line it wrote before it exited with code 2, up to the list of options. */
    private static String hostRefuses(final String... options) throws Exception {
        final List<String> command = new ArrayList<>(List.of(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
                "-cp", System.getProperty("java.class.path"), MatchHost.class.getName()));
        command.addAll(List.of(options));
        final Process host = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            assertTrue(host.waitFor(30, TimeUnit.SECONDS), "the host exited: " + String.join(" ", options));
            final String out = new String(host.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            assertEquals(host.exitValue(), 2, out);
            final int list = out.indexOf("The options are: ");
            return list < 0 ? out : out.substring(0, list + "The options are: ".length());
        } finally {
            host.destroyForcibly();
        }
    }
}
