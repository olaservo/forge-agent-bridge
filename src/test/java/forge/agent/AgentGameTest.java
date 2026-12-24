package forge.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import forge.game.player.Player;
import forge.gamemodes.match.LobbySlot;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.ChatMessage;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.interfaces.IUpdateable;

/**
 * Hosts a Limited match in-process with the host seat played by the AI and lets the bridge take
 * the other seat, driven over its HTTP API like the MCP server does. The agent's deck is lands
 * plus Goblin Bushwhacker (kicker: an optional-cost dialog when cast) and Civic Wayfinder (an
 * enters trigger with a yes/no prompt, then a library-search dialog), so the pending-decision
 * path is exercised. The host puts three Forests in play on the agent's first turn, so that it casts one
 * of them at once. The host's deck is all lands, so the game ends when the agent's creatures have attacked
 * for 20. Policy: answer a decision with its first option; on our main phase try each
 * hand card once (lands get played, spells get cast with Auto payment); otherwise press OK; when
 * OK is disabled, Cancel if allowed, else select the first card the prompt offers, or the first card
 * in hand (discard to hand size).
 */
public class AgentGameTest {

    private static final String DECK = String.join("\n",
            "[metadata]",
            "Name=Agent Kicker Test",
            "[Main]",
            "4 Mountain",
            "14 Forest",
            "4 Goblin Bushwhacker",
            "18 Civic Wayfinder");

    private FServerManager server;
    private ServerGameLobby lobby;
    private AgentBridge bridge;
    private BridgeHttp http;

    @BeforeClass
    public void initializeModel() {
        RiggedMatch.initializeModel();
    }

    @AfterClass(alwaysRun = true)
    public void tearDown() throws Exception {
        try {
            if (http != null) {
                http.saveFixtures("game");
            }
        } finally {
            if (bridge != null) {
                bridge.stop();
            }
            if (server != null) {
                server.stopServer();
            }
        }
    }

