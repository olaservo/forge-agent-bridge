package forge.agent;

import java.io.File;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import forge.deck.Deck;
import forge.deck.DeckFormat;
import forge.deck.DeckSection;
import forge.game.GameLogEntry;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.phase.PhaseType;
import forge.game.player.PlayerView;
import forge.game.spellability.StackItemView;
import forge.gamemodes.match.GameLobby.GameLobbyData;
import forge.gamemodes.net.NetworkEventView;
import forge.gamemodes.match.NextGameDecision;
import forge.gamemodes.match.Selection;
import forge.gamemodes.match.YieldUpdate;
import forge.gamemodes.net.ChatMessage;
import forge.gamemodes.net.client.ClientGameLobby;
import forge.gamemodes.net.EventFormat;
import forge.gamemodes.net.EventParticipant;
import forge.gamemodes.net.EventPhase;
import forge.gamemodes.net.client.FGameClient;
import forge.gamemodes.net.event.DraftPickEvent;
import forge.gamemodes.net.event.HeartbeatEvent;
import forge.gamemodes.net.event.MessageEvent;
import forge.gamemodes.net.event.UpdateLobbyPlayerEvent;
import forge.gui.interfaces.IDraftEventHandler;
import forge.interfaces.IGameController;
import forge.interfaces.ILobbyListener;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeConstants;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.trackable.TrackableObject;
import forge.trackable.TrackableTypes;
import forge.util.Localizer;

/**
 * One headless Forge client: connection, lobby, draft and game state, plus the actions the bridge
 * exposes. Every incoming event bumps {@link #revision} so callers can long-poll for changes.
 */
final class AgentSession implements ILobbyListener, IDraftEventHandler {

    private final AtomicLong revision = new AtomicLong();
    private final Object changeLock = new Object();

    private final AgentGuiGame gui = new AgentGuiGame(this::changed, this::reconnectStateChanged);
    private final ClientGameLobby lobby = new ClientGameLobby();
    private volatile FGameClient client;
    private volatile String host;
    private volatile int port;
    private volatile String name;
    private volatile boolean connected;
    private volatile String closeReason;
    /**
     * Forge's client sends a heartbeat only after 15 s without writing, and closes the connection after 45 s
     * without reading. The host answers each heartbeat. A seat that writes more often than that to a quiet
     * host gets nothing to read, so the bridge sends heartbeats on a timer of its own.
     */
    private static final long HEARTBEAT_MILLIS = 10_000;
    private ScheduledExecutorService heartbeat;

    private volatile GameLobbyData lobbyData;
    /** How MatchHost's line about its event begins. */
    static final String EVENT_NOTICE = "This lobby hosts ";
    /** What MatchHost's line to a player who joins after its event has in it. */
    static final String EVENT_OVER = " event of this lobby is over. ";
    /** That line, as the host of this connection sent it, or null. */
    private volatile String eventNotice;
    /** The event the listed picks were made in. Guarded by draftLock. */
    String draftEventId;
    /**
     * The event during whose draft the connection broke. By the event and not a flag, so that the pack the host
     * sends again when the seat is back, which can be its first, does not take the mark away. Guarded by {@code draftLock}.
     */
    private String awayInEvent;
    /**
     * The booster draft the lobby had set up when the connection broke with no sign yet that it had begun. Forge's
     * draft host answers a seat that comes back during a draft with a line of its own, which makes this the event
     * the seat was away in. Guarded by {@code draftLock}.
     */
    private String awayIfDrafting;
    private volatile int mySlot = -1;
    /** The seat at the web page of a draft that is made on one, or null. */
    private volatile TableSeat table;
    /** Whether a table the host names is followed: from before the connection is made, since its line can come at once, until it ends. */
    private volatile boolean followsTable;

    /** A chat line. {@code from} is the player who said it, or null for a line from the host itself. */
    record ChatLine(String from, String text) {
    }

    /** How many chat lines the status holds. */
    private static final int CHAT_LINES = 20;
    /** The last chat lines, and how many there have been in all. Both under the lock of {@code chat}. */
    private final Deque<ChatLine> chat = new ArrayDeque<>();
    private int chatCount;

    // draft
    /** Replaced under {@code draftLock}: draft events arrive on the network thread and a pick on an HTTP thread. */
    private volatile DraftState draft = DraftState.NONE;
    private final Object draftLock = new Object();
    /** Held around Forge's network event decks, which a bridge reads and writes from more than one thread. */
    static final Object EVENT_DECKS = new Object();
    /** The deck this seat sent for its slot. */
    private volatile Deck lobbyDeck;
    /** Check the first assigned lobby slot after a socket break, even if Forge already confirmed it. Under draftLock. */
    private boolean checkRejoinedSlot;
    final List<String> picks = new CopyOnWriteArrayList<>();
    final List<String> autoPicks = new CopyOnWriteArrayList<>();
    /**
     * The pick sent to the host and not yet in {@link #picks}. The host tells every client when a seat has picked,
     * and drops a pick whose card is not in the seat's pack without a word. Under {@code draftLock}.
     */
    private String sentPick;
    /** The host picked for the seat, and its notice that the seat has picked is still to come. Under {@code draftLock}. */
    private boolean autoPickEcho;

