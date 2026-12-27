package forge.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import forge.game.Game;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.HostedMatch;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.RemoteClient;
import forge.gamemodes.net.server.ServerGameLobby;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

/**
 * {@link MatchHost} with two bridge seats and no seat of its own. The first seat to join takes slot 0,
 * which a desktop host keeps for itself. Ports are picked free at run time.
 */
public class AgentHostedMatchTest {

    private static final String PRECON_FILE = "res/quest/precons/Azorius Advance.dck";
    private static final String DECK = String.join("\n",
            "[metadata]",
            "Name=Agent Hosted Match Test",
            "[Main]",
            "20 Mountain",
            "20 Goblin Piker");

    private MatchHost host;
    private ServerGameLobby lobby;
    private Thread loop;
    private int hostPort;
    private final List<AgentBridge> bridges = new ArrayList<>();

    @BeforeClass
    public void initializeModel() {
        RiggedMatch.initializeModel();
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() throws Exception {
        for (final AgentBridge b : bridges) {
            b.stop();
        }
        bridges.clear();
        if (host != null) {
            host.close();
            if (loop != null) {
                loop.join(5_000);
            }
        }
    }

    @Test(timeOut = 300_000)
    public void twoSeatsPlayTwoMatchesWithNoHostSeat() throws Exception {
        host(true);
        final BridgeHttp first = seat();
        final BridgeHttp second = seat();

        JsonObject st = first.post("/sit", BridgeHttp.body("port", hostPort, "name", "FirstBot", "dck", DECK));
        assertEquals(st.getAsJsonObject("lobby").get("mySlot").getAsInt(), 0, "the first seat takes slot 0: " + st);
        st = second.post("/sit", BridgeHttp.body("port", hostPort, "name", "SecondBot", "dck", DECK));
        assertEquals(st.getAsJsonObject("lobby").get("mySlot").getAsInt(), 1, "the second seat takes slot 1: " + st);

        final JsonObject full = seat().postExpectingError("/sit", BridgeHttp.body("port", hostPort, "name", "LateBot"));
        assertTrue(full.get("error").getAsString().contains("gave no seat"), "a full lobby is an error: " + full);

        inGame(first, second);
        final List<String> names = new ArrayList<>();
        for (final Player p : lobby.getHostedMatch().getGame().getPlayers()) {
            names.add(p.getName());
        }
        assertEquals(names, List.of("FirstBot", "SecondBot"), "the game has the two seats and nobody else");
        endMatch(first, second);
        assertFalse(lobby.getSlot(0).isReady() || lobby.getSlot(1).isReady(), "the host unreadies both seats after a match");
        assertEquals(lobby.getSlot(0).getType(), LobbySlotType.REMOTE, "the seats stay in the lobby");

        first.post("/lobby/ready", BridgeHttp.body("ready", true));
        second.post("/lobby/ready", BridgeHttp.body("ready", true));
        inGame(first, second);
        endMatch(first, second);
    }

    /**
     * A second match in the same lobby is game 1 of its match, as the first was. {@code gamesOpened} tells
     * them apart. The first seat's game state is recorded at the opening hand and the end of the first match,
     * back in the lobby, and at the opening hand of the second.
     */
    @Test(timeOut = 300_000)
    public void theSecondMatchOpensAsAnotherGame() throws Exception {
        host(true);
        final BridgeHttp first = seat();
        final BridgeHttp second = seat();
        try {
            first.post("/sit", BridgeHttp.body("port", hostPort, "name", "FirstBot", "dck", DECK));
            second.post("/sit", BridgeHttp.body("port", hostPort, "name", "SecondBot", "dck", DECK));
            inGame(first, second);
            openingHands(first, second);
            final JsonObject one = first.get("/game");
            first.record("GET /game#firstMatch", one);
            first.record("GET /status#firstMatch", first.get("/status"));

            first.post("/game/act", BridgeHttp.body("action", "concede", "id", null));
            for (final BridgeHttp seat : List.of(first, second)) {
                AgentGameTest.waitFor("the game ends on the concession", 30_000, () -> {
                    final JsonObject g = seat.get("/game");
                    return g.get("gameOver").getAsBoolean() && g.get("finished").getAsBoolean();
                }, () -> seat.get("/game"));
            }
            first.record("GET /game#firstMatchOver", first.get("/game"));
            first.record("GET /status#firstMatchOver", first.get("/status"));
            first.post("/game/act", BridgeHttp.body("action", "quit", "id", null));
            second.post("/game/act", BridgeHttp.body("action", "quit", "id", null));
            AgentGameTest.waitFor("the host ends the match", 30_000, () -> lobby.getHostedMatch() == null, () -> RiggedMatch.describe(lobby));
            Thread.sleep(1_000);
            first.record("GET /game#betweenMatches", first.get("/game"));

            first.post("/lobby/ready", BridgeHttp.body("ready", true));
            second.post("/lobby/ready", BridgeHttp.body("ready", true));
            inGame(first, second);
            openingHands(first, second);
            final JsonObject two = first.get("/game");
            first.record("GET /game#secondMatch", two);
            first.record("GET /status#secondMatch", first.get("/status"));
            first.record("GET /game/log#secondMatch", first.get("/game/log"));
            assertEquals(one.getAsJsonObject("match").get("game").getAsInt(), 1, "the first match opens with its game 1");
            assertEquals(two.getAsJsonObject("match").get("game").getAsInt(), 1, "the second match opens with its game 1");
            assertTrue(two.get("gamesOpened").getAsInt() > one.get("gamesOpened").getAsInt(),
                    "the second match is another game: " + one.get("gamesOpened") + " then " + two.get("gamesOpened"));
            endMatch(first, second);
        } finally {
            first.saveFixtures("rematch");
        }
    }

    /** The seat that is asked chooses to play, and both seats draw their seven cards. */
    private static void openingHands(final BridgeHttp... seats) throws Exception {
        for (final BridgeHttp seat : seats) {
            final JsonObject g = seat.get("/game");
            if (!g.get("waiting").getAsBoolean() && g.get("prompt").getAsString().contains("play or draw")) {
                seat.post("/game/act", BridgeHttp.body("action", "ok", "id", null));
            }
        }
        for (final BridgeHttp seat : seats) {
            AgentGameTest.waitFor("a seat has its opening hand", 30_000, () -> RiggedMatch.me(seat.get("/game")).getAsJsonArray("hand").size() == 7,
                    () -> seat.get("/game"));
        }
    }

    @Test(timeOut = 300_000)
    public void aDeckTheLobbyRefusesIsNamedInChat() throws Exception {
        host(false);
        final BridgeHttp first = seat();
        final BridgeHttp second = seat();
        first.post("/sit", BridgeHttp.body("port", hostPort, "name", "FirstBot", "dck", DECK));
        second.post("/sit", BridgeHttp.body("port", hostPort, "name", "SecondBot", "deckFile", PRECON_FILE));

        AgentGameTest.waitFor("the host says in chat that the 40-card deck is not legal", 20_000,
                () -> chat(first).contains("FirstBot's deck Agent Hosted Match Test is not legal here: should have at least 60 cards. "
                        + "Its main deck has 40 cards. Choose another deck."), () -> chat(first));
        // Under test the bridge runs from classes and the Forge jar is on the classpath.
        AgentGameTest.waitFor("each player who joins is told the host's Forge build", 10_000,
                () -> chat(second).contains(MatchHost.FORGE_BUILD + Versions.forge() + "."), () -> chat(second));
        assertEquals(first.get("/status").getAsJsonObject("build").get("forge").getAsString(), Versions.forge());
        assertEquals(first.get("/status").getAsJsonObject("build").get("bridge").getAsString(), "dev");
        Thread.sleep(RiggedMatch.PAST_START_DELAY_MILLIS); // longer than the host's start delay
        assertTrue(lobby.getHostedMatch() == null, "no match with a refused deck");

        first.post("/lobby/deck", BridgeHttp.body("dck", DECK.replace("20 Goblin Piker", "4 Goblin Piker\n36 Mountain")));
        inGame(first, second);
        endMatch(first, second);
    }

    /**
     * With no match running the host opens the slot of a seat whose connection breaks, and the seat joins again as a
     * new player. Forge says so for every slot but the first, which is the one a seat alone in the lobby holds.
     */
    @Test(timeOut = 120_000)
    public void aSeatAloneInTheLobbyComesBackWhenItsConnectionBreaks() throws Exception {
        host(true);
        final BridgeHttp seat = seat();
        JsonObject st = seat.post("/sit", BridgeHttp.body("port", hostPort, "name", "LoneBot", "dck", DECK));
        assertEquals(st.getAsJsonObject("lobby").get("mySlot").getAsInt(), 0, st.toString());
        AgentGameTest.waitFor("the seat is told the host's Forge build", 10_000, () -> chat(seat).contains(MatchHost.FORGE_BUILD));

        breakConnection(0);
        AgentGameTest.waitFor("the client is reconnecting", 10_000, () -> "RECONNECTING".equals(reconnectState(seat)));
        AgentGameTest.waitFor("the client is back", 20_000, () -> "CONNECTED".equals(reconnectState(seat)));
        Thread.sleep(7_000); // past the 5 s after which Forge's client asks for its seat again
        st = seat.get("/status");
        assertEquals(reconnectState(seat), "CONNECTED", st.toString());
        assertEquals(st.getAsJsonObject("lobby").get("mySlot").getAsInt(), 0, st.toString());
        assertFalse(st.getAsJsonObject("lobby").has("myDeck"), "a replacement slot has no submitted deck: " + st);
        assertEquals(lobby.getSlot(0).getName(), "LoneBot");
        assertEquals(lobby.getSlot(1).getType(), LobbySlotType.OPEN, "the seat holds one slot");
        assertTrue(FServerManager.getInstance().getClientBySlotIndex(0) != null);
        assertFalse(st.getAsJsonObject("lobby").getAsJsonArray("slots").get(0).getAsJsonObject().get("ready").getAsBoolean(),
                "the seat reads the lobby as the host has it, where the slot is a new player's: " + st);
    }

    /**
     * During a game Forge keeps the slot of a seat whose connection breaks, and the seat's client comes back to the
     * game. Forge's handler for the lost connection calls the server's lobby listener, which on a desktop host is
     * its lobby screen, and logs what a handler throws and carries on (GameProtocolHandler.exceptionCaught).
     */
    @Test(timeOut = 300_000)
    public void aSeatWhoseConnectionBreaksDuringAGameComesBackToIt() throws Exception {
        host(true);
        final BridgeHttp first = seat();
        final BridgeHttp second = seat();
        first.post("/sit", BridgeHttp.body("port", hostPort, "name", "FirstBot", "dck", DECK));
        second.post("/sit", BridgeHttp.body("port", hostPort, "name", "SecondBot", "dck", DECK));
        inGame(first, second);
        openingHands(first, second);

        final RemoteClient client = FServerManager.getInstance().getClientBySlotIndex(0);
        final List<Throwable> thrown = new CopyOnWriteArrayList<>();
        final Channel channel = channel(0);
        channel.pipeline().addBefore(channel.pipeline().lastContext().name(), "thrown", new ChannelInboundHandlerAdapter() {
            @Override
            public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
                thrown.add(cause);
                ctx.fireExceptionCaught(cause);
            }
        });
        channel.close();
        AgentGameTest.waitFor("the other seat is told", 10_000, () -> chat(second).contains("FirstBot disconnected."));
        AgentGameTest.waitFor("the seat is back", 30_000, () -> chat(second).contains("FirstBot has reconnected.") && "CONNECTED".equals(reconnectState(first)));
        assertTrue(FServerManager.getInstance().getClientBySlotIndex(0) == client, "Forge kept the seat's client");
        assertEquals(thrown, List.of(), "the host's handlers for the lost connection threw nothing");
        AgentGameTest.waitFor("the seat has the game again", 30_000, () -> {
            final JsonObject g = first.get("/game");
            return g.get("inGame").getAsBoolean() && RiggedMatch.me(g).getAsJsonArray("hand").size() == 7;
        });
        assertTrue(first.get("/status").getAsJsonObject("lobby").has("myDeck"), "a live match still owns the deck");
        endMatch(first, second);
    }

