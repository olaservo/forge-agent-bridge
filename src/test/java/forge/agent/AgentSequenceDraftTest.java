package forge.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import forge.deck.Deck;
import forge.gamemodes.limited.LimitedPoolType;
import forge.gamemodes.match.LobbySlot;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.EventFormat;
import forge.gamemodes.net.EventPhase;
import forge.gamemodes.net.draft.BoosterDraftHost;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.interfaces.IUpdateable;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeConstants;
import forge.model.FModel;

/**
 * Hosts each two-player draft in-process with no seat of the host's own, and two bridge seats draft it over
 * HTTP as the MCP server would. Each seat picks the first card of every pack it is sent. The test checks who
 * was sent each pack and how many cards it held, and that each pool is what that seat picked and did not burn.
 */
public class AgentSequenceDraftTest {

    /** A cube that ships with Forge, with more cards than any of the drafts takes. */
    private static final String CUBE = "Cube Tutor 720";
    private static final String REPEATS = "Bun Magic Cube";
    private FServerManager server;
    private ServerGameLobby lobby;
    private final List<AgentBridge> bridges = new ArrayList<>();

    /** One pack as a seat was sent it. */
    /**
     * A pack's steps as the formats define them, written out apart from SequenceDraft's own table: s is a card kept
     * by the seat that starts the pack and y one it burns, o a card kept by the other seat and x one that seat burns.
     */
    private static final Map<SequenceDraft.Variant, String> STEPS = Map.of(
            SequenceDraft.Variant.GLIMPSE, "syyoxxsyyoxxs",
            SequenceDraft.Variant.ONE_TWO_ONE, "soos",
            SequenceDraft.Variant.PANCAKE, "sooxxss");

    private record Sent(int seat, int packNumber, int packSize, String picked) {
    }

