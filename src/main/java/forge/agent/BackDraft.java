package forge.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import forge.item.PaperCard;

/**
 * Backdraft: each seat sorts its 45 cards into three packs of 15, at the same time and unseen by the other. The
 * packs are then drafted face up, one of each builder in turn. The seat that did not build a pack picks first from
 * it, one card, and after that the seats pick two each in turn, so that the first picker gets seven of the fifteen.
 */
final class BackDraft extends TableDraft {

    private static final int PACK = 15;
    private static final int PACKS = 3;

    /** The cards each seat has not put in a pack yet. */
    private final List<List<PaperCard>> hands = new ArrayList<>();
    /** The packs each seat has built. */
    private final List<List<List<PaperCard>>> built = List.of(new ArrayList<>(), new ArrayList<>());
    /** The pack being drafted, from 0, and how many picks have been made from it. */
    private int pack;
    private int picks;

    BackDraft(final List<PaperCard> cards) {
        final int each = PACK * PACKS;
        hands.add(new ArrayList<>(cards.subList(0, each)));
        hands.add(new ArrayList<>(cards.subList(each, 2 * each)));
    }

    private boolean building() {
        return built.get(0).size() < PACKS || built.get(1).size() < PACKS;
    }

    private int builder() {
        return pack % 2;
    }

    private List<PaperCard> cards() {
        return built.get(builder()).get(pack / 2);
    }

    /** How many cards the next pick takes. */
    private int due() {
        return picks == 0 ? 1 : 2;
    }

    @Override
    boolean over() {
        return pack == 2 * PACKS;
    }

    @Override
    String at(final int seat) {
        if (over()) {
            return null;
        }
        if (building()) {
            final int done = built.get(seat).size();
            return done == PACKS ? null : "0:" + (done + 1);
        }
        final int turn = (1 - builder() + picks) % 2;
        return seat == turn ? (pack + 1) + ":" + (picks + 1) : null;
    }

    @Override
    String progress() {
        return building() ? "Building the packs" : "Pack " + (pack + 1) + " of " + 2 * PACKS;
    }

    @Override
    String prompt(final int seat) {
        if (building()) {
            return at(seat) == null ? "The other seat is still building its packs."
                    : "Build pack " + (built.get(seat).size() + 1) + " of 3: select " + PACK + " of your cards. The other seat picks first from each of your packs. "
                            + (built.get(seat).size() == 1 ? "The 15 cards left are pack 3." : "");
        }
        if (at(seat) == null) {
            return "The other seat picks " + count(due()) + ".";
        }
        return "Pick " + count(due()) + " from the pack " + (builder() == seat ? "you" : "the other seat") + " built.";
    }

    @Override
    List<Map<String, Object>> zones(final int seat) {
        if (!building()) {
            return List.of(zone("Pack", cards()));
        }
        final List<Map<String, Object>> out = new ArrayList<>();
        if (!hands.get(seat).isEmpty()) {
            out.add(zone("Your cards", hands.get(seat)));
        }
        for (int i = 0; i < built.get(seat).size(); i++) {
            out.add(zone("Your pack " + (i + 1), built.get(seat).get(i)));
        }
        return out;
    }

    @Override
    List<Map<String, Object>> moves(final int seat) {
        if (building()) {
            return List.of(select("pack", "Build pack " + (built.get(seat).size() + 1) + " from the selected cards", "Your cards", PACK, PACK));
        }
        return List.of(select("pick", "Pick " + count(due()), "Pack", due(), due()));
    }

    @Override
    void act(final int seat, final Move move) {
        if (moves(seat).stream().noneMatch(m -> m.get("action").equals(move.action()))) {
            throw unknown(move, moves(seat));
        }
        if (building()) {
            final List<PaperCard> hand = hands.get(seat);
            final List<PaperCard> chosen = selected(move, PACK, hand, "your cards");
            removeAll(hand, chosen);
            built.get(seat).add(new ArrayList<>(chosen));
            if (built.get(seat).size() == PACKS - 1) {
                built.get(seat).add(new ArrayList<>(hand));
                hand.clear();
                record("Building", seat, "built three packs");
            }
            return;
        }
        final List<PaperCard> chosen = selected(move, due(), cards(), "the pack");
        removeAll(cards(), chosen);
        takeSeen(seat, chosen);
        record("Pack " + (pack + 1), seat, "picked " + names(chosen));
        picks++;
        if (cards().isEmpty()) {
            pack++;
            picks = 0;
        }
    }
}
