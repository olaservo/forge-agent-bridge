package forge.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import forge.item.PaperCard;

/**
 * Winston, and Winchester, which is the same with the piles face up. A seat goes through three piles in order and
 * takes one or passes it, which adds a card to it. Passing the last gives the seat the top card of the stock.
 *
 * <p>When the stock runs out, piles that are taken stay empty and are gone past, and the draft ends with the last
 * pile. So that a turn always gives a card, the last pile that is left cannot be passed unless the stock has a card
 * for the pile and one for the seat.
 */
final class PileDraft extends TableDraft {

    private static final int PILES = 3;

    private final boolean faceUp;
    private final Deque<PaperCard> stock;
    private final List<List<PaperCard>> piles = new ArrayList<>();
    private int turn = 1;
    /** The pile the seat is at. */
    private int pile;

    PileDraft(final List<PaperCard> cards, final boolean faceUp) {
        this.faceUp = faceUp;
        this.stock = new ArrayDeque<>(cards);
        for (int i = 0; i < PILES; i++) {
            piles.add(new ArrayList<>(List.of(stock.pop())));
        }
    }

    @Override
    boolean over() {
        return stock.isEmpty() && piles.stream().allMatch(List::isEmpty);
    }

    private int seat() {
        return (turn - 1) % 2;
    }

    @Override
    String at(final int seat) {
        return over() || seat != seat() ? null : turn + ":" + (pile + 1);
    }

    @Override
    String progress() {
        return "Turn " + turn + ", " + count(stock.size()) + " in the stock";
    }

    @Override
    String prompt(final int seat) {
        return at(seat) == null ? "The other seat is at the piles." : "You are at pile " + (pile + 1) + ". Take it or pass it.";
    }

    @Override
    List<Map<String, Object>> zones(final int seat) {
        final List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < PILES; i++) {
            final boolean seen = faceUp || (at(seat) != null && i == pile);
            out.add(seen ? zone("Pile " + (i + 1), piles.get(i)) : faceDown("Pile " + (i + 1), piles.get(i).size()));
        }
        out.add(faceDown("Stock", stock.size()));
        return out;
    }

    /** The next pile with a card in it after the one given, or {@link #PILES}. */
    private int after(final int from) {
        int next = from + 1;
        while (next < PILES && piles.get(next).isEmpty()) {
            next++;
        }
        return next;
    }

    @Override
    List<Map<String, Object>> moves(final int seat) {
        final List<Map<String, Object>> out = new ArrayList<>();
        out.add(move("take", "Take pile " + (pile + 1) + ": " + names(piles.get(pile))));
        final int next = after(pile);
        final String adds = stock.isEmpty() ? "Leave pile " + (pile + 1) : "Add a card from the stock to pile " + (pile + 1);
        if (next < PILES) {
            out.add(move("pass", adds + " and go to pile " + (next + 1)));
        } else if (stock.size() >= 2) {
            out.add(move("pass", adds + " and take the next card of the stock unseen"));
        }
        return out;
    }

    @Override
    void act(final int seat, final Move move) {
        if (moves(seat).stream().noneMatch(m -> m.get("action").equals(move.action()))) {
            throw unknown(move, moves(seat));
        }
        final String round = "Turn " + turn;
        final List<PaperCard> here = piles.get(pile);
        final int size = here.size();
        if ("take".equals(move.action())) {
            final String own = "took pile " + (pile + 1) + ": " + names(here);
            if (faceUp) {
                takeSeen(seat, here);
                record(round, seat, own);
            } else {
                takeUnseen(seat, here);
                record(round, seat, own, "took pile " + (pile + 1) + ", " + count(size));
            }
            here.clear();
            if (!stock.isEmpty()) {
                here.add(stock.pop());
            }
            nextTurn();
            return;
        }
        record(round, seat, "passed pile " + (pile + 1) + ", " + count(size));
        if (!stock.isEmpty()) {
            here.add(stock.pop());
        }
        pile = after(pile);
        if (pile == PILES) {
            final List<PaperCard> top = List.of(stock.pop());
            takeUnseen(seat, top);
            record(round, seat, "took the top card of the stock: " + names(top), "took the top card of the stock");
            nextTurn();
        }
    }

    private void nextTurn() {
        turn++;
        pile = after(-1);
    }
}
