package forge.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.util.Map;

import org.testng.annotations.Test;

import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.model.FModel;

public class DesktopCopilotTest {
    @Test
    public void countsTheLiveDeckAndIncludesBothFaces() {
        RiggedMatch.initializeModel();
        final var cards = FModel.getMagicDb().getCommonCards();
        final var deck = new Deck("Unsaved");
        final var delver = cards.getCard("Delver of Secrets");
        deck.getMain().add(cards.getCard("Island"), 16);
        final var side = deck.getOrCreate(DeckSection.Sideboard);
        side.add(delver, 2);
        final var before = new DesktopCopilot();
        before.cards("sideboard", side);
        assertEquals(before.view.get("sideboard"), Map.of(delver.getName(), 2));
        assertTrue(before.text.get(delver.getName()).contains("Insectile Aberration"));
        side.remove(delver, 1);
        deck.getMain().add(delver, 1);
        final var after = new DesktopCopilot();
        after.cards("main", deck.getMain());
        after.cards("sideboard", side);
        assertEquals(after.view.get("mainCount"), 17);
        assertEquals(after.view.get("sideboardCount"), 1);
        assertEquals(before.view.get("sideboardCount"), 2);
    }
}
