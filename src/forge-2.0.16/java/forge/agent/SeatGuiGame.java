package forge.agent;

import java.util.List;

import forge.game.card.CardView;
import forge.gamemodes.net.NetworkGuiGame;

/** The calls a seat's client answers whose form differs between Forge versions, for Forge 2.0.16. */
abstract class SeatGuiGame extends NetworkGuiGame {

    /** Asks which of the manipulable cards stay on top. The rest go to the second pile. */
    abstract List<CardView> arrange(String title, Iterable<CardView> cards, Iterable<CardView> manipulable,
            boolean toTop, boolean toSecondPile, String secondPile);

    @Override
    public List<CardView> manipulateCardList(final String title, final Iterable<CardView> cards, final Iterable<CardView> manipulable,
            final boolean toTop, final boolean toBottom, final boolean toAnywhere) {
        return arrange(title, cards, manipulable, toTop, toBottom, "bottom");
    }
}