    @Test(timeOut = 600_000)
    public void agentPlaysAMatchAgainstTheHostAi() throws Exception {
        final int hostPort = RiggedMatch.freePort();
        server = FServerManager.getInstance();
        lobby = new ServerGameLobby();
        server.startServer(hostPort);
        server.setLobby(lobby);
        lobby.setListener(new IUpdateable() {
            @Override
            public void update(final boolean fullUpdate) {
                server.updateLobbyState();
            }

            @Override
            public void update(final int slot, final LobbySlotType type) {
            }
        });

        final LobbySlot hostSlot = lobby.getSlot(0);
        hostSlot.setType(LobbySlotType.AI);
        hostSlot.setDeck(RiggedMatch.deck("Host lands", "40 Forest"));
        hostSlot.setIsReady(true);
        MatchHost.setLimited(lobby, true);

        bridge = new AgentBridge();
        bridge.start(0);
        http = new BridgeHttp(bridge.port());

        http.post("/connect", BridgeHttp.body("host", "127.0.0.1", "port", hostPort, "name", "AgentBot"));
        waitFor("agent takes lobby slot 1", 20_000, () -> http.get("/status").getAsJsonObject("lobby").get("mySlot").getAsInt() == 1);

        final JsonObject deck = http.post("/lobby/deck", BridgeHttp.body("dck", DECK));
        assertEquals(deck.get("size").getAsInt(), 40, "deck text parsed: " + deck);
        final JsonObject lobbyAfterReady = http.post("/lobby/ready", BridgeHttp.body("ready", true));
        assertEquals(lobbyAfterReady.get("mySlot").getAsInt(), 1);
        http.post("/chat", BridgeHttp.body("text", "gl hf"));
        waitFor("the host sends our chat line back under our name", 20_000,
                () -> http.get("/status").getAsJsonArray("chat").contains(BridgeHttp.body("from", "AgentBot", "text", "gl hf")));
        waitFor("host sees the agent's deck and ready flag", 20_000,
                () -> lobby.getSlot(1).isReady() && lobby.getSlot(1).getDeck() != null);

        final JsonObject err = http.postExpectingError("/game/act", BridgeHttp.body("action", "ok"));
        assertTrue(err.get("error").getAsString().contains("no game"), "acting before the game is an error: " + err);

        final Runnable start = lobby.startGame();
        assertNotNull(start, "lobby accepted the match setup");
        start.run();
        waitFor("agent gets openView", 30_000, () -> http.get("/game").get("inGame").getAsBoolean());

        int actions = 0;
        int decisions = 0;
        int casts = 0;
        int searches = 0;
        long lastCardSelect = 0;
        String lastAutoPrompt = null;
        boolean landsPut = false;
        final Set<String> decisionKinds = new LinkedHashSet<>();
        final Set<String> tried = new HashSet<>();
        long seen = -1;
        int quiet = 0;
        final long deadline = System.currentTimeMillis() + 540_000;
        JsonObject g = http.get("/game");
        while (!g.get("gameOver").getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < deadline, "game did not end in time; last state " + g);
            final JsonObject status = http.get("/wait", Map.of("since", String.valueOf(seen), "timeout", "3"));
            final long rev = status.get("revision").getAsLong();
            if (rev == seen && ++quiet < 2) {
                continue; // nothing new since we last acted; the host is thinking
            }
            // Something changed, or six seconds passed with no reaction (a rejected card selection
            // produces no event at all), so re-evaluate the current state.
            quiet = 0;
            seen = rev;
            final JsonObject now = http.get("/game");
            if (!now.has("gameOver")) {
                continue; // Forge's client closed a connection that was silent for 45 s and is reconnecting
            }
            g = now;
            if (g.get("gameOver").getAsBoolean()) {
                break;
            }
            final JsonObject buttons = g.getAsJsonObject("buttons");
            final boolean okEnabled = buttons.get("okEnabled").getAsBoolean();
            final boolean cancelEnabled = buttons.get("cancelEnabled").getAsBoolean();
            final String okLabel = buttons.get("ok").getAsString();
            final JsonElement pd = g.get("pendingDecision");
            final boolean myTurn = isMe(g, g.get("activePlayer"));
            final String phase = g.get("phase").isJsonNull() ? "" : g.get("phase").getAsString();

            if (!landsPut && myTurn && phase.startsWith("MAIN") && okEnabled && g.get("priorityPrompt").getAsBoolean()) {
                landsPut = true;
                for (final Player p : lobby.getHostedMatch().getGame().getPlayers()) {
                    for (int i = 0; i < 3 && "AgentBot".equals(p.getName()); i++) {
                        RiggedMatch.put(p, "Forest");
                    }
                }
            }

            if (pd != null && !pd.isJsonNull()) {
                final JsonObject d = pd.getAsJsonObject();
                http.record("GET /game#decision", g);
                decisions++;
                decisionKinds.add(d.get("kind").getAsString());
                final JsonArray choices = new JsonArray();
                final String kind = d.get("kind").getAsString();
                String text = null;
                if ("text".equals(kind) || "number".equals(kind) || "assign".equals(kind)) {
                    text = d.get("default").isJsonNull() ? "0" : d.get("default").getAsString();
                } else {
                    final int min = d.get("min").getAsInt();
                    final int n = d.getAsJsonArray("options").size();
                    for (int i = 0; i < Math.max(min, 1) && i < n; i++) {
                        choices.add(i);
                    }
                }
                http.post("/game/decide", BridgeHttp.body("id", d.get("id").getAsInt(), "choices", choices, "text", text));
            } else if (g.get("waiting").getAsBoolean()) {
                assertFalse(iHavePriority(g), "no priority while waiting: " + g);
                // The other player is acting; nothing to do.
            } else if ("Auto".equals(okLabel)) {
                // Auto can be enabled for a cost the lands cannot pay (a kicked spell); pressing it again changes
                // nothing, so the second time on the same prompt, cancel.
                final boolean again = g.get("prompt").getAsString().equals(lastAutoPrompt);
                lastAutoPrompt = again ? null : g.get("prompt").getAsString();
                actions++;
                http.post("/game/act", BridgeHttp.body("action", okEnabled && !again ? "ok" : "cancel"));
            } else if (okEnabled && myTurn && "COMBAT_DECLARE_ATTACKERS".equals(phase) && tried.add(g.get("turn").getAsInt() + ":attack")) {
                actions++;
                http.post("/game/act", BridgeHttp.body("action", "alphaStrike"));
            } else if (librarySearch(g) != null) {
                // Forge shows a search as a prompt that accepts cards in the library, not as a dialog.
                searches++;
                actions++;
                http.post("/game/act", BridgeHttp.body("action", "selectCard", "id", librarySearch(g)));
            } else if (g.get("priorityPrompt").getAsBoolean() && myTurn && phase.startsWith("MAIN") && nextUntried(g, tried) != null
                    && System.currentTimeMillis() - lastCardSelect > 2_000) {
                // Two selections close together run concurrently on the host and can wedge the game thread.
                final JsonObject card = nextUntried(g, tried);
                tried.add(key(g, card));
                casts++;
                actions++;
                lastCardSelect = System.currentTimeMillis();
                http.post("/game/act", BridgeHttp.body("action", "selectCard", "id", card.get("id").getAsInt()));
            } else if (okEnabled) {
                actions++;
                http.post("/game/act", BridgeHttp.body("action", "ok"));
            } else if (cancelEnabled) {
                actions++;
                http.post("/game/act", BridgeHttp.body("action", "cancel"));
            } else if (System.currentTimeMillis() - lastCardSelect > 2_000) {
                // A prompt that accepts only some cards says which in selection (a discard of the highest mana value).
                final JsonArray offered = g.has("selection") ? g.getAsJsonObject("selection").getAsJsonArray("cards") : new JsonArray();
                // A prompt that takes several cards: picking the first again would unpick it (Curse of the Cabal, sacrifice 2).
                final Integer next = RiggedMatch.required(g);
                final JsonObject card = offered.isEmpty() ? firstCardInHand(g) : next != null ? byId(offered, next) : offered.get(0).getAsJsonObject();
                if (card != null) {
                    actions++;
                    lastCardSelect = System.currentTimeMillis();
                    http.post("/game/act", BridgeHttp.body("action", "selectCard", "id", card.get("id").getAsInt()));
                }
            }
        }

