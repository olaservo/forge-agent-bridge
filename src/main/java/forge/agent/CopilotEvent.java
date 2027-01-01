package forge.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import forge.deck.CardPool;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.gamemodes.limited.BoosterDraft;
import forge.gamemodes.limited.LimitedPlayer;
import forge.gamemodes.match.LobbySlot;
import forge.gamemodes.net.EventParticipant;
import forge.gamemodes.net.NetworkEvent;
import forge.gamemodes.net.draft.BoosterDraftHost;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.item.PaperCard;

/**
 * What the watched seat is shown before its matches, read from the host: the pack and picks in a draft that
 * Forge runs, then the pool and the deck the player readied with. The host holds these whatever client the player
 * uses, the tablet included. Unsaved edits in the player's deck editor stay on the player's client.
 */
final class CopilotEvent {
    private CopilotEvent() {
    }

    /**
     * Null when the slot takes no part in the lobby's event.
     *
     * @param tablePool the slot's cards from a draft at a {@link DraftTable}, which Forge does not run, or null
     */
    static Map<String, Object> view(final ServerGameLobby lobby, final int slot, final List<PaperCard> tablePool) {
        final NetworkEvent e = lobby.getCurrentEvent();
        final EventParticipant p = e == null ? null : participant(e, slot);
        if (p == null) {
            return null;
        }
        final BoosterDraft draft = e.getDraft();
        final BoosterDraftHost host = lobby.getDraftHost();
        if (draft != null && host != null) {
            // Forge's draft host changes the packs holding its own lock (BoosterDraftHost.handlePick).
            synchronized (host) {
                if (!host.isFinished()) {
                    return drafting(draft, draft.getAllPlayers().get(p.getSeatIndex()));
                }
            }
        }
        CardPool pool = null;
        if (tablePool != null) {
            pool = new CardPool();
            pool.add(tablePool);
        } else if (draft != null) {
            pool = draft.getAllPlayers().get(p.getSeatIndex()).getDeck().getAllCardsInASinglePool();
        }
        return deck(pool, lobby.getSlot(slot));
    }

    private static EventParticipant participant(final NetworkEvent e, final int slot) {
        for (final EventParticipant p : e.getParticipants()) {
            if (p.getLobbySlotIndex() == slot && p.isHuman()) {
                return p;
            }
        }
        return null;
    }

    /** Called holding the draft host's lock. */
    private static Map<String, Object> drafting(final BoosterDraft draft, final LimitedPlayer player) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("stage", "draft");
        // nextChoice only reads the pack in front of the seat, and sets the seat's pack number to that pack's,
        // as Forge did when it sent the pack.
        final List<PaperCard> next = player.nextChoice();
        final List<PaperCard> pack = next == null ? List.of() : new ArrayList<>(next);
        final List<Map<String, Object>> cards = new ArrayList<>();
        for (final PaperCard pc : pack) {
            cards.add(Snapshots.describe(pc));
        }
        m.put("pack", cards);
        m.put("packSize", pack.size());
        m.put("packNumber", draft.getRound());
        m.put("packCount", draft.getNumRounds());
        m.put("action", pack.isEmpty() ? "wait" : "take");
        if (draft instanceof SequenceDraft sequence) {
            final SequenceDraft.Variant variant = sequence.variant();
            m.put("format", variant.title);
            final String host = sequence.hostRules() == null ? "" : sequence.hostRules() + " ";
            m.put("rules", host + switch (variant) {
                case GLIMPSE -> "Alternate taking one and burning two, twice each. The opener takes one last card. Drop the rest.";
                case ONE_TWO_ONE -> "The opener takes one, the other player takes two, then the opener takes the last card.";
                case PANCAKE -> "The opener takes one. The other player takes two and burns two. The opener takes two. Drop the rest.";
            } + " The opener alternates each pack. A burn removes a card from the draft.");
            // As in SequenceDraft.keepsPackAfterPick, a burn advances the step without growing the pool.
            if (!pack.isEmpty()) {
                final int step = variant.packSize - pack.size();
                m.put("pickNumber", step + 1); // The bridge exposes one-based pick numbers.
                m.put("action", variant.burns(step) ? "burn" : "take");
            }
        } else {
            m.put("format", "Booster Draft");
            final String picks = switch (ForgeDraft.defaultPicks(draft, draft.getPodSize())) {
                case ALWAYS -> "Take two cards per pack when available, one at a time.";
                case FIRST_PICK -> "Take two cards on the first pick of each round when available, then one per pack.";
                default -> "Take one card per pack.";
            };
            m.put("rules", picks + " Wait for another pack when none is available.");
        }
        m.put("packsWaiting", Math.max(0, player.getPackQueueSize() - 1));
        final CardPool picks = player.getDeck().getAllCardsInASinglePool();
        m.put("picks", counts(picks));
        m.put("picksCount", picks.countAll());
        return m;
    }

    /** After the draft, or in a sealed event, where the host keeps no pool: the readied deck holds the whole pool. */
    static Map<String, Object> deck(final CardPool pool, final LobbySlot slot) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("stage", "deck");
        final Map<String, Object> cardText = new TreeMap<>();
        if (pool != null) {
            m.put("pool", counts(pool));
            m.put("poolCount", pool.countAll());
            describeAll(pool, cardText);
        }
        final Deck readied = slot.isReady() ? slot.getDeck() : null;
        m.put("ready", readied != null);
        if (readied != null) {
            final CardPool side = readied.has(DeckSection.Sideboard) ? readied.get(DeckSection.Sideboard) : new CardPool();
            m.put("main", counts(readied.getMain()));
            m.put("mainCount", readied.getMain().countAll());
            m.put("sideboard", counts(side));
            m.put("sideboardCount", side.countAll());
            describeAll(readied.getMain(), cardText);
            describeAll(side, cardText);
        }
        m.put("cards", cardText);
        return m;
    }

    private static Map<String, Integer> counts(final CardPool pool) {
        final Map<String, Integer> m = new TreeMap<>();
        for (final Map.Entry<PaperCard, Integer> e : pool) {
            m.merge(e.getKey().getName(), e.getValue(), Integer::sum);
        }
        return m;
    }

    private static void describeAll(final CardPool pool, final Map<String, Object> into) {
        for (final Map.Entry<PaperCard, Integer> e : pool) {
            into.putIfAbsent(e.getKey().getName(), Snapshots.describe(e.getKey()));
        }
    }
}
