package forge.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import forge.item.PaperCard;

/**
 * A two-player draft whose moves are not picks of one card from a pack, such as taking a row of a grid. Forge's
 * draft screen has no way to make them, so {@link DraftTable} shows the draft on a web page. Seats are 0 and 1.
 * A draft is not thread-safe: the table calls it holding a lock.
 *
 * <p>What a seat may see is decided in {@link #view}, from the zones a format gives for that seat.
 */
abstract class TableDraft {

    /** The formats, with the number of cards each deals from a cube and the rules the host says in chat. */
    enum Format {
        GRID("Grid", 162, GridDraft::new,
                "18 grids of nine cards, one at a time, face up. One seat takes a row or a column, the other takes a row or a column of what is left, "
                        + "and the rest goes to nobody. The seat that goes first changes with each grid."),
        WINSTON("Winston", 90, cards -> new PileDraft(cards, false),
                "90 cards: a face-down stock and three face-down piles of one card. On your turn look at the first pile and take it or pass. "
                        + "A pile you pass gets a card from the stock, and you look at the next. A pile that is taken is replaced by one card. "
                        + "Pass all three and you get the top card of the stock unseen."),
        WINCHESTER("Winchester", 90, cards -> new PileDraft(cards, true),
                "90 cards: a face-down stock and three face-up piles of one card. On your turn take the first pile or pass. "
                        + "A pile you pass gets a card from the stock, and you go on to the next. A pile that is taken is replaced by one card. "
                        + "Pass all three and you get the top card of the stock unseen."),
        SOLOMON("Solomon", 96, SplitDraft::new,
                "12 rounds of eight cards, face up. One seat splits the eight into two piles of any size, the other takes the pile it wants, "
                        + "and the first gets the other pile. The seat that splits changes with each round."),
        BACKDRAFT("Backdraft", 90, BackDraft::new,
                "Each seat gets 45 cards and builds three packs of 15 from them for the other seat to pick first from, so build them weak. "
                        + "The six packs are then drafted face up, one at a time: the seat that did not build the pack picks one card, then each seat picks two in turn."),
        GLIDE("Glide", 90, GlideDraft::new,
                "45 rounds with three cards face up. Both seats choose one at the same time, unseen by the other. "
                        + "When both choose the same card, the seat with priority gets it, the other takes one of the cards left, and priority passes to that other seat. Cards taken are replaced."),
        TWISTED("Twisted", 120, StackDraft::new,
                "A stack of 120 cards. On your turn you see the top card and take it, or skip it once a turn, which puts it on the face-up discard, and take the next one. "
                        + "Once a turn, before you take, you may buy a card from the discard for three cards of your pool, which go to the discard."),
        SHARED_SEALED("Shared Sealed", 180, SharedDraft::new,
                "One face-up pool of 180 cards. The first seat takes one card, then each seat takes two in turn, until each has 45. The rest goes to nobody.");

        final String title;
        /** How many cards a full draft takes. */
        final int cards;
        private final Function<List<PaperCard>, TableDraft> maker;
        private final String rules;

        Format(final String title, final int cards, final Function<List<PaperCard>, TableDraft> maker, final String rules) {
            this.title = title;
            this.cards = cards;
            this.maker = maker;
            this.rules = rules;
        }

        /** The format of that name, with any case and with spaces, hyphens or underscores between the words, or null. */
        static Format named(final String name) {
            final String wanted = name.trim().toUpperCase(Locale.ROOT).replaceAll("[ -]+", "_");
            for (final Format f : values()) {
                if (f.name().equals(wanted)) {
                    return f;
                }
            }
            return null;
        }

        /** The names as {@code --variant} takes them. */
        static String options() {
            return Arrays.stream(values()).map(Format::option).collect(Collectors.joining(", "));
        }

        /** The name as {@code --variant} takes it. */
        String option() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

        String rules() {
            return title + (title.endsWith("draft") ? ". " : " draft. ") + rules;
        }

        /** @param cards the cards in the order they are dealt, so already shuffled: {@link #cards} of them */
        TableDraft deal(final List<PaperCard> cards) {
            if (cards.size() < this.cards) {
                throw new IllegalArgumentException("a " + title + " draft takes " + this.cards + " cards, got " + cards.size());
            }
            return maker.apply(List.copyOf(cards.subList(0, this.cards)));
        }
    }

    /**
     * What a seat does. {@code cards} names the cards of a move that selects some, one entry per copy, and
     * {@code give} the cards of the seat's own pool a move costs.
     */
    record Move(String action, List<String> cards, List<String> give) {
        static Move of(final String action, final String... cards) {
            return new Move(action, List.of(cards), List.of());
        }
    }

    /** A line of the record: what the seat that moved reads, and what the other one may. */
    private record Line(String round, int seat, String own, String seen) { }

    private final List<List<PaperCard>> pools = List.of(new ArrayList<>(), new ArrayList<>());
    /** The cards of each seat's pool that the other seat saw it take. */
    private final List<List<PaperCard>> seen = List.of(new ArrayList<>(), new ArrayList<>());
    private final List<Line> lines = new ArrayList<>();

    abstract boolean over();

    /**
     * Names the move that is waited for from a seat, or null when none is. A move carries it, so that one sent
     * twice is not made twice.
     */
    abstract String at(int seat);

    /** Makes a move of a seat that {@link #at} waits for. One that is not open to it is an IllegalArgumentException and changes nothing. */
    abstract void act(int seat, Move move);

