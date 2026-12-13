package forge.agent;

import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.deck.DeckSection;
import forge.gamemodes.limited.BoosterDraft;
import forge.gamemodes.limited.CustomLimited;
import forge.gamemodes.limited.DeckColors;
import forge.gamemodes.limited.DraftPack;
import forge.gamemodes.limited.IBoosterDraft;
import forge.gamemodes.limited.LimitedPlayer;
import forge.gamemodes.limited.LimitedPlayerAI;
import forge.gamemodes.limited.LimitedPoolType;
import forge.item.PaperCard;
import forge.item.PaperCardPredicates;
import forge.localinstance.properties.ForgeConstants;
import forge.model.FModel;
import forge.util.FileSection;
import forge.util.FileUtil;
import forge.util.MyRandom;

/**
 * A two-player draft from one shared pack at a time: Rochester, Glimpse, Double Rochester or Pancake. Forge's
 * lobby runs it as it runs a booster draft ({@code ServerGameLobby.configureEvent}, {@code startDraftEvent}), so
 * a seat is sent the pack when it is its turn and answers with one card, and a Forge client or a bridge seat
 * drafts it with no change. The rules are in what this class answers to the lobby's {@code BoosterDraftHost}:
 * which seat a new pack goes to, and whether a seat keeps the pack after a pick.
 */
final class SequenceDraft extends BoosterDraft {

    /**
     * The order in which the cards leave a pack. {@code A} is the seat the pack starts with and {@code B} the
     * other, and that first seat alternates from pack to pack. A lower-case letter is a card that seat burns:
     * it picks it and it is not in its pool. Cards left when the steps run out are drafted by nobody.
     */
    enum Variant {
        ROCHESTER("Rochester", 15, 6, "ABABABABABABABA",
                "The two seats take turns picking one card from the pack until it is empty. "
                        + "A seat sees the pack only on its turn, so the other seat's picks are not shown."),
        GLIMPSE("Glimpse", 4, 22, "ABBA",
                "The first seat picks one card, the other seat picks two, and the first seat gets the last card."),
        DOUBLE_ROCHESTER("Double Rochester", 7, 12, "ABBAAAA",
                "The first seat picks one card, the other seat picks two, and the first seat takes the last four."),
        PANCAKE("Pancake", 11, 18, "ABBbbAA",
                "The first seat picks one card. The other seat picks two cards, then picks two more that are burned: "
                        + "they go to nobody. The first seat picks two more, and the last four cards go to nobody.");

        final String title;
        final int packSize;
        final int packs;
        private final String steps;
        private final String rules;

        Variant(final String title, final int packSize, final int packs, final String steps, final String rules) {
            this.title = title;
            this.packSize = packSize;
            this.packs = packs;
            this.steps = steps;
            this.rules = rules;
        }

        /** The variant of that name, with any case and with spaces, hyphens or underscores between the words. */
        static Variant named(final String name) {
            final String wanted = name.trim().toUpperCase(Locale.ROOT).replaceAll("[ -]+", "_");
            for (final Variant v : values()) {
                if (v.name().equals(wanted)) {
                    return v;
                }
            }
            throw new IllegalArgumentException("no two-player draft named '" + name + "'. There are: rochester, glimpse, double-rochester, pancake, " + TableDraft.Format.options());
        }

        /** The name as an option takes it and the host's event line gives it, such as {@code double-rochester}. */
        String option() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

        /** How many cards a full draft takes. */
        int cards() {
            return packSize * packs;
        }

        /** How many cards leave a pack before the rest is dropped. */
        int steps() {
            return steps.length();
        }

        /** Whether the card at that step goes to the seat the pack started with. */
        boolean first(final int step) {
            return Character.toUpperCase(steps.charAt(step)) == 'A';
        }

        boolean burns(final int step) {
            return Character.isLowerCase(steps.charAt(step));
        }

        /** The rules in words, for the host to say in chat. */
        String rules() {
            return title + " draft, " + packs + " packs of " + packSize + " cards, one pack at a time. " + rules
                    + " The seat that goes first changes with each pack.";
        }
    }

    /** How the description of a two-player draft's product begins. */
    static final String DESCRIBED = "Two-player draft, ";

    private final Variant variant;
    private final String cube;
    private final Deque<DraftPack> packs = new ArrayDeque<>();
    private final int packCount;
    /** The colours each AI seat drafted for after its last pick that was not a burn. */
    private final Map<LimitedPlayer, List<Byte>> keptColors = new IdentityHashMap<>();

