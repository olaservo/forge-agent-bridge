package forge.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.nio.file.Files;
import java.nio.file.Path;

import org.testng.annotations.Test;

/**
 * Deck text that gives Forge no name for the deck: a caller is told what the text needs. Forge makes no deck from
 * text with no [metadata] section and throws a NullPointerException on one with no name. Nothing here loads Forge's cards.
 */
public class DeckTextTest {

    @Test
    public void textWithANameIsADeck() {
        assertEquals(AgentBridge.deckOf("[metadata]\nName=Burn\n[Main]\n20 Mountain\n").getName(), "Burn");
        assertEquals(AgentBridge.deckOf("name = Burn\r\n[main]\r\n20 Mountain").getName(), "Burn", "the lines before a section are metadata");
    }

    @Test
    public void aBareCardListIsRefused() {
        refused("4 Lightning Bolt\n20 Mountain");
    }

    @Test
    public void textThatStartsWithItsCardsIsRefused() {
        refused("[Main]\n4 Lightning Bolt\n20 Mountain");
    }

    @Test
    public void metadataWithoutANameIsRefused() {
        refused("[metadata]\nDeck Type=constructed\n[Main]\n20 Mountain");
    }

    @Test
    public void blankTextIsRefused() {
        refused(" \n");
    }

    @Test
    public void aDeckFileWithoutANameIsNotReportedMissing() throws Exception {
        final Path file = Files.createTempFile("nameless", ".dck");
        try {
            for (final String text : new String[] {"[Main]\n20 Mountain\n", "[metadata]\nDeck Type=constructed\n[Main]\n20 Mountain\n"}) {
                Files.writeString(file, text);
                final IllegalArgumentException e = expectThrows(IllegalArgumentException.class, () -> AgentBridge.readDeckFile(file.toString()));
                assertTrue(e.getMessage().contains("[metadata]") && e.getMessage().contains("Name="), e.getMessage());
                assertFalse(e.getMessage().contains("no deck file"), e.getMessage());
            }
            Files.writeString(file, "[metadata]\nName=Burn\n[Main]\n20 Mountain\n");
            assertEquals(AgentBridge.readDeckFile(file.toString()).getName(), "Burn");
        } finally {
            Files.delete(file);
        }
        final IllegalArgumentException gone = expectThrows(IllegalArgumentException.class, () -> AgentBridge.readDeckFile(file.toString()));
        assertTrue(gone.getMessage().contains("no deck file at"), gone.getMessage());
    }

    private static void refused(final String text) {
        final IllegalArgumentException e = expectThrows(IllegalArgumentException.class, () -> AgentBridge.deckOf(text));
        assertTrue(e.getMessage().contains("[metadata]") && e.getMessage().contains("Name="), e.getMessage());
    }
}
