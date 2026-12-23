package forge.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import forge.card.ColorSet;
import io.netty.channel.Channel;
import forge.card.MagicColor;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.HostedMatch;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.EventFormat;
import forge.gamemodes.net.EventPhase;
import forge.gamemodes.net.NetworkEvent;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.RemoteClient;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.gamemodes.limited.LimitedPlayer;
import forge.gamemodes.limited.LimitedPlayerAI;
import forge.gui.GuiBase;
import forge.item.PaperCard;
import forge.item.PaperCardPredicates;
import forge.localinstance.properties.ForgePreferences;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;

/**
 * {@link MatchHost} running a draft and a sealed event before its matches, with bridge seats and no seat of
 * its own. Ports are picked free at run time.
 */
public class AgentHostedEventTest {

    private static final String OTHER_DECK = String.join("\n",
            "[metadata]",
            "Name=Not From The Event",
            "[Main]",
            "40 Forest");

    private MatchHost host;
    private ServerGameLobby lobby;
    private Thread loop;
    private int hostPort;
    private final List<AgentBridge> bridges = new ArrayList<>();
    private final ExecutorService pickers = Executors.newCachedThreadPool();

    @BeforeClass
    public void initializeModel() {
        RiggedMatch.initializeModel();
    }

    @AfterClass(alwaysRun = true)
    public void stopPickers() {
        pickers.shutdownNow();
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
        assertNull(((AgentGuiBase) GuiBase.getInterface()).script, "a closed host leaves Forge's dialogs as they were");
    }

    /**
     * Three seats draft in a pod of four with one Forge AI drafter. The host unreadies them when the pools are
     * out, and the match is between the two that stay and ready with a deck.
     */
    @Test(timeOut = 420_000)
    public void threeSeatsDraftAndTwoOfThemPlay() throws Exception {
        host(3, 0, new HostEvent(EventFormat.BOOSTER_DRAFT, "block", List.of(), "M11", 4, 0, 0));
        assertTrue(host.eventLine().matches("MATCH_HOST_EVENT format=draft id=\\w+ pod=4 timer=0 product=.*Magic 2011 \\(M11\\)"), host.eventLine());
        final List<BridgeHttp> seats = List.of(seat(), seat(), seat());
        final List<String> names = List.of("FirstBot", "SecondBot", "ThirdBot");
        for (int i = 0; i < 3; i++) {
            final JsonObject st = seats.get(i).post("/sit", BridgeHttp.body("port", hostPort, "name", names.get(i)));
            assertEquals(st.getAsJsonObject("lobby").get("mySlot").getAsInt(), i);
        }
        AgentGameTest.waitFor("a seat that joins is told what the event is", 10_000,
                () -> chat(seats.get(2)).contains("This lobby hosts a booster draft") && chat(seats.get(2)).contains("pod of 4"));
        assertTrue(chat(seats.get(0)).contains("Forge's AI drafts in 1 seat"), chat(seats.get(0)));
        seats.get(0).post("/lobby/ready", BridgeHttp.body("ready", true));
        seats.get(1).post("/lobby/ready", BridgeHttp.body("ready", true));
        Thread.sleep(RiggedMatch.PAST_START_DELAY_MILLIS); // longer than the host's start delay
        assertEquals(lobby.getCurrentEvent().getParticipants().size(), 0, "no draft before the third seat is ready");
        seats.get(2).post("/lobby/ready", BridgeHttp.body("ready", true));

        final List<Future<Integer>> picking = new ArrayList<>();
        for (final BridgeHttp seat : seats) {
            picking.add(pickers.submit(() -> draft(seat)));
        }
        for (final Future<Integer> picked : picking) {
            assertEquals(picked.get(240, TimeUnit.SECONDS).intValue(), 45, "each seat makes 45 picks");
        }
        assertEquals(lobby.getCurrentEvent().getParticipants().size(), 4, "three seats and one AI drafter");

        AgentGameTest.waitFor("the host says the draft is over", 10_000, () -> chat(seats.get(0)).contains("The draft is over"));
        final String eventId = lobby.getCurrentEvent().getEventId();
        for (final BridgeHttp seat : seats) {
            AgentGameTest.waitFor("the host unreadies a seat and names the event for the match", 10_000, () -> {
                final JsonObject l = seat.get("/status").getAsJsonObject("lobby");
                final JsonObject mine = l.getAsJsonArray("slots").get(l.get("mySlot").getAsInt()).getAsJsonObject();
                return !mine.get("ready").getAsBoolean() && eventId.equals(l.get("activeEventId").getAsString());
            });
        }

        for (final BridgeHttp seat : seats.subList(0, 2)) {
            final JsonObject deck = buildDeck(seat);
            assertFalse(deck.get("ready").getAsBoolean(), "the deck is set and the seat is not ready yet: " + deck);
            seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        }
        Thread.sleep(RiggedMatch.PAST_START_DELAY_MILLIS);
        assertTrue(lobby.getHostedMatch() == null, "no match while a seat in the lobby is not ready");

        buildDeck(seats.get(2));
        AgentGameTest.waitFor("the third seat's deck reaches its slot", 10_000, () -> lobby.getSlot(2).getDeck() != null);
        seats.get(2).post("/lobby/ready", BridgeHttp.body("ready", true));
        AgentGameTest.waitFor("the host says a match is for two", 10_000, () -> chat(seats.get(0)).contains("3 players are ready here, and a match is for two."));
        Thread.sleep(RiggedMatch.PAST_START_DELAY_MILLIS); // longer than the host's start delay
        assertNull(lobby.getHostedMatch(), "no game of three after a draft");
        seats.get(2).post("/disconnect", new JsonObject());
        inGame(seats.get(0), seats.get(1));
        final List<String> players = new ArrayList<>();
        for (final Player p : lobby.getHostedMatch().getGame().getPlayers()) {
            players.add(p.getName());
        }
        assertEquals(players, List.of("FirstBot", "SecondBot"), "the match is between the seats that stayed");
        assertEquals(lobby.getSlot(2).getType(), LobbySlotType.OPEN);
        assertNull(lobby.getSlot(2).getDeck(), "the slot a player left holds no deck for the next player");
        endMatch(seats.get(0), seats.get(1));
    }