    @BeforeClass
    public void initializeModel() {
        RiggedMatch.initializeModel();
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() {
        giveUpTheDraft();
        for (final AgentBridge b : bridges) {
            b.stop();
        }
        bridges.clear();
        if (server != null) {
            server.stopServer();
            server = null;
        }
    }

    /**
     * Forge's stopServer leaves a draft host's clocks running. One that runs out later picks for its seat and
     * sends the pack on through the server, which is the one the next lobby uses.
     */
    private void giveUpTheDraft() {
        final BoosterDraftHost draftHost = lobby == null ? null : lobby.getDraftHost();
        if (draftHost != null) {
            draftHost.shutdown();
        }
        lobby = null;
    }

    @DataProvider
    public Object[][] variants() {
        final Object[][] all = new Object[SequenceDraft.Variant.values().length][];
        for (final SequenceDraft.Variant v : SequenceDraft.Variant.values()) {
            all[v.ordinal()] = new Object[] {v};
        }
        return all;
    }

    @Test(dataProvider = "variants", timeOut = 300_000)
    public void twoSeatsDraft(final SequenceDraft.Variant variant) throws Exception {
        drafts(variant, SequenceDraft.fromCube(variant, CUBE), false);
    }

    /** This cube has up to three copies of a card. Each copy is a card of its own in the deal. */
    @Test(dataProvider = "variants", timeOut = 300_000)
    public void twoSeatsDraftACubeWithRepeatedCards(final SequenceDraft.Variant variant) throws Exception {
        final List<PaperCard> dealt = SequenceDraft.dealt(SequenceDraft.cube(new File(ForgeConstants.DRAFT_DIR), REPEATS).getCardPool().toFlatList());
        assertEquals(dealt.stream().filter(c -> c.getName().equals("Hallowed Fountain")).count(), 3);
        drafts(variant, SequenceDraft.fromCube(variant, REPEATS), false);
    }

    /**
     * Every pack holds several copies of a card, the seats name the card they pick, and a seat burns copies of
     * cards it has. A pick takes one copy from the pack, and a burn takes one from the pool.
     */
    @Test(dataProvider = "variants", timeOut = 300_000)
    public void twoSeatsDraftPacksWithCopiesOfACard(final SequenceDraft.Variant variant) throws Exception {
        final List<PaperCard> cards = new ArrayList<>();
        for (int i = 0; i < variant.cards(); i++) {
            cards.add(FModel.getMagicDb().getCommonCards().getCard(i % 3 == 0 ? "Lightning Bolt" : "Grizzly Bears"));
        }
        drafts(variant, new SequenceDraft(variant, cards, "two cards"), true);
    }

    private void drafts(final SequenceDraft.Variant variant, final SequenceDraft draft, final boolean byName) throws Exception {
        final BridgeHttp[] seats = {seat(), seat()};
        openLobby(seats, variant.name());
        draft.withRules("Use the agreed cube restrictions.");

        final String steps = STEPS.get(variant);
        assertEquals(draft.getNumRounds(), variant.packs);
        lobby.createEvent(EventFormat.BOOSTER_DRAFT);
        assertTrue(lobby.configureEvent(LimitedPoolType.Custom, draft, 120, 0));
        assertNotNull(lobby.startDraftEvent());

        final List<Sent> sent = new ArrayList<>();
        final List<List<String>> kept = List.of(new ArrayList<>(), new ArrayList<>());
        final int[] draftSeat = {-1, -1};
        final long deadline = System.currentTimeMillis() + 240_000;
        while (!(pooled(seats[0]) && pooled(seats[1]))) {
            assertTrue(System.currentTimeMillis() < deadline, "the draft ends: " + sent.size() + " picks so far");
            boolean picked = false;
            for (int i = 0; i < 2; i++) {
                final JsonObject pack = seats[i].get("/draft/pack");
                if (!pack.get("pickPending").getAsBoolean()) {
                    continue;
                }
                draftSeat[i] = pack.get("seatIndex").getAsInt();
                final int packNumber = pack.get("packNumber").getAsInt();
                final int packSize = pack.get("packSize").getAsInt();
                final String card = pack.getAsJsonArray("pack").get(0).getAsJsonObject().get("name").getAsString();
                if (packNumber <= 2) {
                    // Watch both opening orders. A waiting seat must see neither the other seat's cards nor an action.
                    final Map<String, Object> view = CopilotEvent.view(lobby, i, null);
                    assertEquals(view.get("format"), variant.title);
                    assertEquals(view.get("packNumber"), packNumber);
                    assertEquals(view.get("packCount"), variant.packs);
                    assertEquals(view.get("pickNumber"), pack.get("pickNumber").getAsInt());
                    assertEquals(view.get("packSize"), packSize);
                    assertEquals(view.get("picksCount"), kept.get(i).size());
                    assertEquals(view.get("action"), "so".indexOf(steps.charAt(variant.packSize - packSize)) >= 0 ? "take" : "burn");
                    assertTrue(view.get("rules").toString().startsWith("Use the agreed cube restrictions."));
                    final Map<String, Object> waiting = CopilotEvent.view(lobby, 1 - i, null);
                    assertEquals(waiting.get("action"), "wait");
                    assertEquals(waiting.get("pack"), List.of());
                    assertFalse(waiting.containsKey("pickNumber"));
                }
                final JsonObject answer = seats[i].post("/draft/pick", BridgeHttp.body("card", byName ? card : "0", "at", pack.get("at").getAsString()));
                assertFalse(answer.has("stale"), "the pick is from the waiting pack: " + answer);
                sent.add(new Sent(draftSeat[i], packNumber, packSize, card));
                if ("so".indexOf(steps.charAt(variant.packSize - packSize)) >= 0) {
                    kept.get(i).add(card);
                }
                picked = true;
            }
            if (!picked) {
                Thread.sleep(20);
            }
        }
        assertTrue(lobby.getDraftHost().isFinished());
        // Forge leaves the event in DRAFTING, where a seat that leaves is kept for a reconnect. A host moves it on.
        lobby.getCurrentEvent().setPhase(EventPhase.POOL_DISTRIBUTION);

        // Every pack went through its steps in order, starting with the seat whose turn it was to go first.
        assertEquals(sent.size(), variant.packs * steps.length(), "picks in the draft");
        for (int n = 0; n < sent.size(); n++) {
            final Sent s = sent.get(n);
            final int pack = n / steps.length();
            final int step = n % steps.length();
            final int starter = pack % 2;
            assertEquals(s.packNumber(), pack + 1, "pack number at pick " + n + ": " + s);
            assertEquals(s.packSize(), variant.packSize - step, "cards in the pack at pick " + n + ": " + s);
            assertEquals(s.seat(), "sy".indexOf(steps.charAt(step)) >= 0 ? starter : 1 - starter, "the seat at pick " + n + ": " + s);
        }

        // Each pool is the cards that seat picked, without the ones it burned.
        final List<String> all = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            final JsonObject pool = seats[i].get("/draft/pool");
            final List<String> names = new ArrayList<>();
            for (final JsonElement c : pool.getAsJsonArray("cards")) {
                names.add(c.getAsJsonObject().get("name").getAsString());
            }
            assertEquals(sorted(names), sorted(kept.get(i)), "the pool of seat " + i);
            assertEquals(pool.get("size").getAsInt(), kept.get(i).size());
            boolean tagged = false;
            for (final JsonElement t : pool.getAsJsonArray("tags")) {
                tagged |= t.getAsString().startsWith("eventId");
            }
            assertTrue(tagged, "event tags: " + pool.getAsJsonArray("tags"));
            all.addAll(names);
        }
        assertEquals(all.size(), variant.packs * steps.replaceAll("[xy]", "").length(), "cards drafted by the two seats");
    }

