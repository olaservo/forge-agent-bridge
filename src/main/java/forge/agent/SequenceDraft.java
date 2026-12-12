package forge.agent;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import forge.deck.CardPool;
import forge.deck.DeckSection;
import forge.gamemodes.limited.BoosterDraft;
import forge.gamemodes.limited.CustomLimited;
import forge.gamemodes.limited.DraftPack;
import forge.gamemodes.limited.IBoosterDraft;
import forge.gamemodes.limited.LimitedPlayer;
import forge.gamemodes.limited.LimitedPoolType;
import forge.item.PaperCard;
import forge.item.PaperCardPredicates;
import forge.localinstance.properties.ForgeConstants;
import forge.model.FModel;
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
                "The two seats take turns picking one card from the pack until it is empty."),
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
            throw new IllegalArgumentException("no two-player draft named '" + name + "'. There are: rochester, glimpse, double-rochester, pancake");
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

    private final Variant variant;
    private final String productName;
    private final Deque<DraftPack> packs = new ArrayDeque<>();
    private final int packCount;
    private final Map<LimitedPlayer, List<PaperCard>> burned = new IdentityHashMap<>();

    /**
     * @param cards the cards in the order they are dealt, so already shuffled. Whole packs are dealt from the
     *     front, as many as the variant has, and the rest is left out.
     */
    SequenceDraft(final Variant variant, final List<PaperCard> cards, final String productName) {
        super(LimitedPoolType.Custom, 2);
        this.variant = variant;
        this.productName = productName;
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
     * cards other than basic lands are shuffled and the variant's number dealt. A cube with fewer is refused.
     */
    static SequenceDraft fromCube(final Variant variant, final String cubeName) {
        final CustomLimited cube = cube(cubeName);
        final List<PaperCard> cards = new ArrayList<>();
        for (final PaperCard card : cube.getCardPool().toFlatList()) {
            if (!PaperCardPredicates.IS_BASIC_LAND_RARITY.test(card)) {
                cards.add(card);
            }
        }
        if (cards.size() < variant.cards()) {
            throw new IllegalArgumentException("a " + variant.title + " draft takes " + variant.cards() + " cards and the cube "
                    + cube.getName() + " has " + cards.size() + " that are not basic lands");
        }
        Collections.shuffle(cards, MyRandom.getRandom());
        // What BoosterDraft sets for a cube: the basic lands offered for the deck, and the AI's rankings.
        IBoosterDraft.LAND_SET_CODE[0] = cube.getLandSetCode() == null ? null : FModel.getMagicDb().getEditions().get(cube.getLandSetCode());
        IBoosterDraft.CUSTOM_RANKINGS_FILE[0] = cube.getCustomRankingsFileName();
        return new SequenceDraft(variant, cards, cube.getName() + ", " + variant.title);
    }

    private static CustomLimited cube(final String name) {
        final String[] files = new File(ForgeConstants.DRAFT_DIR).list();
        final List<String> names = new ArrayList<>();
        for (final String file : files == null ? new String[0] : files) {
            if (!file.endsWith(FILE_EXT)) {
                continue;
            }
            final CustomLimited cube = CustomLimited.parse(FileUtil.readFile(ForgeConstants.DRAFT_DIR + file), FModel.getDecks().getCubes());
            if (name.trim().equalsIgnoreCase(cube.getName())) {
                return cube;
            }
            names.add(cube.getName());
        }
        Collections.sort(names);
        throw new IllegalArgumentException("no cube named '" + name + "' in " + ForgeConstants.DRAFT_DIR + ". " + DialogScript.listed(names, name));
    }

    Variant variant() {
        return variant;
    }

    @Override
    public String getProductName() {
        return productName;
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

    /** One pack per round, to one seat. The base class opens a pack for every seat. */
    @Override
    public boolean startRound() {
        if (packs.isEmpty()) {
            return false;
        }
        nextBoosterGroup++;
        getAllPlayers().get((nextBoosterGroup - 1) % 2).receiveOpenedPack(packs.poll());
        return true;
    }

    /**
     * The host asks this after each pick that leaves cards in the pack, and passes the pack to the other seat
     * on false. The step is read from the size of the pack, since a pick that empties it is not asked about.
     */
    @Override
    public boolean keepsPackAfterPick(final LimitedPlayer player) {
        final DraftPack pack = player.nextChoice();
        final int taken = variant.packSize - pack.size();
        if (variant.burns(taken - 1)) {
            burned.computeIfAbsent(player, p -> new ArrayList<>()).add(player.getLastPick());
        }
        if (taken >= variant.steps()) {
            // Nobody drafts the rest. The host does not pass an empty pack, and the round ends.
            pack.clear();
            return false;
        }
        return variant.first(taken) == variant.first(taken - 1);
    }

    /** The host calls this before it builds the pools. */
    @Override
    public void postDraftActions() {
        super.postDraftActions();
        for (final Map.Entry<LimitedPlayer, List<PaperCard>> entry : burned.entrySet()) {
            final CardPool pool = entry.getKey().getDeck().get(DeckSection.Sideboard);
            for (final PaperCard card : entry.getValue()) {
                pool.remove(card);
            }
        }
    }
}
