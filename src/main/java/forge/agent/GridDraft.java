package forge.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import forge.item.PaperCard;

/**
 * Grid: nine cards are laid out three by three, one seat takes a row or a column, the other takes a row or a
 * column of what is left, and the next nine are laid out. A second line that crosses the first has two cards.
 */
final class GridDraft extends TableDraft {

    private static final int SIDE = 3;
    private static final int CARDS = SIDE * SIDE;

    private final List<PaperCard> cards;
    private final int grids;
    /** The grid on the table row by row, with null where a card is gone. */
    private final PaperCard[] cells = new PaperCard[CARDS];
    private int grid;
    private boolean second;

    GridDraft(final List<PaperCard> cards) {
        this.cards = cards;
        this.grids = cards.size() / CARDS;
        layOut();
    }

    private void layOut() {
        for (int i = 0; i < CARDS; i++) {
            cells[i] = cards.get(grid * CARDS + i);
        }
    }

    @Override
    boolean over() {
        return grid == grids;
    }

    @Override
    String at(final int seat) {
        final int turn = (grid + (second ? 1 : 0)) % 2;
        return over() || seat != turn ? null : (grid + 1) + ":" + (second ? 2 : 1);
    }

    @Override
    String progress() {
        return "Grid " + (grid + 1) + " of " + grids;
    }

    @Override
    String prompt(final int seat) {
        if (at(seat) == null) {
            return "The other seat takes a row or a column.";
        }
        return second ? "Take a row or a column of what is left. The rest goes to nobody."
                : "Take a row or a column. The other seat then takes one of what is left.";
    }

    @Override
    List<Map<String, Object>> zones(final int seat) {
        final List<Map<String, Object>> out = new ArrayList<>();
        for (int row = 0; row < SIDE; row++) {
            out.add(zone("Row " + (row + 1), Arrays.asList(cells).subList(row * SIDE, (row + 1) * SIDE)));
        }
        return out;
    }

    /** The cards left in a line. A row's cells are one apart and a column's three. */
    private List<PaperCard> line(final boolean row, final int n) {
        final List<PaperCard> out = new ArrayList<>();
        for (int i = 0; i < SIDE; i++) {
            final PaperCard card = cells[row ? n * SIDE + i : i * SIDE + n];
            if (card != null) {
                out.add(card);
            }
        }
        return out;
    }

    @Override
    List<Map<String, Object>> moves(final int seat) {
        final List<Map<String, Object>> out = new ArrayList<>();
        for (final boolean row : new boolean[] {true, false}) {
            for (int n = 0; n < SIDE; n++) {
                if (!line(row, n).isEmpty()) {
                    out.add(move((row ? "row " : "column ") + (n + 1), "Take " + names(line(row, n))));
                }
            }
        }
        return out;
    }

    @Override
    void act(final int seat, final Move move) {
        if (moves(seat).stream().noneMatch(m -> m.get("action").equals(move.action()))) {
            throw unknown(move, moves(seat));
        }
        final boolean row = move.action().startsWith("row");
        final int n = move.action().charAt(move.action().length() - 1) - '1';
        final List<PaperCard> taken = line(row, n);
        takeSeen(seat, taken);
        record("Grid " + (grid + 1), seat, "took " + move.action() + ": " + names(taken));
        for (int i = 0; i < SIDE; i++) {
            cells[row ? n * SIDE + i : i * SIDE + n] = null;
        }
        if (second) {
            grid++;
            if (!over()) {
                layOut();
            }
        }
        second = !second;
    }
}