    /** Where the draft is, such as {@code Grid 3 of 18}. */
    abstract String progress();

    /** What the seat is asked to do, or what it waits for. */
    abstract String prompt(int seat);

    /** What is on the table, as the seat may see it. */
    abstract List<Map<String, Object>> zones(int seat);

    /** The moves open to a seat that is waited for. */
    abstract List<Map<String, Object>> moves(int seat);

    /** What a seat may see. The cards in it are {@link PaperCard}s, which the table writes out. */
    final Map<String, Object> view(final int seat) {
        final Map<String, Object> m = new LinkedHashMap<>();
        if (!over()) {
            m.put("progress", progress());
            m.put("prompt", prompt(seat));
            m.put("zones", zones(seat));
            m.put("moves", at(seat) == null ? List.of() : moves(seat));
        }
        final List<Map<String, Object>> log = new ArrayList<>();
        for (final Line line : lines) {
            final Map<String, Object> l = new LinkedHashMap<>();
            l.put("round", line.round);
            l.put("you", line.seat == seat);
            l.put("text", line.seat == seat ? line.own : line.seen);
            log.add(l);
        }
        m.put("log", log);
        m.put("pool", pool(seat));
        m.put("opponentPool", List.copyOf(seen.get(1 - seat)));
        m.put("opponentCount", pools.get(1 - seat).size());
        return m;
    }

    /** The cards a seat has drafted. */
    final List<PaperCard> pool(final int seat) {
        return List.copyOf(pools.get(seat));
    }

    // ---- For the formats ----

    /** Adds cards to a seat's pool, where the other seat sees them. */
    final void takeSeen(final int seat, final List<PaperCard> cards) {
        pools.get(seat).addAll(cards);
        seen.get(seat).addAll(cards);
    }

    /** Adds cards to a seat's pool, of which the other seat knows only how many there are. */
    final void takeUnseen(final int seat, final List<PaperCard> cards) {
        pools.get(seat).addAll(cards);
    }

    /** Takes the named cards out of a seat's pool. */
    final List<PaperCard> giveUp(final int seat, final List<String> names) {
        final List<PaperCard> given = named(pools.get(seat), names, "your pool");
        for (final PaperCard card : given) {
            removeOne(pools.get(seat), card);
            removeOne(seen.get(seat), card);
        }
        return given;
    }

    final void record(final String round, final int seat, final String own, final String seenAs) {
        lines.add(new Line(round, seat, own, seenAs));
    }

    final void record(final String round, final int seat, final String text) {
        record(round, seat, text, text);
    }

    /** A copy of each named card from a list, which stays as it is. A name that is not there as often as it is asked for is refused. */
    static List<PaperCard> named(final List<PaperCard> from, final List<String> names, final String where) {
        final List<PaperCard> left = new ArrayList<>(from);
        final List<PaperCard> out = new ArrayList<>();
        final List<String> missing = new ArrayList<>();
        for (final String name : names) {
            final PaperCard found = left.stream().filter(c -> c.getName().equalsIgnoreCase(name.trim())).findFirst().orElse(null);
            if (found == null) {
                missing.add(name);
            } else {
                removeOne(left, found);
                out.add(found);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("not in " + where + ", or more copies than are there: " + String.join(", ", missing));
        }
        return out;
    }

    /** Copies of a card are equal, so this takes one of them. */
    static void removeOne(final List<PaperCard> from, final PaperCard card) {
        from.remove(card);
    }

    static void removeAll(final List<PaperCard> from, final List<PaperCard> cards) {
        cards.forEach(card -> removeOne(from, card));
    }

    /** The cards of a move that has to select that many. */
    static List<PaperCard> selected(final Move move, final int count, final List<PaperCard> from, final String where) {
        if (move.cards.size() != count) {
            throw new IllegalArgumentException("'" + move.action + "' takes " + count(count) + " in `cards`, got " + move.cards.size());
        }
        return named(from, move.cards, where);
    }

    static IllegalArgumentException unknown(final Move move, final List<Map<String, Object>> open) {
        return new IllegalArgumentException("'" + move.action + "' is not one of: " + open.stream().map(m -> String.valueOf(m.get("action"))).collect(Collectors.joining(", ")));
    }

    static String names(final List<PaperCard> cards) {
        return cards.isEmpty() ? "nothing" : cards.stream().map(PaperCard::getName).collect(Collectors.joining(", "));
    }

    static String count(final int cards) {
        return cards == 1 ? "1 card" : cards + " cards";
    }

    /** Cards that lie face up for the seat. A null is a place a card has left. */
    static Map<String, Object> zone(final String name, final List<PaperCard> cards) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("size", (int) cards.stream().filter(c -> c != null).count());
        m.put("cards", new ArrayList<>(cards));
        return m;
    }

    /** Cards the seat may count and not see. */
    static Map<String, Object> faceDown(final String name, final int size) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("size", size);
        return m;
    }

    /** @param does what the move does, in words */
    static Map<String, Object> move(final String action, final String does) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", action);
        m.put("does", does);
        return m;
    }

    /** A move that names between {@code min} and {@code max} cards of a zone. */
    static Map<String, Object> select(final String action, final String does, final String from, final int min, final int max) {
        final Map<String, Object> m = move(action, does);
        m.put("from", from);
        m.put("min", min);
        m.put("max", max);
        return m;
    }
}