    /** With {@code --tables} the host opens lobbies for two after the draft, and the drafters play there with their decks. */
    @Test(timeOut = 420_000)
    public void theDraftersMoveToATable() throws Exception {
        host(2, 0, new HostEvent(EventFormat.BOOSTER_DRAFT, "block", List.of(), "M11", 2, 0, 0), 1);
        final List<BridgeHttp> seats = List.of(seat(), seat());
        final List<String> names = List.of("FirstBot", "SecondBot");
        for (int i = 0; i < 2; i++) {
            seats.get(i).post("/sit", BridgeHttp.body("port", hostPort, "name", names.get(i)));
            seats.get(i).post("/lobby/ready", BridgeHttp.body("ready", true));
        }
        final List<Future<Integer>> picking = new ArrayList<>();
        for (final BridgeHttp seat : seats) {
            picking.add(pickers.submit(() -> draft(seat)));
        }
        for (final Future<Integer> picked : picking) {
            assertEquals(picked.get(240, TimeUnit.SECONDS).intValue(), 45, "each seat makes 45 picks");
        }
        AgentGameTest.waitFor("the table opens and a drafter is told where", 120_000,
                () -> chat(seats.get(0)).contains("Table 1 is open at 127.0.0.1 port "));
        final int tablePort = host.openTables.get(1);
        final String eventId = lobby.getCurrentEvent().getEventId();

        buildDeck(seats.get(0)); // one drafter builds before the move and one after
        for (int i = 0; i < 2; i++) {
            seats.get(i).post("/disconnect", new JsonObject());
            seats.get(i).post("/sit", BridgeHttp.body("port", tablePort, "name", names.get(i)));
        }
        AgentGameTest.waitFor("the table says what it is for", 10_000, () -> chat(seats.get(1)).contains("This table is for two players from the draft"));
        assertEquals(seats.get(0).get("/status").getAsJsonObject("lobby").get("activeEventId").getAsString(), eventId,
                "the table names the event, without which Forge's desktop lists no decks");
        for (final BridgeHttp seat : seats) {
            buildDeck(seat);
            seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        }
        for (final BridgeHttp seat : seats) {
            AgentGameTest.waitFor("the match starts at the table", 60_000, () -> {
                final JsonObject g = seat.get("/game");
                return g.get("inGame").getAsBoolean() && g.has("players") && g.getAsJsonArray("players").size() == 2;
            });
        }
        assertNull(lobby.getHostedMatch(), "the draft's own lobby plays nothing");
        host.close();
        AgentGameTest.waitFor("the table closes with the host", 20_000, () -> host.openTables.isEmpty());
    }

    /** One player and two AI seats would be a game of three. The last AI seat leaves. */
    @Test(timeOut = 300_000)
    public void anAiSeatTooManyLeavesForAMatchOfTwo() throws Exception {
        host(3, 2, new HostEvent(EventFormat.SEALED, "block", List.of(), "M11", 0, 0, 0));
        final BridgeHttp seat = seat();
        seat.post("/sit", BridgeHttp.body("port", hostPort, "name", "OnlyBot"));
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        AgentGameTest.waitFor("the pool arrives", 60_000, () -> seat.get("/status").getAsJsonObject("draft").get("poolReceived").getAsBoolean());
        AgentGameTest.waitFor("the host unreadies the seat", 10_000, () -> !lobby.getSlot(0).isReady());
        buildDeck(seat);
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        inGame(seat);
        assertEquals(lobby.getHostedMatch().getGame().getPlayers().size(), 2);
        assertEquals(lobby.getSlot(1).getType(), LobbySlotType.AI);
        assertEquals(lobby.getSlot(2).getType(), LobbySlotType.OPEN);
    }

    @Test
    public void tablesGoWithAnEvent() {
        assertNull(MatchHost.tablesProblem(0, null, false));
        assertNull(MatchHost.tablesProblem(4, null, true));
        assertNull(MatchHost.tablesProblem(0, "5a04f4f3", false));
        assertTrue(MatchHost.tablesProblem(5, null, true).contains("0 to 4"));
        assertTrue(MatchHost.tablesProblem(1, null, false).contains("--draft"));
        assertTrue(MatchHost.tablesProblem(0, "5a04f4f3", true).contains("--event-id"));
    }

    @Test
    public void theStartDelayIsSaidInSeconds() {
        assertEquals(MatchHost.seconds(3000), "3 seconds", "the host's own delay");
        assertEquals(MatchHost.seconds(1000), "1 second");
        assertEquals(MatchHost.seconds(RiggedMatch.START_DELAY_MILLIS), "0.3 seconds", "the delay of the host tests");
    }

    /**
     * A seat that drops during the draft and stays away. Forge picks for it and keeps its slot, and the host
     * opens the slot when the draft ends, so the seat that stayed is not left waiting on it. When the drafter
     * comes back under the same name it joins as a new player.
     */
    @Test(timeOut = 300_000)
    public void aDrafterWhoDroppedLosesTheSlotWhenTheDraftEnds() throws Exception {
        host(2, 0, new HostEvent(EventFormat.BOOSTER_DRAFT, "block", List.of(), "M11", 2, 0, 0));
        final BridgeHttp stays = seat();
        final BridgeHttp drops = seat();
        stays.post("/sit", BridgeHttp.body("port", hostPort, "name", "StayBot"));
        drops.post("/sit", BridgeHttp.body("port", hostPort, "name", "DropBot"));
        stays.post("/lobby/ready", BridgeHttp.body("ready", true));
        drops.post("/lobby/ready", BridgeHttp.body("ready", true));
        AgentGameTest.waitFor("the draft starts", 20_000, () -> drops.get("/status").getAsJsonObject("draft").get("pickPending").getAsBoolean());
        drops.post("/disconnect", new JsonObject());

        assertTrue(draft(stays) > 0, "the seat that stayed drafts to the end");
        AgentGameTest.waitFor("the host opens the slot of the drafter who dropped", 10_000,
                () -> lobby.getSlot(1).getType() == LobbySlotType.OPEN && chat(stays).contains("DropBot was not connected when the draft ended"));
        assertEquals(lobby.getSlot(0).getType(), LobbySlotType.REMOTE);
        assertFalse(lobby.getSlot(0).isReady(), "the seat that stayed is unreadied with its pool");

        drops.post("/sit", BridgeHttp.body("port", hostPort, "name", "DropBot"));
        AgentGameTest.waitFor("the drafter who comes back takes the open slot as a new player", 10_000,
                () -> lobby.getSlot(1).getType() == LobbySlotType.REMOTE && FServerManager.getInstance().getClientBySlotIndex(1) != null);
        AgentGameTest.waitFor("a player who joins after the event is told it is over", 10_000,
                () -> chat(drops).contains("The draft event of this lobby is over"));
    }

    /**
     * Forge keeps a login name as it was typed and trims the name in its /skipreconnect, so the host cannot name
     * a lost client whose name ends in a space. It has Forge drop its one lost client without a name.
     */
    @Test(timeOut = 300_000)
    public void aDrafterWhoseNameEndsInASpaceLosesTheSlotToo() throws Exception {
        host(2, 0, new HostEvent(EventFormat.BOOSTER_DRAFT, "block", List.of(), "M11", 2, 0, 0));
        final BridgeHttp stays = seat();
        final BridgeHttp drops = seat();
        stays.post("/sit", BridgeHttp.body("port", hostPort, "name", "StayBot"));
        drops.post("/sit", BridgeHttp.body("port", hostPort, "name", "DropBot "));
        AgentGameTest.waitFor("the name keeps its space", 10_000, () -> "DropBot ".equals(lobby.getSlot(1).getName()));
        stays.post("/lobby/ready", BridgeHttp.body("ready", true));
        drops.post("/lobby/ready", BridgeHttp.body("ready", true));
        AgentGameTest.waitFor("the draft starts", 20_000, () -> drops.get("/status").getAsJsonObject("draft").get("pickPending").getAsBoolean());
        drops.post("/disconnect", new JsonObject());

        assertTrue(draft(stays) > 0, "the seat that stayed drafts to the end");
        AgentGameTest.waitFor("the host opens the slot of the drafter who dropped", 10_000,
                () -> lobby.getSlot(1).getType() == LobbySlotType.OPEN && chat(stays).contains("was not connected when the draft ended"));
        assertTrue(chat(stays).contains("Host forced AI takeover for DropBot ."), "Forge dropped its record of the lost client");
    }