    /**
     * @param cards the cards in the order they are dealt, so already shuffled. Whole packs are dealt from the
     *     front, as many as the variant has, and the rest is left out.
     */
    SequenceDraft(final Variant variant, final List<PaperCard> cards, final String cube) {
        super(LimitedPoolType.Custom, 2);
        this.variant = variant;
        this.cube = cube;
        final int count = Math.min(variant.packs, cards.size() / variant.packSize);
        if (count == 0) {
            throw new IllegalArgumentException("a " + variant.title + " pack has " + variant.packSize + " cards, got " + cards.size());
        }
        for (int i = 0; i < count; i++) {
            packs.add(new DraftPack(new ArrayList<>(cards.subList(i * variant.packSize, (i + 1) * variant.packSize)), i + 1));
        }
        this.packCount = count;
    }

    /**
     * A draft from a cube in Forge's {@code res/draft}, by the {@code Name} in its {@code .draft} file. The cube's
     * cards that can be dealt are shuffled and the variant's number dealt. A cube with fewer is refused.
     */
    static SequenceDraft fromCube(final Variant variant, final String cubeName) {
        final Deal deal = deal(variant.title, variant.cards(), cubeName);
        return new SequenceDraft(variant, deal.cards(), deal.cube());
    }

    /** A cube's cards that can be dealt, shuffled, and its name. */
    record Deal(List<PaperCard> cards, String cube) { }

    /** Shuffles what can be dealt of a cube, for a draft of that title that takes that many cards. */
    static Deal deal(final String title, final int needed, final String cubeName) {
        final CustomLimited cube = cube(new File(ForgeConstants.DRAFT_DIR), cubeName);
        final List<PaperCard> all = cube.getCardPool().toFlatList();
        final List<PaperCard> cards = dealt(all);
        final List<String> out = new ArrayList<>();
        for (final PaperCard card : all) {
            final String why = leftOut(card);
            if (why != null && !out.contains(card.getName() + " (" + why + ")")) {
                out.add(card.getName() + " (" + why + ")");
            }
        }
        if (!out.isEmpty()) {
            System.err.println("[match-host] left out of the " + title + " draft: " + String.join("; ", out));
        }
        if (cards.size() < needed) {
            throw new IllegalArgumentException("a " + title + " draft takes " + needed + " cards and the cube "
                    + cube.getName() + " has " + cards.size() + " that can be dealt");
        }
        Collections.shuffle(cards, MyRandom.getRandom());
        // What BoosterDraft sets for a cube: the basic lands offered for the deck, and the AI's rankings.
        IBoosterDraft.LAND_SET_CODE[0] = cube.getLandSetCode() == null ? null : FModel.getMagicDb().getEditions().get(cube.getLandSetCode());
        IBoosterDraft.CUSTOM_RANKINGS_FILE[0] = cube.getCustomRankingsFileName();
        return new Deal(cards, cube.getName());
    }

    /**
     * The cards of a cube that are dealt: not the basic lands, and not the cards {@link #leftOut} names.
     */
    static List<PaperCard> dealt(final List<PaperCard> cube) {
        final List<PaperCard> cards = new ArrayList<>();
        for (final PaperCard card : cube) {
            if (!PaperCardPredicates.IS_BASIC_LAND.test(card) && leftOut(card) == null) {
                cards.add(card);
            }
        }
        return cards;
    }

    /**
     * Why a card of a cube is not dealt, or null when it is. A card that acts during a draft, such as Cogwork
     * Librarian: Forge applies those as the card is picked, by keeping the pack with the seat or changing what is in
     * it, and the sequence here has one seat and one pack size for each step. A conspiracy, which a deck built
     * from the pool has no place for. A name Forge has no card for, which it reads from a cube as a card with no rules.
     */
    static String leftOut(final PaperCard card) {
        if (card.getRules().isUnsupported()) {
            return "not a card Forge has";
        }
        final Iterable<String> actions = card.getRules().getMainPart().getDraftActions();
        if (actions != null && actions.iterator().hasNext()) {
            return "acts during a draft";
        }
        return card.getRules().getType().isConspiracy() ? "a conspiracy" : null;
    }

    /** The cube of that name among the {@code .draft} files of a folder. Only that file is parsed in full. */
    static CustomLimited cube(final File folder, final String name) {
        final String[] files = folder.list();
        final List<String> names = new ArrayList<>();
        for (final String file : files == null ? new String[0] : files) {
            if (!file.endsWith(FILE_EXT)) {
                continue;
            }
            final List<String> lines = FileUtil.readFile(new File(folder, file));
            final FileSection data = FileSection.parse(lines, FileSection.COLON_KV_SEPARATOR);
            final String cubeName = data.get("Name");
            if (cubeName == null) {
                continue;
            }
            if (!name.trim().equalsIgnoreCase(cubeName.trim())) {
                names.add(cubeName.trim());
                continue;
            }
            // Forge deals from every card it has when the deck file is not found.
            final String deckFile = data.get("DeckFile");
            if (deckFile == null || FModel.getDecks().getCubes().get(deckFile) == null) {
                throw new IllegalArgumentException("the cube " + cubeName.trim() + " names the deck file '" + deckFile + "', which is not among Forge's cube decks");
            }
            return CustomLimited.parse(lines, FModel.getDecks().getCubes());
        }
        Collections.sort(names);
        throw new IllegalArgumentException("no cube named '" + name + "' in " + folder + ". " + DialogScript.listed(names, name));
    }

