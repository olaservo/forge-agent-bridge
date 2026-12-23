package forge.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.net.ServerSocket;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.google.gson.JsonObject;

import forge.gamemodes.match.LobbySlot;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.interfaces.IUpdateable;

/**
 * The sit-down call and auto-join against an in-process host. Both ports are picked free at run time,
 * so this test can run beside the others.
 */
public class AgentAutoJoinTest {

    private static final long INTERVAL_MILLIS = 300;
    private static final String PRECON_FILE = "res/quest/precons/Azorius Advance.dck";
    private static final String DECK = String.join("\n",
            "[metadata]",
            "Name=Agent Auto-Join Test",
            "[Main]",
            "20 Mountain",
            "20 Goblin Piker");

    private FServerManager server;
    private ServerGameLobby lobby;
    private AgentBridge bridge;
    private BridgeHttp http;

    @BeforeClass
    public void initializeModel() {
        RiggedMatch.initializeModel();
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() {
        if (bridge != null) {
            bridge.stop();
        }
        if (server != null) {
            server.stopServer();
        }
    }

    @Test(timeOut = 120_000)
    public void sitTakesASeatAndReadiesOnlyWithADeck() throws Exception {
        final int hostPort = freePort();
        host(hostPort);
        bridge = new AgentBridge();
        bridge.start(0);
        http = new BridgeHttp(bridge.port());

        final JsonObject err = http.postExpectingError("/sit",
                BridgeHttp.body("port", hostPort, "name", "SitBot", "deck", "no deck has this name"));
        assertTrue(err.get("error").getAsString().contains("no deck named"), "unknown deck is an error: " + err);
        Thread.sleep(500);
        final JsonObject noFile = http.postExpectingError("/sit",
                BridgeHttp.body("port", hostPort, "name", "SitBot", "deckFile", "res/quest/precons/no such file.dck"));
        assertTrue(noFile.get("error").getAsString().contains("no deck file"), "a missing deck file is an error: " + noFile);
        Thread.sleep(500);
        assertEquals(lobby.getSlot(1).getType(), LobbySlotType.OPEN, "a bad deck takes no seat");

        JsonObject st = http.post("/sit", BridgeHttp.body("port", hostPort, "name", "SitBot"));
        assertEquals(st.getAsJsonObject("lobby").get("mySlot").getAsInt(), 1, "the answer already has the slot: " + st);
        assertEquals(lobby.getSlot(1).getName(), "SitBot");
        Thread.sleep(500);
        assertFalse(lobby.getSlot(1).isReady(), "no deck, so not ready");

        http.post("/disconnect", new JsonObject());
        AgentGameTest.waitFor("the host sees the seat leave", 10_000, () -> lobby.getSlot(1).getType() == LobbySlotType.OPEN);
        // A deck that ships with Forge, by its path under the working directory
        st = http.post("/sit", BridgeHttp.body("port", hostPort, "name", "SitBot", "deckFile", PRECON_FILE));
        final JsonObject mine = st.getAsJsonObject("lobby").getAsJsonArray("slots").get(1).getAsJsonObject();
        assertTrue(mine.get("ready").getAsBoolean(), "the answer already shows the seat ready: " + st);
        assertTrue(seatedAndReady(), "the host has the deck and the ready flag");
        assertEquals(lobby.getSlot(1).getDeck().getName(), "Azorius Advance");
        assertEquals(lobby.getSlot(1).getDeck().getMain().countAll(), 60);

        // The lobby has two seats and SitBot holds the second
        final AgentBridge second = new AgentBridge();
        second.start(0);
        try {
            final JsonObject full = new BridgeHttp(second.port()).postExpectingError("/sit",
                    BridgeHttp.body("port", hostPort, "name", "LateBot"));
            assertTrue(full.get("error").getAsString().contains("gave no seat"), "a full lobby is an error: " + full);
        } finally {
            second.stop();
        }
    }

    @Test(timeOut = 120_000)
    public void aConnectThatReachesNoHostSaysSoAndLeavesTheSeatFree() throws Exception {
        final int hostPort = freePort();
        bridge = new AgentBridge();
        bridge.start(0);
        http = new BridgeHttp(bridge.port());

        for (final String route : new String[] {"/connect", "/sit"}) {
            final String error = http.postExpectingError(route, BridgeHttp.body("port", hostPort, "name", "LateBot")).get("error").getAsString();
            assertTrue(error.contains("127.0.0.1:" + hostPort) && error.contains("nothing is listening"), route + " names the address: " + error);
            assertFalse(error.contains("Exception"), route + " answers in plain words: " + error);
            final JsonObject connection = http.get("/status").getAsJsonObject("connection");
            assertFalse(connection.get("connected").getAsBoolean(), "not connected after " + route + ": " + connection);
            assertTrue(connection.get("reconnectState").isJsonNull() && connection.get("closeReason").isJsonNull(), "no client is kept after " + route + ": " + connection);
        }

        host(hostPort);
        final JsonObject st = http.post("/sit", BridgeHttp.body("port", hostPort, "name", "LateBot"));
        assertEquals(st.getAsJsonObject("lobby").get("mySlot").getAsInt(), 1, "the next try takes a seat: " + st);
        assertTrue(st.getAsJsonObject("connection").get("connected").getAsBoolean(), "and is connected: " + st);
    }

    @Test(timeOut = 120_000)
    public void autoJoinSitsDownOncePerLobby() throws Exception {
        final int hostPort = freePort();
        bridge = new AgentBridge();
        bridge.start(0);
        http = new BridgeHttp(bridge.port());
        bridge.autoJoin(BridgeHttp.body("host", "127.0.0.1", "port", hostPort, "name", "AutoBot", "dck", DECK), INTERVAL_MILLIS);

        Thread.sleep(3 * INTERVAL_MILLIS);
        assertFalse(http.get("/status").getAsJsonObject("connection").get("connected").getAsBoolean(), "no host yet");

        host(hostPort);
        AgentGameTest.waitFor("the seat is taken with a deck and ready", 20_000, this::seatedAndReady);
        assertEquals(lobby.getSlot(1).getName(), "AutoBot");

        http.post("/disconnect", new JsonObject());
        AgentGameTest.waitFor("the host sees the seat leave", 10_000, () -> lobby.getSlot(1).getType() == LobbySlotType.OPEN);
        Thread.sleep(5 * INTERVAL_MILLIS);
        assertEquals(lobby.getSlot(1).getType(), LobbySlotType.OPEN, "no second try while the same lobby is up");

        server.stopServer();
        Thread.sleep(3 * INTERVAL_MILLIS);
        host(hostPort);
        AgentGameTest.waitFor("the seat is taken at the next lobby", 20_000, this::seatedAndReady);
    }

    @Test(timeOut = 120_000)
    public void aStoppedBridgeTakesNoSeat() throws Exception {
        final int hostPort = freePort();
        bridge = new AgentBridge();
        bridge.start(0);
        bridge.autoJoin(BridgeHttp.body("host", "127.0.0.1", "port", hostPort, "name", "AutoBot", "dck", DECK), INTERVAL_MILLIS);
        Thread.sleep(3 * INTERVAL_MILLIS);
        bridge.stop();

        host(hostPort);
        Thread.sleep(10 * INTERVAL_MILLIS);
        assertEquals(lobby.getSlot(1).getType(), LobbySlotType.OPEN, "auto-join ended with its bridge");
        assertTrue(Thread.getAllStackTraces().keySet().stream().noneMatch(t -> "Agent-AutoJoin".equals(t.getName())), "no auto-join thread is left");
    }

    private void host(final int port) {
        server = FServerManager.getInstance();
        lobby = new ServerGameLobby();
        server.startServer(port);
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
    }

    private boolean seatedAndReady() {
        final LobbySlot slot = lobby.getSlot(1);
        return slot.getType() == LobbySlotType.REMOTE && slot.isReady() && slot.getDeck() != null;
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}
