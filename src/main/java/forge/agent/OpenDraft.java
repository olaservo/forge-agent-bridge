package forge.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import forge.item.PaperCard;

/**
 * Rochester and Double Rochester: one pack at a time lies face up, and the seats pick from it in a fixed order. Both
 * see the pack and every pick. The seat that picks first changes with each pack. When a pick is of all the cards
 * that are left, there is nothing to choose and the seat gets them.
 */
final class OpenDraft extends TableDraft {

    private final int packSize;
    /** The seat that takes each card of a pack: {@code A} is the one that picks first from it and {@code B} the other. */
    private final String steps;
    private final List<List<PaperCard>> packs = new ArrayList<>();
    /** The pack being drafted, from 0. */
    private int pack;

    /** @param steps a letter for each card of a pack */
    OpenDraft(final List<PaperCard> cards, final int packSize, final String steps) {
        this.packSize = packSize;
        this.steps = steps;
        for (int i = 0; i + packSize <= cards.size(); i += packSize) {
            packs.add(new ArrayList<>(cards.subList(i, i + packSize)));
        }
    }

    @Override
    boolean over() {
        return pack == packs.size();
    }

    /** How many cards have left the pack. */
    private int taken() {
        return packSize - packs.get(pack).size();
    }

    private int seat() {
        return steps.charAt(taken()) == 'A' ? pack % 2 : 1 - pack % 2;
    }

    /** How many cards the seat picks before it is the other seat's turn or the pack is empty. */
    private int due() {
        int end = taken();
        while (end < packSize && steps.charAt(end) == steps.charAt(taken())) {
            end++;
        }
        return end - taken();
    }

    @Override
    String at(final int seat) {
        return over() || seat != seat() ? null : (pack + 1) + ":" + (taken() + 1);
    }

    @Override
    String progress() {
        return "Pack " + (pack + 1) + " of " + packs.size();
    }

    @Override
    String prompt(final int seat) {
        return at(seat) == null ? "The other seat picks " + count(due()) + "." : "Pick " + count(due()) + " from the pack.";
    }

    @Override
    List<Map<String, Object>> zones(final int seat) {
        return List.of(zone("Pack", packs.get(pack)));
    }

    @Override
    List<Map<String, Object>> moves(final int seat) {
        return List.of(select("pick", "Pick " + count(due()), "Pack", due(), due()));
    }

    @Override
    void act(final int seat, final Move move) {
        if (!"pick".equals(move.action())) {
            throw unknown(move, moves(seat));
        }
        take(seat, selected(move, due(), packs.get(pack), "the pack"), "picked ");
        final List<PaperCard> left = packs.get(pack);
        if (!left.isEmpty() && due() == left.size()) {
            take(seat(), List.copyOf(left), "got the last " + count(left.size()) + ": ");
        }
        if (left.isEmpty()) {
            pack++;
        }
    }

    private void take(final int seat, final List<PaperCard> cards, final String how) {
        removeAll(packs.get(pack), cards);
        takeSeen(seat, cards);
        record("Pack " + (pack + 1), seat, how + names(cards));
    }
}
