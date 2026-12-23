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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import forge.gamemodes.match.LobbySlot;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.event.MessageEvent;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.RemoteClient;
import forge.gamemodes.net.server.ServerGameLobby;

/**
 * A read-only watch on one seat of a {@link MatchHost}, for an agent that advises the player in it.
 * The seat is named by its lobby name, and the watched player is the first one seated under it. Before each game the host's GUI object for that seat is replaced
 * with a {@link CopilotGui}, and {@code GET /copilot} on a loopback port returns what it holds. There is
 * no route that acts for the seat. A request needs the token in an {@code Authorization: Bearer} header.
 * The token comes from the environment variable {@value #TOKEN_ENV}. Without one the host makes a random
 * token and prints it nowhere, so nothing can read the port.
 * With {@code --copilot-session <file>} the host writes the port's address, the token and the seat there, for
 * an advising client the host does not start, and deletes the file when it stops.
 * Each player in the lobby is told in chat that the seat is watched.
 */
final class Copilot {

    private static final Set<String> LOCAL_HOSTS = Set.of("127.0.0.1", "localhost", "[::1]");
    static final String TOKEN_ENV = "FORGE_COPILOT_TOKEN";
    private static final long POLL_MILLIS = 250;

    private final String seat;
    private final int requestedPort;
    private final String tokenText;
    private final byte[] token;
    private final Path session;
    private final Gson gson = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    /** Forge's server, from {@link #start}: the options are read before Forge is loaded. */
    private FServerManager server;
    private ServerGameLobby lobby;
    private HttpServer http;
    private volatile CopilotGui gui;
    /** The event's draft at a web page, once it has started, or null. */
    private volatile DraftTable table;
    private RemoteClient watchedClient;
    /** Why no seat is watched in the game that started last, or null. */
    private volatile String reason;
    private volatile boolean stopped;

    Copilot(final String seat, final int port, final String token) {
        this(seat, port, token, null);
    }

    Copilot(final String seat, final int port, final String token, final Path session) {
        this.seat = seat;
        this.requestedPort = port;
        this.tokenText = token == null || token.isBlank() ? randomToken() : token;
        this.token = ("Bearer " + tokenText).getBytes(StandardCharsets.UTF_8);
        this.session = session;
    }