    /** Closes the host's end of the connection of the seat in a slot. */
    private static void breakConnection(final int slot) throws Exception {
        channel(slot).close();
    }

    /** The host's end of the connection of the seat in a slot. */
    private static Channel channel(final int slot) throws Exception {
        final Field channel = RemoteClient.class.getDeclaredField("channel");
        channel.setAccessible(true);
        return (Channel) channel.get(FServerManager.getInstance().getClientBySlotIndex(slot));
    }

    private static String reconnectState(final BridgeHttp seat) throws Exception {
        return seat.get("/status").getAsJsonObject("connection").get("reconnectState").getAsString();
    }

    private void host(final boolean limited) throws Exception {
        hostPort = RiggedMatch.freePort();
        host = new MatchHost(hostPort, 2, limited);
        host.startDelayMillis = RiggedMatch.START_DELAY_MILLIS;
        lobby = host.open();
        loop = new Thread(() -> {
            try {
                host.run();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "MatchHost-Test");
        loop.setDaemon(true);
        loop.start();
    }

    private BridgeHttp seat() throws Exception {
        final AgentBridge bridge = new AgentBridge();
        bridge.start(0);
        bridges.add(bridge);
        return new BridgeHttp(bridge.port());
    }

    private static String chat(final BridgeHttp seat) throws Exception {
        final StringBuilder text = new StringBuilder();
        for (final JsonElement line : seat.get("/status").getAsJsonArray("chat")) {
            text.append(line.getAsJsonObject().get("text").getAsString()).append('\n');
        }
        return text.toString();
    }

    /** Waits until the host has filled the libraries, since a concession while it sets the game up breaks the host. */
    private void inGame(final BridgeHttp... seats) throws Exception {
        AgentGameTest.waitFor("the host sets up the game", 40_000, () -> {
            final HostedMatch match = lobby.getHostedMatch();
            final Game game = match == null ? null : match.getGame();
            if (game == null || game.getPlayers().size() < 2) {
                return false;
            }
            for (final Player p : game.getPlayers()) {
                if (p.getCardsIn(ZoneType.Library).isEmpty()) {
                    return false;
                }
            }
            return true;
        }, () -> RiggedMatch.describe(lobby));
        Thread.sleep(500);
        for (final BridgeHttp seat : seats) {
            AgentGameTest.waitFor("a seat shows the first prompt of a game", 40_000, () -> {
                final JsonObject g = seat.get("/game");
                return g.get("inGame").getAsBoolean() && g.has("gameOver") && !g.get("gameOver").getAsBoolean()
                        && !g.get("prompt").getAsString().isEmpty();
            }, () -> seat.get("/game"));
        }
    }

    /** The first seat concedes, both leave the match, and the host goes back to waiting. */
    private void endMatch(final BridgeHttp first, final BridgeHttp second) throws Exception {
        first.post("/game/act", BridgeHttp.body("action", "concede", "id", null));
        for (final BridgeHttp seat : List.of(first, second)) {
            AgentGameTest.waitFor("the game ends on the concession", 30_000, () -> seat.get("/game").get("gameOver").getAsBoolean(), () -> seat.get("/game"));
        }
        // Seats that read the result before leaving take longer than the host's start delay
        Thread.sleep(RiggedMatch.PAST_START_DELAY_MILLIS + 1_000);
        assertTrue(first.get("/game").get("gameOver").getAsBoolean(), "the host starts no match while the seats are still in the finished one");
        first.post("/game/act", BridgeHttp.body("action", "quit", "id", null));
        second.post("/game/act", BridgeHttp.body("action", "quit", "id", null));
        AgentGameTest.waitFor("the host ends the match", 30_000, () -> lobby.getHostedMatch() == null, () -> RiggedMatch.describe(lobby));
    }
}
