package forge.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import forge.item.PaperCard;

/**
 * Glide: three cards lie face up, both seats choose one at the same time, and the cards taken are replaced. When
 * both choose the same card the seat with priority gets it, the other seat takes one of those left, and priority
 * passes to it. With two copies of a card on the table both seats get one.
 */
final class GlideDraft extends TableDraft {

    private static final int FACE_UP = 3;

    private final List<PaperCard> stock;
    private final List<PaperCard> table = new ArrayList<>();
    private final PaperCard[] chosen = new PaperCard[2];
    private final int rounds;
    private int round = 1;
    private int priority;
    /** The seat that lost its card to the other's priority and chooses again, or -1. */
    private int again = -1;

    GlideDraft(final List<PaperCard> cards) {
        this.stock = new ArrayList<>(cards);
        this.rounds = cards.size() / 2;
        refill();
    }

    private void refill() {
        while (table.size() < FACE_UP && !stock.isEmpty()) {
            table.add(stock.remove(0));
        }
    }

    @Override
    boolean over() {
        return table.isEmpty();
    }

    @Override
    String at(final int seat) {
        if (over() || (again >= 0 ? seat != again : chosen[seat] != null)) {
            return null;
        }
        return round + ":" + (again >= 0 ? 2 : 1);
    }

    @Override
    String progress() {
        return "Round " + round + " of " + rounds;
    }

    @Override
    String prompt(final int seat) {
        if (again >= 0) {
            return seat == again ? "Both of you chose the same card and the other seat had priority. Take one of the cards left. You have priority next round."
                    : "Both of you chose the same card and you had priority. The other seat takes one of the cards left.";
        }
        if (chosen[seat] != null) {
            return "You chose " + chosen[seat].getName() + ". The other seat is still choosing.";
        }
        return "Choose a card. The other seat chooses at the same time. " + (priority == seat ? "You have" : "The other seat has") + " priority if you choose the same one.";
    }

    @Override
    List<Map<String, Object>> zones(final int seat) {
        return List.of(zone("Table", table), faceDown("Stock", stock.size()));
    }

    @Override
    List<Map<String, Object>> moves(final int seat) {
        return List.of(select("pick", "Choose the selected card", "Table", 1, 1));
    }

    @Override
    void act(final int seat, final Move move) {
        if (!"pick".equals(move.action())) {
            throw unknown(move, moves(seat));
        }
        final PaperCard card = selected(move, 1, table, "the table").get(0);
        if (again >= 0) {
            take(seat, card);
            again = -1;
            nextRound();
            return;
        }
        chosen[seat] = card;
        if (chosen[1 - seat] == null) {
            return;
        }
        // A seat chooses by name, and two copies can be different printings.
        final String name = chosen[0].getName();
        final boolean same = name.equals(chosen[1].getName());
        final boolean clash = same && table.stream().filter(c -> c.getName().equals(name)).count() < 2;
        final int first = priority;
        take(first, chosen[first]);
        if (!clash) {
            take(1 - first, same ? named(table, List.of(name), "the table").get(0) : chosen[1 - first]);
            nextRound();
            return;
        }
        priority = 1 - first;
        if (table.size() == 1) {
            take(priority, table.get(0));
            nextRound();
        } else {
            again = priority;
        }
    }

    private void take(final int seat, final PaperCard card) {
        removeOne(table, card);
        takeSeen(seat, List.of(card));
        record("Round " + round, seat, "took " + card.getName());
    }

    private void nextRound() {
        chosen[0] = null;
        chosen[1] = null;
        round++;
        refill();
    }
}
