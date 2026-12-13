package forge.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import forge.item.PaperCard;

/**
 * Shared Sealed: both seats build from one face-up pool, which they divide by picking from it. The first seat takes
 * one card, then each takes two in turn, and the last pick is one card, so that both end with the same number.
 */
final class SharedDraft extends TableDraft {

    private static final int EACH = 45;

    private final List<PaperCard> cards;
    private int picks;

    SharedDraft(final List<PaperCard> cards) {
        this.cards = new ArrayList<>(cards);
    }

    @Override
    boolean over() {
        return picks > EACH;
    }

    /** How many cards the next pick takes. */
    private int due() {
        return picks == 0 || picks == EACH ? 1 : 2;
    }

    @Override
    String at(final int seat) {
        return over() || seat != picks % 2 ? null : (picks + 1) + ":1";
    }

    @Override
    String progress() {
        return "Pick " + (picks + 1) + " of " + (EACH + 1);
    }

    @Override
    String prompt(final int seat) {
        return at(seat) == null ? "The other seat takes " + count(due()) + "." : "Take " + count(due()) + " from the pool you share.";
    }

    @Override
    List<Map<String, Object>> zones(final int seat) {
        return List.of(zone("Shared pool", cards));
    }

    @Override
    List<Map<String, Object>> moves(final int seat) {
        return List.of(select("pick", "Take " + count(due()), "Shared pool", due(), due()));
    }

    @Override
    void act(final int seat, final Move move) {
        if (!"pick".equals(move.action())) {
            throw unknown(move, moves(seat));
        }
        final List<PaperCard> chosen = selected(move, due(), cards, "the shared pool");
        removeAll(cards, chosen);
        takeSeen(seat, chosen);
        picks++;
        record("Pick " + picks, seat, "took " + names(chosen));
    }
}
