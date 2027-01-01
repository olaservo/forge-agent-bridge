package forge.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import forge.agent.TableDraft.Move;
import forge.gamemodes.net.EventFormat;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.item.PaperCard;
import forge.model.FModel;

/** Drafts on a web page: the rules of each format, the page's routes, the bridge's, and {@link MatchHost} from the lobby to the match. */
public class AgentDraftTableTest {

    private static final String CUBE = "Cube Tutor 720";
    /** No code has a 0. */
    private static final String WRONG_CODE = "0000";

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<AgentBridge> bridges = new ArrayList<>();
    private DraftTable table;
    private MatchHost host;
    private ServerGameLobby lobby;
    private Thread loop;
    private int hostPort;

    /** A player's page: the address the host sent and the code in it. */
    private record Page(String base, String code) { }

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
        if (table != null) {
            table.stop();
            table = null;
        }
        if (host != null) {
            host.close();
            if (loop != null) {
                loop.join(5_000);
            }
            host = null;
        }
    }

    private static List<PaperCard> cards(final int count) {
        return SequenceDraft.deal("test", 200, CUBE).cards().subList(0, count);
    }

    private static List<String> names(final List<PaperCard> cards) {
        return cards.stream().map(PaperCard::getName).toList();
    }

    private static String name(final PaperCard card) {
        return card.getName();
    }

    private static Move move(final String action, final PaperCard... cards) {
        return new Move(action, names(List.of(cards)), List.of());
    }

    private static void refused(final TableDraft draft, final int seat, final Move move) {
        final String at = draft.at(seat);
        final List<String> pool = names(draft.pool(seat));
        assertThrows(IllegalArgumentException.class, () -> draft.act(seat, move));
        assertEquals(draft.at(seat), at, "a refused move changes nothing");
        assertEquals(names(draft.pool(seat)), pool);
    }

    private static List<String> actions(final TableDraft draft, final int seat) {
        return draft.moves(seat).stream().map(m -> (String) m.get("action")).toList();
    }

    /** The names of the cards that lie open to a seat in a zone, or null when it sees only how many there are. */
    private static List<String> open(final TableDraft draft, final int seat, final String zone) {
        final Map<String, Object> z = draft.zones(seat).stream().filter(m -> zone.equals(m.get("name"))).findFirst().orElseThrow();
        if (!z.containsKey("cards")) {
            return null;
        }
        final List<String> out = new ArrayList<>();
        for (final Object card : (List<?>) z.get("cards")) {
            out.add(card == null ? null : ((PaperCard) card).getName());
        }
        return out;
    }

    @Test
    public void aGridGivesEachSeatALine() {
        final List<PaperCard> cards = cards(27);
        final GridDraft draft = new GridDraft(cards);
        assertEquals(draft.at(0), "1:1");
        assertNull(draft.at(1));
        draft.act(0, move("row 2"));
        assertNull(draft.at(0));
        assertEquals(draft.at(1), "1:2", "the other seat takes from what is left");
        refused(draft, 1, move("row 2"));
        refused(draft, 1, move("row 4"));
        refused(draft, 1, move("diagonal"));
        assertEquals(open(draft, 0, "Row 2"), Arrays.asList(null, null, null), "a card that is gone leaves its place empty");
        draft.act(1, move("column 1"));
        assertEquals(names(draft.pool(0)), names(cards.subList(3, 6)));
        assertEquals(names(draft.pool(1)), names(List.of(cards.get(0), cards.get(6))), "a line that crosses the first has two cards");

        assertEquals(draft.at(1), "2:1", "the seat that goes first changes with each grid");
        draft.act(1, move("column 3"));
        draft.act(0, move("column 1"));
        assertEquals(names(draft.pool(1)).subList(2, 5), names(List.of(cards.get(11), cards.get(14), cards.get(17))));
        assertEquals(draft.pool(0).size(), 6, "a line beside the first has three");

        draft.act(0, move("row 1"));
        assertFalse(draft.over());
        draft.act(1, move("row 3"));
        assertTrue(draft.over());
        assertNull(draft.at(0));
        assertNull(draft.at(1));
        assertFalse(draft.view(0).containsKey("zones"), "no grid is shown once the draft is over");
    }

    @Test
    public void copiesOfACardAreDraftedApart() {
        final List<PaperCard> cards = new ArrayList<>(cards(9));
        final PaperCard twice = cards.get(0);
        cards.set(1, twice);
        cards.set(4, twice);
        final GridDraft draft = new GridDraft(cards);
        draft.act(0, move("row 1"));
        draft.act(1, move("column 2"));
        assertEquals(names(draft.pool(0)).stream().filter(twice.getName()::equals).count(), 2);
        assertEquals(names(draft.pool(1)).stream().filter(twice.getName()::equals).count(), 1);
    }

    @Test
    public void aWinstonPileIsSeenOnlyByTheSeatAtIt() {
        final List<PaperCard> c = cards(10);
        final PileDraft draft = new PileDraft(c);
        assertEquals(draft.at(0), "1:1");
        assertEquals(open(draft, 0, "Pile 1"), List.of(name(c.get(0))));
        assertNull(open(draft, 0, "Pile 2"));
        assertNull(open(draft, 1, "Pile 1"));
        draft.act(0, move("pass"));
        assertNull(open(draft, 0, "Pile 1"), "the card added to a pile that was passed is not seen");
        assertEquals(open(draft, 0, "Pile 2"), List.of(name(c.get(1))));
        draft.act(0, move("pass"));
        draft.act(0, move("pass"));
        assertEquals(names(draft.pool(0)), List.of(name(c.get(6))), "who passes all three takes the top card of the stock");

        assertEquals(draft.at(1), "2:1");
        assertEquals(open(draft, 1, "Pile 1"), names(List.of(c.get(0), c.get(3))));
        draft.act(1, move("take"));
        assertEquals(names(draft.pool(1)), names(List.of(c.get(0), c.get(3))));
        assertEquals(draft.view(0).get("opponentPool"), List.of(), "the other seat reads how many cards, and not which");
        assertEquals(draft.view(0).get("opponentCount"), 2);
        assertFalse(String.valueOf(draft.view(0).get("log")).contains(name(c.get(0))));
        assertFalse(String.valueOf(draft.view(1).get("log")).contains(name(c.get(6))));

        // The pile that was taken starts again with c7. Two passes use up the stock.
        draft.act(0, move("pass"));
        draft.act(0, move("pass"));
        assertEquals(actions(draft, 0), List.of("take"), "with no stock the last pile is taken");
        refused(draft, 0, move("pass"));
        draft.act(0, move("take"));
        assertEquals(open(draft, 1, "Pile 1"), names(List.of(c.get(7), c.get(8))));
        draft.act(1, move("pass"));
        assertEquals(actions(draft, 1), List.of("take"), "the empty third pile is gone past");
        draft.act(1, move("take"));
        draft.act(0, move("take"));
        assertTrue(draft.over());
    }

    @Test
    public void everyWinchesterPileGetsACardAfterOneIsTaken() {
        final List<PaperCard> c = cards(10);
        final OpenPileDraft draft = new OpenPileDraft(c);
        for (int seat = 0; seat < 2; seat++) {
            assertEquals(open(draft, seat, "Pile 4"), List.of(name(c.get(3))));
            assertNull(open(draft, seat, "Stock"));
        }
        assertNull(draft.at(1));
        refused(draft, 0, move("pass"));
        refused(draft, 0, move("pile 5"));
        draft.act(0, move("pile 3"));
        assertEquals(draft.view(1).get("opponentPool"), List.of(c.get(2)));
        assertEquals(open(draft, 1, "Pile 1"), names(List.of(c.get(0), c.get(4))));
        assertEquals(open(draft, 1, "Pile 3"), List.of(name(c.get(6))), "the pile that was taken gets a card too");

        // The stock has two cards left, for the first two piles. After that the piles run out.
        draft.act(1, move("pile 1"));
        assertEquals(open(draft, 0, "Pile 1"), List.of(name(c.get(8))));
        assertEquals(open(draft, 0, "Pile 2").size(), 3);
        assertEquals(open(draft, 0, "Pile 4").size(), 2);
        draft.act(0, move("pile 2"));
        assertEquals(actions(draft, 1), List.of("pile 1", "pile 3", "pile 4"), "an empty pile is not taken");
        refused(draft, 1, move("pile 2"));
        draft.act(1, move("pile 4"));
        draft.act(0, move("pile 1"));
        assertFalse(draft.over());
        draft.act(1, move("pile 3"));
        assertTrue(draft.over());
        assertNull(draft.at(0));
    }

    @Test
    public void bothSeatsSeeEveryPickOfAnOpenPack() {
        final List<PaperCard> c = cards(14);
        final OpenDraft draft = new OpenDraft(c, 7, "ABBAAAA");
        assertEquals(open(draft, 0, "Pack"), names(c.subList(0, 7)));
        assertEquals(open(draft, 1, "Pack"), names(c.subList(0, 7)), "the pack lies open to the seat that waits as well");
        assertNull(draft.at(1));
        refused(draft, 0, move("pick", c.get(0), c.get(1)));
        refused(draft, 0, move("pick", c.get(8)));
        draft.act(0, move("pick", c.get(2)));
        assertEquals(draft.view(1).get("opponentPool"), List.of(c.get(2)));
        assertEquals(draft.at(1), "1:2");
        refused(draft, 1, move("pick", c.get(0)));
        draft.act(1, move("pick", c.get(0), c.get(6)));
        assertEquals(names(draft.pool(0)), names(List.of(c.get(2), c.get(1), c.get(3), c.get(4), c.get(5))), "the last four need no pick");
        assertEquals(draft.at(1), "2:1", "the seat that picks first changes with each pack");
        draft.act(1, move("pick", c.get(7)));
        draft.act(0, move("pick", c.get(8), c.get(9)));
        assertTrue(draft.over());
        assertEquals(draft.pool(0).size(), 7);
        assertEquals(draft.pool(1).size(), 7);
    }

    @Test
    public void aSplitGivesTheSplitterThePileThatIsLeft() {
        final List<PaperCard> c = cards(16);
        final SplitDraft draft = new SplitDraft(c);
        refused(draft, 0, move("split", c.get(0), c.get(8)));
        refused(draft, 0, move("split", c.get(0), c.get(0)));
        draft.act(0, move("split", c.get(0), c.get(5), c.get(2)));
        assertNull(draft.at(0));
        assertEquals(open(draft, 1, "Pile 2").size(), 5);
        draft.act(1, move("pile 1"));
        assertEquals(names(draft.pool(1)), names(List.of(c.get(0), c.get(5), c.get(2))));
        assertEquals(draft.pool(0).size(), 5);
        assertEquals(draft.at(1), "2:1", "the seat that splits changes with each round");
        draft.act(1, move("split"));
        draft.act(0, move("pile 2"));
        assertEquals(draft.pool(0).size(), 13, "a pile can have all eight");
        assertTrue(draft.over());
    }

    @Test
    public void aBackdraftPackIsPickedFirstByTheOtherSeat() {
        final List<PaperCard> c = cards(90);
        final BackDraft draft = new BackDraft(c);
        assertEquals(draft.at(0), "0:1");
        assertEquals(draft.at(1), "0:1", "both seats build at the same time");
        assertEquals(open(draft, 1, "Your cards"), names(c.subList(45, 90)));
        refused(draft, 0, move("pack", c.get(0)));
        draft.act(0, new Move("pack", names(c.subList(0, 15)), List.of()));
        draft.act(0, new Move("pack", names(c.subList(15, 30)), List.of()));
        assertNull(draft.at(0), "the cards left are the third pack");
        assertFalse(String.valueOf(draft.view(1)).contains(name(c.get(0))), "a pack is not seen before it is drafted");
        draft.act(1, new Move("pack", names(c.subList(45, 60)), List.of()));
        draft.act(1, new Move("pack", names(c.subList(60, 75)), List.of()));

        assertEquals(draft.at(1), "1:1", "seat 1 built the first pack, so seat 2 picks first");
        assertEquals(open(draft, 1, "Pack"), names(c.subList(0, 15)));
        refused(draft, 1, move("pick", c.get(0), c.get(1)));
        draft.act(1, move("pick", c.get(0)));
        refused(draft, 0, move("pick", c.get(1)));
        for (int i = 1; i < 15; i += 2) {
            draft.act(i / 2 % 2, move("pick", c.get(i), c.get(i + 1)));
        }
        assertEquals(draft.pool(1).size(), 7);
        assertEquals(draft.pool(0).size(), 8);
        assertEquals(draft.at(0), "2:1");
        assertEquals(open(draft, 0, "Pack"), names(c.subList(45, 60)));
    }

    @Test
    public void twoPrintingsOfACardAreEnoughForBothToGlideTo() {
        final List<PaperCard> c = new ArrayList<>(cards(8));
        final List<PaperCard> bolts = FModel.getMagicDb().getCommonCards().getAllCards("Lightning Bolt");
        final PaperCard other = bolts.stream().filter(b -> !b.equals(bolts.get(0))).findFirst().orElseThrow();
        c.set(0, bolts.get(0));
        c.set(1, other);
        final GlideDraft draft = new GlideDraft(c);
        draft.act(0, move("pick", bolts.get(0)));
        draft.act(1, move("pick", bolts.get(0)));
        assertEquals(names(draft.pool(0)), List.of("Lightning Bolt"));
        assertEquals(names(draft.pool(1)), List.of("Lightning Bolt"));
        assertNotEquals(draft.pool(0).get(0), draft.pool(1).get(0), "each has a printing of their own");
        assertEquals(draft.at(0), "2:1");
    }

    @Test
    public void priorityDecidesWhenBothGlideToTheSameCard() {
        final List<PaperCard> c = cards(8);
        final GlideDraft draft = new GlideDraft(c);
        draft.act(1, move("pick", c.get(1)));
        assertNull(draft.at(1));
        assertEquals(draft.at(0), "1:1");
        assertEquals(draft.view(0).get("opponentCount"), 0);
        assertFalse(draft.prompt(0).contains(name(c.get(1))), "a choice is not shown before both are made");
        draft.act(0, move("pick", c.get(0)));
        assertEquals(names(draft.pool(0)), List.of(name(c.get(0))));
        assertEquals(names(draft.pool(1)), List.of(name(c.get(1))));

        // The table is now c2, c3, c4, and seat 0 has priority.
        draft.act(0, move("pick", c.get(3)));
        draft.act(1, move("pick", c.get(3)));
        assertEquals(draft.pool(0).size(), 2);
        assertNull(draft.at(0));
        assertEquals(draft.at(1), "2:2", "the seat without priority takes another card");
        refused(draft, 1, move("pick", c.get(3)));
        draft.act(1, move("pick", c.get(4)));
        assertTrue(draft.prompt(1).contains("You have priority"), draft.prompt(1));

        // c2, c5, c6, then c2 and c7: the last card goes to the seat that lost the clash.
        draft.act(0, move("pick", c.get(5)));
        draft.act(1, move("pick", c.get(6)));
        draft.act(0, move("pick", c.get(2)));
        draft.act(1, move("pick", c.get(2)));
        assertTrue(draft.over());
        assertEquals(draft.pool(0).size(), 4);
        assertEquals(name(draft.pool(1).get(3)), name(c.get(2)));
    }

    @Test
    public void aCardOfTheDiscardCostsThreeOfThePool() {
        final List<PaperCard> c = cards(10);
        final StackDraft draft = new StackDraft(c);
        assertEquals(open(draft, 0, "Top card"), List.of(name(c.get(0))));
        assertThrows(java.util.NoSuchElementException.class, () -> open(draft, 1, "Top card"));
        draft.act(0, move("skip"));
        assertEquals(actions(draft, 0), List.of("take"), "one skip a turn");
        draft.act(0, move("take"));
        for (int i = 2; i < 6; i++) {
            draft.act(i % 2 == 0 ? 1 : 0, move("take"));
        }
        // Seat 0 has c1, c3, c5 and seat 1 has c2, c4, on turn.
        assertEquals(actions(draft, 1), List.of("take", "skip"), "two cards buy nothing");
        draft.act(1, move("take"));
        refused(draft, 0, new Move("buy", List.of(name(c.get(0))), names(List.of(c.get(1), c.get(3)))));
        refused(draft, 0, new Move("buy", List.of(name(c.get(0))), names(List.of(c.get(1), c.get(3), c.get(2)))));
        draft.act(0, new Move("buy", List.of(name(c.get(0))), names(List.of(c.get(1), c.get(3), c.get(5)))));
        assertEquals(names(draft.pool(0)), List.of(name(c.get(0))));
        assertEquals(open(draft, 1, "Discard").size(), 3);
        assertEquals(actions(draft, 0), List.of("take", "skip"), "the seat still takes a card, and buys once a turn");
        draft.act(0, move("take"));
        draft.act(1, move("take"));
        assertEquals(actions(draft, 0), List.of("take"), "the last card of the stack is not skipped");
        draft.act(0, move("take"));
        assertTrue(draft.over());
    }

    /** Plays each format at random to the end: it ends, each card is in one place, and no seat sees what it may not. */
    @Test
    public void everyFormatRunsToItsEnd() {
        final List<PaperCard> cards = cards(200);
        for (final TableDraft.Format format : TableDraft.Format.values()) {
            for (int seed = 0; seed < 20; seed++) {
                final Random random = new Random(seed);
                final TableDraft draft = format.deal(cards);
                int moves = 0;
                while (!draft.over()) {
                    assertTrue(moves++ < 1000, format + " does not end");
                    final int seat = draft.at(0) == null || (draft.at(1) != null && random.nextBoolean()) ? 1 : 0;
                    if (format == TableDraft.Format.WINSTON) {
                        assertTrue(draft.zones(1 - seat).stream().noneMatch(z -> z.containsKey("cards")), "a pile is seen from the other seat");
                        assertEquals(draft.zones(seat).stream().filter(z -> z.containsKey("cards")).count(), 1);
                    }
                    draft.view(1 - seat);
                    draft.act(seat, anyMove(draft, seat, random));
                }
                final int[] sizes = {draft.pool(0).size(), draft.pool(1).size()};
                switch (format) {
                    case WINSTON -> assertEquals(sizes[0] + sizes[1], 90);
                    case WINCHESTER -> assertEquals(sizes[0] + sizes[1], 80);
                    case DOUBLE_ROCHESTER -> assertEquals(sizes, new int[] {42, 42}, format.title);
                    case SOLOMON -> assertEquals(sizes[0] + sizes[1], 96);
                    case ROCHESTER, BACKDRAFT, GLIDE, SHARED_SEALED -> assertEquals(sizes, new int[] {45, 45}, format.title);
                    case GRID -> assertTrue(sizes[0] + sizes[1] >= 18 * 5 && sizes[0] + sizes[1] <= 18 * 6);
                    case TWISTED -> assertTrue(sizes[0] + sizes[1] <= 120, Arrays.toString(sizes));
                }
                final List<PaperCard> drafted = new ArrayList<>(draft.pool(0));
                drafted.addAll(draft.pool(1));
                assertEquals(Set.copyOf(drafted).size(), drafted.size(), format + ": a card is in both pools");
                assertTrue(cards.subList(0, format.cards).containsAll(drafted));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> TableDraft.Format.GRID.deal(cards.subList(0, 161)));
    }

    private static Move anyMove(final TableDraft draft, final int seat, final Random random) {
        final List<Map<String, Object>> open = draft.moves(seat);
        final Map<String, Object> move = open.get(random.nextInt(open.size()));
        final List<String> chosen = new ArrayList<>();
        if (move.containsKey("from")) {
            final List<String> from = new ArrayList<>(open(draft, seat, (String) move.get("from")));
            Collections.shuffle(from, random);
            final int min = (Integer) move.get("min");
            chosen.addAll(from.subList(0, min + random.nextInt((Integer) move.get("max") - min + 1)));
        }
        final List<String> give = new ArrayList<>();
        if (move.containsKey("give")) {
            give.addAll(names(draft.pool(seat)).subList(0, (Integer) move.get("give")));
        }
        return new Move((String) move.get("action"), chosen, give);
    }

    @Test(timeOut = 60_000)
    public void theTableTakesMovesFromTheSeatWhoseTurnItIs() throws Exception {
        table = DraftTable.open(TableDraft.Format.GRID, new GridDraft(cards(18)), CUBE, "Grid draft. Rules.", 0);
        final Page left = page(table.linkFor(0, null));
        final Page first = page(table.linkFor(0, null));
        final Page second = page(table.linkFor(1, null));
        assertNotEquals(first.code, left.code, "the next player in a slot has another code");
        assertEquals(state(left, 401).get("error").getAsString().substring(0, 7), "No seat");
        assertEquals(state(new Page(first.base, ""), 401).keySet(), Set.of("error"));
        assertFalse(state(first, 200).get("started").getAsBoolean());
        assertEquals(act(first, "row 1", "1:1", 409).get("error").getAsString(), "The draft has not started.");

        table.start(Map.of(0, 1, 1, 0), List.of("Second", "First"));
        assertEquals(table.linkFor(0, null).substring(table.linkFor(0, null).length() - 4), first.code, "a player who reconnects keeps the code");
        final JsonObject waiting = state(first, 200);
        assertNull(table.forCopilot(0, "Second"), "another seat's name");
        assertNull(table.forCopilot(2, "First"), "no such slot");
        final JsonObject acting = state(second, 200);
        acting.remove("at");
        assertEquals(table.forCopilot(1, "Second"), acting, "the same cards as the page, without the move token");
        assertFalse(waiting.get("yourTurn").getAsBoolean());
        assertEquals(waiting.get("you").getAsString(), "First");
        assertTrue(waiting.get("at").isJsonNull());
        assertTrue(row(waiting, 0).get(0).getAsJsonObject().has("oracle"), "a card is written with its text");
        assertEquals(act(first, "row 1", "1:1", 409).get("error").getAsString(), "It is not your turn.");

        // A page that waits for a change is answered by the other seat's move.
        final CompletableFuture<HttpResponse<String>> change = http.sendAsync(
                request(first, "/state?after=" + waiting.get("revision").getAsLong()).GET().build(), HttpResponse.BodyHandlers.ofString());
        final JsonObject moved = act(second, "row 1", "1:1", 200);
        assertEquals(moved.getAsJsonArray("pool").size(), 3);
        final JsonObject seen = JsonParser.parseString(change.get(10, TimeUnit.SECONDS).body()).getAsJsonObject();
        assertTrue(seen.get("yourTurn").getAsBoolean());
        assertTrue(row(seen, 0).get(0).isJsonNull(), "a card that is gone leaves its place empty");
        assertEquals(seen.getAsJsonArray("opponentPool").size(), 3);

        assertEquals(act(second, "row 1", "1:1", 409).get("error").getAsString(), "It is not your turn.", "a move sent twice is made once");
        assertEquals(act(first, "row 2", "1:1", 409).get("error").getAsString(), "The draft has moved on.");
        assertTrue(act(first, "row 1", "1:2", 400).get("error").getAsString().contains("is not one of"));
        assertEquals(send(request(first, "/act").POST(HttpRequest.BodyPublishers.ofString("row 1")).build(), 400).keySet(), Set.of("error"));
        assertEquals(state(first, 200).get("at").getAsString(), "1:2");
    }

    /** A page that waits as its slot goes to another player must not be shown what that player sees. */
    @Test(timeOut = 30_000)
    public void aRequestThatWaitsWithAnOldCodeIsRefused() throws Exception {
        table = DraftTable.open(TableDraft.Format.GRID, new GridDraft(cards(18)), CUBE, "Grid draft. Rules.", 0);
        final Page left = page(table.linkFor(0, null));
        table.linkFor(1, null);
        final long revision = state(left, 200).get("revision").getAsLong();
        final CompletableFuture<HttpResponse<String>> waiting = http.sendAsync(
                request(left, "/state?after=" + revision).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThrows(java.util.concurrent.TimeoutException.class, () -> waiting.get(1, TimeUnit.SECONDS));
        final Page next = page(table.linkFor(0, null));
        assertEquals(waiting.get(10, TimeUnit.SECONDS).statusCode(), 401);
        table.start(Map.of(0, 1, 1, 0), List.of("Second", "First"));
        assertTrue(state(next, 200).get("started").getAsBoolean());
        assertEquals(act(left, "row 1", "1:1", 401).keySet(), Set.of("error"));
    }

    /** A browser on the device a player joined with needs no code, unless two players joined from its address. */
    @Test(timeOut = 30_000)
    public void aRequestWithNoCodeGetsTheSeatOfItsAddress() throws Exception {
        table = DraftTable.open(TableDraft.Format.GRID, new GridDraft(cards(18)), CUBE, "Grid draft. Rules.", 0);
        final InetAddress here = InetAddress.getByName("127.0.0.1");
        final Page first = page(table.linkFor(0, new InetSocketAddress(here, 50_000)));
        final Page second = page(table.linkFor(1, new InetSocketAddress(InetAddress.getByName("192.0.2.7"), 50_000)));
        final HttpRequest bare = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + table.port() + "/state")).GET().build();
        assertFalse(send(bare, 200).get("started").getAsBoolean());
        table.start(Map.of(0, 0, 1, 1), List.of("First", "Second"));
        assertEquals(send(bare, 200).get("you").getAsString(), "First");
        assertEquals(state(second, 200).get("you").getAsString(), "Second");
        assertEquals(state(new Page(first.base, WRONG_CODE), 401).get("error").getAsString().substring(0, 7), "No seat", "a wrong code is not helped by the address");

        table.linkFor(1, new InetSocketAddress(here, 50_001));
        assertEquals(send(bare, 401).get("error").getAsString().substring(0, 15), "The host cannot");
        assertEquals(state(first, 200).get("you").getAsString(), "First");
        table.linkFor(1, null);
        assertEquals(send(bare, 200).get("you").getAsString(), "First");
    }

    /** A code is short enough to guess, so an address that sends ten wrong ones has to wait, whatever it sends next. */
    @Test(timeOut = 30_000)
    public void anAddressThatSendsTenWrongCodesHasToWait() throws Exception {
        table = DraftTable.open(TableDraft.Format.GRID, new GridDraft(cards(18)), CUBE, "Grid draft. Rules.", 0);
        table.refusedMillis = 2_000;
        final Page first = page(table.linkFor(0, null));
        final Page second = page(table.linkFor(1, null));
        assertNotEquals(first.code, second.code);
        final Page wrong = new Page(first.base, WRONG_CODE);
        final HttpRequest bare = HttpRequest.newBuilder(URI.create(first.base + "/state")).GET().build();
        for (int i = 0; i < 12; i++) {
            send(bare, 401);
        }
        for (int i = 0; i < 9; i++) {
            state(wrong, 401);
        }
        assertFalse(state(first, 200).get("started").getAsBoolean(), "requests with no code are not counted");
        assertEquals(state(wrong, 401).get("error").getAsString().substring(0, 7), "No seat", "a right code does not clear the count");
        assertTrue(state(wrong, 429).get("error").getAsString().contains("Wait a minute"));
        assertEquals(state(first, 429).keySet(), Set.of("error"), "a right code has to wait too");
        assertEquals(act(second, "row 1", "1:1", 429).keySet(), Set.of("error"));
        assertEquals(send(bare, 401).get("error").getAsString().substring(0, 15), "The host cannot", "a request with no code does not wait");
        Thread.sleep(2_100);
        state(first, 200);
        for (int i = 0; i < 9; i++) {
            state(wrong, 401);
        }
        state(second, 200);
    }

    @Test
    public void thePagesPortIsNotABridgesOwn() {
        assertEquals(MatchHost.tablePort(36760), 36761);
        assertEquals(MatchHost.tablePort(36743), 36745);
        assertEquals(MatchHost.tablePort(65535), 0);
    }

    @Test(timeOut = 30_000)
    public void thePageIsServedWithoutACode() throws Exception {
        table = DraftTable.open(TableDraft.Format.GRID, new GridDraft(cards(9)), CUBE, "Grid draft. Rules.", 0);
        final HttpResponse<String> page = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + table.port() + "/")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(page.statusCode(), 200);
        assertTrue(page.body().contains("<title>Draft table</title>"));
        assertTrue(page.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'none'"));
        final DraftTable other = DraftTable.open(TableDraft.Format.GRID, new GridDraft(cards(9)), CUBE, "Grid draft. Rules.", table.port());
        assertNotEquals(other.port(), table.port(), "a port in use is replaced by a free one");
        other.stop();
    }

    @Test(timeOut = 300_000)
    public void aCopilotSeesOnlyItsSeatsTable() throws Exception {
        host(TableDraft.Format.GRID, 120);
        host.copilot = new Copilot("CoachMe", 0, "test");
        host.copilot.start(lobby);
        final BridgeHttp a = sit("CoachMe");
        final BridgeHttp b = sit("OtherSeat");
        final Page page = pageOf(a);
        assertFalse(host.copilot.view().containsKey("table"));
        ready(a);
        ready(b);
        AgentGameTest.waitFor("the copilot sees the table", 20_000, () -> host.copilot.view().containsKey("table"));
        final Map<String, Object> view = host.copilot.view();
        assertEquals(view.get("stage"), "table");
        assertEquals(view.get("watching"), false, "a draft is not a game");
        final JsonObject expected = state(page, 200);
        expected.remove("at");
        assertEquals(view.get("table"), expected);
        assertFalse(expected.toString().contains(page.code()));
    }

    /** The helper is given the lines the host sent a player, and the address of the player's page without its code. */
    @Test(timeOut = 300_000)
    public void theHelperIsNotGivenASeatsCode() throws Exception {
        host(TableDraft.Format.GRID, 120);
        host.helper = new Helper(null);
        host.helper.start(lobby);
        final Page page = pageOf(sit("NinthBot"));
        final HttpRequest chat = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + host.helper.port() + "/helper/chat"))
                .header("Authorization", "Bearer " + host.helper.token()).GET().build();
        final List<String> told = new ArrayList<>();
        AgentGameTest.waitFor("the helper has the line with the page's address", 10_000, () -> {
            told.clear();
            for (final JsonElement line : send(chat, 200).getAsJsonArray("lines")) {
                final JsonObject l = line.getAsJsonObject();
                if (l.has("to") && "NinthBot".equals(l.get("to").getAsString())) {
                    told.add(l.get("text").getAsString());
                }
            }
            return told.contains(MatchHost.TABLE_SHORT + page.base.substring("http://".length()));
        });
        assertTrue(told.contains(MatchHost.TABLE_LINK + page.base), told.toString());
        assertFalse(told.toString().contains("/#"), told.toString());
    }

    @Test(timeOut = 300_000)
    public void twoSeatsDraftAGridAndPlay() throws Exception {
        host(TableDraft.Format.GRID, 120);
        host.copilot = new Copilot("FirstBot", 0, "test");
        host.copilot.start(lobby);
        assertTrue(host.eventLine().matches("MATCH_HOST_EVENT format=draft id=\\w+ variant=grid product=Two-player draft, Grid: " + CUBE), host.eventLine());
        final BridgeHttp a = sit("FirstBot");
        final BridgeHttp b = sit("SecondBot");
        final List<Page> pages = List.of(pageOf(a), pageOf(b));
        assertNotEquals(pages.get(0).code, pages.get(1).code);
        assertTrue(chat(a).contains("This lobby hosts a two-player draft on a web page"), chat(a));
        assertFalse(state(pages.get(0), 200).get("started").getAsBoolean(), "no draft before both are ready");
        ready(a);
        ready(b);
        AgentGameTest.waitFor("the draft starts", 20_000, () -> state(pages.get(0), 200).get("started").getAsBoolean());
        AgentGameTest.waitFor("a seat reads that the draft is on", 10_000,
                () -> "DRAFTING".equals(a.get("/status").getAsJsonObject("lobby").getAsJsonObject("event").get("phase").getAsString()));
        assertEquals(host.copilot.view().get("stage"), "table");
        draft(pages, 36);
        for (final BridgeHttp seat : List.of(a, b)) {
            AgentGameTest.waitFor("the pool arrives", 20_000, () -> seat.get("/draft/pool").get("poolReceived").getAsBoolean());
        }
        final Map<String, Object> build = host.copilot.view();
        assertEquals(build.get("stage"), "deck");
        assertEquals(build.get("poolCount"), state(pages.get(0), 200).getAsJsonArray("pool").size());
        assertFalse(build.containsKey("main"), "unsubmitted edits stay in the client");
        // Each seat has in Forge what its own page shows.
        for (int i = 0; i < 2; i++) {
            final JsonObject pool = List.of(a, b).get(i).get("/draft/pool");
            assertEquals(sorted(pool.getAsJsonArray("cards")), sorted(state(pages.get(i), 200).getAsJsonArray("pool")));
            assertTrue(pool.get("name").getAsString().startsWith("Draft - " + CUBE), pool.get("name").getAsString());
        }
        AgentGameTest.waitFor("the host says the draft is over", 10_000, () -> chat(a).contains("The draft is over"));
        // A deck with too few cards is refused with what its player does next.
        assertEquals(built(a, 0).get("problem").getAsString(), "should have at least 40 cards");
        ready(a);
        AgentGameTest.waitFor("the host says how to mend the deck", 20_000, () -> chat(a).contains("FirstBot's deck Draft - " + CUBE)
                && chat(a).contains(" is not legal here: should have at least 40 cards. Its main deck has 23 cards. Open it in Forge's deck editor, "
                        + "add cards from your pool or basic lands until the main deck has at least 40, save it and press Ready again."), () -> chat(a));
        for (final BridgeHttp seat : List.of(a, b)) {
            deck(seat);
            ready(seat);
            if (seat == a) {
                AgentGameTest.waitFor("the copilot sees the submitted deck", 20_000,
                        () -> {
                            final Map<String, Object> submitted = host.copilot.view();
                            return Boolean.TRUE.equals(submitted.get("ready")) && (int) submitted.get("mainCount") >= 40;
                        });
            }
        }
        AgentGameTest.waitFor("the match starts", 60_000, () -> lobby.getHostedMatch() != null && lobby.getHostedMatch().getGame() != null);
        AgentGameTest.waitFor("the copilot follows its seat into the match", 20_000,
                () -> "match".equals(host.copilot.view().get("stage")));
        final Map<String, Object> match = host.copilot.view();
        assertEquals(match.get("seat"), "FirstBot");
        assertEquals(match.get("watching"), true);
        assertFalse(match.containsKey("table"));
        assertFalse(match.containsKey("pool"));
    }

    /** An agent drafts through its bridge, which takes the table's address from the host's line. */
    @Test(timeOut = 300_000)
    public void aSeatDraftsThroughItsBridge() throws Exception {
        host(TableDraft.Format.SOLOMON, 120);
        final List<BridgeHttp> seats = List.of(sit("ThirdBot"), sit("FourthBot"));
        for (final BridgeHttp seat : seats) {
            AgentGameTest.waitFor("the bridge reads the table", 20_000, () -> seat.get("/status").has("table") && !seat.get("/status").getAsJsonObject("table").get("variant").isJsonNull());
            assertFalse(seat.get("/status").getAsJsonObject("table").get("started").getAsBoolean());
            ready(seat);
        }
        for (int i = 0; i < 24; i++) {
            final BridgeHttp seat = turn(seats);
            final JsonObject view = seat.get("/table");
            final JsonObject move = BridgeHttp.body("at", view.get("at").getAsString());
            if (i % 2 == 0) {
                final JsonArray three = new JsonArray();
                view.getAsJsonArray("zones").get(0).getAsJsonObject().getAsJsonArray("cards").asList().subList(0, 3).forEach(c -> three.add(c.getAsJsonObject().get("name").getAsString()));
                move.addProperty("action", "split");
                move.add("cards", three);
            } else {
                move.addProperty("action", "pile 1");
            }
            if (i == 0) {
                final JsonObject wrong = move.deepCopy();
                wrong.getAsJsonArray("cards").add("No Such Card");
                assertTrue(seat.postExpectingError("/table/act", wrong).get("error").getAsString().contains("No Such Card"));
            }
            final JsonObject after = seat.post("/table/act", move);
            assertFalse(after.has("stale"));
            if (i == 0) {
                final JsonObject again = seat.post("/table/act", move);
                assertTrue(again.get("stale").getAsBoolean(), "a move sent twice is made once");
                assertEquals(again.get("problem").getAsString(), "It is not your turn.");
                seat.record("POST /table/act#stale", again);
                assertTrue(seat.post("/table/act", move).has("zones"), "the answer to a late move has the table");
            }
        }
        for (final BridgeHttp seat : seats) {
            AgentGameTest.waitFor("the pool arrives", 20_000, () -> seat.get("/draft/pool").get("poolReceived").getAsBoolean());
            assertEquals(sorted(seat.get("/draft/pool").getAsJsonArray("cards")), sorted(seat.get("/table").getAsJsonArray("pool")));
            assertTrue(seat.get("/status").getAsJsonObject("table").get("over").getAsBoolean());
            assertFalse(seat.get("/status").getAsJsonObject("draft").get("awayDuringDraft").getAsBoolean());
        }
        seats.get(0).saveFixtures("table");
        seats.get(0).post("/disconnect", new JsonObject());
        assertFalse(seats.get(0).get("/status").has("table"));
        assertTrue(seats.get(0).postExpectingError("/table/act", BridgeHttp.body("action", "take", "at", "1:1")).get("error").getAsString().contains("no draft table"));
    }

    /** A card bought in a Twisted draft is paid for with three of the pool, named in the same move. */
    @Test(timeOut = 120_000)
    public void aSeatBuysThroughItsBridge() throws Exception {
        host(TableDraft.Format.TWISTED, 120);
        final List<BridgeHttp> seats = List.of(sit("FifthBot"), sit("SixthBot"));
        for (final BridgeHttp seat : seats) {
            ready(seat);
        }
        String skipped = null;
        for (int i = 0; i < 7; i++) {
            final BridgeHttp seat = turn(seats);
            final JsonObject view = seat.get("/table");
            final JsonObject top = view.getAsJsonArray("zones").get(0).getAsJsonObject().getAsJsonArray("cards").get(0).getAsJsonObject();
            skipped = i == 0 ? top.get("name").getAsString() : skipped;
            seat.post("/table/act", BridgeHttp.body("action", i == 0 ? "skip" : "take", "at", view.get("at").getAsString()));
        }
        final BridgeHttp buyer = turn(seats);
        final JsonObject view = buyer.get("/table");
        buyer.record("GET /table#buy", view);
        final JsonObject late = buyer.post("/table/act", BridgeHttp.body("action", "take", "at", "1:1"));
        assertTrue(late.get("stale").getAsBoolean());
        assertEquals(late.getAsJsonArray("moves"), view.getAsJsonArray("moves"), "a late move takes nothing, and its answer has the moves there are");
        buyer.record("POST /table/act#buy", late);
        final JsonArray given = new JsonArray();
        view.getAsJsonArray("pool").forEach(c -> given.add(c.getAsJsonObject().get("name").getAsString()));
        assertEquals(given.size(), 3);
        final JsonArray bought = new JsonArray();
        bought.add(skipped);
        final JsonObject after = buyer.post("/table/act", BridgeHttp.body("action", "buy", "at", view.get("at").getAsString(), "cards", bought, "give", given));
        assertFalse(after.has("stale"));
        assertEquals(sorted(after.getAsJsonArray("pool")), List.of(skipped));
        assertTrue(after.get("yourTurn").getAsBoolean(), "a seat that bought still takes a card");
        buyer.saveFixtures("twisted");
    }

    /** The browser goes on without the Forge client, so the last move can be made while the client is away. */
    @Test(timeOut = 300_000)
    public void aPlayerWhoDropsDuringTheDraftComesBackToThePool() throws Exception {
        host(TableDraft.Format.GRID, 120);
        final BridgeHttp a = sit("SeventhBot");
        final BridgeHttp b = sit("EighthBot");
        final List<Page> pages = List.of(pageOf(a), pageOf(b));
        ready(a);
        ready(b);
        AgentGameTest.waitFor("the draft starts", 20_000, () -> state(pages.get(0), 200).get("started").getAsBoolean());
        draft(pages, 4);
        final JsonObject before = state(pages.get(0), 200);
        assertEquals(before.get("lobbyStatus").getAsString(), "CONNECTED");
        assertEquals(before.get("lobbyPort").getAsInt(), hostPort);
        bridges.get(0).stop();
        AgentGameTest.waitFor("the browser sees Forge leave", 10_000,
                () -> state(pages.get(0), 200).get("lobbyStatus").getAsString().equals("AWAY"));
        assertEquals(state(pages.get(0), 200).get("at"), before.get("at"), "the move is still good");
        assertEquals(state(pages.get(1), 200).get("lobbyStatus").getAsString(), "CONNECTED");
        draft(pages, 2);
        final BridgeHttp brieflyBack = sit("SeventhBot");
        assertEquals(pageOf(brieflyBack), pages.get(0));
        AgentGameTest.waitFor("the browser sees Forge return", 10_000,
                () -> state(pages.get(0), 200).get("lobbyStatus").getAsString().equals("CONNECTED"));
        bridges.get(2).stop();
        AgentGameTest.waitFor("the browser sees the second drop", 10_000,
                () -> state(pages.get(0), 200).get("lobbyStatus").getAsString().equals("AWAY"));
        draft(pages, 30);
        AgentGameTest.waitFor("the host waits with the pools", 10_000, () -> chat(b).contains("The last card is drafted"));
        assertFalse(b.get("/draft/pool").get("poolReceived").getAsBoolean());
        final BridgeHttp back = sit("SeventhBot");
        assertEquals(pageOf(back), pages.get(0), "the page's address is sent again and is the same");
        for (final BridgeHttp seat : List.of(back, b)) {
            AgentGameTest.waitFor("the pool arrives", 20_000, () -> seat.get("/draft/pool").get("poolReceived").getAsBoolean());
        }
        assertEquals(sorted(back.get("/draft/pool").getAsJsonArray("cards")), sorted(state(pages.get(0), 200).getAsJsonArray("pool")));
        for (final Page page : pages) {
            assertEquals(state(page, 200).get("lobbyStatus").getAsString(), "SENT");
        }
    }

    @Test
    public void theOptionsForADraftOnAPage() {
        assertEquals(HostEvent.fromArgs(new String[] {"--draft", "--cube", CUBE, "--variant", "shared-sealed"}).table, TableDraft.Format.SHARED_SEALED);
        assertTrue(expectThrows(IllegalArgumentException.class, () -> HostEvent.fromArgs(new String[] {"--draft", "--cube", CUBE, "--variant", "nothing"})).getMessage().contains("winston"));
        final String[] winston = {"--draft", "--cube", CUBE, "--variant", "winston"};
        assertTrue(HostEvent.fromArgs(winston).rulesLine().matches("Winston draft, 90 cards\\. Its rules are at https://\\S+/winston\\.md"));
        assertEquals(HostEvent.fromArgs(new String[] {"--draft", "--cube", CUBE, "--variant", "winston", "--rules", " Take a pile\nor pass. "}).rulesLine(), "Winston draft. Take a pile or pass.");
        assertThrows(IllegalArgumentException.class, () -> HostEvent.fromArgs(new String[] {"--draft", "--cube", CUBE, "--rules", "Take a pile."}));
        final HostEvent grid = HostEvent.fromArgs(new String[] {"--draft", "--cube", CUBE, "--variant", "Grid"});
        assertEquals(grid.table, TableDraft.Format.GRID);
        assertNull(grid.variant);
        assertNull(grid.seatsProblem(2, 0));
        assertTrue(grid.seatsProblem(3, 0).contains("two seats"));
        assertTrue(grid.seatsProblem(2, 1).contains("--ai"));
        for (final String[] wrong : List.of(new String[] {"--draft", "--variant", "grid"}, new String[] {"--sealed", "--cube", CUBE, "--variant", "grid"},
                new String[] {"--draft", "--cube", CUBE, "--variant", "grid", "--timer", "30"}, new String[] {"--draft", "--cube", CUBE, "--variant", "grid", "--pod", "4"})) {
            assertThrows(IllegalArgumentException.class, () -> HostEvent.fromArgs(wrong));
        }
    }

    // ---- Helpers ----

    /** The cards of a row of the grid. */
    private static JsonArray row(final JsonObject state, final int n) {
        return state.getAsJsonArray("zones").get(n).getAsJsonObject().getAsJsonArray("cards");
    }

    /** The seat whose status says that the table waits for it. */
    private static BridgeHttp turn(final List<BridgeHttp> seats) throws Exception {
        final BridgeHttp[] found = new BridgeHttp[1];
        AgentGameTest.waitFor("the table waits for a seat", 30_000, () -> {
            for (final BridgeHttp seat : seats) {
                final JsonObject table = seat.get("/status").getAsJsonObject("table");
                final JsonElement mine = table == null ? JsonNull.INSTANCE : table.get("yourTurn");
                if (!mine.isJsonNull() && mine.getAsBoolean()) {
                    found[0] = seat;
                }
            }
            return found[0] != null;
        });
        return found[0];
    }

    private void host(final TableDraft.Format format, final int grace) throws Exception {
        // The draft's page is served on the port after the host's.
        final int port = RiggedMatch.freePorts(2);
        host = new MatchHost(port, 2, false, 1, 0, List.of(), new HostEvent(EventFormat.BOOSTER_DRAFT, "cube", List.of(CUBE), null, 2, 0, grace, null, format, null));
        host.startDelayMillis = RiggedMatch.START_DELAY_MILLIS;
        lobby = host.open();
        hostPort = port;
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

    /** Each test has names of its own. Forge can take a name the test before used for that player coming back. */
    private BridgeHttp sit(final String name) throws Exception {
        final AgentBridge bridge = new AgentBridge();
        bridge.start(0);
        bridges.add(bridge);
        final BridgeHttp seat = new BridgeHttp(bridge.port());
        seat.post("/sit", BridgeHttp.body("port", hostPort, "name", name));
        return seat;
    }

    private static void ready(final BridgeHttp seat) throws Exception {
        seat.post("/lobby/ready", BridgeHttp.body("ready", true));
    }

    private static void deck(final BridgeHttp seat) throws Exception {
        assertTrue(built(seat, 17).get("problem").isJsonNull());
    }

    /** Builds a deck of 23 cards of the pool and that many Plains, and returns the bridge's answer. */
    private static JsonObject built(final BridgeHttp seat, final int plains) throws Exception {
        final JsonArray main = new JsonArray();
        for (final JsonElement c : seat.get("/draft/pool").getAsJsonArray("cards")) {
            if (main.size() < 23) {
                main.add(c.getAsJsonObject().get("name").getAsString());
            }
        }
        final JsonObject lands = new JsonObject();
        lands.addProperty("Plains", plains);
        return seat.post("/draft/deck", BridgeHttp.body("main", main, "lands", lands));
    }

    private static String chat(final BridgeHttp seat) throws Exception {
        final StringBuilder text = new StringBuilder();
        for (final JsonElement line : seat.get("/status").getAsJsonArray("chat")) {
            text.append(line.getAsJsonObject().get("text").getAsString()).append('\n');
        }
        return text.toString();
    }

    private static Page page(final String link) {
        final Matcher m = Pattern.compile("(http://[^/]+)/#([A-HJKMNP-Z2-9]{4})$").matcher(link);
        assertTrue(m.find(), link);
        return new Page(m.group(1), m.group(2));
    }

    private static Page pageOf(final BridgeHttp seat) throws Exception {
        AgentGameTest.waitFor("the host sends the page's address", 10_000, () -> chat(seat).contains(MatchHost.TABLE_LINK));
        final String chat = chat(seat);
        return page(chat.substring(chat.lastIndexOf(MatchHost.TABLE_LINK)).split("\n")[0]);
    }

    /** Makes the next moves, each by the player whose turn it is, with a line picked by the move's number. */
    private void draft(final List<Page> pages, final int moves) throws Exception {
        for (int i = 0; i < moves; i++) {
            final JsonObject first = state(pages.get(0), 200);
            final Page turn = first.get("yourTurn").getAsBoolean() ? pages.get(0) : pages.get(1);
            final JsonObject state = turn == pages.get(0) ? first : state(turn, 200);
            final JsonArray open = state.getAsJsonArray("moves");
            act(turn, open.get(i % open.size()).getAsJsonObject().get("action").getAsString(), state.get("at").getAsString(), 200);
        }
    }

    private static List<String> sorted(final JsonArray cards) {
        final List<String> out = new ArrayList<>();
        cards.forEach(c -> out.add(c.getAsJsonObject().get("name").getAsString()));
        out.sort(null);
        return out;
    }

    private static HttpRequest.Builder request(final Page page, final String path) {
        return HttpRequest.newBuilder(URI.create(page.base + path)).header("Authorization", "Bearer " + page.code);
    }

    private JsonObject state(final Page page, final int expected) throws Exception {
        return send(request(page, "/state").GET().build(), expected);
    }

    private JsonObject act(final Page page, final String action, final String at, final int expected) throws Exception {
        return send(request(page, "/act").POST(HttpRequest.BodyPublishers.ofString(BridgeHttp.body("action", action, "at", at).toString())).build(), expected);
    }

    private JsonObject send(final HttpRequest request, final int expected) throws Exception {
        final HttpResponse<String> res = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(res.statusCode(), expected, res.body());
        return JsonParser.parseString(res.body()).getAsJsonObject();
    }
}