    /**
     * A player who leaves while Forge starts the draft has the slot opened without the draft being told, and
     * the draft would wait for that seat's pick. The host tells the draft, which picks for the seat.
     */
    @Test(timeOut = 300_000)
    public void aSeatWhoseSlotOpensDuringTheDraftIsPickedFor() throws Exception {
        host(2, 0, new HostEvent(EventFormat.BOOSTER_DRAFT, "block", List.of(), "M11", 2, 0, 0));
        final BridgeHttp stays = seat();
        final BridgeHttp drops = seat();
        stays.post("/sit", BridgeHttp.body("port", hostPort, "name", "StayBot"));
        drops.post("/sit", BridgeHttp.body("port", hostPort, "name", "DropBot"));
        stays.post("/lobby/ready", BridgeHttp.body("ready", true));
        drops.post("/lobby/ready", BridgeHttp.body("ready", true));
        AgentGameTest.waitFor("the draft starts", 20_000, () -> drops.get("/status").getAsJsonObject("draft").get("pickPending").getAsBoolean());
        // The phase Forge is in while it starts the draft, where a player who leaves is not the draft's concern.
        lobby.getCurrentEvent().setPhase(EventPhase.LOBBY_GATHER);
        drops.post("/disconnect", new JsonObject());
        AgentGameTest.waitFor("Forge opens the slot", 10_000, () -> lobby.getSlot(1).getType() == LobbySlotType.OPEN);
        // Another player in the slot does not make the seat live again: that player was not sent the pack.
        seat().post("/sit", BridgeHttp.body("port", hostPort, "name", "LateBot"));
        lobby.getCurrentEvent().setPhase(EventPhase.DRAFTING);

        assertTrue(draft(stays) > 0, "the seat that stayed drafts to the end");
        AgentGameTest.waitFor("the host unreadies the seat that stayed", 10_000, () -> !lobby.getSlot(0).isReady());
    }