    /**
     * A bridge that was in a draft the host gave up joins another. The seat that picks second is sent its first
     * pack after the other seat has picked from it, and lists no pick of the draft before.
     */
    @Test(timeOut = 120_000)
    public void aDraftThatWasGivenUpIsForgottenInTheNext() throws Exception {
        final BridgeHttp[] seats = {seat(), seat()};
        final List<String> events = new ArrayList<>();
        for (int round = 0; round < 2; round++) {
            // A new name each time: a seat that left a draft is kept for a reconnect under its name.
            openLobby(seats, "Round" + round + "Seat");
            lobby.createEvent(EventFormat.BOOSTER_DRAFT);
            assertTrue(lobby.configureEvent(LimitedPoolType.Custom, SequenceDraft.fromCube(SequenceDraft.Variant.ONE_TWO_ONE, CUBE), 0, 0));
            assertNotNull(lobby.startDraftEvent());

            // The first pack: one seat picks one card, and the other is sent the three that are left.
            final BridgeHttp[] second = new BridgeHttp[1];
            AgentGameTest.waitFor("the second seat is sent the pack", 20_000, () -> {
                for (final BridgeHttp seat : seats) {
                    final JsonObject pack = seat.get("/draft/pack");
                    if (pack.get("pickPending").getAsBoolean() && pack.get("packSize").getAsInt() == 4) {
                        seat.post("/draft/pick", BridgeHttp.body("card", "0", "at", pack.get("at").getAsString()));
                    } else if (pack.get("pickPending").getAsBoolean() && pack.get("packSize").getAsInt() == 3) {
                        second[0] = seat;
                    }
                }
                return second[0] != null;
            });
            final JsonObject draft = second[0].get("/status").getAsJsonObject("draft");
            assertEquals(draft.getAsJsonArray("picks").size(), 0, "round " + round + ", the second seat has not picked in this draft: " + draft.getAsJsonArray("picks"));
            assertFalse(events.contains(draft.get("eventId").getAsString()), "the draft is named by its own event id");
            events.add(draft.get("eventId").getAsString());
            final JsonObject pack = second[0].get("/draft/pack");
            second[0].post("/draft/pick", BridgeHttp.body("card", "0", "at", pack.get("at").getAsString()));
            AgentGameTest.waitFor("the second seat's pick is listed", 10_000, () -> second[0].get("/status").getAsJsonObject("draft").getAsJsonArray("picks").size() == 1);
            // The seats leave and the host gives the draft up.
            for (final BridgeHttp seat : seats) {
                seat.post("/disconnect", new JsonObject());
            }
            giveUpTheDraft();
            server.stopServer();
            server = null;
        }
    }

