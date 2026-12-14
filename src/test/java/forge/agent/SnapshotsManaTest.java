package forge.agent;

import static org.testng.Assert.assertEquals;

import forge.card.mana.ManaAtom;
import forge.game.player.PlayerView;
import forge.trackable.Tracker;
import forge.trackable.TrackableProperty;
import org.testng.annotations.Test;

import java.util.Map;

public class SnapshotsManaTest {

    @Test
    public void aPlayerWhosePoolHasNotArrivedHasNoMana() {
        final PlayerView p = new PlayerView(1, new Tracker());
        p.set(TrackableProperty.Mana, null);
        assertEquals(Snapshots.mana(p), Map.of());
    }

    @Test
    public void floatingManaIsListedByColour() {
        final PlayerView p = new PlayerView(1, new Tracker());
        p.set(TrackableProperty.Mana, Map.of((byte) ManaAtom.GREEN, 2));
        assertEquals(Snapshots.mana(p), Map.of("G", 2));
    }
}
