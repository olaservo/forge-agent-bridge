package forge.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import forge.card.CardEdition;
import forge.gamemodes.limited.LimitedPoolType;
import forge.gamemodes.net.EventFormat;
import forge.model.CardBlock;
import forge.model.FModel;

/**
 * The draft or sealed event a {@link MatchHost} runs before its matches: the format, what the packs are made
 * from, the pod and the clocks. The product is named the way Forge's own setup asks for it, by a pool type
 * and the answers to the dialogs that follow, so every product a desktop host can choose is available here.
 */
final class HostEvent {

    final EventFormat format;
    /** full, block, fantasy, cube, chaos, cubecobra or prerelease. */
    final String pool;
    /** One answer per dialog Forge opens for this pool type, in order. */
    final List<String> answers;
    /** A set code: the block that holds it is chosen, and every pack is from it. Null when the answers say it all. */
    final String set;
    /** Drafters in the pod, Forge's AI among them. 0 is the size Forge recommends for the product. */
    final int pod;
    /** Seconds per pick. 0 is no clock. */
    final int timer;
    /** Seconds a seat that lost its connection has to come back before the host picks for it. */
    final int grace;
    /** A two-player draft from one pack at a time, dealt from the cube that is the first answer. Null for a booster draft. */
    final SequenceDraft.Variant variant;
    /** A two-player draft on a web page, dealt from the cube that is the first answer. Null for any other event. */
    final TableDraft.Format table;
    /** The rules of a two-player draft in words, as {@code --rules} gave them, or null. */
    private final String rules;

    /** Where the rules of each two-player draft are written down, one file for each. forge-mcp-server's forge_host gives them with {@code --rules}. */
    private static final String RULES_AT = "https://github.com/olaservo/forge-mcp-server/blob/main/skills/forge-drafter/drafts/";

    HostEvent(final EventFormat format, final String pool, final List<String> answers, final String set,
            final int pod, final int timer, final int grace) {
        this(format, pool, answers, set, pod, timer, grace, null);
    }

    HostEvent(final EventFormat format, final String pool, final List<String> answers, final String set,
            final int pod, final int timer, final int grace, final SequenceDraft.Variant variant) {
        this(format, pool, answers, set, pod, timer, grace, variant, null, null);
    }

    HostEvent(final EventFormat format, final String pool, final List<String> answers, final String set,
            final int pod, final int timer, final int grace, final SequenceDraft.Variant variant, final TableDraft.Format table, final String rules) {
        this.rules = rules;
        this.variant = variant;
        this.table = table;
        this.format = format;
        this.pool = checkedPool(pool, format);
        this.answers = List.copyOf(answers);
        this.set = set;
        this.pod = pod;
        this.timer = timer;
        this.grace = grace;
    }

    /** The name and the rules of a two-player draft, for chat and the draft's page. Without {@code --rules}, what it deals and where its rules are. */
    String rulesLine() {
        final String title = table == null ? variant.title : table.title;
        final String name = title.endsWith("draft") ? title : title + " draft";
        if (rules != null) {
            return name + ". " + rules;
        }
        return name + ", " + (table == null ? variant.packs + " packs of " + variant.packSize + " cards, one pack at a time" : table.cards + " cards")
                + ". Its rules are at " + RULES_AT + (table == null ? variant.option() : table.option()) + ".md";
    }

    boolean isDraft() {
        return format == EventFormat.BOOSTER_DRAFT;
    }

    /** "draft" or "sealed", as the options and the ready line name it. */
    String formatName() {
        return isDraft() ? "draft" : "sealed";
    }

