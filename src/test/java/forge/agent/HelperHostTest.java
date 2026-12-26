package forge.agent;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * {@link MatchHost} with a {@link Helper}: two bridge seats join, one asks for help in chat, and the helper's port
 * gives the line and says the answer to that seat alone and to both. It also gives the lines the host sent to one seat.
 */
public class HelperHostTest {

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<AgentBridge> bridges = new ArrayList<>();
    private MatchHost host;
    private Thread loop;
    private int hostPort;
    private Path session;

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
        if (session != null) {
            Files.deleteIfExists(session);
        }
    }

    private BridgeHttp sit(final String name) throws Exception {
        final AgentBridge bridge = new AgentBridge();
        bridge.start(0);
        bridges.add(bridge);
        final BridgeHttp seat = new BridgeHttp(bridge.port());
        seat.post("/sit", BridgeHttp.body("port", hostPort, "name", name));
        return seat;
    }

    private static String chat(final BridgeHttp seat) throws Exception {
        final StringBuilder text = new StringBuilder();
        for (final JsonElement line : seat.get("/status").getAsJsonArray("chat")) {
            final JsonObject l = line.getAsJsonObject();
            text.append(l.get("from").isJsonNull() ? "" : l.get("from").getAsString() + ": ").append(l.get("text").getAsString()).append('\n');
        }
        return text.toString();
    }

    private HttpRequest.Builder request(final String path, final String token) {
        final HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + host.helper.port() + path));
        return token == null ? b : b.header("Authorization", "Bearer " + token);
    }

    private JsonObject send(final HttpRequest request, final int expected) throws Exception {
        final HttpResponse<String> res = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(res.statusCode(), expected, res.body());
        return JsonParser.parseString(res.body()).getAsJsonObject();
    }

    /** Whether the helper's chat has the line as one the host sent to that player alone. */
    private boolean told(final String token, final String to, final String text) throws Exception {
        for (final JsonElement line : send(request("/helper/chat", token).GET().build(), 200).getAsJsonArray("lines")) {
            final JsonObject l = line.getAsJsonObject();
            if (l.get("from").isJsonNull() && l.has("to") && to.equals(l.get("to").getAsString()) && text.equals(l.get("text").getAsString())) {
                return true;
            }
        }
        return false;
    }

    private JsonObject say(final JsonObject body, final int expected) throws Exception {
        return send(request("/helper/say", host.helper.token()).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), expected);
    }

    @Test(timeOut = 120_000)
    public void theHelpersPortGivesTheChatAndSaysTheAnswer() throws Exception {
        hostPort = RiggedMatch.freePort();
        session = Files.createTempFile("helper-session", ".json");
        host = new MatchHost(hostPort, 2, true);
        host.startDelayMillis = RiggedMatch.START_DELAY_MILLIS;
        host.helper = new Helper(session);
        host.helper.start(host.open());
        loop = new Thread(() -> {
            try {
                host.run();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "MatchHost-Test");
        loop.setDaemon(true);
        loop.start();

        final JsonObject written = JsonParser.parseString(Files.readString(session)).getAsJsonObject();
        assertEquals(written.get("url").getAsString(), "http://127.0.0.1:" + host.helper.port() + "/helper");
        final String token = written.get("token").getAsString();
        assertEquals(token, host.helper.token());
        send(request("/helper/chat", null).GET().build(), 401);
        send(request("/helper/chat", "wrong").GET().build(), 401);
        send(request("/helper/chat", token).header("Origin", "http://example.com").GET().build(), 403);
        send(request("/helper/seat", token).GET().build(), 404);

        final BridgeHttp ada = sit("Ada");
        final BridgeHttp ben = sit("Ben");
        AgentGameTest.waitFor("each player is told of the helper", 10_000, () -> chat(ada).contains(Helper.NOTICE) && chat(ben).contains(Helper.NOTICE));
        // The last line the host sends a player who joins is the one about its Forge build.
        final String build = MatchHost.FORGE_BUILD + Versions.forge() + ". Every player needs the same build.";
        AgentGameTest.waitFor("the helper has the lines the host sent each player", 10_000, () -> told(token, "Ada", build) && told(token, "Ben", build));
        assertTrue(told(token, "Ben", Helper.NOTICE));
        final JsonArray slots = send(request("/helper/lobby", token).GET().build(), 200).getAsJsonArray("slots");
        assertEquals(slots.size(), 2);
        assertEquals(slots.get(0).getAsJsonObject().get("name").getAsString(), "Ada");
        assertFalse(slots.get(0).getAsJsonObject().get("ready").getAsBoolean());

        // A request that waits is answered by the next line.
        final long last = send(request("/helper/chat", token).GET().build(), 200).get("last").getAsLong();
        final CompletableFuture<HttpResponse<String>> waiting = http.sendAsync(request("/helper/chat?after=" + last, token).GET().build(), HttpResponse.BodyHandlers.ofString());
        ada.post("/chat", BridgeHttp.body("text", "help I was sent back to the lobby"));
        final JsonObject heard = JsonParser.parseString(waiting.get(10, TimeUnit.SECONDS).body()).getAsJsonObject();
        final JsonObject line = heard.getAsJsonArray("lines").get(0).getAsJsonObject();
        assertEquals(line.get("from").getAsString(), "Ada");
        assertEquals(line.get("text").getAsString(), "help I was sent back to the lobby");
        assertEquals(line.get("n").getAsLong(), last + 1);

        say(BridgeHttp.body("text", "Your deck has 38 cards. Add two lands.", "to", "Ada"), 200);
        AgentGameTest.waitFor("the player asked is answered", 10_000, () -> chat(ada).contains(Helper.NAME + ": Your deck has 38 cards. Add two lands."));
        say(BridgeHttp.body("text", "The host is fine."), 200);
        AgentGameTest.waitFor("both players hear a line for all", 10_000, () -> chat(ada).contains("The host is fine.") && chat(ben).contains("The host is fine."));
        assertFalse(chat(ben).contains("38 cards"), "a line for one player is not sent to the other");
        final JsonArray kept = send(request("/helper/chat?after=" + (last + 1), token).GET().build(), 200).getAsJsonArray("lines");
        assertEquals(kept.get(0).getAsJsonObject().get("to").getAsString(), "Ada");
        assertEquals(kept.get(1).getAsJsonObject().get("from").getAsString(), Helper.NAME);
        assertNull(kept.get(1).getAsJsonObject().get("to"));

        assertTrue(say(BridgeHttp.body("text", "Hello", "to", "Cy"), 404).get("error").getAsString().startsWith("No player named Cy"));
        say(BridgeHttp.body("text", " "), 400);
        say(BridgeHttp.body("to", "Ada"), 400);

        host.close();
        assertFalse(Files.exists(session), "the host deletes the session file when it stops");
    }
}
