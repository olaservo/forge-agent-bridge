package forge.agent;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import forge.gamemodes.match.LobbySlot;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.event.MessageEvent;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.ServerGameLobby;

/**
 * A port for an agent that helps the players of a {@link MatchHost} through its chat. It reads the chat and
 * speaks in it, and has no route that acts for a seat or shows a seat's cards.
 *
 * <p>{@code GET /helper/chat} returns the chat lines the host has seen or sent, each with a number. With
 * {@code ?after=<n>} it returns the later ones and waits for one when there is none. {@code POST /helper/say}
 * takes {@code {"text"}} and says it to every player, or with {@code "to": <lobby name>} to that player alone.
 * {@code GET /helper/lobby} is who sits in which slot. The port is on 127.0.0.1 and a request needs the token in
 * an {@code Authorization: Bearer} header. {@code --helper-session <file>} turns the helper on and names the file
 * the host writes {@code {"url", "token"}} to, and deletes when it stops. Each player who joins is told in chat
 * that a helper reads it.
 */
final class Helper {

    /** The name the helper's lines carry in chat. */
    static final String NAME = "Helper";
    static final String NOTICE = "A helper reads this chat. Start a line with \"help\" to ask it about a problem.";
    private static final String HOST_MARK = " (Host)";
    private static final Set<String> LOCAL_HOSTS = Set.of("127.0.0.1", "localhost", "[::1]");
    private static final int KEPT = 500;
    private static final int MAX_TEXT = 500;
    private static final int MAX_BODY = 4096;
    private static final long WAIT_MILLIS = 25_000;

    private final Path session;
    private final String tokenText;
    private final byte[] token;
    private final Gson gson = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    /** The last lines of chat, oldest first. Guarded by this, as is the count. */
    private final Deque<Map<String, Object>> lines = new ArrayDeque<>();
    private long count;
    private FServerManager server;
    private ServerGameLobby lobby;
    private HttpServer http;
    private boolean stopped;

    Helper(final Path session) {
        this.session = session;
        final byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        this.tokenText = HexFormat.of().formatHex(bytes);
        this.token = ("Bearer " + tokenText).getBytes(StandardCharsets.UTF_8);
    }

    /** The helper that {@code --helper-session <file>} asks for, or null without it. */
    static Helper from(final HostOptions.Given given) {
        if (!given.has("--helper-session")) {
            return null;
        }
        try {
            return new Helper(Path.of(given.text("--helper-session")).toAbsolutePath());
        } catch (final InvalidPathException e) {
            throw new IllegalArgumentException("--helper-session takes a file path: " + e.getMessage());
        }
    }

    /** Opens the port and writes the session file. */
    void start(final ServerGameLobby hostLobby) throws IOException {
        lobby = hostLobby;
        server = FServerManager.getInstance();
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.setExecutor(Executors.newCachedThreadPool(r -> {
            final Thread t = new Thread(r, "Helper-HTTP");
            t.setDaemon(true);
            return t;
        }));
        http.createContext("/", this::handle);
        http.start();
        if (session != null) {
            writeSession();
        }
    }

    void stop() {
        synchronized (this) {
            if (stopped) {
                return;
            }
            stopped = true;
            notifyAll();
        }
        if (http == null) {
            return;
        }
        http.stop(0);
        if (session != null) {
            try {
                // Another host may have written the file since.
                if (Files.readString(session).equals(sessionText())) {
                    Files.delete(session);
                }
            } catch (final IOException e) {
                // Gone already.
            }
        }
    }

    int port() {
        return http.getAddress().getPort();
    }

    String token() {
        return tokenText;
    }

    /** What the host's ready line says about the helper. */
    String readyLine() {
        return " helperPort=" + port();
    }

    /** A chat line every player was sent: a player's own, the helper's, or one of the host's with no source. */
    void heard(final String source, final String text) {
        // Forge marks the first slot's player as the host in chat. On this host that player is one like any other.
        keep(source != null && source.endsWith(HOST_MARK) ? source.substring(0, source.length() - HOST_MARK.length()) : source, null, text);
    }

    /** A chat line the host sent to one player. */
    void told(final String to, final String text) {
        keep(null, to, text);
    }

    private synchronized void keep(final String from, final String to, final String text) {
        final Map<String, Object> line = new LinkedHashMap<>();
        line.put("n", ++count);
        line.put("at", Instant.now().toString());
        line.put("from", from);
        if (to != null) {
            line.put("to", to);
        }
        line.put("text", text);
        lines.addLast(line);
        if (lines.size() > KEPT) {
            lines.removeFirst();
        }
        notifyAll();
    }

    private String sessionText() {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", "http://127.0.0.1:" + port() + "/helper");
        m.put("token", tokenText);
        return gson.toJson(m);
    }