    /** The host's clock picks for the seat that is second in a pack, and the pick is listed where it was made. */
    @Test(timeOut = 120_000)
    public void aPickTheClockMadeIsListedAtItsPlaceInThePack() throws Exception {
        final BridgeHttp[] seats = {seat(), seat()};
        openLobby(seats, "Clock");
        lobby.createEvent(EventFormat.BOOSTER_DRAFT);
        assertTrue(lobby.configureEvent(LimitedPoolType.Custom, SequenceDraft.fromCube(SequenceDraft.Variant.ONE_TWO_ONE, CUBE), 3, 0));
        assertNotNull(lobby.startDraftEvent());
        final BridgeHttp[] second = new BridgeHttp[1];
        AgentGameTest.waitFor("the second seat is sent the pack", 20_000, () -> {
            for (final BridgeHttp seat : seats) {
                final JsonObject pack = seat.get("/draft/pack");
                if (pack.get("pickPending").getAsBoolean() && pack.get("packSize").getAsInt() == 4) {
                    seat.post("/draft/pick", BridgeHttp.body("card", "0", "at", pack.get("at").getAsString()));
                } else if (pack.get("pickPending").getAsBoolean() && pack.get("packSize").getAsInt() == 3) {
                    second[0] = seat;
                }
            }
            return second[0] != null;
        });
        AgentGameTest.waitFor("the clock picks for the second seat", 20_000, () -> second[0].get("/status").getAsJsonObject("draft").getAsJsonArray("autoPicks").size() > 0);
        final String first = second[0].get("/status").getAsJsonObject("draft").getAsJsonArray("autoPicks").get(0).getAsString();
        assertTrue(first.endsWith("(pack 1 pick 2)"), first);
        for (final BridgeHttp seat : seats) {
            seat.post("/disconnect", new JsonObject());
        }
    }

    /** The clock's notice can come after the seat sent a pick of its own, when no pick is pending. */
    @Test
    public void aClockPickThatBeatTheSeatsOwnIsListedAtItsPlaceToo() {
        final AgentSession session = new AgentSession();
        final PaperCard card = FModel.getMagicDb().getCommonCards().getCard("Plains");
        session.draftPackArrived(0, List.of(card, card), 3, 1, 5);
        // The state a sent pick leaves: the pack is shown and no pick is pending.
        session.draftAutoPicked(0, card, 3, 1);
        assertFalse((Boolean) session.draftSnapshot(false).get("pickPending"));
        session.autoPicks.clear();
        // Forge counts this seat's picks in the draft and calls it pick 1.
        session.draftAutoPicked(0, card, 3, 1);
        assertEquals(session.autoPicks, List.of("Plains (pack 3 pick 2)"));
    }

    /** A draft's own pool keeps its picks listed. A sealed pool after a draft the host gave up comes without them. */
    @Test
    public void aPoolOfAnotherEventStartsThePickListAgain() {
        final PaperCard card = FModel.getMagicDb().getCommonCards().getCard("Plains");
        for (final String poolEvent : List.of("draft1", "sealed2")) {
            final AgentSession session = new AgentSession();
            session.draftPackArrived(0, List.of(card), 1, 0, 0);
            session.draftEventId = "draft1";
            session.picks.add("Plains");
            session.autoPicks.add("Plains (pack 1 pick 1)");
            session.receiveEventPool(poolEvent, new Deck("bridge test pool"));
            final boolean same = poolEvent.equals("draft1");
            assertEquals(session.picks.size(), same ? 1 : 0, "picks listed with the pool of " + poolEvent);
            assertEquals(session.autoPicks.size(), same ? 1 : 0, "clock picks listed with the pool of " + poolEvent);
            assertEquals(session.draftSnapshot(false).get("eventId"), poolEvent);
        }
    }