    /**
     * Reads {@code --draft} or {@code --sealed} and the options that go with them. Null when neither is given.
     * An option that does not fit is an IllegalArgumentException.
     */
    static HostEvent fromArgs(final String[] args) {
        EventFormat format = null;
        String pool = null;
        String set = null;
        String cube = null;
        SequenceDraft.Variant variant = null;
        TableDraft.Format table = null;
        String rules = null;
        final List<String> answers = new ArrayList<>();
        int pod = 0;
        int timer = 0;
        int grace = 120;
        boolean eventOption = false;
        for (int i = 0; i < args.length; i++) {
            if ("--draft".equals(args[i]) || "--sealed".equals(args[i])) {
                if (format != null) {
                    throw new IllegalArgumentException("--draft and --sealed are one or the other");
                }
                format = "--draft".equals(args[i]) ? EventFormat.BOOSTER_DRAFT : EventFormat.SEALED;
            } else if ("--variant".equals(args[i]) && i + 1 == args.length) {
                throw new IllegalArgumentException("--variant takes a name: " + SequenceDraft.Variant.options());
            } else if (i + 1 == args.length) {
                if (List.of("--pool", "--set", "--cube", "--rules", "--choose", "--pod", "--timer", "--grace").contains(args[i])) {
                    throw new IllegalArgumentException(args[i] + " takes a value");
                }
            } else {
                switch (args[i]) {
                    case "--pool" -> pool = args[++i];
                    case "--set" -> set = args[++i];
                    case "--cube" -> cube = args[++i];
                    case "--variant" -> {
                        table = TableDraft.Format.named(args[++i]);
                        variant = table == null ? SequenceDraft.Variant.named(args[i]) : null;
                    }
                    case "--rules" -> rules = args[++i].strip().replaceAll("\\s+", " ");
                    case "--choose" -> answers.add(args[++i]);
                    case "--pod" -> pod = Integer.parseInt(args[++i]);
                    case "--timer" -> timer = Integer.parseInt(args[++i]);
                    case "--grace" -> grace = Integer.parseInt(args[++i]);
                    default -> {
                        continue;
                    }
                }
                eventOption = true;
            }
        }
        if (format == null) {
            if (eventOption) {
                throw new IllegalArgumentException("--pool, --set, --cube, --variant, --rules, --choose, --pod, --timer and --grace go with --draft or --sealed");
            }
            return null;
        }
        if (set != null && cube != null) {
            throw new IllegalArgumentException("--set and --cube are one or the other");
        }
        if (cube != null) {
            if (pool != null && !"cube".equalsIgnoreCase(pool)) {
                throw new IllegalArgumentException("--cube goes with --pool cube");
            }
            pool = "cube";
            answers.add(0, cube);
        }
        if (set != null) {
            if (pool != null && !"block".equalsIgnoreCase(pool)) {
                throw new IllegalArgumentException("--set goes with --pool block");
            }
            if (!answers.isEmpty()) {
                // The one choice Forge asks for after the block is the packs, and --choose would answer it with other sets.
                throw new IllegalArgumentException("--choose is not for --set, where every pack is from the set. For other packs give --pool block, "
                        + "a --choose with the block's name and a --choose with the packs");
            }
            pool = "block";
        }
        if (pool == null) {
            throw new IllegalArgumentException("--" + (format == EventFormat.BOOSTER_DRAFT ? "draft" : "sealed")
                    + " needs a product: --set <code>, --cube <name>, or --pool <type> with a --choose for each choice Forge then asks for");
        }
        if (pod != 0 && (pod < 2 || pod > 8)) {
            throw new IllegalArgumentException("--pod takes 2 to 8, got " + pod);
        }
        if (pod != 0 && format == EventFormat.SEALED) {
            throw new IllegalArgumentException("--pod is for a draft: a sealed event has no pod");
        }
        if (timer < 0 || grace < 0) {
            throw new IllegalArgumentException("--timer and --grace take 0 or more seconds");
        }
        if (table != null && timer > 0) {
            throw new IllegalArgumentException("--variant " + table.title + " takes no --timer: its page has no clock");
        }
        if (variant != null && timer > 0) {
            // Forge's pick message names a card and no place in the pack (DraftPickEvent), and Forge sends what follows
            // a pick outside its lock (BoosterDraftHost). The pack comes back to the seat, at once from an AI seat, so
            // the late pick is taken for a later turn, which in Pancake can be a burn.
            throw new IllegalArgumentException("--variant takes no --timer: the same pack comes back to a seat, "
                    + "and a pick that reaches the host after its clock has picked is taken as the seat's next pick from it");
        }
        if (rules != null && (rules.isEmpty() || (variant == null && table == null))) {
            throw new IllegalArgumentException("--rules goes with --variant and takes the rules of that draft in words");
        }
        if (variant != null || table != null) {
            if (format != EventFormat.BOOSTER_DRAFT || cube == null || answers.size() > 1) {
                throw new IllegalArgumentException("--variant goes with --draft and --cube <name>, and takes no --choose: the draft is dealt from the cube");
            }
            if (pod != 0 && pod != 2) {
                throw new IllegalArgumentException("--variant " + (table == null ? variant.title : table.title) + " is a draft for two seats, got --pod " + pod);
            }
            pod = 2;
        }
        return new HostEvent(format, pool, answers, set, pod, timer, grace, variant, table, rules);
    }