    /** The host waits for the thread that sends the pools to leave Forge's draft host. */
    @Test
    public void theHostSeesAThreadInsideAClass() throws Exception {
        final class Sender {
            final java.util.concurrent.CountDownLatch in = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch out = new java.util.concurrent.CountDownLatch(1);

            void send() {
                in.countDown();
                try {
                    out.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        final Sender sender = new Sender();
        assertFalse(MatchHost.threadInside(Sender.class));
        final Thread thread = new Thread(sender::send);
        thread.start();
        assertTrue(sender.in.await(10, TimeUnit.SECONDS));
        assertTrue(MatchHost.threadInside(Sender.class), "a thread is in the class's method");
        sender.out.countDown();
        thread.join(10_000);
        assertFalse(MatchHost.threadInside(Sender.class), "the thread has left");
    }

    /** A card that asks its drafter something while the draft runs: the host declines a yes or no. */
    @Test
    public void aQuestionWhileTheEventRunsIsAnsweredByTheHost() {
        final DialogScript script = new DialogScript(List.of(), null);
        script.setUpDone();
        assertEquals(script.choose("Peek at a booster pack with Whispergear Sneak?", 0, List.of("Yes", "No"), null), List.of("No"));
        assertEquals(script.choose("Draft an extra pick with Cogwork Librarian?", 1, List.of("Yes", "No"), null), List.of("No"));
        assertEquals(script.choose("Choose a color", 1, List.of("White", "Blue"), null), List.of("White"));
        assertEquals(script.choose("Peek at another player's last pick?", 0, List.of("Seat 1", "Seat 2"), null), List.of());
        assertNull(script.input("Which cube?"));
    }

    /**
     * One seat and one Forge AI seat draft in a pod of two. The AI plays the deck it builds from its picks.
     * A deck that is not from the event is refused.
     */
    @Test(timeOut = 300_000)
    public void aSeatDraftsAgainstTheHostsAiAndPlaysIt() throws Exception {
        host(2, 1, new HostEvent(EventFormat.BOOSTER_DRAFT, "block", List.of(), "M11", 2, 0, 0));
        final BridgeHttp seat = seat();
        seat.post("/sit", BridgeHttp.body("port", hostPort, "name", "DraftBot"));
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        assertEquals(draft(seat), 45, "three packs of 15 between two drafters");
        AgentGameTest.waitFor("the AI slot has the deck it built", 10_000, () -> lobby.getSlot(1).getDeck() != null);
        assertTrue(lobby.getSlot(1).getDeck().getMain().countAll() >= 40, "the AI's deck is a Limited deck");
        AgentGameTest.waitFor("the host unreadies the seat", 10_000, () -> !lobby.getSlot(0).isReady());

        // A pool Forge sent while its drafter was away is sent again once the drafter is in the slot.
        final NetworkEvent event = lobby.getCurrentEvent();
        final Deck pool = new Deck(event.getDraft().getAllPlayers().get(lobby.findSeatForLobbySlot(0)).getDeck(), NetworkEvent.poolNameFor(event));
        NetworkEvent.setEventTags(pool, event);
        host.undelivered.put(0, new MatchHost.Missed(pool, "DraftBot"));
        AgentGameTest.waitFor("the host sends the pool a drafter missed", 10_000, () -> chat(seat).contains("DraftBot is back and was sent the pool from the draft."));
        assertTrue(host.undelivered.isEmpty());
        // A pool kept for a slot that another player holds by now is dropped.
        host.undelivered.put(0, new MatchHost.Missed(pool, "Someone Else"));
        AgentGameTest.waitFor("a pool for a player who is no longer in the slot is dropped", 10_000, () -> host.undelivered.isEmpty());
        assertFalse(chat(seat).contains("Someone Else is back"));

        seat.post("/lobby/deck", BridgeHttp.body("dck", OTHER_DECK));
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        AgentGameTest.waitFor("a deck that is not from the event is refused", 10_000, () -> chat(seat).contains("is not from this event"));
        assertTrue(lobby.getHostedMatch() == null, "no match with a deck that is not from the event");

        buildDeck(seat);
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        inGame(seat);
        assertEquals(lobby.getHostedMatch().getGame().getPlayers().size(), 2);
        seat.post("/game/act", BridgeHttp.body("action", "concede", "id", null));
        AgentGameTest.waitFor("the game ends on the concession", 30_000, () -> seat.get("/game").get("gameOver").getAsBoolean());
        seat.post("/game/act", BridgeHttp.body("action", "quit", "id", null));
        AgentGameTest.waitFor("the host ends the match", 30_000, () -> lobby.getHostedMatch() == null);
    }

    /** One seat and one Forge AI seat open sealed pools, and the AI plays the deck it builds from its own. */
    @Test(timeOut = 300_000)
    public void aSeatPlaysSealedAgainstTheHostsAi() throws Exception {
        host(2, 1, new HostEvent(EventFormat.SEALED, "block", List.of(), "M11", 0, 0, 0));
        assertTrue(host.eventLine().matches("MATCH_HOST_EVENT format=sealed id=\\w+ product=.*Magic 2011 \\(M11\\)"), host.eventLine());
        final BridgeHttp seat = seat();
        seat.post("/sit", BridgeHttp.body("port", hostPort, "name", "SealedBot"));
        AgentGameTest.waitFor("the seat is told of the event and the AI", 10_000,
                () -> chat(seat).contains("This lobby hosts a sealed event") && chat(seat).contains("takes part in the event"));
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        AgentGameTest.waitFor("the pool arrives", 30_000, () -> seat.get("/status").getAsJsonObject("draft").get("poolReceived").getAsBoolean());
        assertEquals(seat.get("/draft/pool").get("size").getAsInt(), 90, "six boosters of 15");
        AgentGameTest.waitFor("the AI slot has the deck it built", 10_000, () -> lobby.getSlot(1).getDeck() != null);
        assertTrue(lobby.getSlot(1).getDeck().getMain().countAll() >= 40, "the AI's deck is a Limited deck");
        AgentGameTest.waitFor("the host unreadies the seat", 10_000, () -> !lobby.getSlot(0).isReady());

        buildDeck(seat);
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        inGame(seat);
        assertEquals(lobby.getHostedMatch().getGame().getPlayers().size(), 2);
        seat.post("/game/act", BridgeHttp.body("action", "concede", "id", null));
        AgentGameTest.waitFor("the game ends on the concession", 30_000, () -> seat.get("/game").get("gameOver").getAsBoolean());
        seat.post("/game/act", BridgeHttp.body("action", "quit", "id", null));
        AgentGameTest.waitFor("the host ends the match", 30_000, () -> lobby.getHostedMatch() == null);
    }

    /**
     * A two-player draft from one pack at a time: one seat and one Forge AI seat draft 1-2-1 from a cube, and
     * play the match with the decks they build.
     */
    @Test(timeOut = 300_000)
    public void aSeatDraftsAgainstTheHostsAi() throws Exception {
        host(2, 1, new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("Cube Tutor 720"), null, 2, 0, 0, SequenceDraft.Variant.ONE_TWO_ONE));
        assertTrue(host.eventLine().matches("MATCH_HOST_EVENT format=draft id=\\w+ pod=2 timer=0 variant=1-2-1 product=Two-player draft, 1-2-1: Cube Tutor 720"), host.eventLine());
        final BridgeHttp seat = seat();
        seat.post("/sit", BridgeHttp.body("port", hostPort, "name", "OneTwoOneBot"));
        AgentGameTest.waitFor("the seat is told the rules of the draft", 10_000,
                () -> chat(seat).contains("This lobby hosts a two-player draft") && chat(seat).contains("1-2-1 draft, 22 packs of 4 cards"));
        final String notice = seat.get("/status").getAsJsonObject("lobby").getAsJsonObject("event").get("notice").getAsString();
        assertTrue(notice.startsWith("This lobby hosts a two-player draft from the cube Cube Tutor 720. ") && notice.contains("1-2-1 draft, 22 packs of 4 cards"), notice);
        assertEquals(seat.get("/status").getAsJsonObject("lobby").getAsJsonObject("event").get("product").getAsString(), "Two-player draft, 1-2-1: Cube Tutor 720");
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        assertEquals(draft(seat), 44, "two cards from each of 22 packs");
        assertEquals(seat.get("/draft/pool").get("size").getAsInt(), 44);
        assertEquals(seat.get("/status").getAsJsonObject("draft").getAsJsonArray("picks").size(), 44, "the draft's own pool keeps its picks listed");
        assertEquals(notice(seat), "", "the line that no deck is needed goes when the pool arrives");
        assertFalse(seat.get("/status").getAsJsonObject("draft").get("awayDuringDraft").getAsBoolean());
        AgentGameTest.waitFor("the AI slot has the deck it built", 10_000, () -> lobby.getSlot(1).getDeck() != null);
        assertTrue(lobby.getSlot(1).getDeck().getMain().countAll() >= 40, "the AI's deck is a Limited deck");
        AgentGameTest.waitFor("the host unreadies the seat", 10_000, () -> !lobby.getSlot(0).isReady());

        buildDeck(seat);
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        inGame(seat);
        seat.post("/game/act", BridgeHttp.body("action", "concede", "id", null));
        AgentGameTest.waitFor("the game ends on the concession", 30_000, () -> seat.get("/game").get("gameOver").getAsBoolean());
        seat.post("/game/act", BridgeHttp.body("action", "quit", "id", null));
        AgentGameTest.waitFor("the host ends the match", 30_000, () -> lobby.getHostedMatch() == null);
    }

    /**
     * A copilot on the seat sees, from the host, the pack in front of the seat and its picks, then its pool, then
     * the deck it readied with, then its game. It writes the address and the token for a client it did not start.
     */
    @Test(timeOut = 300_000)
    public void aCopilotFollowsTheSeatFromItsDraftToItsGame() throws Exception {
        host(2, 1, new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("Cube Tutor 720"), null, 2, 0, 0, SequenceDraft.Variant.ONE_TWO_ONE));
        final Path session = Files.createTempDirectory("copilot").resolve("copilot.json");
        host.copilot = new Copilot("CoachMe", 0, "test-token", session);
        host.copilot.start(lobby);
        final JsonObject written = JsonParser.parseString(Files.readString(session)).getAsJsonObject();
        assertEquals(written.get("url").getAsString(), "http://127.0.0.1:" + host.copilot.port() + "/copilot");
        assertEquals(written.get("token").getAsString(), "test-token");
        assertEquals(written.get("seat").getAsString(), "CoachMe");

        final BridgeHttp seat = seat();
        seat.post("/sit", BridgeHttp.body("port", hostPort, "name", "CoachMe"));
        AgentGameTest.waitFor("the seat is in the lobby", 10_000, () -> chat(seat).contains("has a copilot"));
        assertFalse(host.copilot.view().containsKey("stage"), "nothing to see before the event starts: " + host.copilot.view());
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));

        AgentGameTest.waitFor("a pack is in front of the seat", 30_000, () -> seat.get("/draft/pack").get("pickPending").getAsBoolean());
        final Map<String, Object> first = host.copilot.view();
        assertEquals(first.get("stage"), "draft", first.toString());
        assertEquals(first.get("watching"), false);
        assertEquals(names(first.get("pack")), names(seat.get("/draft/pack").get("pack")), "the copilot sees the seat's pack");
        assertEquals(first.get("picksCount"), 0);

        final JsonObject pack = seat.get("/draft/pack");
        seat.post("/draft/pick", BridgeHttp.body("card", "0", "at", pack.get("at").getAsString()));
        AgentGameTest.waitFor("the copilot sees the pick", 10_000, () -> ((Integer) host.copilot.view().get("picksCount")) > 0);

        draft(seat);
        AgentGameTest.waitFor("the AI slot has the deck it built", 10_000, () -> lobby.getSlot(1).getDeck() != null);
        AgentGameTest.waitFor("the host unreadies the seat", 10_000, () -> !lobby.getSlot(0).isReady());
        AgentGameTest.waitFor("the copilot sees the pool", 10_000, () -> "deck".equals(host.copilot.view().get("stage")));
        final Map<String, Object> pool = host.copilot.view();
        assertEquals(pool.get("poolCount"), seat.get("/draft/pool").get("size").getAsInt(), pool.toString());
        assertEquals(pool.get("ready"), false);

        buildDeck(seat);
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        inGame(seat);
        final Map<String, Object> game = host.copilot.view();
        assertEquals(game.get("stage"), "match");
        assertEquals(game.get("watching"), true);

