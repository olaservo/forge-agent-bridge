package forge.agent;

import java.io.BufferedReader;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import forge.ai.AiProfileUtil;
import forge.card.CardEdition;
import forge.deck.CardPool;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.deck.DeckFormat;
import forge.game.GameType;
import forge.gamemodes.limited.BoosterDraft;
import forge.gamemodes.limited.IBoosterDraft;
import forge.gamemodes.limited.LimitedPlayer;
import forge.gamemodes.limited.LimitedPlayerAI;
import forge.gamemodes.limited.LimitedPoolType;
import forge.gamemodes.limited.SealedCardPoolGenerator;
import forge.gamemodes.limited.SealedDeckBuilder;
import forge.gamemodes.match.GameLobby.GameLobbyData;
import forge.gamemodes.match.LobbySlot;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.ChatMessage;
import forge.gamemodes.net.EventParticipant;
import forge.gamemodes.net.EventPhase;
import forge.gamemodes.net.NetworkEvent;
import forge.gamemodes.net.ProtocolMethod;
import forge.gamemodes.net.client.ClientGameLobby;
import forge.gamemodes.net.draft.BoosterDraftHost;
import forge.gamemodes.net.event.GuiGameEvent;
import forge.gamemodes.net.event.MessageEvent;
import forge.gamemodes.net.event.ReceiveEventPoolEvent;
import forge.gamemodes.net.event.UpdateLobbyPlayerEvent;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.RemoteClient;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.gamemodes.quest.QuestController;
import forge.gui.GuiBase;
import forge.gui.interfaces.IDraftEventHandler;
import forge.interfaces.ILobbyListener;
import forge.interfaces.IUpdateable;
import forge.item.PaperCard;
import forge.item.PreconDeck;
import forge.localinstance.properties.ForgeNetPreferences.FNetPref;
import forge.localinstance.properties.ForgePreferences;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.util.MyRandom;
import forge.util.NameGenerator;

/**
 * A Forge host with no window and no seat of its own. Every slot is open, so the players are whoever
 * joins: agent seats through the bridge, people through a Forge client. It starts a match when every
 * slot is taken and each seat is ready with a legal deck, and waits for the next one when the match
 * ends. A match is one game, or the best of three or five with {@code --games}. With {@code --ai} the
 * last slots are played by Forge's AI. With {@code --draft} or {@code --sealed} it first runs that event for
 * the seats, as Forge's desktop host does from its Limited lobby, and the matches are played with the decks
 * built from its pools, two players at a time. {@code --tables N} then opens N more lobbies for two, each a host
 * of its own on the first free port from this host's plus 10, which {@code --event-id} tells whose decks it takes. Run it like {@link AgentMain}, from the folder that holds Forge's {@code res}:
 * {@code java -cp <this jar><path separator><forge jar> forge.agent.MatchHost [--port N] [--seats N] [--games N] [--ai N] [--ai-deck <file or name>]... [--limited]
 * [--draft | --sealed] [--set CODE | --cube NAME | --pool TYPE] [--choose TEXT]... [--variant NAME] [--rules TEXT] [--pod N] [--timer SECONDS] [--grace SECONDS]
 * [--tables N] [--event-id ID] [--copilot <seat name>] [--copilot-port N] [--copilot-session FILE] [--helper-session FILE] [--exit-with-parent]}.
 */
public final class MatchHost {

    private static final long POLL_MILLIS = 250;
    /** The most slots a Forge lobby holds (GameLobby.MAX_PLAYERS). */
    private static final int MAX_SEATS = 8;
    /** How far after this host's port the ones of its {@code --tables} begin, clear of a bridge's default and {@link #tablePort}. */
    private static final int FIRST_TABLE = 10;
    /** How the line begins that tells a player who joins which Forge build the host runs. */
    static final String FORGE_BUILD = "This host runs Forge ";
    /** How the line begins that sends a player the address of the draft's page. */
    static final String TABLE_LINK = "Draft in a web browser at this address. It is for your seat only: ";
    static final String TABLE_SHORT = "To type it on the device you joined with, this is enough: ";

    private final int port;
    private final int seats;
    private final boolean limited;
    private final int games;
    private final int ai;
    private final List<String> aiDecks;
    /** The draft or sealed event that comes before the matches, or null. */
    private final HostEvent event;
    /** How many lobbies for two to open when the event is over. */
    int tables;
    /** How long the players have between the line that every seat is ready and the start. The host tests set a shorter one. */
    long startDelayMillis = 3000;
    /** The launcher's two-seat timing log. Other hosts keep the stock GUI. */
    Consumer<String> promptLog = Boolean.getBoolean("forge.agent.promptTiming") ? System.out::println : null;
    /** The event whose decks a match here takes: this host's own once it is over, or the one of {@code --event-id}. */
    volatile String deckEvent;
    /** The tables that are open, by number, and the port of each. */
    final Map<Integer, Integer> openTables = new ConcurrentSkipListMap<>();
    private final List<Process> tableHosts = new CopyOnWriteArrayList<>();
    /** How many players were told that a match is for two, or 0. */
    private int toldTooMany;
    private final FServerManager server = FServerManager.getInstance();
    private final Map<Integer, Deck> refused = new HashMap<>();
    /** The connection in each slot that has been told of the event and the AI seats, by the address it comes from. */
    private final Map<Integer, SocketAddress> told = new HashMap<>();
    private final Set<Integer> deckless = new HashSet<>();
    /** Slots that read as a player's with no client connected, and at how many looks in a row. */
    private final Map<Integer, Integer> absent = new HashMap<>();
    /** For such a slot, who was in the lobby when Forge was last asked to drop its record of the lost client. */
    private final Map<Integer, String> asked = new HashMap<>();
    /** A pool Forge sent to a slot nobody was in, and the name the slot had then. */
    record Missed(Deck pool, String name) { }

    /** The pools of drafters who were not connected when Forge sent them, by slot. Forge hands those to the host. */
    final Map<Integer, Missed> undelivered = new ConcurrentHashMap<>();
    /** Slots seen open since the draft began. The drafter who held one is gone, whoever sits in it later. */
    private final Set<Integer> opened = ConcurrentHashMap.newKeySet();
    /** Set when Forge sends out what the last pick of the draft queued, which ends with the pools. */
    private volatile boolean lastPickSent;
    private ServerGameLobby lobby;
    private volatile boolean stopped;
    /** True once Forge has started the draft or opened the sealed pools. */
    private volatile boolean eventStarted;
    /** True once the event's pools are with the seats. From then on a match is between the seats still in the lobby. */
    private volatile boolean eventOver;
    private DialogScript script;
    /** The page of an event that is drafted on one, or null. */
    private DraftTable table;
    /** Watches one seat for an advising agent, or null. */
    Copilot copilot;
    /** Gives the chat to an agent that helps the players, or null. */
    Helper helper;

    MatchHost(final int port, final int seats, final boolean limited) {
        this(port, seats, limited, 1);
    }

    MatchHost(final int port, final int seats, final boolean limited, final int games) {
        this(port, seats, limited, games, 0, List.of());
    }

    /**
     * @param ai how many of the seats Forge's AI plays
     * @param aiDecks a deck for each AI seat in slot order, as a deck file or a deck name. An AI seat with none gets a precon.
     */
    MatchHost(final int port, final int seats, final boolean limited, final int games, final int ai, final List<String> aiDecks) {
        this(port, seats, limited, games, ai, aiDecks, null);
    }

    /** @param event a draft or sealed event to run before the matches, or null. With one the lobby is a Limited lobby. */
    MatchHost(final int port, final int seats, final boolean limited, final int games, final int ai, final List<String> aiDecks, final HostEvent event) {
        final String problem = seatsProblem(seats, limited, ai, aiDecks.size(), event);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        this.port = port;
        this.seats = seats;
        this.limited = limited || event != null;
        this.games = games;
        this.ai = ai;
        this.aiDecks = List.copyOf(aiDecks);
        this.event = event;
    }

