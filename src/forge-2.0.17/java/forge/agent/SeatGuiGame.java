package forge.agent;

import java.util.List;
import java.util.Locale;

import forge.game.card.CardView;
import forge.game.zone.ZoneType;
import forge.gamemodes.net.NetworkGuiGame;

/** The calls a seat's client answers whose form differs between Forge versions, for Forge 2.0.17. */
abstract class SeatGuiGame extends NetworkGuiGame {

    /** Asks which of the manipulable cards stay on top. The rest go to the second pile. */
    abstract List<CardView> arrange(String title, Iterable<CardView> cards, Iterable<CardView> manipulable,
            boolean toTop, boolean toSecondPile, String secondPile);

    @Override
    public List<CardView> manipulateCardList(final String title, final Iterable<CardView> cards, final Iterable<CardView> manipulable,
            final ZoneType secondPile) {
        return arrange(title, cards, manipulable, true, true, secondPile == ZoneType.Library ? "bottom" : secondPile.name().toLowerCase(Locale.ROOT));
    }
}