    private static String randomToken() {
        final byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * The copilot that {@code --copilot <seat name>}, {@code --copilot-port <n>} and {@code --copilot-session <file>}
     * ask for, or null without the first. A port that is not a port number and a path that cannot be one are an
     * IllegalArgumentException.
     */
    static Copilot fromArgs(final String[] args) {
        String seat = null;
        int port = 0;
        Path session = null;
        for (int i = 0; i + 1 < args.length; i++) {
            if ("--copilot".equals(args[i])) {
                seat = args[++i];
            } else if ("--copilot-port".equals(args[i])) {
                try {
                    port = Integer.parseInt(args[++i]);
                } catch (final NumberFormatException e) {
                    port = -1;
                }
                if (port < 0 || port > 65_535) {
                    throw new IllegalArgumentException("--copilot-port takes a port number, 0 for any free one, got " + args[i]);
                }
            } else if ("--copilot-session".equals(args[i])) {
                try {
                    session = Path.of(args[++i]).toAbsolutePath();
                } catch (final InvalidPathException e) {
                    throw new IllegalArgumentException("--copilot-session takes a file path: " + e.getMessage());
                }
            }
        }
        return seat == null ? null : new Copilot(seat, port, System.getenv(TOKEN_ENV), session);
    }

    /** Opens the loopback port and starts watching the lobby for the seat. */
    void start(final ServerGameLobby hostLobby) throws IOException {
        lobby = hostLobby;
        server = FServerManager.getInstance();
        try {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", requestedPort), 0);
        } catch (final IOException e) {
            throw new IOException("--copilot-port " + requestedPort + ": " + e.getMessage(), e);
        }
        http.setExecutor(Executors.newCachedThreadPool(r -> {
            final Thread t = new Thread(r, "Copilot-HTTP");
            t.setDaemon(true);
            return t;
        }));
        http.createContext("/", this::handle);
        http.start();
        if (session != null) {
            writeSession();
        }
        final Thread t = new Thread(this::announce, "Copilot-Lobby");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        if (http != null) {
            http.stop(0);
        }
        // A copilot whose port did not open wrote no file.
        if (session != null && http != null) {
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

    /** Called once the port is open: {@code {"url", "token", "seat"}}. */
    private String sessionText() {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", "http://127.0.0.1:" + port() + "/copilot");
        m.put("token", tokenText);
        m.put("seat", seat);
        return gson.toJson(m);
    }

    /** Written beside the file and moved over it, so a reader never sees half a file. Readable by this user only on POSIX. */
    private void writeSession() throws IOException {
        Files.createDirectories(session.getParent());
        final Path temp = Files.createTempFile(session.getParent(), ".copilot", ".tmp");
        try {
            if (Files.getFileStore(temp).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            }
            Files.writeString(temp, sessionText());
            Files.move(temp, session, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
        System.err.println("[copilot] session file " + session);
    }

    /** The event's draft at a web page, from when it starts. */
    void watchTable(final DraftTable draft) {
        table = draft;
    }

    int port() {
        return http.getAddress().getPort();
    }

    /** What the host's ready line says about the copilot. */
    String readyLine() {
        return " copilotPort=" + port() + " copilot=" + seat;
    }

    /**
     * Puts the copilot's GUI on the watched client's slot. The host clears a slot's GUI after each match, so this
     * runs before each game. With two seats under the watched name it watches neither, since the name no longer
     * says whose cards the agent would see.
     */
    void install() {
        gui = null;
        final List<RemoteClient> named = named();
        final RemoteClient client = watched();
        if (named.size() > 1) {
            reason = named.size() + " seats are named " + seat + ", so the copilot watches neither in this game.";
            server.broadcast(new MessageEvent(reason + " One of them has to take another name."));
        } else if (client == null) {
            reason = "No seat named " + seat + " is in this game.";
        } else {
            reason = null;
            gui = new CopilotGui(client);
            System.err.println("[copilot] watching " + seat + " in slot " + client.getIndex());
            return;
        }
        System.err.println("[copilot] " + reason);
    }

    /** The clients seated under the watched name, in slot order. */
    private List<RemoteClient> named() {
        final List<RemoteClient> out = new ArrayList<>();
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            final LobbySlot s = lobby.getSlot(i);
            final RemoteClient client = s.getType() == LobbySlotType.REMOTE && seat.equals(s.getName()) ? server.findClientByIndex(i) : null;
            if (client != null) {
                out.add(client);
            }
        }
        return out;
    }

    /**
     * The client the copilot watches: the first one seated under the watched name. It stays that client while it
     * keeps its seat, whatever another seat is named later.
     */
    private synchronized RemoteClient watched() {
        final RemoteClient kept = watchedClient;
        if (kept != null && kept.hasValidSlot() && server.findClientByIndex(kept.getIndex()) == kept) {
            return kept;
        }
        final List<RemoteClient> named = named();
        watchedClient = named.isEmpty() ? null : named.get(0);
        return watchedClient;
    }

    /** Tells each player in the lobby once, in chat, that the seat has a copilot. A player who joins later is told then. */
    private void announce() {
        final Set<RemoteClient> told = Collections.newSetFromMap(new IdentityHashMap<>());
        while (!stopped) {
            try {
                final boolean seated = watched() != null;
                final Set<RemoteClient> present = Collections.newSetFromMap(new IdentityHashMap<>());
                for (int i = 0; seated && i < lobby.getNumberOfSlots(); i++) {
                    final RemoteClient client = lobby.getSlot(i).getType() == LobbySlotType.REMOTE ? server.findClientByIndex(i) : null;
                    if (client != null) {
                        present.add(client);
                        if (told.add(client)) {
                            server.sendToSlot(i, new MessageEvent(seat + " has a copilot: an AI assistant that sees " + seat + "'s packs, picks, deck, hand and prompts and can advise " + seat + "."));
                        }
                    }
                }
                // A seat that left and comes back is told again.
                told.retainAll(present);
            } catch (final RuntimeException e) {
                System.err.println("[copilot] " + e);
            }
            // Also after a failure, which can come at every look.
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (final InterruptedException e) {
                return;
            }
        }
    }

    /**
     * What the watched seat is shown. {@code stage} says where it is: {@code draft} in a draft Forge runs,
     * {@code table} in a draft at a web page, {@code deck} between the draft and the match, {@code match} in a game.
     * With none of those, only the seat's name.
     */
    Map<String, Object> view() {
        final Map<String, Object> m = new LinkedHashMap<>();
        final CopilotGui g = gui;
        // install() also runs before an event's pools go out, and a GUI on the slot then is not yet a game.
        final boolean watching = g != null && g.getClient().getGui() == g && lobby.getHostedMatch() != null;
        m.put("seat", seat);
        m.put("watching", watching);
        if (watching) {
            m.put("stage", "match");
            m.putAll(g.snapshot());
            return m;
        }
        final Map<String, Object> event = event();
        if (event != null) {
            m.putAll(event);
        }
        if (reason != null && lobby.getHostedMatch() != null) {
            m.put("reason", reason);
        }
        return m;
    }

    /** The watched seat's draft or deck, or null outside an event and while two seats have the watched name. */
    private Map<String, Object> event() {
        final RemoteClient client = named().size() == 1 ? watched() : null;
        if (client == null) {
            return null;
        }
        final int slot = client.getIndex();
        final DraftTable t = table;
        final JsonObject seen = t == null ? null : t.forCopilot(slot, seat);
        if (seen != null) {
            final Map<String, Object> m = new LinkedHashMap<>();
            m.put("stage", "table");
            m.put("table", seen);
            return m;
        }
        return CopilotEvent.view(lobby, slot, t == null ? null : t.poolOf(slot));
    }

    private void handle(final HttpExchange ex) throws IOException {
        try {
            final String host = ex.getRequestHeaders().getFirst("Host");
            final String name = host == null ? "" : host.replaceFirst(":\\d+$", "").toLowerCase();
            if (ex.getRequestHeaders().getFirst("Origin") != null || !LOCAL_HOSTS.contains(name)) {
                write(ex, 403, Map.of("error", "local programs only"));
            } else if (!authorised(ex)) {
                write(ex, 401, Map.of("error", "the Authorization header must carry the copilot token"));
            } else if (!"GET".equals(ex.getRequestMethod())) {
                write(ex, 405, Map.of("error", "the copilot port is read-only"));
            } else if ("/copilot".equals(ex.getRequestURI().getPath())) {
                write(ex, 200, view());
            } else {
                write(ex, 404, Map.of("error", "GET /copilot is the only route"));
            }
        } catch (final Exception e) {
            e.printStackTrace();
            write(ex, 500, Map.of("error", e.toString()));
        }
    }

    private boolean authorised(final HttpExchange ex) {
        final String given = ex.getRequestHeaders().getFirst("Authorization");
        return given != null && MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), token);
    }

    private void write(final HttpExchange ex, final int code, final Object payload) throws IOException {
        final byte[] bytes = gson.toJson(payload).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