    /** Why a host cannot have these seats, or null. The constructor and {@link HostOptions} both ask here. */
    static String seatsProblem(final int seats, final boolean limited, final int ai, final int aiDecks, final HostEvent event) {
        if (seats < 2 || seats > MAX_SEATS) {
            return "--seats takes 2 to " + MAX_SEATS + ", got " + seats;
        }
        final String problem = aiProblem(seats, limited, ai, aiDecks, event != null);
        return problem != null || event == null ? problem : event.seatsProblem(seats, ai);
    }

    /** Why these AI seats cannot be hosted, or null. */
    static String aiProblem(final int seats, final boolean limited, final int ai, final int aiDecks) {
        return aiProblem(seats, limited, ai, aiDecks, false);
    }

    /** @param event true when a draft or sealed event comes first, where an AI seat drafts or opens a pool like the others */
    static String aiProblem(final int seats, final boolean limited, final int ai, final int aiDecks, final boolean event) {
        if (ai < 0 || ai >= seats) {
            return "--ai takes 0 to " + (seats - 1) + " with " + seats + " seats, so that one seat is left for a player, got " + ai;
        }
        if (aiDecks > ai) {
            return "--ai-deck was given " + aiDecks + " times for " + ai + " AI seats";
        }
        if (event && aiDecks > 0) {
            return "--ai-deck is not available with --draft or --sealed: an AI seat plays the deck it builds from its pool";
        }
        if (ai > 0 && limited && !event) {
            return "--ai is not available with --limited: an AI seat has no pool to build a Limited deck from";
        }
        return null;
    }

    /** Why these tables cannot be hosted, or null. */
    static String tablesProblem(final int tables, final String eventId, final boolean event) {
        if (tables < 0 || tables > MAX_SEATS / 2) {
            return "--tables takes 0 to " + MAX_SEATS / 2 + ", got " + tables;
        }
        if (tables > 0 && !event) {
            return "--tables goes with --draft or --sealed";
        }
        if (eventId != null && event) {
            return "--event-id is for a lobby that plays the decks of an event held elsewhere, so it does not go with --draft or --sealed";
        }
        return null;
    }

    public static void main(final String[] args) throws Exception {
        final HostOptions options;
        try {
            options = HostOptions.parse(args);
        } catch (final IllegalArgumentException e) {
            System.err.println("[match-host] " + e.getMessage());
            System.exit(2);
            return;
        }
        if (options.exitWithParent()) {
            ParentWatch.exitWithParent("[match-host]");
        }
        final int port = options.port();
        final int seats = options.seats();
        final int games = options.games();
        final int ai = options.ai();
        final int tables = options.tables();
        final HostEvent event = options.event();
        final Copilot copilot = options.copilot();
        final Helper helper = options.helper();

        GuiBase.setInterface(new AgentGuiBase());
        System.err.println("[match-host] loading card database");
        FModel.initialize(null, preferences -> {
            preferences.setPref(FPref.LOAD_CARD_SCRIPTS_LAZILY, false);
            preferences.setPref(FPref.UI_LANGUAGE, "en-US");
            return null;
        });
        FModel.getNetPreferences().setPref(FNetPref.UPnP, "NEVER");

        final MatchHost host = new MatchHost(port, seats, options.limited(), games, ai, options.aiDecks(), event);
        host.tables = tables;
        host.deckEvent = options.eventId();
        final ServerGameLobby lobby;
        try {
            lobby = host.open();
        } catch (final IllegalArgumentException e) {
            System.err.println("[match-host] " + e.getMessage());
            System.exit(2);
            return;
        } catch (final Exception | LinkageError e) {
            // Forge throws the BindException of a port in use undeclared, and its threads would keep the process alive.
            // A LinkageError means this jar calls something the Forge build beside it does not have.
            System.err.println("[match-host] could not start on port " + port + ": " + e);
            System.exit(1);
            return;
        }
        host.copilot = copilot;
        if (copilot != null) {
            try {
                copilot.start(lobby);
            } catch (final IOException | RuntimeException e) {
                // The lobby is open by now, and Forge's threads would keep the process alive.
                System.err.println("[match-host] could not start the copilot: " + e);
                host.close();
                System.exit(1);
                return;
            }
        }
        host.helper = helper;
        if (helper != null) {
            try {
                helper.start(lobby);
            } catch (final IOException | RuntimeException e) {
                System.err.println("[match-host] could not start the helper's port: " + e);
                host.close();
                System.exit(1);
                return;
            }
        }
        Runtime.getRuntime().addShutdownHook(new Thread(host::closeOwn, "MatchHost-Shutdown"));
        for (int i = seats - ai; i < seats; i++) {
            System.out.println("MATCH_HOST_AI slot=" + i + " name=" + lobby.getSlot(i).getName() + " deck=" + (event == null ? lobby.getSlot(i).getDeckName() : ""));
        }
        if (event != null) {
            System.out.println(host.eventLine());
        }
        System.out.println("MATCH_HOST_READY port=" + port + " games=" + games + " forge=" + Versions.forge() + " bridge=" + Versions.bridge()
                + (ai > 0 ? " ai=" + ai : "")
                + (event == null ? "" : " event=" + event.formatName())
                + (tables > 0 ? " tables=" + tables : "")
                + (host.table == null ? "" : " table=" + host.table.port())
                + (host.copilot == null ? "" : host.copilot.readyLine())
                + (host.helper == null ? "" : host.helper.readyLine()));
        System.out.flush();
        try {
            host.run();
        } catch (final RuntimeException e) {
            // run() has closed the host. Forge's network threads would keep the process alive.
            System.err.println("[match-host] stopped: " + e);
            System.exit(1);
        }
    }

    /**
     * Sets the lobby to Limited or Constructed. Forge's daily snapshot of 2026-12-22 replaced
     * {@code setLimitedMode(boolean)} with {@code setLimitedType(GameType)}. Before it Forge started every Limited
     * match as {@code GameType.Draft}, which this passes. One jar runs on either, so this looks the method up.
     */
    static void setLimited(final ServerGameLobby lobby, final boolean limited) {
        try {
            try {
                ServerGameLobby.class.getMethod("setLimitedType", GameType.class).invoke(lobby, limited ? GameType.Draft : null);
            } catch (final NoSuchMethodException e) {
                ServerGameLobby.class.getMethod("setLimitedMode", boolean.class).invoke(lobby, limited);
            }
        } catch (final InvocationTargetException e) {
            // The method is there and threw.
            throw new IllegalStateException("Forge could not set its lobby to " + (limited ? "Limited" : "Constructed") + ": " + e.getCause(), e.getCause());
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("this Forge build has no setLimitedType or setLimitedMode on its lobby", e);
        }
    }