        final JsonObject full = http.get("/game");
        assertFalse(full.get("winner").getAsString().isEmpty(), "winner reported: " + full);
        assertTrue(full.get("turn").getAsInt() > 1, "more than one turn: " + full);
        assertTrue(full.get("prompt").getAsString().startsWith("Game over. Winner: "), "the prompt says the game is over: " + full);
        assertFalse(full.get("waiting").getAsBoolean(), "not waiting after game over: " + full);
        assertFalse(full.get("hasPriority").getAsBoolean(), "no priority after game over: " + full);
        assertTrue(actions > 10, "agent passed priority through the game: " + actions);
        assertTrue(decisions + searches > 0, "a kicker dialog or a library search was answered");
        final JsonObject log = http.get("/game/log", Map.of("since", "0"));
        assertTrue(log.getAsJsonArray("log").size() > 10, "game log arrived");
        System.out.println("[AgentGameTest] game over on turn " + full.get("turn") + ", winner " + full.get("winner")
                + ", " + actions + " actions, " + casts + " card selections on our main phase, " + decisions + " decisions " + decisionKinds + ", " + searches + " library searches"
                + ", " + full.get("incorrectActions") + " incorrect");

        http.post("/game/act", BridgeHttp.body("action", "quit"));
        waitFor("host ends the match", 30_000, () -> !lobby.isMatchActive());
        assertFalse(lobby.getSlot(1).isReady(), "lobby resets ready flags after the match");
        final JsonObject end = http.get("/status");
        assertFalse(end.getAsJsonObject("game").get("inGame").getAsBoolean());
        final int shown = end.getAsJsonArray("chat").size();
        assertTrue(shown == 20 ? end.get("chatCount").getAsInt() >= 20 : end.get("chatCount").getAsInt() == shown, "chatCount counts every line: " + end);
        http.post("/disconnect", new JsonObject());
    }

    /** The session keeps the lines the status shows and no more, and counts every line it was sent. */
    @Test
    public void theStatusShowsTheLastChatLinesAndCountsThemAll() {
        final AgentSession session = new AgentSession();
        assertEquals(session.status().get("chat"), List.of());
        assertEquals(session.status().get("chatCount"), 0);
        for (int i = 1; i <= 19; i++) {
            session.message(i % 2 == 0 ? "AgentBot" : null, "line " + i, ChatMessage.MessageType.PLAYER);
        }
        final List<?> few = (List<?>) session.status().get("chat");
        assertEquals(few.size(), 19);
        assertEquals(few.get(0), new AgentSession.ChatLine(null, "line 1"));
        assertEquals(session.status().get("chatCount"), 19);
        for (int i = 20; i <= 45; i++) {
            session.message(i % 2 == 0 ? "AgentBot" : null, "line " + i, ChatMessage.MessageType.PLAYER);
        }
        final List<?> last = (List<?>) session.status().get("chat");
        assertEquals(last.size(), 20, "the last 20 lines: " + last);
        assertEquals(last.get(0), new AgentSession.ChatLine("AgentBot", "line 26"));
        assertEquals(last.get(19), new AgentSession.ChatLine(null, "line 45"));
        assertEquals(session.status().get("chatCount"), 45, "every line is counted");
    }

    private static boolean isMe(final JsonObject g, final JsonElement name) {
        return name != null && !name.isJsonNull() && !g.get("me").isJsonNull() && name.getAsString().equals(g.get("me").getAsString());
    }

    static boolean iHavePriority(final JsonObject g) {
        final JsonElement players = g.get("players");
        if (players == null || !players.isJsonArray()) {
            return false;
        }
        for (final JsonElement p : players.getAsJsonArray()) {
            final JsonObject po = p.getAsJsonObject();
            if (po.get("isMe").getAsBoolean()) {
                return po.get("hasPriority").getAsBoolean();
            }
        }
        return false;
    }

    /** One try per card per turn: a rejected selection (no mana, second land) is not worth repeating. */
    private static String key(final JsonObject g, final JsonObject card) {
        return g.get("turn").getAsInt() + ":" + card.get("id").getAsInt();
    }

    private static JsonObject nextUntried(final JsonObject g, final Set<String> tried) {
        final JsonArray hand = myHand(g);
        if (hand == null) {
            return null;
        }
        for (final JsonElement c : hand) {
            if (!tried.contains(key(g, c.getAsJsonObject()))) {
                return c.getAsJsonObject();
            }
        }
        return null;
    }

    /** The first card a library search offers, or null when the prompt is not a search or a card is chosen already. */
    private static Integer librarySearch(final JsonObject g) {
        if (!g.has("selection") || !g.getAsJsonObject("selection").getAsJsonArray("chosen").isEmpty()) {
            return null;
        }
        final JsonArray cards = g.getAsJsonObject("selection").getAsJsonArray("cards");
        final JsonObject first = cards.isEmpty() ? null : cards.get(0).getAsJsonObject();
        return first != null && "Library".equals(RiggedMatch.str(first.get("zone"))) ? first.get("id").getAsInt() : null;
    }

    private static JsonObject byId(final JsonArray cards, final int id) {
        for (final JsonElement c : cards) {
            if (c.getAsJsonObject().get("id").getAsInt() == id) {
                return c.getAsJsonObject();
            }
        }
        return cards.get(0).getAsJsonObject();
    }

    private static JsonObject firstCardInHand(final JsonObject g) {
        final JsonArray hand = myHand(g);
        return hand == null || hand.isEmpty() ? null : hand.get(0).getAsJsonObject();
    }

    private static JsonArray myHand(final JsonObject g) {
        final JsonElement players = g.get("players");
        if (players == null || !players.isJsonArray()) {
            return null;
        }
        for (final JsonElement p : players.getAsJsonArray()) {
            final JsonObject po = p.getAsJsonObject();
            if (po.get("isMe").getAsBoolean() && po.has("hand")) {
                return po.getAsJsonArray("hand");
            }
        }
        return null;
    }

    interface Check {
        boolean ok() throws Exception;
    }

    /** What a wait reads for the message of its timeout. */
    interface State {
        Object read() throws Exception;
    }

    static void waitFor(final String what, final long timeoutMillis, final Check cond) throws Exception {
        waitFor(what, timeoutMillis, cond, null);
    }

    /** The same wait, and its timeout says what {@code state} reads then. */
    static void waitFor(final String what, final long timeoutMillis, final Check cond, final State state) throws Exception {
        final long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!cond.ok()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("timed out waiting for: " + what + atTimeout(state));
            }
            Thread.sleep(100);
        }
    }

    private static String atTimeout(final State state) {
        if (state == null) {
            return "";
        }
        try {
            return "\nat the timeout: " + state.read();
        } catch (final Exception e) {
            return "\nat the timeout the state could not be read: " + e;
        }
    }
}
