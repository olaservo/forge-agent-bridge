package forge.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import forge.deck.Deck;
import forge.gamemodes.match.GameLobby.GameLobbyData;
import forge.gamemodes.net.ChatMessage;
import forge.gamemodes.net.EventFormat;
import forge.gamemodes.net.client.ClientGameLobby;
import forge.gamemodes.net.client.FGameClient;
import forge.gamemodes.net.client.FGameClient.ReconnectState;
import forge.gamemodes.net.event.DraftPickEvent;
import forge.gamemodes.net.event.UpdateLobbyPlayerEvent;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.RemoteClient;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.gui.interfaces.IDraftEventHandler;
import forge.interfaces.ILobbyListener;
import forge.item.PaperCard;
import io.netty.channel.Channel;

/** Forge's own client, as a phone or a desktop runs it, in a hosted lobby or draft when its connection drops once. */
public class StockClientDraftReconnectTest {

    private MatchHost host;
    private ServerGameLobby lobby;
    private Thread loop;
    private FGameClient client;
    private int[] backoff;
    private int[] forgesBackoff;

    private volatile List<PaperCard> pack = List.of();
    private volatile int draftSeat = -1;
    private volatile int slot = -1;
    private final AtomicInteger lobbies = new AtomicInteger();
    private final AtomicInteger packs = new AtomicInteger();
    private final AtomicInteger ownPicks = new AtomicInteger();
    private final List<ReconnectState> states = new CopyOnWriteArrayList<>();

    @BeforeClass
    public void initializeModel() throws Exception {
        RiggedMatch.initializeModel();
        // Forge waits 1, 5, 15, 45 and 60 s between tries, which is two and a half minutes in all.
        final Field f = FGameClient.class.getDeclaredField("BACKOFF_SECONDS");
        f.setAccessible(true);
        backoff = (int[]) f.get(null);
        forgesBackoff = backoff.clone();
        System.arraycopy(new int[] {1, 2, 2, 2, 2}, 0, backoff, 0, 5);
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() throws Exception {
        if (client != null) {
            client.close();
        }
        if (host != null) {
            host.close();
            loop.join(5_000);
        }
    }

    @AfterClass(alwaysRun = true)
    public void restoreBackoff() {
        if (forgesBackoff != null) {
            System.arraycopy(forgesBackoff, 0, backoff, 0, forgesBackoff.length);
        }
    }

    /** Hosts a two-player draft against Forge's AI, or a lobby with no event, and seats Forge's client in it. */
    private void join(final HostEvent event) throws Exception {
        pack = List.of();
        packs.set(0);
        ownPicks.set(0);
        states.clear();
        slot = -1;
        final int port = RiggedMatch.freePort();
        host = new MatchHost(port, 2, false, 1, 1, List.of(), event);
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

        final AgentGuiGame gui = new AgentGuiGame(() -> { }, states::add);
        client = new FGameClient("Phone", gui, "127.0.0.1", port);
        final ClientGameLobby clientLobby = new ClientGameLobby();
        client.addLobbyListener(new ILobbyListener() {
            @Override public void update(final GameLobbyData state, final int s) {
                slot = s;
                lobbies.incrementAndGet();
            }
            @Override public void message(final String source, final String message, final ChatMessage.MessageType type) { }
            @Override public void close() { }
            @Override public ClientGameLobby getLobby() {
                return clientLobby;
            }
        });
        client.setDraftHandler(new IDraftEventHandler() {
            @Override public void draftPackArrived(final int seat, final List<PaperCard> cards, final int packNo, final int pickNo, final int timer) {
                draftSeat = seat;
                pack = new ArrayList<>(cards);
                packs.incrementAndGet();
            }
            @Override public void draftSeatPicked(final int seat, final int[] depths) {
                if (seat == draftSeat) {
                    ownPicks.incrementAndGet();
                }
            }
            @Override public void draftAutoPicked(final int seat, final PaperCard card, final int packNo, final int pickInPack) { }
            @Override public void receiveEventPool(final String eventId, final Deck pool) { }
        });
        client.connect();
        AgentGameTest.waitFor("the client has a slot", 20_000, () -> slot >= 0);
    }

    private void cutTheConnection() throws Exception {
        final RemoteClient remote = FServerManager.getInstance().getClientBySlotIndex(slot);
        final Field channel = RemoteClient.class.getDeclaredField("channel");
        channel.setAccessible(true);
        ((Channel) channel.get(remote)).close();
        AgentGameTest.waitFor("the client reconnects", 10_000, () -> states.contains(ReconnectState.RECONNECTING));
    }

    /** With no draft or match the host frees the slot, and the client joins as a new player. */
    @Test(timeOut = 150_000)
    public void aStockClientThatDropsInTheLobbyIsConnectedAgain() throws Exception {
        join(null);
        cutTheConnection();
        final int before = lobbies.get();
        AgentGameTest.waitFor("the client is connected and sent the lobby", 20_000,
                () -> client.getReconnectState() == ReconnectState.CONNECTED && lobbies.get() > before);
        client.send(UpdateLobbyPlayerEvent.isReadyUpdate(true));
        AgentGameTest.waitFor("the host sees it ready", 10_000, () -> lobby.getSlot(slot).isReady());
    }

    @Test(timeOut = 150_000)
    public void aStockClientIsConnectedAfterItsPackIsSentAgain() throws Exception {
        join(new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("Cube Tutor 720"), null, 2, 0, 120, SequenceDraft.Variant.GLIMPSE));
        client.send(UpdateLobbyPlayerEvent.isReadyUpdate(true));
        AgentGameTest.waitFor("the first pack", 60_000, () -> packs.get() > 0);

        final int before = packs.get();
        cutTheConnection();
        AgentGameTest.waitFor("the pack is sent again", 20_000, () -> packs.get() > before);

        // Longer than the client's 5 s watch and its next try.
        Thread.sleep(9_000);
        final int picked = ownPicks.get();
        client.send(new DraftPickEvent(draftSeat, pack.get(0)));
        Thread.sleep(2_000);
        final boolean taken = ownPicks.get() > picked;
        assertEquals(client.getReconnectState(), ReconnectState.CONNECTED, "states: " + states);
        assertTrue(taken, "the pick after the reconnect reaches the host");
    }
}