    /**
     * Starts the server and a lobby whose slots are open, but for the AI seats, which are the last slots.
     * An AI deck that cannot be found or is not legal here is an IllegalArgumentException, before the server starts.
     * So is an event whose product Forge cannot set up, and the server is stopped again.
     */
    ServerGameLobby open() {
        final List<Deck> decks = new ArrayList<>();
        final List<String> sources = new ArrayList<>();
        if (event != null) {
            // Before the server starts: a set in no block is found here.
            script = event.script();
        }
        for (int i = 0; event == null && i < ai; i++) {
            final Deck deck = i < aiDecks.size() ? aiDeck(aiDecks.get(i)) : randomPrecon();
            decks.add(deck);
            sources.add(i < aiDecks.size() ? "" : ", picked at random from Forge's precons");
        }
        // Forge takes the games per match from this preference when a match starts (HostedMatch.getDefaultRules).
        // It is set for this process only. Forge saves the preferences file when it imports a cube, and
        // withOwnPreferences keeps this out of that.
        FModel.getPreferences().setPref(FPref.UI_MATCHES_PER_GAME, String.valueOf(games));
        // A match with one human in it asks for the player name in a dialog when this preference is blank, and
        // saves the preferences file (HostedMatch.startGame). The host has no player of its own to name.
        if (ai > 0 && FModel.getPreferences().getPref(FPref.PLAYER_NAME).isBlank()) {
            FModel.getPreferences().setPref(FPref.PLAYER_NAME, "Host");
        }
        lobby = new ServerGameLobby();
        server.startServer(port);
        server.setLobby(lobby);
        server.setLobbyListener(listener());
        lobby.setListener(new IUpdateable() {
            @Override
            public void update(final boolean fullUpdate) {
                // Forge keeps a slot's deck when its player leaves, and the next player to take the slot would hold it.
                for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
                    final LobbySlot slot = lobby.getSlot(i);
                    if (slot.getType() == LobbySlotType.OPEN && slot.getDeck() != null) {
                        slot.setDeck(null);
                        slot.setDeckName(null);
                    }
                    if (slot.getType() == LobbySlotType.OPEN) {
                        opened.add(i);
                        // Nor does the next player get the pool of a drafter who did not come back.
                        synchronized (undelivered) {
                            undelivered.remove(i);
                        }
                    }
                }
                server.updateLobbyState();
            }

            @Override
            public void update(final int slot, final LobbySlotType type) {
            }
        });
        // Forge gives the host the first slot. This host does not play, so the first player to join takes it.
        final LobbySlot first = lobby.getSlot(0);
        first.setType(LobbySlotType.OPEN);
        first.setName("");
        first.setIsReady(false);
        while (lobby.getNumberOfSlots() < seats) {
            lobby.addSlot();
        }
        // What the desktop lobby sends for a slot switched to AI: the type, a generated name and the deck
        // (PlayerPanel.radioMouseAdapter, VLobby.fireDeckChangeListener). Forge reads an AI slot as ready.
        final List<String> names = new ArrayList<>();
        for (int i = 0; i < ai; i++) {
            final int index = seats - ai + i;
            final LobbySlot slot = lobby.getSlot(index);
            // In an event the AI builds its deck from the pool it drafts or opens.
            final Deck deck = event == null ? decks.get(i) : null;
            final String name = NameGenerator.getRandomName("Any", "Any", names);
            names.add(name);
            slot.setType(LobbySlotType.AI);
            slot.setName(name);
            if (deck != null) {
                slot.setDeck(deck);
                slot.setDeckName(deck.getName());
            }
            // With no profile on the slot Forge uses the AI profile preference, and saves the preferences
            // file when that names no profile (GamePlayerUtil.createAiPlayer). The file is not this host's to write.
            final String profile = FModel.getPreferences().getPref(FPref.UI_CURRENT_AI_PROFILE);
            if (!AiProfileUtil.getProfilesDisplayList().contains(profile)) {
                slot.setAiProfile(FPref.UI_CURRENT_AI_PROFILE.getDefault());
            }
            log("slot " + index + " is Forge AI " + name + (deck == null ? ", which takes part in the event" : " with the deck " + deck.getName() + sources.get(i))
                    + ", AI profile " + (slot.getAiProfile() == null ? profile : slot.getAiProfile()));
        }
        setLimited(lobby, limited);
        if (deckEvent != null) {
            // Forge's desktop lists an event's decks in a Limited lobby only when the lobby names the event.
            lobby.selectEventForMatch(deckEvent, true);
        }
        if (event != null) {
            try {
                withOwnPreferences(this::configureEvent);
            } catch (final RuntimeException e) {
                if (table != null) {
                    table.stop();
                }
                server.stopServer();
                releaseDialogs();
                throw e;
            }
        }
        return lobby;
    }

    /**
     * Runs a step with the preferences as they are in the machine's file, and puts this process's own settings
     * back after it. An import from CubeCobra saves every preference (CubeImporter.parseFromURL), and the host's
     * games per match, language and player name are not the machine's to keep.
     */
    static void withOwnPreferences(final Runnable step) {
        final ForgePreferences here = FModel.getPreferences();
        final ForgePreferences file = new ForgePreferences();
        final Map<FPref, String> changed = new HashMap<>();
        for (final FPref pref : FPref.values()) {
            if (!here.getPref(pref).equals(file.getPref(pref))) {
                changed.put(pref, here.getPref(pref));
                here.setPref(pref, file.getPref(pref));
            }
        }
        try {
            step.run();
        } finally {
            changed.forEach(here::setPref);
        }
    }

    /**
     * Sets the event up in the lobby as the desktop host's event dialog does (CLobby.openEventConfigDialog): the
     * event, the product, the pod and pick rule, the clocks. Forge asks for the product in dialogs, which
     * {@link DialogScript} answers.
     */
    private void configureEvent() {
        final AgentGuiBase gui = (AgentGuiBase) GuiBase.getInterface();
        if (!event.isDraft() && event.poolType() == LimitedPoolType.Custom) {
            rehearseSealedPools(gui);
        }
        // It stays for the life of the host: a message Forge would show in a dialog is logged.
        gui.script = script;
        lobby.createEvent(event.format);
        final boolean configured;
        try {
            final BoosterDraft draft = event.isDraft() && event.table == null ? buildDraft() : null;
            configured = lobby.configureEvent(event.poolType(), draft, event.timer, event.grace);
        } catch (final IllegalArgumentException e) {
            throw e;
        } catch (final RuntimeException e) {
            // Forge's own complaint about the product, such as a block with a number of packs it has no sealed pool for.
            throw new IllegalArgumentException("Forge could not set up the " + event.formatName() + " event: " + e.getMessage() + " " + script.problem(), e);
        }
        if (!configured) {
            throw new IllegalArgumentException("Forge could not set up the " + event.formatName() + " event. " + script.problem());
        }
        if (!script.unused().isEmpty()) {
            throw new IllegalArgumentException("Forge did not ask for these choices: " + String.join("; ", script.unused())
                    + ". It set up " + lobby.getCurrentEvent().getProductDescription() + ".");
        }
        script.setUpDone();
        if (event.table != null) {
            openTable();
        }
        if (lobby.getCurrentEvent().getDraft() instanceof SequenceDraft sequence) {
            // What a seat and a Forge client read as the product, and how either tells the draft from a booster draft.
            lobby.getCurrentEvent().setProductDescription(sequence.description());
        }
    }

    /**
     * Deals a draft that is made on a web page and serves the page. For Forge the event is a booster draft with no
     * draft object: it keeps the slot of a player who drops while the event reads DRAFTING, and has no packs to send.
     */
    private void openTable() {
        final SequenceDraft.Deal deal = SequenceDraft.deal(event.table.title, event.table.cards, event.answers.get(0));
        try {
            table = DraftTable.open(event.table, event.table.deal(deal.cards()), deal.cube(), event.rulesLine(), tablePort(port));
        } catch (final IOException e) {
            throw new IllegalArgumentException("the draft's page could not be served: " + e.getMessage(), e);
        }
        lobby.getCurrentEvent().setProductDescription(SequenceDraft.DESCRIBED + event.table.title + ": " + deal.cube());
    }

    /** The port after the host's. Not the one a bridge on this machine takes when it is given none, and 0, which is any free port, past the last. */
    static int tablePort(final int hostPort) {
        final int next = hostPort + 1 == AgentMain.DEFAULT_PORT ? hostPort + 2 : hostPort + 1;
        return next > 65535 ? 0 : next;
    }

    /**
     * A cube marked singleton gives out each card once, and Forge fails part way through the pools when it runs
     * out (UnOpenedProduct.getBoosterPack), with some players holding a pool. This opens a pool for every seat
     * from a second copy of the product first. A cube Forge cannot set up at all is left to the real set-up to refuse.
     */
    private void rehearseSealedPools(final AgentGuiBase gui) {
        final DialogScript before = gui.script;
        gui.script = event.script();
        final SealedCardPoolGenerator rehearsal;
        try {
            rehearsal = new SealedCardPoolGenerator(event.poolType());
        } catch (final RuntimeException e) {
            return;
        } finally {
            gui.script = before;
        }
        if (rehearsal.isEmpty()) {
            return;
        }
        try {
            for (int i = 0; i < seats; i++) {
                rehearsal.getCardPool(false);
            }
        } catch (final RuntimeException e) {
            throw new IllegalArgumentException("The cube " + rehearsal.getProductName() + " does not hold a sealed pool for each of " + seats
                    + " seats. Forge: " + e.getMessage() + ". Host fewer seats or give a lower --choose.", e);
        }
    }

    /** The draft with its product, pod size and pick rule, before any seat is in it. */
    private BoosterDraft buildDraft() {
        if (event.variant != null) {
            // Dealt from the cube here, with two seats and its own rule for who picks.
            return SequenceDraft.fromCube(event.variant, event.answers.get(0)).withRules(event.rulesLine());
        }
        final BoosterDraft draft = BoosterDraft.createDraftForNetwork(event.poolType());
        if (draft == null) {
            throw new IllegalArgumentException("Forge could not set up the draft. " + script.problem());
        }
        if (draft.getNumRounds() == 0) {
            // Forge returns a draft with no packs when it finds no cube to offer.
            throw new IllegalArgumentException("Forge set up a draft with no packs. " + script.problem());
        }
        final int pod = event.pod != 0 ? event.pod : Math.max(draft.getPodSize(), seats);
        draft.setPodSize(pod);
        draft.setDoublePick(ForgeDraft.defaultPicks(draft, pod));
        return draft;
    }

    /** What the event is, for the program that started the host: one line of key=value, the product last since it has spaces. */
    String eventLine() {
        final NetworkEvent e = lobby.getCurrentEvent();
        return "MATCH_HOST_EVENT format=" + event.formatName() + " id=" + e.getEventId()
                + (e.getDraft() == null ? "" : " pod=" + e.getDraft().getPodSize() + " timer=" + e.getPickTimerSeconds())
                + (event.variant == null ? "" : " variant=" + event.variant.option())
                + (event.table == null ? "" : " variant=" + event.table.option())
                + " product=" + e.getProductDescription();
    }

    /** What the event is, for a player who joins. */
    private String eventNotice() {
        final NetworkEvent e = lobby.getCurrentEvent();
        final String start = eventStarted ? " It is under way."
                : " It starts when " + (seats - ai) + " player" + (seats - ai == 1 ? " has" : "s have") + " joined and readied. No deck is needed to ready.";
        if (event.table != null) {
            return AgentSession.EVENT_NOTICE + "a two-player draft on a web page, from the cube " + event.answers.get(0) + ". " + event.rulesLine() + start;
        }
        if (e.getDraft() == null) {
            return AgentSession.EVENT_NOTICE + "a sealed event, " + e.getProductDescription() + "." + start;
        }
        final String clock = e.getPickTimerSeconds() > 0 ? " Each pick has " + e.getPickTimerSeconds() + " seconds." : " Picks have no clock.";
        if (e.getDraft() instanceof SequenceDraft sequence) {
            return AgentSession.EVENT_NOTICE + "a two-player draft from the cube " + sequence.cube() + ". " + event.rulesLine() + clock + start;
        }
        final int pod = e.getDraft().getPodSize();
        final int drafters = pod - seats;
        return AgentSession.EVENT_NOTICE + "a booster draft, " + e.getProductDescription() + ", in a pod of " + pod + "."
                + (drafters > 0 ? " Forge's AI drafts in " + drafters + " seat" + (drafters == 1 ? "" : "s") + " and does not play afterwards." : "")
                + clock
                + start;
    }

    /** The deck in a file, as the bridge's {@code deckFile} reads it, or the saved deck or precon of that name. */
    Deck aiDeck(final String given) {
        Deck deck = new java.io.File(given).isFile() ? AgentBridge.readDeckFile(given) : AgentBridge.savedDeck(given);
        if (deck == null) {
            for (final PreconDeck precon : QuestController.getPrecons()) {
                if (precon.getName().equalsIgnoreCase(given)) {
                    deck = precon.getDeck();
                    break;
                }
            }
        }
        if (deck == null) {
            throw new IllegalArgumentException("--ai-deck: no deck file at '" + given + "' and no deck of that name in network-events, constructed or Forge's precons");
        }
        final String problem = FModel.getPreferences().getPrefBoolean(FPref.ENFORCE_DECK_LEGALITY) ? format().getDeckConformanceProblem(deck) : null;
        if (problem != null) {
            throw new IllegalArgumentException("--ai-deck: " + deck.getName() + " is not legal here: " + problem);
        }
        return deck;
    }

    private Deck randomPrecon() {
        final List<Deck> legal = new ArrayList<>();
        for (final PreconDeck precon : QuestController.getPrecons()) {
            if (format().getDeckConformanceProblem(precon.getDeck()) == null) {
                legal.add(precon.getDeck());
            }
        }
        if (legal.isEmpty()) {
            throw new IllegalArgumentException("--ai: Forge's precons have no deck that is legal here. Give one with --ai-deck");
        }
        return legal.get(MyRandom.getRandom().nextInt(legal.size()));
    }

    private DeckFormat format() {
        return limited ? DeckFormat.Limited : GameType.Constructed.getDeckFormat();
    }

    /**
     * Opens the slot of a player who has no connection. A player who lost the connection during the draft and
     * was not back when it ended is one. Forge picked for them, kept their slot and sent their pool to nobody,
     * so the others would be left waiting on it.
     *
     * <p>The first look only notes the slot: a slot reads REMOTE a moment before Forge maps a joining client to
     * it. The second asks Forge to drop the record it keeps of the lost client, and either that or the player's
     * login takes the record, never both. The host does not open a slot itself, which it could not do in one
     * step with a login. A slot Forge does not open is left, and Forge is asked again when the lobby changes.
     */
    private void freeAbsentPlayers() {
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            final LobbySlot slot = lobby.getSlot(i);
            if (slot.getType() != LobbySlotType.REMOTE || server.getClientBySlotIndex(i) != null) {
                absent.remove(i);
                asked.remove(i);
                continue;
            }
            final int looks = absent.merge(i, 1, Integer::sum);
            final String lobbyNow = whoIsHere();
            if (looks == 1 || lobbyNow.equals(asked.get(i))) {
                continue;
            }
            asked.put(i, lobbyNow);
            final String name = slot.getName();
            final boolean poolless = undelivered.containsKey(i);
            // Forge keeps the lost client under its login name and gives a login with that name the old slot
            // back, whoever holds the slot by then. Its /skipreconnect drops that record and opens the slot.
            String answer = askForge("/skipreconnect " + name);
            if (answer != null && answer.startsWith("No disconnected player named") && nobodyIn(i)) {
                // The record is not under the slot's name when the player renamed the slot, or when the name
                // starts or ends with a space, which Forge trims from the command. With one lost client Forge
                // needs no name.
                answer = askForge("/skipreconnect");
            }
            if (nobodyIn(i)) {
                // Two lost clients Forge cannot be told apart by name, or none on record for the slot.
                log("slot " + i + " is left to " + name + ", who is not connected. Forge answered: " + answer);
            }
            if (lobby.getSlot(i).getType() != LobbySlotType.REMOTE) {
                absent.remove(i);
                asked.remove(i);
                say(name + (poolless ? " was not connected when the draft ended and has no pool." : " is not connected.") + " The slot is open again.");
            }
        }
    }

    /** Each slot's type and whether a client is in it. */
    private String whoIsHere() {
        final StringBuilder here = new StringBuilder();
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            here.append(lobby.getSlot(i).getType()).append(server.getClientBySlotIndex(i) == null ? "- " : "+ ");
        }
        return here.toString();
    }

    private boolean nobodyIn(final int i) {
        return lobby.getSlot(i).getType() == LobbySlotType.REMOTE && server.getClientBySlotIndex(i) == null;
    }

    /**
     * The server's lobby listener, which on a desktop host is its lobby screen. Forge calls it unchecked when a
     * player's connection breaks during a match (FServerManager.DeregisterClientHandler.channelInactive).
     */
    private static class NoScreen implements ILobbyListener {
        @Override
        public void message(final String source, final String message, final ChatMessage.MessageType type) {
        }

        @Override
        public void update(final GameLobbyData state, final int slot) {
        }

        @Override
        public void close() {
        }

        @Override
        public ClientGameLobby getLobby() {
            return null;
        }
    }

    /** The listener between host commands: it gives the chat to the helper, when there is one. */
    private ILobbyListener listener() {
        return new NoScreen() {
            @Override
            public void message(final String source, final String message, final ChatMessage.MessageType type) {
                final Helper h = helper;
                if (h != null) {
                    h.heard(source, message);
                }
            }
        };
    }

    /** Gives Forge a host command and returns what it said in chat, which is how it answers one. */
    private String askForge(final String command) {
        final String[] said = new String[1];
        server.setLobbyListener(new NoScreen() {
            @Override
            public void message(final String source, final String message, final ChatMessage.MessageType type) {
                said[0] = message;
            }
        });
        try {
            server.handleCommand(command);
        } catch (final RuntimeException e) {
            // Forge finds the record and then takes it, and a login in between leaves it nothing to take.
            log("a player logged in again as the host asked Forge to drop a slot: " + e);
        } finally {
            server.setLobbyListener(listener());
        }
        return said[0];
    }

    /**
     * Forge sent a pool to a slot nobody was in, which hands it to the host without the slot. The cards say whose
     * it is. Two drafters can hold the same cards, so a drafter with nobody in the slot is taken first.
     */
    private void poolWentToNobody(final Deck pool) {
        final NetworkEvent e = lobby.getCurrentEvent();
        final List<LimitedPlayer> players = e.getDraft().getAllPlayers();
        for (final boolean absentOnly : new boolean[] {true, false}) {
            for (final EventParticipant p : e.getParticipants()) {
                final int slot = p.getLobbySlotIndex();
                if (p.isAI() || slot < 0 || undelivered.containsKey(slot) || (absentOnly && server.getClientBySlotIndex(slot) != null)
                        || !players.get(p.getSeatIndex()).getDeck().getAllCardsInASinglePool().equals(pool.getAllCardsInASinglePool())) {
                    continue;
                }
                // With the lobby listener, which takes the pool of a slot that opens: an open slot gets none.
                synchronized (undelivered) {
                    if (lobby.getSlot(slot).getType() == LobbySlotType.REMOTE) {
                        undelivered.put(slot, new Missed(pool, lobby.getSlot(slot).getName()));
                    }
                }
                return;
            }
        }
        log("Forge sent a pool to nobody, and it matches no drafter's picks");
    }

    /**
     * Sends a drafter who is back the pool Forge sent while they were away. Forge sends a pool once, and a
     * player who comes back to a finished draft gets nothing from it (BoosterDraftHost.onSeatReconnected).
     * This runs once the draft is out of the phase DRAFTING, where a player who leaves gives up the slot, so a
     * send that fails has nobody left to go to.
     */
    private void deliverMissedPools() {
        for (final Map.Entry<Integer, Missed> entry : undelivered.entrySet()) {
            final int i = entry.getKey();
            final Missed missed = entry.getValue();
            final LobbySlot slot = lobby.getSlot(i);
            if (slot.getType() != LobbySlotType.REMOTE || !missed.name().equals(slot.getName())) {
                // The slot opened, and is another player's if it is taken again.
                undelivered.remove(i, missed);
                continue;
            }
            final RemoteClient client = server.getClientBySlotIndex(i);
            if (client != null && undelivered.remove(i, missed)) {
                client.send(new ReceiveEventPoolEvent(lobby.getCurrentEvent().getEventId(), missed.pool()));
                if (table != null) {
                    table.lobbyStatus(i, port, DraftTable.LobbyStatus.SENT);
                }
                say(missed.name() + " is back and was sent the pool from the draft.");
            }
        }
    }

    /**
     * Whether a thread is running code of the class. Forge's draft host sends the pools after it lets go of its
     * lock, from the call that made the last pick, and has nothing else to say when they are sent.
     */
    static boolean threadInside(final Class<?> type) {
        for (final StackTraceElement[] stack : Thread.getAllStackTraces().values()) {
            for (final StackTraceElement frame : stack) {
                if (frame.getClassName().startsWith(type.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * A seat is still ready from before the event. Readying again says its deck is built. This runs as soon as
     * the pools are out, and a seat that set its deck before it is unreadied all the same.
     */
    private void unreadyPlayers() {
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            if (lobby.getSlot(i).getType() == LobbySlotType.REMOTE) {
                lobby.applyToSlot(i, UpdateLobbyPlayerEvent.isReadyUpdate(false));
            }
        }
    }

    /** A time as a chat line says it: "3 seconds", "1 second", "0.3 seconds". */
    static String seconds(final long millis) {
        final String count = millis % 1000 == 0 ? String.valueOf(millis / 1000) : String.valueOf(millis / 1000.0);
        return count + (millis == 1000 ? " second" : " seconds");
    }

    /** Returns when every open slot is taken and ready and the players have had notice that the event starts, or the host is stopped. */
    private void gatherPlayers(final String what) throws InterruptedException {
        while (!stopped) {
            tellJoiners();
            if (!everySlotTaken() || lobby.findFirstUnreadySlot() != null) {
                Thread.sleep(POLL_MILLIS);
                continue;
            }
            say("Every seat is ready. The " + what + " starts in " + seconds(startDelayMillis) + ".");
            Thread.sleep(startDelayMillis);
            // A player who took a seat during the wait starts the event too, and is told what it is first.
            tellJoiners();
            if (stopped || (everySlotTaken() && lobby.findFirstUnreadySlot() == null)) {
                break;
            }
        }
    }

    /**
     * Runs the event: waits until every open slot is taken and ready, starts it as the desktop host's Start
     * Event button does (CLobby.startEvent), and returns once each seat has its pool.
     */
    private void runEvent() throws InterruptedException {
        final NetworkEvent e = lobby.getCurrentEvent();
        final String what = event.isDraft() ? "draft" : "sealed event";
        gatherPlayers(what);
        if (stopped) {
            return;
        }
        if (copilot != null) {
            // Before the pools go out, as before a match.
            copilot.install();
        }
        for (int i = 1, next = port + FIRST_TABLE; i <= tables; i++, next++) {
            next = freePort(next);
            openMatchTable(i, next, e.getEventId());
        }
        final Map<Integer, Deck> aiDecks;
        if (event.table != null) {
            while (!stopped && !seatTable(e)) {
                say("A player left as the draft was starting. It starts when every seat is taken and ready again.");
                gatherPlayers(what);
            }
            if (stopped) {
                return;
            }
            runTable(e);
            if (stopped) {
                return;
            }
            aiDecks = Map.of();
        } else {
            aiDecks = event.isDraft() ? runDraft(e) : runSealed(e);
            if (aiDecks == null) {
                return;
            }
        }
        log(what + " finished, pools sent");
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            final LobbySlot slot = lobby.getSlot(i);
            final Deck deck = aiDecks.get(i);
            if (deck != null) {
                slot.setDeck(deck);
                slot.setDeckName(deck.getName());
                log("slot " + i + ", Forge AI " + slot.getName() + ", built a deck of " + deck.getMain().countAll() + " cards");
            }
        }
        deckEvent = e.getEventId();
        eventOver = true;
        // The desktop host does this when its own pool arrives. It tells the seats which event the match is for.
        lobby.selectEventForMatch(e.getEventId(), true);
        say("The " + what + " is over and each player has a pool. Build a deck of at least 40 cards from it. "
                + (tableHosts.stream().anyMatch(Process::isAlive) ? "Matches are for two players, at tables whose addresses come in this chat. "
                : "Ready up to play here. A match is for two players and starts when every player still in this lobby is ready, "
                + "so leave the lobby to play somewhere else."));
        openTables.forEach(this::sayTable);
    }

    /**
     * Runs a booster draft from Forge's start of it until each seat has its pool. Returns the deck each AI seat built
     * from its picks, by slot, or null when the host was stopped first.
     */
    private Map<Integer, Deck> runDraft(final NetworkEvent e) throws InterruptedException {
        final BoosterDraft draft = e.getDraft();
        server.setDraftHandler(new IDraftEventHandler() {
            @Override
            public void draftPackArrived(final int seatIndex, final List<PaperCard> pack, final int packNumber, final int pickNumber, final int timerDurationSeconds) {
            }

            @Override
            public void draftSeatPicked(final int seatIndex, final int[] seatQueueDepths) {
                // Forge tells every seat of the last pick and then sends the pools, in one go. No seat has a
                // pack left after the last pick of a round, and the next round's packs go out with that news,
                // so with the draft finished it is the last pick of the draft.
                final BoosterDraftHost draftHost = lobby.getDraftHost();
                if (draftHost != null && draftHost.isFinished() && Arrays.stream(seatQueueDepths).allMatch(depth -> depth == 0)) {
                    lastPickSent = true;
                }
            }

            @Override
            public void draftAutoPicked(final int seatIndex, final PaperCard card, final int packNumber, final int pickInPack) {
            }

            @Override
            public void receiveEventPool(final String eventId, final Deck pool) {
                poolWentToNobody(pool);
            }
        });
        opened.clear();
        if (lobby.startDraftEvent() == null) {
            throw new IllegalStateException("Forge did not start the draft. " + script.problem());
        }
        eventStarted = true;
        // So that each seat's client reads that the draft is on, also a seat with no pack yet.
        sendLobby();
        final StringBuilder seating = new StringBuilder();
        for (final EventParticipant p : e.getParticipants()) {
            seating.append(' ').append(p.getSeatIndex()).append('=').append(p.getName());
        }
        log("draft started, seats:" + seating);
        while (!stopped && !lobby.getDraftHost().isFinished()) {
            // A player who comes back in a new client is told what the event is again.
            tellJoiners();
            // A player who leaves while Forge starts the draft, before it is in the phase DRAFTING, has
            // the slot opened and the draft is not told (FServerManager.channelInactive). The draft would
            // wait for that seat's pick, also when another player has taken the slot since, who was not
            // sent the pack. Telling it again of a seat it knows is gone does nothing.
            for (final EventParticipant p : e.getParticipants()) {
                if (p.isHuman() && opened.contains(p.getLobbySlotIndex())) {
                    lobby.getDraftHost().onSeatDisconnected(p.getSeatIndex());
                }
            }
            Thread.sleep(POLL_MILLIS);
        }
        if (stopped) {
            return null;
        }
        // The draft reads finished before Forge has built the pools (BoosterDraftHost.addFinishDraft). It
        // builds them holding the draft host's lock and sends them after it lets go, each to whoever is in
        // the slot by then. The lobby changes below wait for the lock and then for that call to return.
        synchronized (lobby.getDraftHost()) {
            log("draft finished");
        }
        while (!stopped && threadInside(BoosterDraftHost.class)) {
            Thread.sleep(POLL_MILLIS);
        }
        if (stopped) {
            return null;
        }
        if (!lastPickSent) {
            // Forge reads finished before it has run the cards that act after a draft and built the pools.
            // If that fails, nothing the last pick queued is sent.
            throw new IllegalStateException("Forge finished the draft and did not send the pools. Its log has the error.");
        }
        poolsAreOut(e);
        final Map<Integer, Deck> aiDecks = new HashMap<>();
        final CardEdition lands = IBoosterDraft.LAND_SET_CODE[0];
        final List<LimitedPlayer> players = draft.getAllPlayers();
        for (final EventParticipant p : e.getParticipants()) {
            if (p.isAI() && p.getLobbySlotIndex() >= 0 && players.get(p.getSeatIndex()) instanceof LimitedPlayerAI drafter) {
                aiDecks.put(p.getLobbySlotIndex(), drafter.buildDeck(lands == null ? null : lands.getCode()));
            }
        }
        return aiDecks;
    }

    /** Opens the sealed pools. Returns the deck each AI seat built from its pool, by slot. */
    private Map<Integer, Deck> runSealed(final NetworkEvent e) {
        lobby.startSealedEvent();
        eventStarted = true;
        unreadyPlayers();
        final Map<Integer, Deck> aiDecks = new HashMap<>();
        // Forge sends a sealed pool to each player and none to an AI slot, so an AI slot's pool is opened here.
        final SealedCardPoolGenerator generator = e.getSealedGenerator();
        for (final EventParticipant p : e.getParticipants()) {
            if (p.isAI() && p.getLobbySlotIndex() >= 0) {
                final CardPool pool = generator.getCardPool(false);
                aiDecks.put(p.getLobbySlotIndex(), new SealedDeckBuilder(pool.toFlatList()).buildDeck(generator.getLandSetCode()));
            }
        }
        return aiDecks;
    }

    /**
     * Moves the event on once each connected seat has been sent its pool, and unreadies the players. Forge 2.0.16
     * leaves a finished draft in the phase DRAFTING, and while it reads that a player who leaves keeps the slot for a
     * reconnect that the draft no longer waits for (FServerManager.channelInactive). In the phase a sealed event ends
     * in, a player who leaves frees the slot.
     */
    private void poolsAreOut(final NetworkEvent e) throws InterruptedException {
        e.setPhase(EventPhase.POOL_DISTRIBUTION);
        deliverMissedPools();
        freeAbsentPlayers();
        Thread.sleep(POLL_MILLIS);
        deliverMissedPools();
        freeAbsentPlayers();
        unreadyPlayers();
    }

    /**
     * Starts a host for two players with the decks of this event. It is a process
     * of its own, because Forge has one server and one lobby to a process, and it ends with this one. It starts with
     * the event, because it takes most of a minute to load the cards, and the players hear of it when the event is over.
     */
    private void openMatchTable(final int number, final int tablePort, final String eventId) {
        final List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        for (final String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (arg.startsWith("-X") || arg.startsWith("-D")) {
                command.add(arg);
            }
        }
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), MatchHost.class.getName(), "--port", String.valueOf(tablePort),
                "--seats", "2", "--games", String.valueOf(games), "--event-id", eventId, ParentWatch.FLAG));
        final Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (final IOException e) {
            say("Table " + number + " could not be opened: " + e.getMessage());
            return;
        }
        tableHosts.add(process);
        if (stopped) {
            process.destroy();
            return;
        }
        final Thread reader = new Thread(() -> {
            try (BufferedReader lines = process.inputReader()) {
                for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                    // To stderr, so that what starts this host finds one ready line on stdout.
                    System.err.println("[table " + number + "] " + line);
                    if (line.startsWith("MATCH_HOST_READY")) {
                        openTables.put(number, tablePort);
                        if (eventOver) {
                            sayTable(number, tablePort);
                        }
                    }
                }
            } catch (final IOException e) {
                log("table " + number + ": " + e);
            }
            // The players hear of a table once it is ready and the event is over.
            final boolean announced = openTables.remove(number) != null && eventOver;
            if (announced && !stopped) {
                say("Table " + number + " has closed.");
            } else if (!stopped) {
                log("table " + number + " ended before the players were told of it");
            }
        }, "MatchHost-Table-" + number);
        reader.setDaemon(true);
        reader.start();
    }

    /** The first port from this one on that nothing listens on. */
    private static int freePort(final int from) {
        for (int p = from; p < 65_535; p++) {
            try (ServerSocket socket = new ServerSocket(p)) {
                return p;
            } catch (final IOException e) {
                log("port " + p + " is in use");
            }
        }
        return from;
    }

    /** Tells each player in the lobby where a table is, with this machine's address as that player reaches it. */
    private void sayTable(final int number, final int tablePort) {
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            final RemoteClient client = server.getClientBySlotIndex(i);
            if (client != null && client.getRemoteAddress() != null) {
                tell(i, tableLine(number, tablePort, client.getRemoteAddress()));
            }
        }
    }

    private static String tableLine(final int number, final int port, final SocketAddress player) {
        return "Table " + number + " is open at " + DraftTable.addressFor(player) + " port " + port
                + ". To play there, build your deck, leave this lobby and join that address.";
    }

    /**
     * Seats the two players at random. Forge keeps the slot of a player who drops from the phase DRAFTING on, and
     * opens it for one who dropped before, which can be as this runs. False when that has happened: the seat is
     * then nobody's, or the next player's, who was told another code.
     */
    private boolean seatTable(final NetworkEvent e) throws InterruptedException {
        opened.clear();
        lobby.populateParticipants();
        lobby.shuffleSeatPositions();
        e.setPhase(EventPhase.DRAFTING);
        Thread.sleep(POLL_MILLIS);
        if (e.getParticipants().size() == 2 && opened.isEmpty() && everySlotTaken()) {
            return true;
        }
        e.setPhase(EventPhase.LOBBY_GATHER);
        return false;
    }

    /**
     * Runs a draft on its page once the players are seated: waits for the last move, and sends each player the pool
     * as Forge sends one. A player whose connection to the lobby is gone then has the event's grace to return.
     */
    private void runTable(final NetworkEvent e) throws InterruptedException {
        final Map<Integer, Integer> seatOfSlot = new HashMap<>();
        final String[] names = new String[2];
        for (final EventParticipant p : e.getParticipants()) {
            seatOfSlot.put(p.getLobbySlotIndex(), p.getSeatIndex());
            names[p.getSeatIndex()] = p.getName();
        }
        eventStarted = true;
        if (copilot != null) {
            copilot.watchTable(table);
        }
        updateTableConnections();
        table.start(seatOfSlot, List.of(names));
        sendLobby();
        say("The draft has started. Seat 1 is " + names[0] + " and seat 2 is " + names[1] + ". Draft on the web page whose address the host sent you here.");
        while (!stopped && !table.over()) {
            tellJoiners();
            updateTableConnections();
            Thread.sleep(POLL_MILLIS);
        }
        final long until = System.currentTimeMillis() + event.grace * 1000L;
        boolean waiting = false;
        while (!stopped && someoneAway() && System.currentTimeMillis() < until) {
            if (!waiting) {
                waiting = true;
                say("The last card is drafted. The pools go out when both players are connected to this lobby, or in " + event.grace + " seconds.");
            }
            updateTableConnections();
            // A bridge that comes back takes the event's notice as the sign that it is seated.
            tellJoiners();
            Thread.sleep(POLL_MILLIS);
        }
        if (stopped) {
            return;
        }
        tellJoiners();
        for (final EventParticipant p : e.getParticipants()) {
            final int slot = p.getLobbySlotIndex();
            final Deck pool = new Deck(NetworkEvent.poolNameFor(e));
            pool.getOrCreate(DeckSection.Sideboard).add(table.pool(p.getSeatIndex()));
            NetworkEvent.setEventTags(pool, e);
            final RemoteClient client = server.getClientBySlotIndex(slot);
            if (client != null) {
                client.send(new ReceiveEventPoolEvent(e.getEventId(), pool));
                table.lobbyStatus(slot, port, DraftTable.LobbyStatus.SENT);
            } else {
                table.lobbyStatus(slot, port, DraftTable.LobbyStatus.MISSED);
                // With the lobby listener, as in poolWentToNobody.
                synchronized (undelivered) {
                    if (lobby.getSlot(slot).getType() == LobbySlotType.REMOTE) {
                        undelivered.put(slot, new Missed(pool, lobby.getSlot(slot).getName()));
                    }
                }
                log("slot " + slot + ", " + p.getName() + ", is not connected and was not sent the pool");
            }
        }
        // As after a draft in Forge: from here a player who leaves frees the slot.
        poolsAreOut(e);
    }

    /** A browser can still draft when the OS has suspended the player's Forge connection. */
    private void updateTableConnections() {
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            table.lobbyStatus(i, port, server.getClientBySlotIndex(i) == null
                    ? DraftTable.LobbyStatus.AWAY : DraftTable.LobbyStatus.CONNECTED);
        }
    }

    /** Whether a slot is a player's and no client is in it. */
    private boolean someoneAway() {
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            if (nobodyIn(i)) {
                return true;
            }
        }
        return false;
    }

    private boolean everySlotTaken() {
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            if (lobby.getSlot(i).getType() == LobbySlotType.OPEN) {
                return false;
            }
        }
        return true;
    }

    /** Runs the event if there is one, then starts a match each time the seats are ready, until {@link #close}. */
    void run() throws InterruptedException {
        try {
            if (event != null) {
                runEvent();
            }
            runMatches();
        } catch (final RuntimeException e) {
            // No lobby is left open that nothing drives.
            close();
            throw e;
        }
    }

    private void runMatches() throws InterruptedException {
        // After a match, the seats still read as ready until they leave it, so the next match waits for one to unready.
        boolean played = false;
        while (!stopped) {
            tellJoiners();
            if (eventOver && lobby.getHostedMatch() == null) {
                // A player who dropped as the draft ended, or during a match that is now over, holds a slot
                // nobody is in, and the next match would wait on it.
                deliverMissedPools();
                freeAbsentPlayers();
            }
            final boolean ready = lobby.getHostedMatch() == null && seatsReady();
            if (played && lobby.getHostedMatch() == null && !ready) {
                played = false;
            }
            if (played || !ready) {
                Thread.sleep(POLL_MILLIS);
                continue;
            }
            say("Every seat is ready. The match starts in " + seconds(startDelayMillis) + ".");
            Thread.sleep(startDelayMillis);
            if (stopped || !seatsReady()) {
                continue;
            }
            if (copilot != null) {
                copilot.install();
            }
            if (promptLog != null && seats == 2 && ai == 0) {
                final RemoteClient first = server.getClientBySlotIndex(0);
                final RemoteClient second = server.getClientBySlotIndex(1);
                // When the requested copilot couldn't choose a seat, leave both GUIs untouched.
                if (first != null && second != null && (copilot == null
                        || first.getGui() instanceof CopilotGui || second.getGui() instanceof CopilotGui)) {
                    PromptGui.install(first, promptLog);
                    PromptGui.install(second, promptLog);
                }
            }
            final Runnable start = lobby.startGame();
            if (start == null) {
                say("The lobby refused to start the match.");
                Thread.sleep(startDelayMillis);
                continue;
            }
            start.run();
            played = true;
            log("match started");
        }
    }

    void close() {
        closeOwn();
        try {
            stopForge();
        } catch (final RuntimeException e) {
            log("Forge's server did not stop: " + e);
            // stopForge did not get to them.
            releaseDialogs();
        }
    }

    /**
     * Stops what is the host's own: the draft's page, the copilot, a running draft's clocks and the tables. One that
     * fails does not keep the others running. This is all the shutdown hook runs: Forge's server has a hook of its
     * own that stops it, and stopServer called from another hook ends in "Shutdown in progress".
     */
    private void closeOwn() {
        stopped = true;
        closing("the draft's page", () -> {
            if (table != null) {
                table.stop();
            }
        });
        closing("the copilot", () -> {
            if (copilot != null) {
                copilot.stop();
            }
        });
        closing("the helper's port", () -> {
            if (helper != null) {
                helper.stop();
            }
        });
        closing("the draft's clocks", () -> {
            // A draft that is still running has pick and grace clocks of its own, which stopServer leaves running.
            final BoosterDraftHost draftHost = lobby == null ? null : lobby.getDraftHost();
            if (draftHost != null) {
                draftHost.shutdown();
            }
        });
        closing("the tables", () -> tableHosts.forEach(Process::destroy));
    }

    private static void closing(final String what, final Runnable step) {
        try {
            step.run();
        } catch (final RuntimeException e) {
            log("could not stop " + what + ": " + e);
        }
    }

    private void stopForge() {
        server.setDraftHandler(null);
        server.stopServer();
        // After the server has stopped: its handler for a connection that broke just before still calls the listener.
        server.setLobbyListener(null);
        releaseDialogs();
    }

    /** Gives Forge's dialogs back to the desktop's own, for a process that goes on after this host. */
    private void releaseDialogs() {
        if (script != null && GuiBase.getInterface() instanceof AgentGuiBase gui && gui.script == script) {
            gui.script = null;
        }
    }

    /**
     * True when every slot holds a ready player with a deck the lobby accepts. Forge asks about a deck that
     * breaks the rules in a dialog, so such a deck is refused in chat here and never reaches that check.
     * After an event a slot a player has left does not count, and the match is between two seats with a player
     * among them ({@link #onlyTwo}): Forge starts a match between the slots that are taken (GameLobby.startGame). A player's deck
     * then has to carry the event's id, as the pool Forge sent does and a deck built from it keeps. That is
     * what Forge's desktop lobby lists for an event (VLobby.updateEventDeckList). The cards are not checked.
     */
    private boolean seatsReady() {
        final DeckFormat format = format();
        final boolean enforce = FModel.getPreferences().getPrefBoolean(FPref.ENFORCE_DECK_LEGALITY);
        final String eventTag = deckEvent == null ? null : "eventId:" + deckEvent;
        boolean ready = true;
        int taken = 0;
        int players = 0;
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            final LobbySlot slot = lobby.getSlot(i);
            if (slot.getType() == LobbySlotType.AI) {
                // Its deck was checked when the lobby opened, or it built it from its pool.
                taken++;
                continue;
            }
            if (slot.getType() != LobbySlotType.REMOTE) {
                refused.remove(i);
                deckless.remove(i);
                ready &= eventOver;
                continue;
            }
            taken++;
            players++;
            final Deck deck = slot.getDeck();
            if (!slot.isReady()) {
                deckless.remove(i);
                ready = false;
                continue;
            }
            if (deck == null) {
                if (eventTag != null && deckless.add(i)) {
                    say(slot.getName() + " is ready with no deck. Choose the deck built from the pool.");
                }
                ready = false;
                continue;
            }
            if (eventTag != null && !deck.getTags().contains(eventTag)) {
                if (refused.put(i, deck) != deck) {
                    say(slot.getName() + "'s deck " + deck.getName() + " is not from this event. Choose the deck built from the event's pool.");
                }
                ready = false;
                continue;
            }
            final String problem = enforce ? format.getDeckConformanceProblem(deck) : null;
            if (problem != null) {
                if (refused.put(i, deck) != deck) {
                    say(refusal(slot.getName(), deck.getName(), deck.getMain().countAll(), problem, format.getMainRange().getMinimum(), eventTag != null));
                }
                ready = false;
            }
        }
        return ready && taken >= 2 && players >= 1 && (!eventOver || onlyTwo(players, taken));
    }

    /**
     * The chat line for a deck that breaks the rules: its name, the size of its main deck, Forge's reason and what
     * the player does next. A deck from an event is one the player built, so the line says how to mend it.
     *
     * @param main the cards in the main deck
     * @param minimum the fewest the format takes there
     * @param fromEvent true in a lobby that takes the decks of a draft or sealed event
     */
    static String refusal(final String player, final String deck, final int main, final String problem, final int minimum, final boolean fromEvent) {
        final String next;
        if (!fromEvent) {
            next = "Choose another deck.";
        } else if (main < minimum) {
            next = "Open it in Forge's deck editor, add cards from your pool or basic lands until the main deck has at least " + minimum
                    + ", save it and press Ready again.";
        } else {
            next = "Change it in Forge's deck editor, save it and press Ready again.";
        }
        return player + "'s deck " + deck + " is not legal here: " + problem + ". Its main deck has " + main + (main == 1 ? " card. " : " cards. ") + next;
    }

    /**
     * Whether the match after an event is between two, with every player in the lobby ready. Forge puts everyone in
     * the lobby in one game. AI seats make room first. More than two players are told to leave it to two of them.
     */
    private boolean onlyTwo(final int players, final int taken) {
        if (players > 2) {
            if (toldTooMany != players) {
                toldTooMany = players;
                say(players + " players are ready here, and a match is for two. It starts when the others have left this lobby"
                        + (openTables.isEmpty() ? "." : " for the tables."));
            }
            return false;
        }
        toldTooMany = 0;
        for (int i = lobby.getNumberOfSlots() - 1, extra = taken - 2; i >= 0 && extra > 0; i--) {
            final LobbySlot slot = lobby.getSlot(i);
            if (slot.getType() == LobbySlotType.AI) {
                log("slot " + i + ", Forge AI " + slot.getName() + ", leaves: a match is for two");
                slot.setType(LobbySlotType.OPEN);
                slot.setName("");
                slot.setIsReady(false);
                slot.setDeck(null);
                slot.setDeckName(null);
                extra--;
            }
        }
        if (taken > 2) {
            server.updateLobbyState();
        }
        return true;
    }

    /**
     * Sends every client the lobby with the event as it is now. Forge copies the event into the lobby it sends only
     * when the lobby changes (ServerGameLobby.updateView), so a client reads the phase the event had at the last
     * change: LOBBY_GATHER through a whole draft.
     */
    private void sendLobby() {
        final NetworkEvent e = lobby.getCurrentEvent();
        lobby.getData().setEventView(e == null ? null : e.toView());
        server.updateLobbyState();
    }

    /**
     * Tells each player who joins, in chat, which slots Forge's AI plays and with which deck, and what the event is
     * until it is over. A player who joins during it is also sent the lobby. Each is told the host's Forge build last,
     * and with no event is sent the lobby after it.
     */
    private void tellJoiners() {
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            final int slotIndex = i;
            final RemoteClient client = server.getClientBySlotIndex(i);
            final SocketAddress from = client == null ? null : client.getRemoteAddress();
            if (lobby.getSlot(i).getType() != LobbySlotType.REMOTE) {
                told.remove(i);
            } else if (from != null && !from.equals(told.put(i, from))) {
                // By connection and not by slot or client: a player can take the slot another left between two
                // looks at it, and Forge keeps the client of a drafter who comes back and gives it the new channel.
                // A slot reads REMOTE a moment before Forge maps its client to it, and until then a message
                // for the slot reaches nobody.
                if (event != null && !eventOver) {
                    tell(i, eventNotice());
                    if (table != null) {
                        final String link = table.linkFor(i, from);
                        tell(i, TABLE_LINK + link);
                        tell(i, TABLE_SHORT + link.substring("http://".length(), link.indexOf("/#")));
                    }
                } else if (event != null) {
                    tell(i, "The " + event.formatName() + AgentSession.EVENT_OVER + "A match here takes a deck built from "
                            + "its pool. Ready with yours, or leave the lobby if you were not in the event: the match waits for every player in it.");
                    openTables.forEach((number, tablePort) -> tell(slotIndex, tableLine(number, tablePort, from)));
                } else if (deckEvent != null) {
                    tell(i, "This table is for two players from the draft. Choose the deck you built from your pool and ready up. "
                            + "The match starts when both are ready.");
                }
                if (event != null) {
                    // Forge gives a drafter's seat to a new client under its name and sends it the pack, but not
                    // the lobby, without which the client does not know it is seated. After the line, because a
                    // bridge whose client is reconnecting ends that on the line, and the client drops a lobby that
                    // comes before.
                    endReconnect(i);
                    sendLobby();
                }
                for (int j = 0; j < lobby.getNumberOfSlots(); j++) {
                    final LobbySlot slot = lobby.getSlot(j);
                    if (slot.getType() != LobbySlotType.AI) {
                        continue;
                    }
                    final String plays = slot.getDeck() == null ? " and takes part in the event, then plays the deck it builds." : " and plays the deck " + slot.getDeckName() + ".";
                    tell(i, slot.getName() + " is Forge's AI" + plays);
                }
                if (helper != null) {
                    tell(i, Helper.NOTICE);
                }
                tell(i, FORGE_BUILD + Versions.forge() + ". Every player needs the same build.");
                if (event == null) {
                    // With no event this is the line a bridge ends its client's reconnect on, and the client
                    // dropped the lobby Forge sent before it.
                    endReconnect(i);
                    server.updateLobbyState();
                }
            }
        }
    }

    /**
     * Ends the reconnect of a Forge client that came back with no game running. The client ends one only on a game
     * view, which Forge does not send then. It would log in again on a new connection, be refused, and lose what its
     * player does. A view of no game is enough. Sent after the chat line that a bridge ends its own reconnect on.
     */
    private void endReconnect(final int slot) {
        if (lobby.getHostedMatch() == null) {
            server.sendToSlot(slot, new GuiGameEvent(ProtocolMethod.setGameView, null, 0L));
        }
    }

    private void say(final String text) {
        log(text);
        server.broadcast(new MessageEvent(text));
    }

    /** Says a line to the player in one slot. The helper is given it too, without the code of a seat's draft page. */
    private void tell(final int slot, final String text) {
        server.sendToSlot(slot, new MessageEvent(text));
        final Helper h = helper;
        if (h != null) {
            h.told(lobby.getSlot(slot).getName(), text.startsWith(TABLE_LINK) ? text.substring(0, text.lastIndexOf("/#")) : text);
        }
    }

    private static void log(final String line) {
        System.err.println("[match-host] " + line);
    }
}
