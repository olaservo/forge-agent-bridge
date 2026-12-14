package forge.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import forge.item.PaperCard;

/** Solomon: one seat splits eight cards into two piles, the other takes the pile it wants and the first gets the rest. */
final class SplitDraft extends TableDraft {

    private static final int CARDS = 8;

    private final List<PaperCard> cards;
    private final int rounds;
    private int round;
    /** The two piles once they are made, else null. A pile can be empty. */
    private List<List<PaperCard>> piles;

    SplitDraft(final List<PaperCard> cards) {
        this.cards = cards;
        this.rounds = cards.size() / CARDS;
    }

    private List<PaperCard> table() {
        return cards.subList(round * CARDS, (round + 1) * CARDS);
    }

    @Override
    boolean over() {
        return round == rounds;
    }

    @Override
    String at(final int seat) {
        final int turn = (round + (piles == null ? 0 : 1)) % 2;
        return over() || seat != turn ? null : (round + 1) + ":" + (piles == null ? 1 : 2);
    }

    @Override
    String progress() {
        return "Round " + (round + 1) + " of " + rounds;
    }

    @Override
    String prompt(final int seat) {
        if (piles == null) {
            return at(seat) == null ? "The other seat splits the eight cards into two piles. You then take the pile you want."
                    : "Split the eight cards into two piles. Select the cards of pile 1, and the rest are pile 2. The other seat takes the pile it wants and you get the other.";
        }
        return at(seat) == null ? "The other seat takes one of the piles. You get the other." : "Take pile 1 or pile 2. The other seat gets the other one.";
    }

    @Override
    List<Map<String, Object>> zones(final int seat) {
        return piles == null ? List.of(zone("Table", table())) : List.of(zone("Pile 1", piles.get(0)), zone("Pile 2", piles.get(1)));
    }

    @Override
    List<Map<String, Object>> moves(final int seat) {
        if (piles == null) {
            return List.of(select("split", "Make pile 1 of the selected cards and pile 2 of the others", "Table", 0, CARDS));
        }
        return List.of(move("pile 1", "Take " + names(piles.get(0))), move("pile 2", "Take " + names(piles.get(1))));
    }

    @Override
    void act(final int seat, final Move move) {
        if (moves(seat).stream().noneMatch(m -> m.get("action").equals(move.action()))) {
            throw unknown(move, moves(seat));
        }
        final String name = "Round " + (round + 1);
        if (piles == null) {
            final List<PaperCard> first = named(table(), move.cards(), "the eight cards");
            final List<PaperCard> rest = new ArrayList<>(table());
            removeAll(rest, first);
            piles = List.of(first, rest);
            record(name, seat, "split: " + names(first) + " / " + names(rest));
            return;
        }
        final int chosen = move.action().endsWith("1") ? 0 : 1;
        takeSeen(seat, piles.get(chosen));
        takeSeen(1 - seat, piles.get(1 - chosen));
        record(name, seat, "took " + move.action() + ": " + names(piles.get(chosen)));
        record(name, 1 - seat, "got the other pile: " + names(piles.get(1 - chosen)));
        piles = null;
        round++;
    }
}
