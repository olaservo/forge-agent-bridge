package forge.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.function.Function;

/**
 * Answers the dialogs Forge opens while it sets up a draft or sealed product, for a host with no window.
 * Forge asks for the block, the packs, the cube or the theme through {@code SGuiChoose} and {@code SOptionPane},
 * which end in {@link AgentGuiBase}. The answers are given in the order Forge asks. A dialog with no answer
 * left, or an answer that is not among its choices, is cancelled as a person would cancel it, and
 * {@link #problem} says which dialog it was and what it offered. Once the product is set up, a question Forge
 * asks while the event runs is answered No when it is a yes or no. Any other is cancelled where it can be and
 * takes the first choice where it cannot. Each is logged.
 */
final class DialogScript {

    private static final int LISTED = 12;

    private final Deque<String> answers = new ArrayDeque<>();
    private final String set;
    private final List<String> problems = new ArrayList<>();
    private final List<String> said = new ArrayList<>();
    private boolean setUp;

    /**
     * @param answers one answer per dialog, in order
     * @param set a set code, or null. With no answer left, a choice that names only this set is taken, so every pack is from it.
     */
    DialogScript(final List<String> answers, final String set) {
        this.answers.addAll(answers);
        this.set = set;
    }

    /** The product is set up. A dialog from here on is one Forge opens while the event runs. */
    synchronized void setUpDone() {
        setUp = true;
    }

    /** A list dialog. An empty list is Cancel. */
    synchronized <T> List<T> choose(final String message, final int min, final Collection<T> choices, final Function<T, String> display) {
        final List<T> items = new ArrayList<>(choices);
        final List<String> labels = new ArrayList<>();
        for (final T item : items) {
            labels.add(display == null ? String.valueOf(item) : display.apply(item));
        }
        if (min < 0) {
            // Forge shows a list this way to reveal it. There is nothing to choose.
            return List.of();
        }
        if (setUp) {
            // A card that asks its drafter whether to use it. Forge reads only "No" as declining, and a
            // cancelled question goes on to the next one (LimitedPlayer.handleWhispergearSneak).
            final int no = labels.size() == 2 && labels.contains("Yes") ? labels.indexOf("No") : -1;
            final List<T> taken = no >= 0 ? List.of(items.get(no))
                    : min > 0 ? List.copyOf(items.subList(0, Math.min(min, items.size()))) : List.of();
            System.err.println("[match-host] Forge asked \"" + message + "\" while the event ran. The host has nobody to ask and "
                    + (taken.isEmpty() ? "cancelled it." : no >= 0 ? "answered No." : "took " + labels.subList(0, taken.size()) + "."));
            return taken;
        }
        String answer = answers.poll();
        if (answer == null && set != null) {
            for (int i = 0; i < labels.size(); i++) {
                if (namesOnly(labels.get(i), set)) {
                    return List.of(items.get(i));
                }
            }
        }
        if (answer == null) {
            problems.add("Forge asked \"" + message + "\" and no answer was given. " + listed(labels, null));
            return min > 0 ? List.copyOf(items.subList(0, Math.min(min, items.size()))) : List.of();
        }
        int at = indexOf(labels, answer);
        if (at < 0 && answer.contains("/")) {
            // Packs given as A/B/C to a dialog that asks for one pack at a time.
            // An answer of slashes alone splits into nothing.
            final String[] parts = answer.split("/");
            for (int i = parts.length - 1; i > 0; i--) {
                answers.addFirst(parts[i].trim());
            }
            if (parts.length > 0) {
                answer = parts[0].trim();
                at = indexOf(labels, answer);
            }
        }
        if (at < 0) {
            problems.add("\"" + answer + "\" is not among Forge's choices for \"" + message + "\". " + listed(labels, answer));
            return min > 0 ? List.copyOf(items.subList(0, Math.min(min, items.size()))) : List.of();
        }
        return List.of(items.get(at));
    }

    /** A dialog that asks for text. Null is Cancel. */
    synchronized String input(final String message) {
        if (setUp) {
            System.err.println("[match-host] Forge asked \"" + message + "\" while the event ran. The host has nobody to ask and cancelled it.");
            return null;
        }
        final String answer = answers.poll();
        if (answer == null) {
            problems.add("Forge asked \"" + message + "\" and no answer was given.");
        }
        return answer;
    }

    /** A dialog that only tells the user something, or asks yes or no. The caller answers it with its default. */
    synchronized void message(final String message) {
        said.add(message);
        System.err.println("[match-host] Forge said: " + message);
    }

    /** Why the product could not be set up, or a general line when no dialog went wrong. */
    synchronized String problem() {
        final List<String> all = new ArrayList<>(problems);
        all.addAll(said);
        return all.isEmpty() ? "Forge gave no reason." : String.join(" ", all);
    }

    /** The answers no dialog asked for. */
    synchronized List<String> unused() {
        return List.copyOf(answers);
    }

    /** The choice with this label. A label's bracketed ending, as in "Magic 2011 (set)", may be left out. */
    private static int indexOf(final List<String> labels, final String answer) {
        for (int i = 0; i < labels.size(); i++) {
            if (labels.get(i).equalsIgnoreCase(answer)) {
                return i;
            }
        }
        for (int i = 0; i < labels.size(); i++) {
            final String label = labels.get(i);
            final int bracket = label.lastIndexOf(" (");
            if (bracket > 0 && label.endsWith(")") && label.substring(0, bracket).equalsIgnoreCase(answer)) {
                return i;
            }
        }
        return -1;
    }

    /** True for "M11", "M11/M11/M11", "6 M11" and "M11, M11, M11" with the set M11. */
    private static boolean namesOnly(final String label, final String set) {
        boolean named = false;
        for (final String word : label.split("[^A-Za-z0-9]+")) {
            if (word.isEmpty() || word.chars().allMatch(Character::isDigit)) {
                continue;
            }
            if (!word.equalsIgnoreCase(set)) {
                return false;
            }
            named = true;
        }
        return named;
    }

    /** The choices that contain the answer, or the first few. */
    private static String listed(final List<String> labels, final String answer) {
        final List<String> near = new ArrayList<>();
        if (answer != null) {
            for (final String label : labels) {
                if (label.toLowerCase().contains(answer.toLowerCase())) {
                    near.add(label);
                }
            }
        }
        final List<String> from = near.isEmpty() ? labels : near;
        final String head = near.isEmpty() ? "The choices are: " : "Choices that contain it: ";
        final String more = from.size() > LISTED ? ", and " + (from.size() - LISTED) + " more" : "";
        return head + String.join("; ", from.subList(0, Math.min(LISTED, from.size()))) + more + ".";
    }
}