    private static String checkedPool(final String name, final EventFormat format) {
        final String pool = name.toLowerCase(Locale.ROOT);
        if (!List.of("full", "block", "fantasy", "cube", "chaos", "cubecobra", "prerelease").contains(pool)) {
            throw new IllegalArgumentException("--pool takes full, block, fantasy, cube, chaos, cubecobra or prerelease, got " + name);
        }
        if ("prerelease".equals(pool) && format == EventFormat.BOOSTER_DRAFT) {
            throw new IllegalArgumentException("--pool prerelease is for a sealed event");
        }
        if ("chaos".equals(pool) && format == EventFormat.SEALED) {
            throw new IllegalArgumentException("--pool chaos is for a draft");
        }
        return pool;
    }

    /** Why this event cannot be hosted for that many seats with that many of them Forge's AI, or null. */
    String seatsProblem(final int seats, final int ai) {
        if (table != null && ai > 0) {
            return "--variant " + table.title + " takes no --ai: Forge's AI cannot draft on its page";
        }
        return seatsProblem(seats);
    }

    /** Why this event cannot be hosted for that many seats, or null. */
    String seatsProblem(final int seats) {
        if ((variant != null || table != null) && seats > 2) {
            return "--variant " + (table == null ? variant.title : table.title) + " is a draft for two seats, got --seats " + seats;
        }
        if (pod != 0 && pod < seats) {
            return "--pod " + pod + " is smaller than the " + seats + " seats";
        }
        return null;
    }

    /** Forge's pool type. Its names are translated text, so this needs Forge's model loaded. */
    LimitedPoolType poolType() {
        return switch (pool) {
            case "full" -> LimitedPoolType.Full;
            case "block" -> LimitedPoolType.Block;
            case "fantasy" -> LimitedPoolType.FantasyBlock;
            case "cube" -> LimitedPoolType.Custom;
            case "chaos" -> LimitedPoolType.Chaos;
            case "cubecobra" -> LimitedPoolType.Import;
            default -> LimitedPoolType.Prerelease;
        };
    }

    /**
     * The answers for Forge's dialogs. With {@code --set} the first is the block that holds the set, found in
     * Forge's block list, so this needs the card database. A set in no block is an IllegalArgumentException.
     */
    DialogScript script() {
        if (variant != null || table != null) {
            // SequenceDraft reads the cube itself, and Forge asks nothing.
            return new DialogScript(List.of(), null);
        }
        if (set == null) {
            return new DialogScript(answers, null);
        }
        CardBlock found = null;
        for (final CardBlock block : FModel.getBlocks()) {
            final int boosters = isDraft() ? block.getCntBoostersDraft() : block.getCntBoostersSealed();
            if (boosters <= 0 || (isDraft() && block.getName().contains("Conspiracy"))) {
                continue;
            }
            for (final CardEdition edition : block.getSets()) {
                // The first block in Forge's list that holds the set, and a later one only when it holds nothing else.
                if (edition.getCode().equalsIgnoreCase(set) && (found == null || (found.getSets().size() > 1 && block.getSets().size() == 1))) {
                    found = block;
                }
            }
        }
        if (found == null) {
            throw new IllegalArgumentException("--set: no block in Forge's res/blockdata/blocks.txt holds the set " + set
                    + " with boosters for a " + formatName());
        }
        final List<String> all = new ArrayList<>();
        all.add(found.toString());
        all.addAll(answers);
        return new DialogScript(all, set);
    }
}
