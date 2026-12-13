package forge.agent;

import java.util.List;
import java.util.function.Supplier;

import forge.game.card.CardView;
import forge.gamemodes.net.server.RemoteClient;
import forge.gamemodes.net.server.RemoteClientGuiGame;

/** The calls a host sends a seat whose form differs between Forge versions, for Forge 2.0.16. */
abstract class HostGuiGame extends RemoteClientGuiGame {

    HostGuiGame(final RemoteClient client) {
        super(client);
    }

    /** Runs the call, which asks the seat to arrange cards. */
    abstract List<CardView> arrange(String title, Iterable<CardView> manipulable, Supplier<List<CardView>> call);

    @Override
    public List<CardView> manipulateCardList(final String title, final Iterable<CardView> cards, final Iterable<CardView> manipulable,
            final boolean toTop, final boolean toBottom, final boolean toAnywhere) {
        return arrange(title, manipulable, () -> super.manipulateCardList(title, cards, manipulable, toTop, toBottom, toAnywhere));
    }
}