    /** Written beside the file and moved over it, so a reader never sees half a file. Readable by this user only on POSIX. */
    private void writeSession() throws IOException {
        Files.createDirectories(session.getParent());
        final Path temp = Files.createTempFile(session.getParent(), ".helper", ".tmp");
        try {
            if (Files.getFileStore(temp).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            }
            Files.writeString(temp, sessionText());
            Files.move(temp, session, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
        System.err.println("[helper] session file " + session);
    }

    private void handle(final HttpExchange ex) throws IOException {
        try {
            final String host = ex.getRequestHeaders().getFirst("Host");
            final String name = host == null ? "" : host.replaceFirst(":\\d+$", "").toLowerCase();
            final String given = ex.getRequestHeaders().getFirst("Authorization");
            final String path = ex.getRequestURI().getPath();
            final String method = ex.getRequestMethod();
            if (ex.getRequestHeaders().getFirst("Origin") != null || !LOCAL_HOSTS.contains(name)) {
                write(ex, 403, Map.of("error", "local programs only"));
            } else if (given == null || !MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), token)) {
                write(ex, 401, Map.of("error", "the Authorization header must carry the helper token"));
            } else if ("/helper/chat".equals(path) && "GET".equals(method)) {
                write(ex, 200, chat(ex.getRequestURI().getQuery()));
            } else if ("/helper/lobby".equals(path) && "GET".equals(method)) {
                write(ex, 200, lobbyView());
            } else if ("/helper/say".equals(path) && "POST".equals(method)) {
                say(ex);
            } else {
                write(ex, 404, Map.of("error", "GET /helper/chat, GET /helper/lobby and POST /helper/say are the routes"));
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final Exception e) {
            e.printStackTrace();
            write(ex, 500, Map.of("error", e.toString()));
        }
    }

    private synchronized Map<String, Object> chat(final String query) throws InterruptedException {
        long after = 0;
        if (query != null && query.matches("after=\\d{1,18}")) {
            after = Long.parseLong(query.substring("after=".length()));
            final long until = System.nanoTime() + WAIT_MILLIS * 1_000_000;
            for (long left = WAIT_MILLIS; count <= after && !stopped && left > 0; left = (until - System.nanoTime()) / 1_000_000) {
                wait(left);
            }
        }
        final List<Map<String, Object>> later = new ArrayList<>();
        for (final Map<String, Object> line : lines) {
            if ((Long) line.get("n") > after) {
                later.add(line);
            }
        }
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("last", count);
        m.put("lines", later);
        return m;
    }

    private Map<String, Object> lobbyView() {
        final List<Map<String, Object>> slots = new ArrayList<>();
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            final LobbySlot slot = lobby.getSlot(i);
            final Map<String, Object> s = new LinkedHashMap<>();
            s.put("slot", i);
            s.put("type", slot.getType().name());
            s.put("name", slot.getType() == LobbySlotType.OPEN ? null : slot.getName());
            s.put("ready", slot.isReady());
            slots.add(s);
        }
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("forge", Versions.forge());
        m.put("bridge", Versions.bridge());
        m.put("slots", slots);
        return m;
    }

    private void say(final HttpExchange ex) throws IOException {
        String text = null;
        String to = null;
        try {
            final JsonObject given = gson.fromJson(new String(ex.getRequestBody().readNBytes(MAX_BODY), StandardCharsets.UTF_8), JsonObject.class);
            if (given != null && given.has("text")) {
                text = given.get("text").getAsString().strip();
                to = given.has("to") && !given.get("to").isJsonNull() ? given.get("to").getAsString() : null;
            }
        } catch (final JsonParseException | IllegalStateException | UnsupportedOperationException | ClassCastException e) {
            text = null;
        }
        if (text == null || text.isEmpty() || text.length() > MAX_TEXT || text.contains("\n")) {
            write(ex, 400, Map.of("error", "send {\"text\"}, one line of at most " + MAX_TEXT + " characters, and \"to\" with a lobby name for one player"));
            return;
        }
        if (to == null) {
            // Forge gives a line for everyone to the host's listener, which keeps it.
            server.broadcast(new MessageEvent(NAME, text));
        } else {
            int slot = -1;
            for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
                if (lobby.getSlot(i).getType() == LobbySlotType.REMOTE && to.equals(lobby.getSlot(i).getName())) {
                    slot = slot == -1 ? i : -2;
                }
            }
            if (slot < 0) {
                write(ex, 404, Map.of("error", slot == -1 ? "No player named " + to + " is in the lobby." : "Two players are named " + to + ". Say it to everyone."));
                return;
            }
            server.sendToSlot(slot, new MessageEvent(NAME, text));
            keep(NAME, to, text);
        }
        write(ex, 200, Map.of("said", text));
    }

    private void write(final HttpExchange ex, final int code, final Object payload) throws IOException {
        final byte[] bytes = gson.toJson(payload).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
