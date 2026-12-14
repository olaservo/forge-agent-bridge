package forge.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import forge.item.PaperCard;

/**
 * Winchester: four piles lie face up and a seat takes any one of them. Then every pile gets a card from the stock,
 * the one that was taken as well. When the stock has run out the seats take the piles that are left.
 */
final class OpenPileDraft extends TableDraft {

    private static final int PILES = 4;

    private final Deque<PaperCard> stock;
    private final List<List<PaperCard>> piles = new ArrayList<>();
    private int turn = 1;

    OpenPileDraft(final List<PaperCard> cards) {
        this.stock = new ArrayDeque<>(cards);
        for (int i = 0; i < PILES; i++) {
            piles.add(new ArrayList<>());
        }
        deal();
    }

    private void deal() {
        for (final List<PaperCard> pile : piles) {
            if (!stock.isEmpty()) {
                pile.add(stock.pop());
            }
        }
    }

    @Override
    boolean over() {
        return piles.stream().allMatch(List::isEmpty);
    }

    @Override
    String at(final int seat) {
        return over() || seat != (turn - 1) % 2 ? null : turn + ":1";
    }

    @Override
    String progress() {
        return "Turn " + turn + ", " + count(stock.size()) + " in the stock";
    }

    @Override
    String prompt(final int seat) {
        return at(seat) == null ? "The other seat takes a pile." : "Take a pile.";
    }

    @Override
    List<Map<String, Object>> zones(final int seat) {
        final List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < PILES; i++) {
            out.add(zone("Pile " + (i + 1), piles.get(i)));
        }
        out.add(faceDown("Stock", stock.size()));
        return out;
    }

    @Override
    List<Map<String, Object>> moves(final int seat) {
        final List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < PILES; i++) {
            if (!piles.get(i).isEmpty()) {
                out.add(move("pile " + (i + 1), "Take " + names(piles.get(i))));
            }
        }
        return out;
    }

    @Override
    void act(final int seat, final Move move) {
        for (int i = 0; i < PILES; i++) {
            final List<PaperCard> pile = piles.get(i);
            if (!pile.isEmpty() && move.action().equals("pile " + (i + 1))) {
                takeSeen(seat, pile);
                record("Turn " + turn, seat, "took pile " + (i + 1) + ": " + names(pile));
                pile.clear();
                deal();
                turn++;
                return;
            }
        }
        throw unknown(move, moves(seat));
    }
}