    /**
     * When the host passes priority for our seat because it has no available actions. Forge's check misses
     * casts and abilities from the graveyard, so the default is opponents' turns only. See docs/http-api.md.
     */
    static final String AUTO_PASS_OFF = "off";
    static final String AUTO_PASS_OPPONENT_TURNS = "opponent-turns";
    static final String AUTO_PASS_ALWAYS = "always";
    private volatile String autoPass = AUTO_PASS_OPPONENT_TURNS;
    /** The setting last sent to the host, and the game it was sent for. */
    private volatile boolean yieldSent;
    private volatile int yieldSentForGame;
    /** The game for which the host was asked to list actionable cards. */
    private volatile int highlightsSentForGame;
    /** When that was, and how long the host is given to take it up before an empty list is believed. */
    private volatile long highlightsSentAt;
    private static final long HIGHLIGHTS_SETTLE_MILLIS = 2000;
    /** The game after which the seat last sent the host continue or newMatch, by the count of games opened, and which. */
    private volatile int decisionGame = -1;
    private volatile NextGameDecision decision;
    /** The count of the last prompt the bridge answered for the seat. */
    private final AtomicInteger answered = new AtomicInteger(-1);
    private static final ExecutorService ANSWERS = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "Agent-Answers");
        t.setDaemon(true);
        return t;
    });

    {
        gui.answersItself = this::answersItself;
        gui.lobbyDeck = () -> lobbyDeck;
    }

    /** The game for which the host was sent the seat's stops. */
    private volatile int seededForGame;
    /** The game whose settings were sent with a prompt up. Read and written under {@code yieldLock}. */
    private int settledForGame;
    /**
     * Yield settings the bridge relies on, sent after the stops. The seed carries this machine's Forge
     * preferences for them, and without a seed the host uses its own.
     */
    private static final Map<FPref, String> YIELD_SETTINGS = yieldSettings();

    private static Map<FPref, String> yieldSettings() {
        final Map<FPref, String> m = new LinkedHashMap<>();
        // What ends a yield until the stack is empty or until end of turn.
        m.put(FPref.YIELD_INTERRUPT_ON_OPPONENT_SPELL, "true");
        m.put(FPref.YIELD_INTERRUPT_ON_ATTACKERS, "true");
        m.put(FPref.YIELD_INTERRUPT_ON_TARGETING, "false");
        m.put(FPref.YIELD_INTERRUPT_ON_TRIGGERS, "false");
        m.put(FPref.YIELD_INTERRUPT_ON_REVEAL, "false");
        m.put(FPref.YIELD_INTERRUPT_ON_MASS_REMOVAL, "false");
        m.put(FPref.YIELD_AUTO_PASS_RESPECTS_INTERRUPTS, "false");
        // Anything else makes the host offer a yield with Accept and Decline buttons in place of the priority prompt.
        m.put(FPref.YIELD_DECLINE_SCOPE_STACK_YIELD, "NEVER");
        m.put(FPref.YIELD_DECLINE_SCOPE_NO_ACTIONS, "NEVER");
        return m;
    }
    /** The turn of ours on which we pressed End Turn, or -1. */
    private volatile int endedTurn = -1;
    /** The last turn seen in a phase before its end step, and whether it was ours. Read and written under {@code yieldLock}. */
    private int turnSeen = -1;
    private boolean turnSeenIsOurs;

    /**
     * The host sends its prompt and button labels as text in its own language, and Forge's clients tell them
     * apart by comparing with their own translation. These match a host that runs in the bridge's language.
     */
    private static String endTurnLabel() {
        return label("lblEndTurn");
    }

    static String priorityPrefix() {
        return label("lblPriority") + ": ";
    }

    /** Forge's text for each label asked for so far. Forge builds a MessageFormat each time it is asked for one. */
    private static final Map<String, String> LABELS = new ConcurrentHashMap<>();

    static {
        // Forge calls this when its language is set, which FModel.initialize does.
        Localizer.getInstance().registerObserver(LABELS::clear);
    }

    private static String label(final String key) {
        return LABELS.computeIfAbsent(key, k -> Localizer.getInstance().getMessage(k));
    }

    private static final long SEAT_WAIT_MILLIS = 10_000;
    private static final long CANCEL_BEFORE_CONCEDE_MILLIS = 1000;
    private static final long ACT_FIRST_REACTION_MILLIS = 1500;
    private static final long ACT_QUIET_MILLIS = 400;
    private static final long ACT_SETTLE_MILLIS = 3000;
    /** No action is sent this soon after switching auto-pass on. */
    private static final long YIELD_ON_GAP_MILLIS = 750;
    private final Object actLock = new Object();
    private final Object yieldLock = new Object();
    private volatile long lastYieldOnAt;
    /** The thread that is sending an action to the host, or null. */
    private volatile Thread actingThread;

    /**
     * The opponent's end step with an empty stack and no card the host lists as playable. Auto-pass is off by
     * then, so that the setting has reached the host before the seat's own main phase, and the host asks. The
     * host fills that list and its "no available actions" flag from one scan and sends the list before the
     * prompt, so an empty list is what auto-pass would have passed on.
     */
    private boolean answersItself(final AgentGuiGame.Prompt p) {
        if (!AUTO_PASS_OPPONENT_TURNS.equals(autoPass) || gui.gamesOpened != highlightsSentForGame
                || System.currentTimeMillis() - highlightsSentAt < HIGHLIGHTS_SETTLE_MILLIS) {
            return false;
        }
        final GameView gv = gui.getGameView();
        final PlayerView me = gui.getCurrentPlayer();
        if (gv == null || me == null || gv.getPlayerTurn() == null || gv.getPlayerTurn().getId() == me.getId()) {
            return false;
        }
        if (gv.getPhase() != PhaseType.END_OF_TURN || gv.peekStack() != null || !p.message().startsWith(priorityPrefix())) {
            return false;
        }
        final Selection sel = gui.getSelection();
        return sel != null && sel.actionable().isEmpty();
    }

    /** Presses OK on the prompt the bridge answers for the seat, unless the prompt has changed. */
    private void answer(final int count) {
        synchronized (actLock) {
            final AgentGuiGame.Prompt p = gui.prompt;
            if (p.count() != count || p.waiting() || !p.okEnabled() || gui.answering != count) {
                return;
            }
            try {
                sending(() -> controller().selectButtonOk());
            } catch (final RuntimeException e) {
                System.err.println("[agent] could not pass the opponent's end step: " + e);
            }
        }
    }

    /**
     * Sends an action to the host as the acting thread. Until it returns, a change on another thread does not send
     * the seed or switch auto-pass on, and the next change tries again ({@link #sendYieldPrefsLocked}). Called
     * holding {@code actLock}.
     */
    private void sending(final Runnable action) {
        actingThread = Thread.currentThread();
        try {
            action.run();
        } finally {
            actingThread = null;
        }
    }

    private void changed() {
        try {
            sendYieldPrefs(false);
        } catch (final RuntimeException e) {
            // The change still counts: the revision goes up and the callers that wait are woken.
            System.err.println("[agent] could not send the seat's settings: " + e);
        }
        final int ready = gui.answerReady;
        if (ready >= 0 && ready == gui.answering && answered.getAndSet(ready) != ready) {
            ANSWERS.execute(() -> answer(ready));
        }
        revision.incrementAndGet();
        synchronized (changeLock) {
            changeLock.notifyAll();
        }
    }

    /** Blocks until the revision passes {@code since} or the timeout elapses; returns the current revision. */
    long awaitChange(final long since, final long timeoutMillis) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + timeoutMillis;
        synchronized (changeLock) {
            while (revision.get() <= since) {
                final long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    break;
                }
                changeLock.wait(left);
            }
        }
        return revision.get();
    }

    // ---- connection ----

    synchronized void connect(final String host0, final int port0, final String name0) {
        if (client != null) {
            disconnect();
        }
        host = host0;
        port = port0;
        name = name0;
        closeReason = null;
        eventNotice = null;
        leaveTable();
        synchronized (draftLock) {
            checkRejoinedSlot = false;
            // A new client knows nothing of a draft this one was in. A seat it takes back can be sent a pack before
            // the lobby says which event it is, and the picks then listed would pass for picks of that draft. A
            // pool stays: its deck can still be built for a match in a lobby the seat comes back to.
            if (draft.pool() == null) {
                startEvent();
                awayInEvent = null;
                awayIfDrafting = null;
                draft = DraftState.NONE;
            }
        }
        // Forge's client logs in again under the name it was made with. The host keeps a seat it holds for a
        // player under the name the player has by then.
        final FGameClient c = new FGameClient(name0, gui, host0, port0) {
            @Override
            public String getUsername() {
                return name;
            }
        };
        c.addLobbyListener(this);
        c.setDraftHandler(this);
        gui.setClientLobby(lobby);
        followsTable = true;
        // Before the connection is made: a close that comes as soon as it is up ends the session like any other.
        connected = true;
        try {
            c.connect();
        } catch (final Exception e) {
            // Netty throws the refusal undeclared. The session is left as a disconnect leaves it.
            connected = false;
            leaveTable();
            try {
                c.close();
            } catch (final RuntimeException closing) {
                // It had no connection to close.
            }
            changed();
            throw new IllegalStateException("could not connect to " + host0 + ":" + port0 + ": "
                    + (e instanceof ConnectException ? "nothing is listening there" : e));
        }
        client = c;
        heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
            final Thread t = new Thread(r, "Agent-Heartbeat");
            t.setDaemon(true);
            return t;
        });
        heartbeat.scheduleWithFixedDelay(() -> sendHeartbeat(c), HEARTBEAT_MILLIS, HEARTBEAT_MILLIS, TimeUnit.MILLISECONDS);
        changed();
    }

    private void sendHeartbeat(final FGameClient c) {
        try {
            if (connected && c.getReconnectState() == FGameClient.ReconnectState.CONNECTED) {
                c.send(new HeartbeatEvent());
            }
        } catch (final RuntimeException e) {
            System.err.println("[agent] could not send a heartbeat: " + e);
        }
    }

    synchronized void disconnect() {
        final FGameClient c = client;
        client = null;
        connected = false;
        if (heartbeat != null) {
            heartbeat.shutdownNow();
            heartbeat = null;
        }
        if (c != null) {
            c.close();
        }
        gui.leaveGame();
        leaveTable();
        lobbyData = null;
        mySlot = -1;
        lobbyDeck = null;
        changed();
    }

    private void leaveTable() {
        followsTable = false;
        final TableSeat left = table;
        table = null;
        if (left != null) {
            left.stop();
        }
    }

    /** The seat at the table of a draft on a web page. Only a host that runs one gives it. */
    TableSeat table() {
        final TableSeat seat = table;
        if (seat == null) {
            throw new IllegalStateException("this lobby has no draft table");
        }
        return seat;
    }

    private FGameClient requireClient() {
        final FGameClient c = client;
        if (c == null) {
            throw new IllegalStateException("not connected");
        }
        return c;
    }

    /** True for a connection we hold, and for one Forge's client is still retrying. */
    boolean seatAlive() {
        final FGameClient c = client;
        if (c == null || !connected) {
            return false;
        }
        final FGameClient.ReconnectState state = c.getReconnectState();
        return state != FGameClient.ReconnectState.FAILED && state != FGameClient.ReconnectState.SEAT_LOST;
    }

    /**
     * Connects, waits for the host to give a slot and, with a deck, sends it and readies. Without a deck the
     * seat is left unready.
     */
    synchronized Map<String, Object> sit(final String host0, final int port0, final String name0, final Deck deck)
            throws InterruptedException {
        connect(host0, port0, name0);
        awaitUntil(() -> mySlot >= 0 || !connected, SEAT_WAIT_MILLIS);
        if (mySlot < 0 || !connected) {
            disconnect();
            throw new IllegalStateException("the host at " + host0 + ":" + port0
                    + " gave no seat; its lobby is full or a match is running");
        }
        if (deck != null) {
            // The host starts only when it has seen both, and it reads them in the order sent
            setDeck(deck);
            setReady(true);
            awaitUntil(this::readyOnHost, SEAT_WAIT_MILLIS);
        }
        return status();
    }

    private boolean readyOnHost() {
        final int slot = mySlot;
        return lobbyData != null && slot >= 0 && slot < lobby.getNumberOfSlots() && lobby.getSlot(slot).isReady();
    }

    /**
     * Waits while a prompt is kept back for its selection. The host has that prompt up, and the seat reads the
     * one before it, so an action checked now would be checked against the wrong prompt.
     */
    private void awaitHeldPrompt() throws InterruptedException {
        awaitUntil(() -> !gui.holdsPrompt(), AgentGuiGame.HELD_PROMPT_WAIT_MS);
    }

    private void awaitUntil(final BooleanSupplier done, final long timeoutMillis) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + timeoutMillis;
        while (true) {
            final long seen = revision.get();
            final long left = deadline - System.currentTimeMillis();
            if (done.getAsBoolean() || left <= 0) {
                return;
            }
            awaitChange(seen, left);
        }
    }

    // ---- ILobbyListener ----

    @Override
    public void message(final String source, final String message, final ChatMessage.MessageType type) {
        synchronized (chat) {
            if (chat.size() == CHAT_LINES) {
                chat.removeFirst();
            }
            chat.addLast(new ChatLine(source, message));
            chatCount++;
        }
        if (source == null && followsTable) {
            final TableSeat held = table;
            final TableSeat given = TableSeat.of(message, host, held, this::changed);
            if (given != null && given != held) {
                if (held != null) {
                    held.stop();
                }
                table = given;
            }
        }
        // MatchHost's line to a player who joins a lobby with an event. From the host, so it names no player.
        if (source == null && message != null && message.startsWith(EVENT_NOTICE)) {
            synchronized (draftLock) {
                // One sent as the last pick was made can come after the pool, when it no longer holds.
                if (draft.pool() == null || !draft.poolEventId().equals(lobbyEventId())) {
                    eventNotice = message;
                }
            }
        }
        // Forge's draft host, to every seat, when one is back (BoosterDraftHost.addBroadcastReconnect). Only the line
        // about this seat is the answer: another seat can come back while this one is still asking.
        if (source == null && message != null && message.startsWith(drafterName() + " reconnected ") && message.endsWith("picking live again.")) {
            synchronized (draftLock) {
                if (awayIfDrafting != null) {
                    awayInEvent = awayIfDrafting;
                    awayIfDrafting = null;
                }
            }
            endReconnect();
        } else if (source == null && message != null && message.equals(name + " has reconnected.")) {
            // The host held the seat for a drafter who came back after the last pick.
            endReconnect();
        } else if (source == null && message != null && (message.equals(name + " joined the lobby.")
                || message.startsWith(EVENT_NOTICE) || message.contains(EVENT_OVER) || message.startsWith(MatchHost.FORGE_BUILD))) {
            // With no draft or match running the host frees the slot of a player who drops, and one who comes back
            // joins as a new player. Forge says so for every slot but the first, MatchHost to each who joins: what
            // its event is, and in a lobby with no event the Forge build it runs.
            endReconnect();
        }
        changed();
    }

    /** The name this seat drafts under, which stays what it was when the draft started. */
    private String drafterName() {
        final GameLobbyData data = lobbyData;
        final NetworkEventView view = data == null ? null : data.getEventView();
        final int slot = mySlot;
        if (view != null && slot >= 0) {
            for (final EventParticipant p : view.getParticipants()) {
                if (p.isHuman() && p.getLobbySlotIndex() == slot) {
                    return p.getName();
                }
            }
        }
        return seatName();
    }

    /** This seat's name as the host has it in the lobby, which can differ from the name asked for. */
    private String seatName() {
        final int slot = mySlot;
        try {
            return slot >= 0 && lobby.getSlot(slot) != null ? lobby.getSlot(slot).getName() : name;
        } catch (final RuntimeException e) {
            return name;
        }
    }

    /**
     * Ends the reconnect of Forge's client outside a game. The client ends one when the host sends the game's view
     * (GameClientHandler), which a host with no game running does not send. So in Forge 2.0.16 the client asks for
     * its seat again 5 s after the host gave it back, is refused, and loses the seat. The host's word that the seat
     * is back, or a pack, is the answer the client waits for. Newer clients also confirm a lobby assignment.
     */
    private void endReconnect() {
        final FGameClient c = client;
        if (c == null || c.getReconnectState() != FGameClient.ReconnectState.RECONNECTING) {
            return;
        }
        try {
            confirmSeatMethod().invoke(c);
        } catch (final ReflectiveOperationException | RuntimeException e) {
            System.err.println("[agent] could not end the reconnect: " + e);
        }
    }

    private static Method confirmSeatMethod() throws NoSuchMethodException {
        Method method;
        try {
            method = FGameClient.class.getDeclaredMethod("onSeatConfirmed");
        } catch (final NoSuchMethodException older) {
            method = FGameClient.class.getDeclaredMethod("onResumeResponseReceived");
        }
        method.setAccessible(true);
        return method;
    }

    @Override
    public void update(final GameLobbyData state, final int slot) {
        lobbyData = state;
        mySlot = slot;
        lobby.setLocalPlayer(slot);
        lobby.setData(state);
        synchronized (draftLock) {
            // A fresh slot has lost the submitted deck. A retained slot in a running match keeps it.
            // Lobby confirmation can precede the chat notice, and ordinary updates can race a new submission.
            if (checkRejoinedSlot && slot >= 0 && slot < lobby.getNumberOfSlots()) {
                checkRejoinedSlot = false;
                if (lobby.getSlot(slot).getDeck() == null && !lobby.getSlot(slot).isReady()) {
                    lobbyDeck = null;
                }
            }
            // A pool is kept for the lobby of its event. Another event has a pool of its own to come.
            final String eventId = lobbyEventId();
            if (draft.pool() != null && eventId != null && !eventId.equals(draft.poolEventId())) {
                startEvent();
                draft = DraftState.NONE;
            }
        }
        changed();
    }

    @Override
    public void close() {
        gui.leaveGame();
        lost("connection closed by host or network");
    }

    /** Forge's client tells its lobby listeners nothing when it stops trying to reconnect. */
    private void reconnectStateChanged(final FGameClient.ReconnectState state) {
        if (state == FGameClient.ReconnectState.RECONNECTING) {
            // While the seat is away Forge can pick for it, and the client is not told. The pack is the seat's to
            // pick from again when the host sends it again (BoosterDraftHost.onSeatReconnected).
            final FGameClient c = client;
            // A draft the lobby says is on, so that a seat that has had no pack of it yet is marked too. MatchHost
            // sends the lobby when the draft starts. Forge 2.0.16 does not, and a client of its own host still
            // reads LOBBY_GATHER in a draft. There a seat with no pack yet is marked when the draft host says it is back.
            final GameLobbyData data = lobbyData;
            final NetworkEventView view = data == null ? null : data.getEventView();
            // On a table the draft waits for the seat's own move, and nothing is picked for it.
            final String booster = view != null && table == null && view.getFormat() == EventFormat.BOOSTER_DRAFT ? view.getEventId() : null;
            final String drafting = booster != null && view.getPhase() == EventPhase.DRAFTING ? booster : null;
            final String away;
            synchronized (draftLock) {
                // Forge's client can report a retry after a pack has ended the reconnect, when its 5 s watch ran
                // out as the pack came (FGameClient.scheduleNextOrFail). That pack waits for its pick.
                if (c == null || c.getReconnectState() != FGameClient.ReconnectState.RECONNECTING) {
                    return;
                }
                checkRejoinedSlot = lobbyDeck != null;
                away = draft.pool() != null && (drafting == null || drafting.equals(draft.poolEventId())) ? null
                        : drafting != null ? drafting : draft.packNumber() > 0 ? draftEventId : null;
                draft = draft.picked();
                if (away != null) {
                    awayInEvent = away;
                }
                // The draft can have begun with the lobby that says so still on its way here.
                awayIfDrafting = away == null && booster != null && !booster.equals(draft.poolEventId()) ? booster : null;
            }
            if (away != null) {
                changed();
            }
        } else if (state == FGameClient.ReconnectState.FAILED) {
            lost("the host could not be reached again");
        } else if (state == FGameClient.ReconnectState.SEAT_LOST) {
            lost("the host no longer holds this seat");
        }
    }

    /** The connection has ended and Forge's client is not retrying. The lobby it showed goes with it. */
    private void lost(final String reason) {
        if (!connected) {
            return;
        }
        connected = false;
        closeReason = reason;
        leaveTable();
        lobbyData = null;
        mySlot = -1;
        lobbyDeck = null;
        changed();
    }

    @Override
    public ClientGameLobby getLobby() {
        return lobby;
    }

    // ---- lobby actions ----

    void setReady(final boolean ready) {
        requireClient().send(UpdateLobbyPlayerEvent.isReadyUpdate(ready));
    }

    void setAvatar(final int index) {
        requireClient().send(UpdateLobbyPlayerEvent.avatarUpdate(index));
    }

    void setName(final String newName) {
        requireClient().send(UpdateLobbyPlayerEvent.nameUpdate(newName));
        name = newName;
        changed();
    }

    void setDeck(final Deck deck) {
        requireClient().send(UpdateLobbyPlayerEvent.deckUpdate(deck));
        synchronized (draftLock) {
            checkRejoinedSlot = false;
            lobbyDeck = deck;
        }
        changed();
    }

    void sendChat(final String text) {
        requireClient().send(new MessageEvent(text));
    }

    // ---- IDraftEventHandler ----

    @Override
    public void draftPackArrived(final int seat, final List<PaperCard> pack, final int packNo, final int pickNo, final int timer) {
        endReconnect();
        synchronized (draftLock) {
            // The first pack of a draft: what is listed belongs to an event before it, also one the host ended without pools.
            // In a two-player draft a seat's first pack can come after the other seat has picked from it, so the
            // lobby's event id tells a new draft too, when it differs from one known before. A pack can come
            // before the lobby has shown its event, and the first id seen is then of the picks already listed.
            final String eventId = lobbyEventId();
            if (draft.pool() != null || (packNo == 1 && pickNo == 0) || (eventId != null && draftEventId != null && !eventId.equals(draftEventId))) {
                startEvent();
            }
            if (eventId != null) {
                draftEventId = eventId;
            }
            // The host's notice that the seat has picked comes before the seat's next pack. One lost with the connection is not waited for.
            autoPickEcho = false;
            // The host counts picks from 0 here and from 1 in its auto-pick notice. The bridge counts from 1.
            draft = draft.packArrived(seat, pack, packNo, pickNo + 1, timer);
        }
        changed();
    }

    @Override
    public void draftSeatPicked(final int seat, final int[] queueDepths) {
        synchronized (draftLock) {
            if (seat == draft.seatIndex()) {
                // The host sends its own pick for the seat first, then this notice for it.
                if (autoPickEcho) {
                    autoPickEcho = false;
                } else if (sentPick != null) {
                    picks.add(sentPick);
                    sentPick = null;
                }
            }
            draft = draft.queueDepths(queueDepths);
        }
        changed();
    }

    @Override
    public void draftAutoPicked(final int seat, final PaperCard card, final int packNo, final int pickInPack) {
        synchronized (draftLock) {
            // Forge 2.0.16 counts the pick from the seat's picks in the whole draft (BoosterDraftHost.addNotifyAutoPick),
            // which is its place in the pack only when every pack goes round the pod. The pack the seat holds says
            // where the pick was made, and the notice comes before the seat's next pack. That holds also when the
            // seat has sent a pick of its own that the clock beat.
            final boolean held = draft.packNumber() > 0;
            autoPicks.add(card.getName() + " (pack " + (held ? draft.packNumber() : packNo) + " pick " + (held ? draft.pickNumber() : pickInPack) + ")");
            picks.add(card.getName());
            autoPickEcho = true;
            draft = draft.picked();
        }
        changed();
    }

    /**
     * Saves a deck with Forge's network event decks and returns its path, or why it was not saved. Forge keeps them
     * in a plain TreeMap. Two threads adding at once can leave it with a loop that every later use runs round forever.
     */
    private static String saveEventDeck(final Deck deck) {
        try {
            synchronized (EVENT_DECKS) {
                FModel.getDecks().getNetworkEventDecks().add(deck);
            }
            return new File(ForgeConstants.DECK_NET_EVENT_DIR, deck.getName() + ".dck").getAbsolutePath();
        } catch (final RuntimeException e) {
            return "not saved: " + e;
        }
    }

    @Override
    public void receiveEventPool(final String eventId, final Deck deck) {
        final String path = saveEventDeck(deck);
        synchronized (draftLock) {
            if (draft.pool() != null || (draftEventId != null && !draftEventId.equals(eventId))) {
                // A second pool with no pack in between is a sealed event after an earlier event. So is a pool of
                // another event than the picks listed, after a draft the host ended without pools.
                startEvent();
            }
            draft = draft.poolReceived(deck, eventId, path);
            draftEventId = eventId;
            // The host's line said no deck is needed to ready. With the pool here the match takes a deck built from it.
            eventNotice = null;
        }
        // The deck in the slot, if any, was for an earlier match.
        lobbyDeck = null;
        changed();
    }

    /** The id of the event the lobby shows, or null when it shows none. */
    private String lobbyEventId() {
        final GameLobbyData data = lobbyData;
        final NetworkEventView view = data == null ? null : data.getEventView();
        return view == null ? null : view.getEventId();
    }

    /** Forgets the picks of the event before this one. */
    private void startEvent() {
        draftEventId = null;
        picks.clear();
        autoPicks.clear();
        sentPick = null;
        autoPickEcho = false;
    }

    /**
     * Builds the deck for the match from the delivered pool, sends it to the host and saves it over the pool file,
     * as the desktop's deck editor does. {@code main} names pool cards, one entry per copy. {@code lands} adds
     * basic lands, which a Limited deck may take in any number. Cards left in the pool become the sideboard.
     */
    synchronized Map<String, Object> buildDeck(final List<String> main, final Map<String, Integer> lands, final String landSet) {
        final Deck pool = draft.pool();
        if (pool == null) {
            throw new IllegalStateException("no pool yet: the draft has not finished");
        }
        final List<PaperCard> left = new ArrayList<>(pool.getAllCardsInASinglePool().toFlatList());
        final Deck deck = new Deck(pool.getName());
        deck.getTags().addAll(pool.getTags());
        final List<String> missing = new ArrayList<>();
        for (final String wanted : main) {
            PaperCard found = null;
            for (final PaperCard pc : left) {
                if (pc.getName().equalsIgnoreCase(wanted.trim())) {
                    found = pc;
                    break;
                }
            }
            if (found == null) {
                missing.add(wanted);
            } else {
                left.remove(found);
                deck.getMain().add(found);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("not in the pool, or more copies than the pool has: " + String.join(", ", missing));
        }
        final String set = landSet != null ? landSet : Snapshots.commonSet(pool);
        int landCount = 0;
        for (final Map.Entry<String, Integer> e : lands.entrySet()) {
            PaperCard land = set == null ? null : FModel.getMagicDb().getCommonCards().getCard(e.getKey(), set);
            if (land == null) {
                land = FModel.getMagicDb().getCommonCards().getCard(e.getKey());
            }
            if (land == null || !land.getRules().getType().isBasicLand()) {
                throw new IllegalArgumentException("'" + e.getKey() + "' is not a basic land");
            }
            if (e.getValue() > 0) {
                deck.getMain().add(land, e.getValue());
                landCount += e.getValue();
            }
        }
        if (!left.isEmpty()) {
            deck.getOrCreate(DeckSection.Sideboard).addAllFlat(left);
        }
        setDeck(deck);
        final String path = saveEventDeck(deck);
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("deck", deck.getName());
        out.put("size", deck.getMain().countAll());
        out.put("lands", landCount);
        out.put("sideboardSize", left.size());
        out.put("path", path);
        out.put("problem", DeckFormat.Limited.getDeckConformanceProblem(deck));
        return out;
    }

    /**
     * Picks a card from the current pack by exact name or 0-based index string. {@code at} names the pack the
     * seat chose from, as {@link DraftState#at()} gave it. When another pack is waiting, or none, the pick is
     * not sent and the answer has {@code stale}. Null sends the pick whatever pack is waiting.
     */
    synchronized Map<String, Object> pick(final String card, final String at) {
        final Map<String, Object> out = new LinkedHashMap<>();
        final DraftState d;
        final PaperCard chosen;
        // Held from the check to the send, so the next pack cannot arrive between them.
        synchronized (draftLock) {
            d = draft;
            if (at != null && !at.trim().equals(d.at())) {
                out.put("stale", true);
                out.put("at", d.at());
                return out;
            }
            final List<PaperCard> pack = d.pack();
            if (pack == null || !d.pickPending()) {
                throw new IllegalStateException("no pack waiting for a pick");
            }
            PaperCard found = null;
            try {
                final int idx = Integer.parseInt(card.trim());
                if (idx >= 0 && idx < pack.size()) {
                    found = pack.get(idx);
                }
            } catch (final NumberFormatException ignored) {
                for (final PaperCard pc : pack) {
                    if (pc.getName().equalsIgnoreCase(card.trim())) {
                        found = pc;
                        break;
                    }
                }
            }
            if (found == null) {
                throw new IllegalArgumentException("'" + card + "' is not in the current pack");
            }
            chosen = found;
            requireClient().send(new DraftPickEvent(d.seatIndex(), chosen));
            // It joins the picks when the host says the seat has picked.
            sentPick = chosen.getName();
            draft = d.picked();
        }
        changed();
        out.put("picked", Snapshots.describe(chosen));
        out.put("packNumber", d.packNumber());
        out.put("pickNumber", d.pickNumber());
        return out;
    }

    // ---- game actions ----

    /**
     * Whether the host should be auto-passing for our seat right now, given the mode and whose turn it is.
     * {@code current} is what the host was last told for this game.
     */
    private boolean wantAutoPass(final boolean current) {
        if (AUTO_PASS_ALWAYS.equals(autoPass)) {
            return true;
        }
        final GameView gv = gui.getGameView();
        final PlayerView me = gui.getCurrentPlayer();
        if (AUTO_PASS_OFF.equals(autoPass) || gv == null || me == null || gv.getPlayerTurn() == null) {
            return false;
        }
        final PhaseType phase = gv.getPhase();
        final int turn = gv.getTurn();
        final boolean ending = phase == PhaseType.END_OF_TURN || phase == PhaseType.CLEANUP;
        if (phase != null && !ending) {
            turnSeen = turn;
            turnSeenIsOurs = gv.getPlayerTurn().getId() == me.getId();
        } else if (turn != turnSeen) {
            // The host sends the turn and its player before the phase, so as a turn begins the view still
            // shows the last turn's cleanup step. Nothing changes until the new turn's first phase is here.
            return current;
        }
        if (turnSeenIsOurs) {
            // On from End Turn or our cleanup step, so it is in place by the opponent's upkeep.
            return phase == PhaseType.CLEANUP || turn == endedTurn;
        }
        // Switch off before the opponent's turn ends, so the setting has reached the host by our main phase.
        return !ending;
    }

    /**
     * Sends the host our auto-pass setting when it differs from what was last sent for this game. The host
     * keeps it per game. Called on every change, so it follows the turn.
     */
    private void sendYieldPrefs(final boolean force) {
        // Called from the Agent-EDT thread, the network thread and HTTP threads. One at a time, so the host
        // receives the settings in the order they were decided.
        synchronized (yieldLock) {
            sendYieldPrefsLocked(force);
        }
    }

    private void sendYieldPrefsLocked(final boolean force) {
        final int game = gui.gamesOpened;
        final IGameController c = gui.getGameController();
        if (c == null || game == 0) {
            return;
        }
        if (game != yieldSentForGame) {
            endedTurn = -1;
            turnSeen = -1;
        }
        // For the first game of a match the host opens the seat's view before it takes anything from the seat, and
        // drops what comes sooner (GameLobby.startGame). So the settings go out again with the first prompt.
        final boolean again = gui.prompted && game != settledForGame;
        if (again || game != seededForGame) {
            final Thread acting = actingThread;
            if (acting != null && acting != Thread.currentThread()) {
                return; // an action is on its way to the host; the next change will try again
            }
            // First, since the seed replaces every setting the host holds for the seat.
            if (!gui.seedStops()) {
                return;
            }
            seededForGame = game;
            lastYieldOnAt = System.currentTimeMillis();
            try {
                for (final Map.Entry<FPref, String> e : YIELD_SETTINGS.entrySet()) {
                    c.setYieldPref(e.getKey(), e.getValue());
                }
            } catch (final RuntimeException e) {
                System.err.println("[agent] could not send the yield settings: " + e);
            }
        }
        if (again || game != highlightsSentForGame) {
            highlightsSentForGame = game;
            highlightsSentAt = System.currentTimeMillis();
            try {
                // The host fills Selection.actionable only for a seat with this setting on.
                c.setYieldPref(FPref.UI_SHOW_ACTIONABLE_HIGHLIGHTS, "true");
            } catch (final RuntimeException e) {
                System.err.println("[agent] could not ask for actionable cards: " + e);
            }
        }
        final boolean want = wantAutoPass(game == yieldSentForGame && yieldSent);
        if (!force && !again && game == yieldSentForGame && want == yieldSent) {
            return;
        }
        final Thread sender = actingThread;
        if (want && sender != null && sender != Thread.currentThread()) {
            return; // an action is on its way to the host; the next change will try again
        }
        if (again) {
            settledForGame = game;
        }
        yieldSentForGame = game;
        yieldSent = want;
        if (want) {
            lastYieldOnAt = System.currentTimeMillis();
        }
        try {
            c.setYieldPref(FPref.YIELD_AUTO_PASS_NO_ACTIONS, String.valueOf(want));
        } catch (final RuntimeException e) {
            System.err.println("[agent] could not send the auto-pass setting: " + e);
        }
    }

    /** The stops the bridge starts with. */
    void setStops(final String mode) {
        if (AgentGuiGame.STOPS_ALL.equals(mode)) {
            gui.ownStops = AgentGuiGame.STOPPABLE;
            gui.opponentStops = AgentGuiGame.STOPPABLE;
        } else if (AgentGuiGame.STOPS_DEFAULT.equals(mode)) {
            gui.ownStops = AgentGuiGame.OWN_STOPS;
            gui.opponentStops = AgentGuiGame.OPPONENT_STOPS;
        } else {
            throw new IllegalArgumentException("stops must be default or all");
        }
    }

    /**
     * Sets where the host stops for the seat on an empty stack. A null set is left as it is. In a game each
     * change goes to the host as the desktop sends a click on a phase label, and the host then passes a
     * priority prompt the seat has up in a step that is no longer a stop. The sets stay for later games.
     */
    Map<String, Object> setStops(final Set<PhaseType> own, final Set<PhaseType> opponent) throws InterruptedException {
        for (final Set<PhaseType> set : Arrays.asList(own, opponent)) {
            if (set != null && !AgentGuiGame.STOPPABLE.containsAll(set)) {
                throw new IllegalArgumentException("UNTAP is not a stop: no player gets priority there");
            }
        }
        if (own != null && !own.contains(PhaseType.MAIN1)) {
            throw new IllegalArgumentException("own needs MAIN1: without it the seat is not asked in its first main phase "
                    + "and cannot play a land or cast a spell before combat");
        }
        synchronized (actLock) {
            final long seen = revision.get();
            boolean sent = false;
            // Not while the seed goes out, which carries the sets as they were when it was made.
            synchronized (yieldLock) {
                final Set<PhaseType> ownBefore = gui.ownStops;
                final Set<PhaseType> opponentBefore = gui.opponentStops;
                if (own != null) {
                    gui.ownStops = Collections.unmodifiableSet(EnumSet.copyOf(own));
                }
                if (opponent != null) {
                    gui.opponentStops = Collections.unmodifiableSet(opponent.isEmpty() ? EnumSet.noneOf(PhaseType.class) : EnumSet.copyOf(opponent));
                }
                final GameView gv = gui.getGameView();
                final PlayerView me = gui.getCurrentPlayer();
                final IGameController c = gui.getGameController();
                // Before the seed the host has nothing to change, and the seed carries the new sets.
                if (gv != null && gv.getPlayers() != null && me != null && c != null && seededForGame == gui.gamesOpened && !gui.gameFinished) {
                    sent = true;
                    for (final PlayerView p : gv.getPlayers()) {
                        final boolean mine = p.getId() == me.getId();
                        final Set<PhaseType> before = mine ? ownBefore : opponentBefore;
                        final Set<PhaseType> now = mine ? gui.ownStops : gui.opponentStops;
                        for (final PhaseType phase : AgentGuiGame.STOPPABLE) {
                            if (before.contains(phase) != now.contains(phase)) {
                                c.sendYieldUpdate(new YieldUpdate.SkipPhase(p, phase, !now.contains(phase)));
                            }
                        }
                    }
                }
            }
            if (sent) {
                settle(seen);
            }
        }
        return stopsSnapshot();
    }

    Map<String, Object> stopsSnapshot() {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("stops", gui.stops());
        m.put("own", phaseNames(gui.ownStops));
        m.put("opponent", phaseNames(gui.opponentStops));
        return m;
    }

    private static List<String> phaseNames(final Set<PhaseType> set) {
        final List<String> names = new ArrayList<>();
        for (final PhaseType phase : PhaseType.values()) {
            if (set.contains(phase)) {
                names.add(phase.name());
            }
        }
        return names;
    }

    void setAutoPass(final String mode) {
        if (!AUTO_PASS_OFF.equals(mode) && !AUTO_PASS_OPPONENT_TURNS.equals(mode) && !AUTO_PASS_ALWAYS.equals(mode)) {
            throw new IllegalArgumentException("autoPass must be off, opponent-turns or always");
        }
        autoPass = mode;
        sendYieldPrefs(true);
        changed();
    }

    private IGameController controller() {
        final IGameController c = gui.getGameController();
        if (c == null) {
            throw new IllegalStateException("no game in progress");
        }
        gui.sent();
        return c;
    }

    private CardView card(final int id) {
        final GameView gv = gui.getGameView();
        if (gv == null || gv.getTracker() == null) {
            throw new IllegalStateException("no game view");
        }
        final CardView cv = gv.getTracker().getObj(TrackableTypes.CardViewType, id);
        if (cv == null) {
            throw new IllegalArgumentException("no card with id " + id);
        }
        return cv;
    }

    /** A prompt that offers stack entries and no card. The host ignores a card click there and a network client is not told. */
    private void stackPromptTakesNoCard() {
        final Selection sel = gui.getSelection();
        if (sel != null && sel.cards().isEmpty() && sel.offersStackItems()) {
            throw new IllegalArgumentException("this prompt takes a spell or ability on the stack: use selectStack with an id from selection.stack");
        }
    }

    /**
     * A spell or ability on the stack that the prompt offers as a target. The host asks a network client to
     * pick these in its stack view, and tells them apart by the id of the stack entry.
     */
    private StackItemView stackItem(final int id) {
        final Selection sel = gui.getSelection();
        if (sel != null) {
            for (final TrackableObject o : sel.targets()) {
                if (o instanceof StackItemView && o.getId() == id) {
                    return (StackItemView) o;
                }
            }
        }
        throw new IllegalArgumentException("the prompt does not offer stack item " + id + "; selection.stack lists the ones it does");
    }

    private PlayerView player(final int id) {
        final GameView gv = gui.getGameView();
        if (gv == null || gv.getTracker() == null) {
            throw new IllegalStateException("no game view");
        }
        final PlayerView pv = gv.getTracker().getObj(TrackableTypes.PlayerViewType, id);
        if (pv == null) {
            throw new IllegalArgumentException("no player with id " + id);
        }
        return pv;
    }

    /** What became of an action: not sent because its prompt is gone, sent, or sent with the view the same afterwards. */
    enum Acted { STALE, SENT, UNCHANGED }

    /**
     * The game as a caller reads it, without the prompt count. The host ignores a click it has no use for, such
     * as a creature that cannot block the chosen attacker, and tells a network client nothing (Forge's
     * NetGameController.selectCard answers true whatever the input did). A view that is the same after a
     * click is the sign the seat gets.
     */
    private Map<String, Object> view() {
        final Map<String, Object> m = gameSnapshot(true);
        m.remove("promptCount");
        return m;
    }

    /**
     * Sends one controller call and returns once the host has reacted and gone quiet. The host runs each
     * call on its own thread, so two sent back to back can overlap there. Waiting spaces them like clicks.
     */
    Acted act(final String action, final Integer id, final Integer color, final Act opts) throws InterruptedException {
        if (id == null && ("selectCard".equals(action) || "selectPlayer".equals(action) || "selectStack".equals(action))) {
            throw new IllegalArgumentException(action + " needs an id. Nothing was sent.");
        }
        if (color == null && "useMana".equals(action)) {
            throw new IllegalArgumentException("useMana needs a color. Nothing was sent.");
        }
        synchronized (actLock) {
            // Let the host finish anything a just-sent "auto-pass on" started before we resume its game thread.
            final long clear = lastYieldOnAt + YIELD_ON_GAP_MILLIS - System.currentTimeMillis();
            if (clear > 0) {
                Thread.sleep(clear);
            }
            // A prompt kept back for its selection is the one the host has up: the action is checked against it.
            awaitHeldPrompt();
            if (opts.at() != null && opts.at() != gui.prompt.count()) {
                return Acted.STALE;
            }
            final String refusal = notAsked(action);
            if (refusal != null) {
                throw new IllegalStateException(refusal);
            }
            final boolean pick = "selectCard".equals(action) || "selectPlayer".equals(action) || "selectStack".equals(action);
            final Map<String, Object> before = pick ? view() : null;
            // The stack before the action, to tell whether the action added to it.
            final StackItemView topBefore = top();
            final int sizeBefore = stackSize();
            long seen = revision.get();
            sending(() -> send(action, id, color, opts));
            settle(seen);
            final AgentGuiGame.Prompt pay = gui.prompt;
            // Not with a decision open, such as a choice of abilities the click brought up: the seat answers that first.
            if (opts.autoPay() && !deciding() && !pay.waiting() && pay.okEnabled() && autoLabel().equals(pay.okLabel())) {
                seen = revision.get();
                sending(() -> controller().selectButtonOk());
                settle(seen);
            }
            final boolean click = !"ok".equals(action) && !"endTurn".equals(action);
            if ((click && opts.endTurn()) || opts.pass()) {
                seen = revision.get();
                final StackItemView top = top();
                if (deciding() || !ownItemOnTop() || stackSize() <= sizeBefore || (topBefore != null && top.getId() == topBefore.getId())) {
                    // Nothing to pass: the action led to a decision or another prompt, an opponent's item is on top, or the
                    // action put nothing on the stack. An item that was there before the action is not passed,
                    // so a card the host refused resolves nothing and does not end the turn.
                } else if (!onlyOwnItemsOnStack()) {
                    // An opponent's item is under the seat's. One pass, and the seat is asked again about theirs.
                    sending(() -> controller().selectButtonOk());
                } else if (click && opts.endTurn()) {
                    // The action cast a spell or activated an ability: the rest of the turn passes with it.
                    sending(() -> send("endTurn", null, null, Act.PLAIN));
                } else {
                    sending(() -> controller().sendYieldUpdate(new YieldUpdate.StackYield(gui.getCurrentPlayer(), true, true)));
                }
                settle(seen);
            }
            // The answer is read after this: a prompt the action brought up is in it.
            awaitHeldPrompt();
            return before != null && before.equals(view()) ? Acted.UNCHANGED : Acted.SENT;
        }
    }

    /**
     * How an action is sent. {@code once}: OK passes priority one time, where it would yield until the stack
     * is empty. {@code endTurn}: with OK, also yield until end of turn; with another action, yield until end of
     * turn if it put the seat's own spell or ability on the stack. {@code autoPay}: press Auto if the
     * action leads to the prompt that pays a cost. {@code pass}: afterwards, pass priority if the seat's own
     * spell or ability is on top of the stack. With an opponent's item under the seat's on the stack, OK,
     * {@code pass} and {@code endTurn} with another action pass one time. {@code at}: send only while this is
     * the prompt count.
     */
    record Act(boolean once, boolean endTurn, boolean autoPay, boolean pass, Integer at) {
        static final Act PLAIN = new Act(false, false, false, false, null);
    }

    private static String autoLabel() {
        return label("lblAuto");
    }

    /** True while the seat is offered priority and the top of the stack is its own spell or ability. */
    private boolean ownItemOnTop() {
        final GameView gv = gui.getGameView();
        final PlayerView me = gui.getCurrentPlayer();
        final AgentGuiGame.Prompt p = gui.prompt;
        if (gv == null || me == null || p.waiting() || !p.okEnabled() || !p.message().startsWith(priorityPrefix())) {
            return false;
        }
        final StackItemView top = gv.peekStack();
        return top != null && top.getActivatingPlayer() != null && top.getActivatingPlayer().getId() == me.getId();
    }

    /**
     * Why an action is not sent, or null. While the seat waits, the host has no prompt up for it, and a click
     * sent then would answer whichever prompt comes next. A pending decision is something the seat is asked.
     * Cancel stays possible on the prompt that says the seat is yielding, where it ends the yield. Undo
     * and conceding are sent at any time. The answers after a game are checked where they are sent.
     */
    private String notAsked(final String action) {
        final GameView gv = gui.getGameView();
        final AgentGuiGame.Prompt p = gui.prompt;
        if (action == null || gv == null || gv.isGameOver() || gui.gameFinished || deciding()) {
            return null;
        }
        if (!p.waiting() && gui.answering != p.count()) {
            return null;
        }
        switch (action) {
            case "ok", "selectCard", "selectPlayer", "selectStack", "useMana", "endTurn", "alphaStrike":
                break;
            case "cancel":
                if (p.waiting() && p.cancelEnabled()) {
                    return null;
                }
                break;
            default:
                return null;
        }
        return "nothing is asked of the seat: " + action + " was not sent. Wait for the next prompt.";
    }

    /** True while a decision waits for the seat's answer. */
    private boolean deciding() {
        final PendingDecision d = gui.pending;
        return d != null && !d.isAnswered();
    }

    private StackItemView top() {
        final GameView gv = gui.getGameView();
        return gv == null ? null : gv.peekStack();
    }

    private int stackSize() {
        final GameView gv = gui.getGameView();
        return gv == null || gv.getStack() == null ? 0 : gv.getStack().size();
    }

    /**
     * True when every spell and ability on the stack is the seat's own. Forge's yield until the stack is empty
     * also passes an item that was under the seat's, and only a new item ends it.
     */
    private boolean onlyOwnItemsOnStack() {
        final GameView gv = gui.getGameView();
        final PlayerView me = gui.getCurrentPlayer();
        if (gv == null || me == null || gv.getStack() == null || gv.getStack().isEmpty()) {
            return false;
        }
        for (final StackItemView item : gv.getStack()) {
            if (item.getActivatingPlayer() == null || item.getActivatingPlayer().getId() != me.getId()) {
                return false;
            }
        }
        return true;
    }

    /** Waits for the host's first reaction after {@code seen}, then lets it settle: it sends several updates per action. */
    private void settle(long seen) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + ACT_SETTLE_MILLIS;
        long wait = ACT_FIRST_REACTION_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            final long now = awaitChange(seen, Math.min(wait, deadline - System.currentTimeMillis()));
            if (now == seen) {
                break; // quiet: the host is done reacting, or never reacted
            }
            seen = now;
            wait = ACT_QUIET_MILLIS;
        }
    }

    private void send(final String action, final Integer id, final Integer color, final Act opts) {
        final IGameController c = controller();
        final GameView gv = gui.getGameView();
        final PlayerView me = gui.getCurrentPlayer();
        final boolean yieldsTurn = "endTurn".equals(action) || ("ok".equals(action) && opts.endTurn());
        if (yieldsTurn && me == null) {
            throw new IllegalStateException("no game in progress");
        }
        // The clicks that end our turn: End Turn, and OK in our end step with nothing on the stack.
        int endsTurn = -1;
        if (gv != null && me != null && gv.getPlayerTurn() != null && gv.getPlayerTurn().getId() == me.getId()) {
            final boolean endTurn = yieldsTurn || ("cancel".equals(action) && endTurnLabel().equals(gui.prompt.cancelLabel()));
            final boolean lastPass = "ok".equals(action) && gv.getPhase() == PhaseType.END_OF_TURN
                    && (gv.getStack() == null || gv.getStack().isEmpty());
            if (endTurn || lastPass) {
                endsTurn = gv.getTurn();
            }
        }
        final boolean priority = !gui.prompt.waiting() && gui.prompt.message().startsWith(priorityPrefix());
        if (yieldsTurn) {
            // What the End Turn button does, whatever the Cancel button reads. On the priority prompt the host
            // passes when the yield arrives, and an OK after it would land on the next prompt.
            c.sendYieldUpdate(new YieldUpdate.SetAutoPassUntilEndOfTurn(me, true));
            if ("ok".equals(action) && !priority) {
                c.selectButtonOk();
            }
        } else if ("ok".equals(action) && !opts.once() && ownItemOnTop() && onlyOwnItemsOnStack()) {
            // The host passes for the seat until the stack is empty, and stops when an opponent adds to it or attacks.
            // With an opponent's item under the seat's, OK is one pass.
            c.sendYieldUpdate(new YieldUpdate.StackYield(me, true, true));
        } else {
            sendAction(c, action, id, color);
        }
        if (endsTurn >= 0) {
            // Auto-pass goes on after the click. Sent while our prompt is still up, it makes the host recompute
            // our actions on a network thread while the click resumes the game thread, and the host died with a
            // ConcurrentModificationException.
            synchronized (yieldLock) {
                endedTurn = endsTurn;
                sendYieldPrefsLocked(false);
            }
        }
    }

    private void sendAction(final IGameController c, final String action, final Integer id, final Integer color) {
        switch (action) {
            case "ok" -> c.selectButtonOk();
            case "cancel" -> c.selectButtonCancel();
            case "selectCard" -> {
                stackPromptTakesNoCard();
                c.selectCard(card(id), null, null);
            }
            case "selectPlayer" -> c.selectPlayer(player(id), null);
            case "selectStack" -> c.selectStackItem(stackItem(id));
            case "useMana" -> c.useMana((byte) (int) color);
            case "alphaStrike" -> c.alphaStrike();
            case "undo" -> c.undoLastAction();
            case "concede" -> {
                cancelSelection(c);
                c.concede();
            }
            case "quit" -> {
                finishedGame("quit", " Concede first, or disconnect.");
                c.nextGameDecision(NextGameDecision.QUIT);
            }
            case "continue" -> {
                undecided(finishedGame("continue", ""));
                unanswered();
                c.nextGameDecision(NextGameDecision.CONTINUE);
                decisionGame = gui.gamesOpened;
                decision = NextGameDecision.CONTINUE;
            }
            case "newMatch" -> {
                finishedGame("newMatch", "");
                unanswered();
                c.nextGameDecision(NextGameDecision.NEW);
                decisionGame = gui.gamesOpened;
                decision = NextGameDecision.NEW;
            }
            default -> throw new IllegalArgumentException("unknown action " + action);
        }
    }

    /**
     * The seat's finished game. Forge's host acts on quit, continue and newMatch whenever they arrive
     * (HostedMatch.addNextGameDecision): during a game, quit ends the match for everyone, and continue ends the
     * game and starts another once every human player has sent it. Forge's clients offer the three only on the
     * screen that ends a game, so they are sent only then.
     */
    private GameView finishedGame(final String action, final String instead) {
        final GameView gv = gui.getGameView();
        if (gv == null || !gv.isGameOver()) {
            throw new IllegalStateException("no game has ended: " + action + " answers the end of a game. Nothing was sent." + instead);
        }
        return gv;
    }

    /** Forge's own clients offer the next game only while the match is undecided (ViewWinLose). */
    private static void undecided(final GameView gv) {
        if (gv.isMatchOver()) {
            throw new IllegalStateException("the match is over: quit leaves it, newMatch plays it again");
        }
    }

    /** One answer per finished game. The host keeps it until every player has answered. */
    private void unanswered() {
        if (decisionGame == gui.gamesOpened) {
            throw new IllegalStateException("you have already answered the end of this game with "
                    + (decision == NextGameDecision.NEW ? "newMatch" : "continue") + ". The next game starts when every player has answered. Nothing was sent.");
        }
    }

    /**
     * Backs out of a prompt that is choosing cards or targets before conceding. Forge's target prompt asks
     * again after the game is over, without end, and the host's game thread died with a StackOverflowError
     * when the seat conceded with one open.
     */
    private void cancelSelection(final IGameController c) {
        final Selection sel = gui.getSelection();
        if (!gui.prompt.cancelEnabled() || sel == null || (sel.cards().isEmpty() && sel.targets().isEmpty())) {
            return;
        }
        final long seen = revision.get();
        c.selectButtonCancel();
        try {
            awaitChange(seen, CANCEL_BEFORE_CONCEDE_MILLIS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Checks a continue before it is sent, and takes the cards the seat moves between its main deck and
     * sideboard before the next game. Both lists empty is no change. The host asks for the main deck once every
     * player has continued. True when the seat had already continued after this game: its choice of cards is
     * replaced and nothing more goes to the host, which holds its answer. A repeat that changes nothing is an error.
     */
    boolean continueAgain(final List<String> in, final List<String> out) {
        final GameView gv = finishedGame("continue", "");
        undecided(gv);
        Sideboarding.Change change = null;
        if (!in.isEmpty() || !out.isEmpty()) {
            final Sideboarding.Decks decks = gui.matchDeck;
            if (decks == null || !gui.sideboardingOpen()) {
                throw new IllegalStateException("no cards can be moved now. Sideboarding is open after a game that did not end the match.");
            }
            change = new Sideboarding.Change(List.copyOf(in), List.copyOf(out));
            Sideboarding.apply(decks, change, gv.getGameType());
        }
        if (decisionGame != gui.gamesOpened) {
            gui.sideboardChange = change;
            return false;
        }
        if (decision != NextGameDecision.CONTINUE || Objects.equals(change, gui.sideboardChange)) {
            unanswered();
        }
        gui.sideboardChange = change;
        changed();
        return true;
    }

    Map<String, Object> sideboardSnapshot() {
        final GameView gv = gui.getGameView();
        return Sideboarding.snapshot(gui.matchDeck, gv == null ? null : gv.getGameType(), gui.sideboardingOpen());
    }

    /** Answers a decision and, like {@link #act}, returns once the host has reacted and gone quiet. False for an unknown id. */
    boolean decide(final int id, final List<Integer> indices, final String text) throws InterruptedException {
        synchronized (actLock) {
            final long seen = revision.get();
            if (!gui.answer(id, indices, text)) {
                return false;
            }
            settle(seen);
            return true;
        }
    }

    // ---- snapshot ----

    Map<String, Object> status() {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("revision", revision.get());
        // Not under "bridge": forge-mcp-server puts its own entry of that name in front of this status.
        final Map<String, Object> build = new LinkedHashMap<>();
        build.put("bridge", Versions.bridge());
        build.put("forge", Versions.forge());
        m.put("build", build);
        final Map<String, Object> conn = new LinkedHashMap<>();
        // Read once: a disconnect can come between two reads.
        final FGameClient c = client;
        conn.put("connected", connected && c != null);
        conn.put("host", host);
        conn.put("port", port);
        conn.put("name", name);
        conn.put("reconnectState", c == null ? null : c.getReconnectState().name());
        conn.put("closeReason", closeReason);
        m.put("connection", conn);
        m.put("lobby", lobbySnapshot());
        m.put("draft", draftSnapshot(false));
        final TableSeat seat = table;
        if (seat != null) {
            m.put("table", seat.summary());
        }
        m.put("game", gameSnapshot(false));
        synchronized (chat) {
            m.put("chat", new ArrayList<>(chat));
            m.put("chatCount", chatCount);
        }
        return m;
    }

    Map<String, Object> lobbySnapshot() {
        final Map<String, Object> m = Snapshots.lobby(lobbyData, lobby, mySlot, lobbyDeck);
        final String notice = eventNotice;
        if (notice != null && m.get("event") instanceof Map<?, ?> event) {
            // Chat keeps its last lines only, and lines of a lobby the seat has left.
            @SuppressWarnings("unchecked")
            final Map<String, Object> em = (Map<String, Object>) event;
            em.put("notice", notice);
        }
        return m;
    }

    Map<String, Object> draftSnapshot(final boolean withCards) {
        // Under the lock a new draft takes to start, so the pack and the picks are of the event named.
        synchronized (draftLock) {
            final Map<String, Object> m = Snapshots.draft(draft, picks, autoPicks, withCards);
            // The event the listed picks were made in, so a reader can tell one draft from the next.
            m.put("eventId", draftEventId);
            // Forge tells a seat nothing of the cards it picked for it while it was gone, also not when it is back.
            // By the lobby's event too: a seat that left before its first pack has no draft of its own yet.
            m.put("awayDuringDraft", awayInEvent != null && (awayInEvent.equals(draftEventId) || awayInEvent.equals(lobbyEventId())));
            return m;
        }
    }

    Map<String, Object> poolSnapshot() {
        return Snapshots.pool(draft);
    }

    Deck pool() {
        return draft.pool();
    }

    Map<String, Object> gameSnapshot(final boolean full) {
        final Snapshots.AutoPass passing = new Snapshots.AutoPass(autoPass, yieldSent && gui.gamesOpened == yieldSentForGame);
        return Snapshots.game(gui, priorityPrefix(), passing, full);
    }

    List<String> gameLog(final int since) {
        final List<String> out = new ArrayList<>();
        final GameView gv = gui.getGameView();
        if (gv == null || gv.getGameLog() == null) {
            return out;
        }
        final List<GameLogEntry> all = gv.getGameLog().getAllEntries();
        for (int i = Math.max(0, since); i < all.size(); i++) {
            out.add(all.get(i).toString());
        }
        return out;
    }
}