        seat.post("/game/act", BridgeHttp.body("action", "concede", "id", null));
        AgentGameTest.waitFor("the game ends on the concession", 30_000, () -> seat.get("/game").get("gameOver").getAsBoolean());
        seat.post("/game/act", BridgeHttp.body("action", "quit", "id", null));
        AgentGameTest.waitFor("the host ends the match", 30_000, () -> lobby.getHostedMatch() == null);
        host.copilot.stop();
        assertFalse(Files.exists(session), "the session file goes with the host");
    }

    /** The names of a list of cards, whether from the copilot's view or a seat's answer. */
    private static List<String> names(final Object cards) {
        final List<String> out = new ArrayList<>();
        final JsonArray array = cards instanceof JsonArray a ? a : new com.google.gson.Gson().toJsonTree(cards).getAsJsonArray();
        for (final JsonElement c : array) {
            out.add(c.getAsJsonObject().get("name").getAsString());
        }
        return out;
    }

    /**
     * A drafter whose connection breaks comes back on a new one, and Forge keeps its client. The host tells it the
     * rules again, and that the draft is under way.
     */
    @Test(timeOut = 300_000)
    public void aDrafterWhoComesBackIsToldTheRulesAgain() throws Exception {
        // With a grace period: without one Forge picks the rest of the draft for a seat the moment it is gone.
        host(2, 1, new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("Cube Tutor 720"), null, 2, 0, 120, SequenceDraft.Variant.PANCAKE));
        final BridgeHttp seat = seat();
        seat.post("/sit", BridgeHttp.body("port", hostPort, "name", "BackBot"));
        AgentGameTest.waitFor("the seat is told the rules of the draft", 10_000, () -> notice(seat).contains("No deck is needed to ready."));
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        AgentGameTest.waitFor("the seat has a pack", 60_000, () -> seat.get("/status").getAsJsonObject("draft").get("pickPending").getAsBoolean());
        assertFalse(notice(seat).contains("under way"), notice(seat));

        final RemoteClient client = FServerManager.getInstance().getClientBySlotIndex(0);
        final Field channel = RemoteClient.class.getDeclaredField("channel");
        channel.setAccessible(true);
        ((Channel) channel.get(client)).close();
        AgentGameTest.waitFor("the drafter who comes back is told the draft is under way", 60_000, () -> notice(seat).endsWith("It is under way."));
        assertTrue(FServerManager.getInstance().getClientBySlotIndex(0) == client, "Forge kept the drafter's client");
        assertTrue(notice(seat).contains("Pancake draft, 18 packs of 11 cards") && notice(seat).contains("/pancake.md"), notice(seat));
        AgentGameTest.waitFor("the seat's client is connected again", 60_000,
                () -> "CONNECTED".equals(seat.get("/status").getAsJsonObject("connection").get("reconnectState").getAsString()));
        // The host sends the pack again, which can be the seat's first of the draft. The seat was away all the same.
        AgentGameTest.waitFor("the pack is sent again", 30_000, () -> pending(seat));
        assertTrue(seat.get("/status").getAsJsonObject("draft").get("awayDuringDraft").getAsBoolean());
        draft(seat);
        assertEquals(seat.get("/draft/pool").get("size").getAsInt(), 45, "the drafter who came back finishes the draft");
    }

    /**
     * With no grace Forge picks for a seat the moment it is gone, and the pack goes to the other seat. The seat that
     * comes back has no pack to pick from, whatever it held when it left.
     */
    @Test(timeOut = 300_000)
    public void aDrafterWhoComesBackAfterForgePickedHasNoPackWaiting() throws Exception {
        host(2, 0, new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("Cube Tutor 720"), null, 2, 0, 0, SequenceDraft.Variant.PANCAKE));
        final BridgeHttp[] seats = {seat(), seat()};
        for (int i = 0; i < 2; i++) {
            seats[i].post("/sit", BridgeHttp.body("port", hostPort, "name", "Away" + i));
            final int at = i;
            AgentGameTest.waitFor("the seat is told the rules of the draft", 10_000, () -> notice(seats[at]).contains("No deck is needed to ready."));
        }
        for (final BridgeHttp seat : seats) {
            seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        }
        AgentGameTest.waitFor("a seat has the first pack", 60_000, () -> pending(seats[0]) || pending(seats[1]));
        final int first = pending(seats[0]) ? 0 : 1;
        final BridgeHttp away = seats[first];
        final BridgeHttp other = seats[1 - first];
        assertEquals(away.get("/status").getAsJsonObject("draft").get("packSize").getAsInt(), 11);

        RemoteClient client = null;
        for (int slot = 0; slot < 2; slot++) {
            if (("Away" + first).equals(lobby.getSlot(slot).getName())) {
                client = FServerManager.getInstance().getClientBySlotIndex(slot);
            }
        }
        final Field channel = RemoteClient.class.getDeclaredField("channel");
        channel.setAccessible(true);
        ((Channel) channel.get(client)).close();
        AgentGameTest.waitFor("Forge picked for the seat that left, and the other seat has the pack", 30_000,
                () -> pending(other) && other.get("/status").getAsJsonObject("draft").get("packSize").getAsInt() == 10);
        AgentGameTest.waitFor("the seat that left is back", 60_000, () -> notice(away).endsWith("It is under way.")
                && "CONNECTED".equals(away.get("/status").getAsJsonObject("connection").get("reconnectState").getAsString()));
        assertFalse(pending(away), "the pack went on without the seat: " + away.get("/status").getAsJsonObject("draft"));
        // Forge picked a card for the seat and told it nothing.
        assertTrue(away.get("/status").getAsJsonObject("draft").get("awayDuringDraft").getAsBoolean());
        assertEquals(away.get("/status").getAsJsonObject("draft").getAsJsonArray("picks").size(), 0);
        assertFalse(other.get("/status").getAsJsonObject("draft").get("awayDuringDraft").getAsBoolean());
    }

    /**
     * A seat that has had no pack yet can leave too, and Forge then picks for it when the pack comes round. It is
     * marked as away from its first pack on.
     */
    @Test(timeOut = 300_000)
    public void aSeatThatLeftBeforeItsFirstPackIsMarkedAway() throws Exception {
        host(2, 0, new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("Cube Tutor 720"), null, 2, 0, 120, SequenceDraft.Variant.PANCAKE));
        final BridgeHttp[] seats = {seat(), seat()};
        for (int i = 0; i < 2; i++) {
            seats[i].post("/sit", BridgeHttp.body("port", hostPort, "name", "Early" + i));
            final int at = i;
            AgentGameTest.waitFor("the seat is told the rules of the draft", 10_000, () -> notice(seats[at]).contains("No deck is needed to ready."));
        }
        for (final BridgeHttp seat : seats) {
            seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        }
        AgentGameTest.waitFor("a seat has the first pack", 60_000, () -> pending(seats[0]) || pending(seats[1]));
        final int first = pending(seats[0]) ? 0 : 1;
        final BridgeHttp starter = seats[first];
        final BridgeHttp waiter = seats[1 - first];
        assertEquals(waiter.get("/status").getAsJsonObject("draft").get("packNumber").getAsInt(), 0, "the other seat has had no pack");
        AgentGameTest.waitFor("the seat with no pack reads that the draft is on", 10_000,
                () -> "DRAFTING".equals(waiter.get("/status").getAsJsonObject("lobby").getAsJsonObject("event").get("phase").getAsString()));

        RemoteClient client = null;
        for (int slot = 0; slot < 2; slot++) {
            if (("Early" + (1 - first)).equals(lobby.getSlot(slot).getName())) {
                client = FServerManager.getInstance().getClientBySlotIndex(slot);
            }
        }
        final Field channel = RemoteClient.class.getDeclaredField("channel");
        channel.setAccessible(true);
        ((Channel) channel.get(client)).close();
        AgentGameTest.waitFor("the seat that left is back", 60_000, () -> notice(waiter).endsWith("It is under way.")
                && "CONNECTED".equals(waiter.get("/status").getAsJsonObject("connection").get("reconnectState").getAsString()));
        assertFalse(pending(waiter), "the other seat still holds the pack");
        assertTrue(waiter.get("/status").getAsJsonObject("draft").get("awayDuringDraft").getAsBoolean(), "marked before its first pack: " + waiter.get("/status"));
        final JsonObject d = starter.get("/status").getAsJsonObject("draft");
        starter.post("/draft/pick", BridgeHttp.body("card", "0", "at", d.get("at").getAsString()));
        AgentGameTest.waitFor("the seat that left has its first pack", 30_000, () -> pending(waiter));
        assertTrue(waiter.get("/status").getAsJsonObject("draft").get("awayDuringDraft").getAsBoolean(), waiter.get("/status").toString());
        assertFalse(starter.get("/status").getAsJsonObject("draft").get("awayDuringDraft").getAsBoolean());
    }

    /**
     * Once the pools are out the host opens the slot of a player whose connection breaks, and the player joins as a
     * new one. Forge says so for the second slot and not for the first. Each seat keeps its pool and plays from it.
     */
    @Test(timeOut = 300_000)
    public void aSeatWhoseConnectionBreaksAfterItsPoolPlaysTheMatch() throws Exception {
        host(2, 0, new HostEvent(EventFormat.SEALED, "block", List.of(), "M11", 0, 0, 0));
        final BridgeHttp[] seats = {seat(), seat()};
        for (int i = 0; i < 2; i++) {
            seats[i].post("/sit", BridgeHttp.body("port", hostPort, "name", "Pool" + i));
            final int at = i;
            AgentGameTest.waitFor("the seat is told of the event", 10_000, () -> !notice(seats[at]).isEmpty());
        }
        for (final BridgeHttp seat : seats) {
            seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        }
        for (final BridgeHttp seat : seats) {
            AgentGameTest.waitFor("the pool arrives", 30_000, () -> seat.get("/status").getAsJsonObject("draft").get("poolReceived").getAsBoolean());
        }
        AgentGameTest.waitFor("the event is over", 10_000, () -> chat(seats[0]).contains("The sealed event is over"));
        for (int i = 0; i < 2; i++) {
            final BridgeHttp seat = seats[i];
            buildDeck(seat);
            dropAndComeBack(seat, "Pool" + i);
            final JsonObject status = seat.get("/status");
            assertTrue(status.getAsJsonObject("draft").get("poolReceived").getAsBoolean(), "the pool is kept: " + status);
            assertFalse(status.getAsJsonObject("draft").get("awayDuringDraft").getAsBoolean(), status.toString());
            assertTrue(status.getAsJsonObject("lobby").get("myDeck") == null || status.getAsJsonObject("lobby").get("myDeck").isJsonNull(), "the deck went with the slot: " + status);
        }
        for (final BridgeHttp seat : seats) {
            buildDeck(seat);
            seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        }
        inGame(seats);
        endMatch(seats[0], seats[1]);
    }

    /** Forge keeps the seat under the name the player has when the connection breaks, and speaks of the drafter by the name from the start. */
    @Test(timeOut = 300_000)
    public void aDrafterWhoChangedNameKeepsTheSeat() throws Exception {
        host(2, 0, new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("Cube Tutor 720"), null, 2, 0, 120, SequenceDraft.Variant.PANCAKE));
        final BridgeHttp[] seats = {seat(), seat()};
        for (int i = 0; i < 2; i++) {
            seats[i].post("/sit", BridgeHttp.body("port", hostPort, "name", "Before" + i));
            final int at = i;
            AgentGameTest.waitFor("the seat is told the rules of the draft", 10_000, () -> notice(seats[at]).contains("No deck is needed to ready."));
        }
        for (final BridgeHttp seat : seats) {
            seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        }
        AgentGameTest.waitFor("a seat has the first pack", 60_000, () -> pending(seats[0]) || pending(seats[1]));
        // The seat with no pack: none is sent again when it is back, so the host's line is all it gets.
        final BridgeHttp waiter = pending(seats[0]) ? seats[1] : seats[0];
        waiter.post("/lobby/name", BridgeHttp.body("name", "After"));
        AgentGameTest.waitFor("the host has the new name", 10_000, () -> "After".equals(lobby.getSlot(0).getName()) || "After".equals(lobby.getSlot(1).getName()));
        dropAndComeBack(waiter, "After");
        assertTrue(chat(waiter).contains(" reconnected ") && !chat(waiter).contains("After reconnected "), "Forge uses the name from the start: " + chat(waiter));
        assertTrue(waiter.get("/status").getAsJsonObject("draft").get("awayDuringDraft").getAsBoolean());
    }

    /** Breaks the connection of the seat in the slot of that name, and waits past the 5 s after which Forge's client asks for its seat again. */
    private void dropAndComeBack(final BridgeHttp seat, final String name) throws Exception {
        RemoteClient client = null;
        for (int slot = 0; slot < lobby.getNumberOfSlots(); slot++) {
            if (name.equals(lobby.getSlot(slot).getName())) {
                client = FServerManager.getInstance().getClientBySlotIndex(slot);
            }
        }
        final Field channel = RemoteClient.class.getDeclaredField("channel");
        channel.setAccessible(true);
        ((Channel) channel.get(client)).close();
        AgentGameTest.waitFor("the client is reconnecting", 10_000, () -> "RECONNECTING".equals(reconnectState(seat)), () -> seat.get("/status"));
        AgentGameTest.waitFor("the client is back", 20_000, () -> "CONNECTED".equals(reconnectState(seat)), () -> seat.get("/status"));
        Thread.sleep(7_000);
        final JsonObject status = seat.get("/status");
        assertEquals(reconnectState(seat), "CONNECTED", status.toString());
        final int slot = status.getAsJsonObject("lobby").get("mySlot").getAsInt();
        assertTrue(slot >= 0 && name.equals(lobby.getSlot(slot).getName()), "the seat is in its slot: " + status);
        assertTrue(FServerManager.getInstance().getClientBySlotIndex(slot) != null);
    }

    private static String reconnectState(final BridgeHttp seat) throws Exception {
        return seat.get("/status").getAsJsonObject("connection").get("reconnectState").getAsString();
    }

    /** A drafter's seat can be taken back by a new client under the same name, as after its program was started again. */
    @Test(timeOut = 300_000)
    public void aNewClientTakesADraftersSeatBack() throws Exception {
        host(2, 1, new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("Cube Tutor 720"), null, 2, 0, 120, SequenceDraft.Variant.PANCAKE));
        final BridgeHttp old = seat();
        old.post("/sit", BridgeHttp.body("port", hostPort, "name", "AgainBot"));
        AgentGameTest.waitFor("the seat is told the rules of the draft", 10_000, () -> notice(old).contains("No deck is needed to ready."));
        old.post("/lobby/ready", BridgeHttp.body("ready", true));
        AgentGameTest.waitFor("the seat has a pack", 60_000, () -> pending(old));
        old.post("/disconnect", BridgeHttp.body());

        final BridgeHttp fresh = seat();
        fresh.post("/sit", BridgeHttp.body("port", hostPort, "name", "AgainBot"));
        assertTrue(fresh.get("/status").getAsJsonObject("lobby").get("mySlot").getAsInt() >= 0, "the new client has the seat");
        AgentGameTest.waitFor("the new client is told the draft is under way", 30_000, () -> notice(fresh).endsWith("It is under way."));
        draft(fresh);
        assertEquals(fresh.get("/draft/pool").get("size").getAsInt(), 45, "the new client finishes the draft");
    }

    private static boolean pending(final BridgeHttp seat) throws Exception {
        return seat.get("/status").getAsJsonObject("draft").get("pickPending").getAsBoolean();
    }

    private static String notice(final BridgeHttp seat) throws Exception {
        final JsonElement notice = seat.get("/status").getAsJsonObject("lobby").getAsJsonObject("event").get("notice");
        return notice == null || notice.isJsonNull() ? "" : notice.getAsString();
    }

    /** Forge's AI burns in Pancake as a seat does: its pool and the deck it builds are without the cards it burned. */
    @Test(timeOut = 300_000)
    public void theHostsAiBurnsItsCardsInPancake() throws Exception {
        host(2, 1, new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("Cube Tutor 720"), null, 2, 0, 0, SequenceDraft.Variant.PANCAKE));
        final BridgeHttp seat = seat();
        seat.post("/sit", BridgeHttp.body("port", hostPort, "name", "PancakeBot"));
        AgentGameTest.waitFor("the seat is told the rules of the draft", 10_000, () -> chat(seat).contains("Pancake draft, 18 packs of 11 cards"));
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
        assertEquals(draft(seat), 63, "three cards from the packs it starts and four from the others, burns among them");
        assertEquals(seat.get("/draft/pool").get("size").getAsInt(), 45);
        for (final LimitedPlayer drafter : lobby.getCurrentEvent().getDraft().getAllPlayers()) {
            assertEquals(drafter.getDeck().get(DeckSection.Sideboard).countAll(), 45, "the pool of " + drafter.getName() + " has no burned card");
            // Forge's AI takes on the colours of a card as it picks it. A burn's colours are taken back.
            final ColorSet colors = SequenceDraft.chosenColors(drafter);
            assertEquals(colors != null, drafter instanceof LimitedPlayerAI, "the colours of an AI seat can be read");
            for (final byte color : MagicColor.WUBRG) {
                if (colors != null && colors.hasAnyColor(color)) {
                    assertTrue(drafter.getDeck().get(DeckSection.Sideboard).countAll(c -> c.getRules().getDeckbuildingColors().hasAnyColor(color)) > 0,
                            "the AI drafts for a colour it kept a card of: " + MagicColor.toLongString(color));
                }
            }
        }
        AgentGameTest.waitFor("the AI slot has the deck it built", 10_000, () -> lobby.getSlot(1).getDeck() != null);
        int drafted = 0;
        for (final Map.Entry<PaperCard, Integer> card : lobby.getSlot(1).getDeck().getAllCardsInASinglePool()) {
            if (!PaperCardPredicates.IS_BASIC_LAND.test(card.getKey())) {
                drafted += card.getValue();
            }
        }
        assertEquals(drafted, 45, "the AI's deck and sideboard are the 45 cards it kept");
    }

    @Test
    public void theOptionsOfATwoPlayerDraftAreChecked() throws Exception {
        final HostEvent glimpse = HostEvent.fromArgs(new String[] {"--draft", "--cube", "Best of Innistrad", "--variant", "glimpse"});
        assertEquals(glimpse.variant, SequenceDraft.Variant.GLIMPSE);
        assertEquals(glimpse.answers, List.of("Best of Innistrad"));
        assertEquals(glimpse.pod, 2);
        assertTrue(glimpse.seatsProblem(2) == null && glimpse.seatsProblem(3).contains("two seats"), "a two-player draft has two seats");
        for (final String[] bad : List.of(
                new String[] {"--variant", "glimpse"},
                new String[] {"--draft", "--variant", "glimpse"},
                new String[] {"--draft", "--cube", "Best of Innistrad", "--variant"},
                new String[] {"--draft", "--set", "M11", "--variant", "glimpse"},
                new String[] {"--sealed", "--cube", "Best of Innistrad", "--variant", "glimpse"},
                new String[] {"--draft", "--cube", "Best of Innistrad", "--variant", "glimpse", "--pod", "4"},
                new String[] {"--draft", "--cube", "Best of Innistrad", "--variant", "pancake", "--timer", "30"},
                new String[] {"--draft", "--cube", "Best of Innistrad", "--variant", "glimpse", "--timer", "30"},
                new String[] {"--draft", "--cube", "Best of Innistrad", "--variant", "1-2-1", "--timer", "30"},
                new String[] {"--draft", "--cube", "Best of Innistrad", "--variant", "rochester", "--timer", "30"},
                new String[] {"--draft", "--cube", "Best of Innistrad", "--variant", "nothing"})) {
            try {
                HostEvent.fromArgs(bad);
                throw new AssertionError("refused: " + String.join(" ", bad));
            } catch (final IllegalArgumentException e) {
                assertFalse(e.getMessage().isEmpty());
            }
        }
        try {
            new MatchHost(RiggedMatch.freePort(), 2, false, 1, 0, List.of(),
                    new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("No Such Cube"), null, 2, 0, 0, SequenceDraft.Variant.GLIMPSE)).open();
            throw new AssertionError("a cube Forge does not have is refused");
        } catch (final IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("no cube named 'No Such Cube'") && e.getMessage().contains("The choices are:") && e.getMessage().contains(" more."), e.getMessage());
        }
        assertNull(((AgentGuiBase) GuiBase.getInterface()).script);
    }

    /**
     * Forge's MTGACube gives out each card once, and twelve boosters for each of three seats take more commons
     * than it has. Forge fails part way through the pools, so the host opens a pool for every seat before the
     * lobby opens.
     */
    @Test
    public void aSingletonCubeTooSmallForTheSeatsIsRefused() throws Exception {
        try {
            new MatchHost(RiggedMatch.freePort(), 3, false, 1, 2, List.of(),
                    new HostEvent(EventFormat.SEALED, "cube", List.of("MTGACube", "12"), null, 0, 0, 0)).open();
            throw new AssertionError("a cube that runs out is refused");
        } catch (final IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("The cube MTGACube does not hold a sealed pool for each of 3 seats") && e.getMessage().contains("depleted"), e.getMessage());
        }
        assertNull(((AgentGuiBase) GuiBase.getInterface()).script);
        host(2, 1, new HostEvent(EventFormat.SEALED, "cube", List.of("MTGACube", "3"), null, 0, 0, 0));
        assertTrue(host.eventLine().contains("format=sealed"), host.eventLine());
    }

    /** An import from CubeCobra saves every preference while the event is set up, so the host's own are out of the way then. */
    @Test
    public void theHostsSettingsAreNotInThePreferencesWhileTheEventIsSetUp() {
        final ForgePreferences here = FModel.getPreferences();
        final String before = here.getPref(FPref.UI_MATCHES_PER_GAME);
        final String inFile = new ForgePreferences().getPref(FPref.UI_MATCHES_PER_GAME);
        final String hosts = "5".equals(inFile) ? "3" : "5";
        here.setPref(FPref.UI_MATCHES_PER_GAME, hosts);
        try {
            MatchHost.withOwnPreferences(() -> assertEquals(here.getPref(FPref.UI_MATCHES_PER_GAME), inFile));
            assertEquals(here.getPref(FPref.UI_MATCHES_PER_GAME), hosts);
        } finally {
            here.setPref(FPref.UI_MATCHES_PER_GAME, before);
        }
    }

    @Test
    public void aProductForgeDoesNotHaveIsRefusedWithItsChoices() throws Exception {
        try {
            new MatchHost(RiggedMatch.freePort(), 2, false, 1, 0, List.of(),
                    new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("No Such Cube"), null, 0, 0, 120)).open();
            throw new AssertionError("a cube Forge does not have is refused");
        } catch (final IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("\"No Such Cube\" is not among Forge's choices") && e.getMessage().contains("The choices are:"), e.getMessage());
        }
        assertNull(((AgentGuiBase) GuiBase.getInterface()).script);
        try {
            new MatchHost(RiggedMatch.freePort(), 2, false, 1, 0, List.of(),
                    new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of("/"), null, 0, 0, 120)).open();
            throw new AssertionError("an answer of a slash alone is refused");
        } catch (final IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("\"/\" is not among Forge's choices"), e.getMessage());
        }
        assertNull(((AgentGuiBase) GuiBase.getInterface()).script);
        try {
            new HostEvent(EventFormat.BOOSTER_DRAFT, "block", List.of(), "NOSET", 0, 0, 120).script();
            throw new AssertionError("a set in no block is refused");
        } catch (final IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("no block"), e.getMessage());
        }
    }

    @Test
    public void theOptionsOfAnEventAreChecked() {
        assertNull(HostEvent.fromArgs(new String[] {"--port", "36743", "--seats", "2"}));
        final HostEvent cube = HostEvent.fromArgs(new String[] {"--draft", "--cube", "Best of Innistrad", "--pod", "4", "--timer", "60"});
        assertEquals(cube.pool, "cube");
        assertEquals(cube.answers, List.of("Best of Innistrad"));
        assertEquals(cube.pod, 4);
        assertEquals(cube.timer, 60);
        final HostEvent packs = HostEvent.fromArgs(new String[] {"--sealed", "--pool", "block", "--choose", "Innistrad", "--choose", "6 ISD"});
        assertEquals(packs.answers, List.of("Innistrad", "6 ISD"));
        for (final String[] bad : List.of(
                new String[] {"--draft"},
                new String[] {"--pod", "4"},
                new String[] {"--draft", "--sealed", "--set", "M11"},
                new String[] {"--draft", "--set", "M11", "--cube", "Best of Innistrad"},
                new String[] {"--draft", "--set", "M11", "--pod", "9"},
                new String[] {"--draft", "--set", "M11", "--choose", "M10/M11/M11"},
                new String[] {"--sealed", "--set", "M11", "--pod", "4"},
                new String[] {"--draft", "--pool", "prerelease"},
                new String[] {"--draft", "--pool", "lots"},
                new String[] {"--draft", "--set", "M11", "--pod"},
                new String[] {"--draft", "--set", "M11", "--timer"},
                new String[] {"--draft", "--set", "M11", "--grace"},
                new String[] {"--draft", "--pool", "block", "--choose"},
                new String[] {"--seats", "2", "--pod"})) {
            try {
                HostEvent.fromArgs(bad);
                throw new AssertionError("refused: " + String.join(" ", bad));
            } catch (final IllegalArgumentException e) {
                assertFalse(e.getMessage().isEmpty());
            }
        }
        try {
            new MatchHost(36743, 9, false);
            throw new AssertionError("more seats than a Forge lobby holds are refused");
        } catch (final IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("--seats takes 2 to 8"), e.getMessage());
        }
        assertTrue(MatchHost.aiProblem(2, true, 1, 0, true) == null, "an AI seat is allowed in an event");
        assertTrue(MatchHost.aiProblem(2, true, 1, 1, true).contains("--ai-deck"), "an AI seat in an event takes no deck");
    }

    /** Picks the first card of every pack until the pool arrives. Returns the number of picks. */
    private static int draft(final BridgeHttp seat) throws Exception {
        int picks = 0;
        long seen = -1;
        final long deadline = System.currentTimeMillis() + 240_000;
        while (System.currentTimeMillis() < deadline) {
            final JsonObject status = seat.get("/wait", Map.of("since", String.valueOf(seen), "timeout", "2"));
            seen = status.get("revision").getAsLong();
            final JsonObject d = status.getAsJsonObject("draft");
            if (d.get("poolReceived").getAsBoolean()) {
                return picks;
            }
            if (d.get("pickPending").getAsBoolean()) {
                final JsonObject picked = seat.post("/draft/pick", BridgeHttp.body("card", "0", "at", d.get("at").getAsString()));
                if (picked.has("picked")) {
                    picks++;
                }
            }
        }
        throw new AssertionError("the draft did not finish, " + picks + " picks made");
    }

    /** A deck of the pool's first 23 cards and 17 Plains. */
    private static JsonObject buildDeck(final BridgeHttp seat) throws Exception {
        final JsonArray main = new JsonArray();
        for (final JsonElement c : seat.get("/draft/pool").getAsJsonArray("cards")) {
            if (main.size() == 23) {
                break;
            }
            main.add(c.getAsJsonObject().get("name").getAsString());
        }
        final JsonObject lands = new JsonObject();
        lands.addProperty("Plains", 17);
        final JsonObject deck = seat.post("/draft/deck", BridgeHttp.body("main", main, "lands", lands));
        assertEquals(deck.get("size").getAsInt(), 40, "a 40-card deck from the pool: " + deck);
        assertTrue(deck.get("problem").isJsonNull(), "the deck is legal for Limited: " + deck);
        final JsonObject lobby = seat.get("/status").getAsJsonObject("lobby");
        final JsonObject answer = new JsonObject();
        answer.addProperty("ready", lobby.getAsJsonArray("slots").get(lobby.get("mySlot").getAsInt()).getAsJsonObject().get("ready").getAsBoolean());
        return answer;
    }

    private void host(final int seats, final int ai, final HostEvent event) throws Exception {
        host(seats, ai, event, 0);
    }

    private void host(final int seats, final int ai, final HostEvent event, final int tables) throws Exception {
        // The host opens its tables on the ports from ten after its own.
        hostPort = RiggedMatch.freePorts(tables > 0 ? 10 + tables : 1);
        host = new MatchHost(hostPort, seats, false, 1, ai, List.of(), event);
        host.startDelayMillis = RiggedMatch.START_DELAY_MILLIS;
        host.tables = tables;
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

    /** Waits until the host has filled the libraries and each seat shows a prompt. */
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
        first.post("/game/act", BridgeHttp.body("action", "quit", "id", null));
        second.post("/game/act", BridgeHttp.body("action", "quit", "id", null));
        AgentGameTest.waitFor("the host ends the match", 30_000, () -> lobby.getHostedMatch() == null, () -> RiggedMatch.describe(lobby));
    }
}