    @Test
    public void aCubeThatIsTooSmallOrUnknownIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> SequenceDraft.fromCube(SequenceDraft.Variant.GLIMPSE, "No Such Cube"));
        assertThrows(IllegalArgumentException.class, () -> new SequenceDraft(SequenceDraft.Variant.GLIMPSE, List.of(), "empty"));
        assertEquals(SequenceDraft.Variant.named("1 2 1"), SequenceDraft.Variant.ONE_TWO_ONE);
        assertEquals(SequenceDraft.Variant.named("1-2-1"), SequenceDraft.Variant.ONE_TWO_ONE);
        assertThrows(IllegalArgumentException.class, () -> SequenceDraft.Variant.named("grid"));
    }

    @Test
    public void basicLandsAndCardsWithNoPlaceInTheDraftAreNotDealt() {
        final List<PaperCard> cube = new ArrayList<>();
        for (final String name : List.of("Lightning Bolt", "Forest", "Wastes", "Cogwork Librarian", "Agent of Acquisitions", "Evolving Wilds")) {
            final PaperCard card = FModel.getMagicDb().getCommonCards().getCard(name);
            assertNotNull(card, name);
            cube.add(card);
        }
        // A conspiracy, which Forge keeps apart from the cards a deck's main part takes.
        final PaperCard conspiracy = FModel.getMagicDb().getVariantCards().getCard("Backup Plan");
        assertNotNull(conspiracy, "Backup Plan");
        cube.add(conspiracy);
        // What Forge makes of a name in a cube's list that it has no card for.
        cube.add(FModel.getMagicDb().getCommonCards().createUnsupportedCard("Lightning Blot"));
        final List<String> dealt = new ArrayList<>();
        for (final PaperCard card : SequenceDraft.dealt(cube)) {
            dealt.add(card.getName());
        }
        assertEquals(dealt, List.of("Lightning Bolt", "Evolving Wilds"));
    }

    /** A cube is found by name next to a file Forge cannot parse, and one whose deck file is missing is refused. */
    @Test
    public void aCubeIsReadFromItsOwnFileOnly() throws Exception {
        final Path folder = Files.createTempDirectory("cubes");
        try {
            Files.copy(Path.of(ForgeConstants.DRAFT_DIR, CUBE + ".draft"), folder.resolve("good.draft"));
            Files.writeString(folder.resolve("broken.draft"), "Name:Broken\nDeckFile:" + CUBE + "\nBooster: many Any\n");
            Files.writeString(folder.resolve("missing.draft"), "Name:Missing\nDeckFile:No Such Deck\n");
            assertEquals(SequenceDraft.cube(folder.toFile(), CUBE.toLowerCase()).getName(), CUBE);
            try {
                SequenceDraft.cube(folder.toFile(), "Missing");
                throw new AssertionError("a cube with no deck file is refused");
            } catch (final IllegalArgumentException e) {
                assertTrue(e.getMessage().contains("names the deck file 'No Such Deck'"), e.getMessage());
            }
            try {
                SequenceDraft.cube(folder.toFile(), "Nothing");
                throw new AssertionError("an unknown cube is refused");
            } catch (final IllegalArgumentException e) {
                assertTrue(e.getMessage().contains("Broken") && e.getMessage().contains("Missing"), e.getMessage());
            }
        } finally {
            for (final File file : folder.toFile().listFiles()) {
                file.delete();
            }
            folder.toFile().delete();
        }
    }

    /** A lobby as MatchHost opens it: the host has no seat, so the first player to join takes its slot. */
    private void openLobby(final BridgeHttp[] seats, final String name) throws Exception {
        server = FServerManager.getInstance();
        lobby = new ServerGameLobby();
        // Chosen here, after the seats have their own ports: a port found free earlier can go to a seat's bridge.
        final int port = RiggedMatch.freePort();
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
        final LobbySlot first = lobby.getSlot(0);
        first.setType(LobbySlotType.OPEN);
        first.setName("");
        first.setIsReady(false);
        while (lobby.getNumberOfSlots() < 2) {
            lobby.addSlot();
        }
        MatchHost.setLimited(lobby, true);
        for (int i = 0; i < seats.length; i++) {
            final BridgeHttp http = seats[i];
            http.post("/connect", BridgeHttp.body("host", "127.0.0.1", "port", port, "name", name + i));
            AgentGameTest.waitFor("seat " + i + " takes a lobby slot", 20_000, () -> http.get("/status").getAsJsonObject("lobby").get("mySlot").getAsInt() >= 0);
        }
    }

    private static boolean pooled(final BridgeHttp seat) throws Exception {
        return seat.get("/status").getAsJsonObject("draft").get("poolReceived").getAsBoolean();
    }

    private static List<String> sorted(final List<String> names) {
        final List<String> copy = new ArrayList<>(names);
        Collections.sort(copy);
        return copy;
    }

    private BridgeHttp seat() throws Exception {
        final AgentBridge bridge = new AgentBridge();
        bridge.start(0);
        bridges.add(bridge);
        return new BridgeHttp(bridge.port());
    }
}
