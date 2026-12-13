package forge.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import forge.item.PaperCard;

/**
 * Twisted: the seats take turns at one stack. A turn gives one card. The seat sees the top card and takes it, or
 * puts it on the discard once and takes the one after it. Once in a turn, before it takes, a seat can buy a card
 * of the discard for three of its pool. The last card of the stack cannot be skipped.
 */
final class StackDraft extends TableDraft {

    private static final int PRICE = 3;

    private final Deque<PaperCard> stack;
    private final List<PaperCard> discard = new ArrayList<>();
    private int turn = 1;
    private int step = 1;
    private boolean skipped;
    private boolean bought;

    StackDraft(final List<PaperCard> cards) {
        this.stack = new ArrayDeque<>(cards);
    }

    @Override
    boolean over() {
        return stack.isEmpty();
    }

    @Override
    String at(final int seat) {
        return over() || seat != (turn - 1) % 2 ? null : turn + ":" + step;
    }

    @Override
    String progress() {
        return "Turn " + turn + ", " + count(stack.size()) + " in the stack";
    }

    @Override
    String prompt(final int seat) {
        if (at(seat) == null) {
            return "The other seat is at the stack.";
        }
        return skipped ? "You skipped a card this turn, so you take this one." : "Take the top card, or skip it and take the next one.";
    }

    @Override
    List<Map<String, Object>> zones(final int seat) {
        final boolean mine = at(seat) != null;
        final List<Map<String, Object>> out = new ArrayList<>();
        if (mine) {
            out.add(zone("Top card", List.of(stack.peek())));
        }
        out.add(faceDown("Stack", stack.size() - (mine ? 1 : 0)));
        out.add(zone("Discard", discard));
        return out;
    }

    @Override
    List<Map<String, Object>> moves(final int seat) {
        final List<Map<String, Object>> out = new ArrayList<>();
        out.add(move("take", "Take " + stack.peek().getName()));
        if (!skipped && stack.size() >= 2) {
            out.add(move("skip", "Put " + stack.peek().getName() + " on the discard and take the next card"));
        }
        if (!bought && !discard.isEmpty() && pool(seat).size() >= PRICE) {
            final Map<String, Object> buy = select("buy", "Buy the selected card of the discard for " + PRICE + " cards of your pool. You still take a card from the stack", "Discard", 1, 1);
            buy.put("give", PRICE);
            out.add(buy);
        }
        return out;
    }

    @Override
    void act(final int seat, final Move move) {
        if (moves(seat).stream().noneMatch(m -> m.get("action").equals(move.action()))) {
            throw unknown(move, moves(seat));
        }
        final String round = "Turn " + turn;
        switch (move.action()) {
            case "take" -> {
                final List<PaperCard> top = List.of(stack.pop());
                takeUnseen(seat, top);
                record(round, seat, "took " + names(top), "took the top card of the stack");
                turn++;
                step = 1;
                skipped = false;
                bought = false;
            }
            case "skip" -> {
                final PaperCard top = stack.pop();
                discard.add(top);
                record(round, seat, "skipped " + top.getName());
                skipped = true;
                step++;
            }
            default -> {
                final List<PaperCard> card = selected(move, 1, discard, "the discard");
                if (move.give().size() != PRICE) {
                    throw new IllegalArgumentException("'buy' takes " + PRICE + " cards of your pool in `give`, got " + move.give().size());
                }
                final List<PaperCard> given = giveUp(seat, move.give());
                removeAll(discard, card);
                discard.addAll(given);
                takeSeen(seat, card);
                record(round, seat, "bought " + names(card) + " for " + names(given));
                bought = true;
                step++;
            }
        }
    }
}
