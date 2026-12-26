package forge.agent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The command line of a {@link MatchHost}, read once and before Forge is loaded. Every option of the host is
 * listed here. An option that is not, a value that is missing, a number that is none and options the host cannot
 * run together are each an IllegalArgumentException with the line the host prints before it exits with code 2.
 *
 * @param limited true with {@code --limited}, and with {@code --event-id}, whose decks are Limited decks
 * @param aiDecks each {@code --ai-deck} in the order given
 * @param event the draft or sealed event, or null
 * @param copilot the copilot of {@code --copilot}, or null
 * @param helper the helper's port of {@code --helper-session}, or null
 */
record HostOptions(int port, int seats, boolean limited, int games, int ai, List<String> aiDecks, int tables, String eventId,
        HostEvent event, Copilot copilot, Helper helper, boolean exitWithParent) {

    private static final List<String> NUMBERS = List.of("--port", "--seats", "--games", "--ai", "--pod", "--timer", "--grace", "--tables", "--copilot-port");
    private static final List<String> TEXTS = List.of("--ai-deck", "--set", "--cube", "--pool", "--choose", "--variant", "--rules", "--event-id",
            "--copilot", "--copilot-session", "--helper-session");
    private static final List<String> FLAGS = List.of("--limited", "--draft", "--sealed", ParentWatch.FLAG);

    static HostOptions parse(final String[] args) {
        final Given given = new Given(args);
        final int seats = given.number("--seats", 2);
        final int games = given.number("--games", 1);
        final int ai = given.number("--ai", 0);
        final int tables = given.number("--tables", 0);
        final List<String> aiDecks = given.all("--ai-deck");
        final String eventId = given.text("--event-id");
        final boolean limited = given.has("--limited") || eventId != null;
        final HostEvent event = HostEvent.from(given);
        final Copilot copilot = Copilot.from(given);
        final Helper helper = Helper.from(given);
        String problem = MatchHost.seatsProblem(seats, limited, ai, aiDecks.size(), event);
        if (problem == null && games != 1 && games != 3 && games != 5) {
            problem = "--games takes 1, 3 or 5, got " + games;
        }
        if (problem == null) {
            problem = MatchHost.tablesProblem(tables, eventId, event != null);
        }
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        return new HostOptions(given.number("--port", 36743), seats, limited, games, ai, aiDecks, tables, eventId, event, copilot, helper, given.has(ParentWatch.FLAG));
    }

    /** What a command line gave each option. Every name on it is an option of the host, and every number reads as one. */
    static final class Given {

        private final Map<String, List<String>> values = new HashMap<>();

        Given(final String[] args) {
            for (int i = 0; i < args.length; i++) {
                final String name = args[i];
                String value = "";
                if (!FLAGS.contains(name)) {
                    if (!NUMBERS.contains(name) && !TEXTS.contains(name)) {
                        throw new IllegalArgumentException(name + " is not an option. The options are: "
                                + String.join(", ", Stream.of(NUMBERS, TEXTS, FLAGS).flatMap(List::stream).toList()));
                    }
                    if (i + 1 == args.length) {
                        throw new IllegalArgumentException("--variant".equals(name) ? "--variant takes a name: " + SequenceDraft.Variant.options() : name + " takes a value");
                    }
                    value = args[++i];
                    if (NUMBERS.contains(name)) {
                        try {
                            Integer.parseInt(value);
                        } catch (final NumberFormatException e) {
                            throw new IllegalArgumentException(name + " takes a whole number, got " + value);
                        }
                    }
                }
                values.computeIfAbsent(name, n -> new ArrayList<>()).add(value);
            }
        }

        boolean has(final String name) {
            return values.containsKey(name);
        }

        /** Each value the option was given, in order. A flag has one for each time it was given. */
        List<String> all(final String name) {
            return List.copyOf(values.getOrDefault(name, List.of()));
        }

        /** The value the option was given last, or null. */
        String text(final String name) {
            final List<String> all = all(name);
            return all.isEmpty() ? null : all.get(all.size() - 1);
        }

        int number(final String name, final int otherwise) {
            final String text = text(name);
            return text == null ? otherwise : Integer.parseInt(text);
        }
    }
}