    Variant variant() {
        return variant;
    }

    @Override
    public String getProductName() {
        return cube + ", " + variant.title;
    }

    /** The cube the packs are dealt from. */
    String cube() {
        return cube;
    }

    /**
     * How the host describes the event's product, in place of Forge's "Custom Cube: " and the product name. Forge
     * begins every product it describes with the kind of pool, so no cube's name makes a product begin like this.
     */
    String description() {
        return DESCRIBED + variant.title + ": " + cube;
    }

    @Override
    public int getNumRounds() {
        return packCount;
    }

    @Override
    public void setPodSize(final int size) {
        if (size != 2) {
            throw new IllegalArgumentException("a " + variant.title + " draft has two seats, got " + size);
        }
    }

    /** The packs were dealt when the draft was made. */
    @Override
    public void initializeBoosters() {
        startRound();
    }

    /**
     * One pack per round, to one seat. The base class opens a pack for every seat. Both seats go through
     * {@code newPack}, which is where a player's count of picks in the round starts again, and the seat with
     * no pack opens an empty one and drops it.
     */
    @Override
    public boolean startRound() {
        if (packs.isEmpty()) {
            return false;
        }
        nextBoosterGroup++;
        final int first = (nextBoosterGroup - 1) % 2;
        for (int i = 0; i < 2; i++) {
            final LimitedPlayer player = getAllPlayers().get(i);
            player.receiveUnopenedPack(i == first ? packs.poll() : new DraftPack(new ArrayList<>(), nextBoosterGroup));
            player.newPack();
            if (i != first) {
                player.passPack();
            }
        }
        return true;
    }

    /**
     * The host asks this after each pick that leaves cards in the pack, and passes the pack to the other seat
     * on false. The step is read from the size of the pack, since a pick that empties it is not asked about.
     * No dealt card acts during the draft, so a pick takes one card from the pack and the host always asks.
     */
    @Override
    public boolean keepsPackAfterPick(final LimitedPlayer player) {
        final DraftPack pack = player.nextChoice();
        final int taken = variant.packSize - pack.size();
        if (variant.burns(taken - 1)) {
            // Out of the pool now and not when the draft ends: a host can read a finished draft's pools
            // before Forge has called postDraftActions.
            player.getDeck().get(DeckSection.Sideboard).remove(player.getLastPick());
            forgetColorsOfTheBurn(player);
        } else {
            rememberColors(player);
        }
        if (taken >= variant.steps()) {
            // Nobody drafts the rest. The host does not pass an empty pack, and the round ends.
            pack.clear();
            return false;
        }
        return variant.first(taken) == variant.first(taken - 1);
    }

    /**
     * Forge's AI adds the colours of the card it picks to the colours it drafts for, and builds its deck in them
     * (LimitedPlayerAI.chooseCard, buildDeck). It picks before this class can say the pick is a burn, so after a
     * burn its colours go back to what they were after its last kept card.
     */
    private void forgetColorsOfTheBurn(final LimitedPlayer player) {
        final DeckColors colors = colorsOf(player);
        if (colors != null) {
            colors.setColorsByList(keptColors.getOrDefault(player, List.of()));
        }
    }

    private void rememberColors(final LimitedPlayer player) {
        final ColorSet chosen = chosenColors(player);
        if (chosen == null) {
            return;
        }
        final List<Byte> list = new ArrayList<>();
        for (final byte color : MagicColor.WUBRG) {
            if (chosen.hasAnyColor(color)) {
                list.add(color);
            }
        }
        keptColors.put(player, list);
    }

    /** The colours Forge's AI in a seat drafts for, or null for a player's seat. */
    static ColorSet chosenColors(final LimitedPlayer player) {
        final DeckColors colors = colorsOf(player);
        return colors == null ? null : colors.getChosenColors();
    }

    /** The field is protected and Forge has no getter for it. Null when the seat is no AI or Forge has changed. */
    private static DeckColors colorsOf(final LimitedPlayer player) {
        if (!(player instanceof LimitedPlayerAI)) {
            return null;
        }
        try {
            final Field field = LimitedPlayerAI.class.getDeclaredField("deckCols");
            field.setAccessible(true);
            return (DeckColors) field.get(player);
        } catch (final ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }
}
