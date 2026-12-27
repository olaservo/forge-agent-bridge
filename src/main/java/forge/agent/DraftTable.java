package forge.agent;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonSerializer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import forge.item.PaperCard;

/**
 * The web page a {@link TableDraft} is drafted on, served by {@link MatchHost} to the network the players join
 * from. Each lobby slot has a code, which the host sends to that slot's player in chat as part of the page's
 * address, after the {@code #}, so a browser does not send it with a request for the page or a picture.
 *
 * <p>{@code GET /} is the page. {@code GET /state} is what the code's seat sees, and with {@code ?after=<rev>} it
 * waits for a change. {@code POST /act} takes {@code {"action", "at"}}, with {@code cards} and {@code give} for a
 * move that names cards. The last two need the code in an {@code Authorization: Bearer} header. Sent without one,
 * they are for the slot whose player joined the lobby from the address that asks, when one slot alone did: a
 * phone's browser then needs only the address, and no code typed from the chat.
 *
 * <p>A code is short enough to type on a phone, so it can be guessed. An address that has sent ten wrong codes
 * is answered 429 for a minute, whatever code it sends.
 */
final class DraftTable {

    private static final String PAGE = "table.html";
    /** No letter or digit that reads as another one, since a code may be typed from another machine's screen. */
    private static final String CODE_LETTERS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int CODE_LENGTH = 4;
    /** How many wrong codes an address may send before its codes are refused for a time. */
    private static final int WRONG_CODES = 10;
    /** What {@link #admit} answers for an address that has to wait. No slot has this number. */
    private static final Integer WAIT = -1;
    private static final long WAIT_MILLIS = 25_000;
    private static final int MAX_BODY = 4096;

    private final TableDraft draft;
    private final TableDraft.Format format;
    private final String cube;
    private final HttpServer http;
    private final byte[] page;
    private final SecureRandom random = new SecureRandom();
    private final Gson gson = new GsonBuilder().serializeNulls().disableHtmlEscaping()
            .registerTypeHierarchyAdapter(PaperCard.class, (JsonSerializer<PaperCard>) (card, type, context) -> context.serialize(Snapshots.describe(card)))
            .create();
    /** How long the codes of an address that sent too many wrong ones are refused. The tests set a shorter time. */
    long refusedMillis = 60_000;
    /** Each slot's code. Guarded by this, as are the fields below and the draft. */
    private final Map<Integer, String> codes = new HashMap<>();
    /** The address each slot's player joined the lobby from. */
    private final Map<Integer, InetAddress> joinedFrom = new HashMap<>();
    /** The wrong codes each address has sent since its last right one. */
    private final Map<InetAddress, Integer> wrongCodes = new HashMap<>();
    /** When an address that sent too many may send a code again, as a System.nanoTime. */
    private final Map<InetAddress, Long> refusedUntil = new HashMap<>();
    private final String rules;
    /** The seat each slot drafts in and the two names by seat, once the draft has started. */
    private Map<Integer, Integer> seats;
    private List<String> names;
    /** The web page and Forge use separate connections. Only a player's own page gets that slot's status. */
    enum LobbyStatus { CONNECTED, AWAY, SENT, MISSED }
    private final Map<Integer, LobbyStatus> lobbyStatus = new HashMap<>();
    private int lobbyPort;
    private long revision = 1;
    private boolean stopped;

    private DraftTable(final TableDraft.Format format, final TableDraft draft, final String cube, final String rules, final HttpServer http, final byte[] page) {
        this.rules = rules;
        this.format = format;
        this.draft = draft;
        this.cube = cube;
        this.http = http;
        this.page = page;
    }

    /** Serves the page on the port, or on a free one when the port is taken. Nobody can draft before {@link #start}. */
    static DraftTable open(final TableDraft.Format format, final TableDraft draft, final String cube, final String rules, final int port) throws IOException {
        final byte[] page;
        try (InputStream in = DraftTable.class.getResourceAsStream(PAGE)) {
            if (in == null) {
                throw new IOException("the bridge jar has no " + PAGE);
            }
            page = in.readAllBytes();
        }
        HttpServer http;
        try {
            http = HttpServer.create(new InetSocketAddress(port), 0);
        } catch (final BindException e) {
            http = HttpServer.create(new InetSocketAddress(0), 0);
        }
        final DraftTable table = new DraftTable(format, draft, cube, rules, http, page);
        http.setExecutor(Executors.newCachedThreadPool(r -> {
            final Thread t = new Thread(r, "DraftTable-HTTP");
            t.setDaemon(true);
            return t;
        }));
        http.createContext("/", table::handle);
        http.start();
        return table;
    }

    int port() {
        return http.getAddress().getPort();
    }

    /**
     * The page's address for the player in a slot. Before the draft each call makes a new code, so that a player
     * who left the slot does not hold the next one's. No two slots have the same code. The address is the one of
     * this machine that the player's connection reaches.
     */
    synchronized String linkFor(final int slot, final SocketAddress player) {
        if (player instanceof InetSocketAddress remote && remote.getAddress() != null) {
            joinedFrom.put(slot, remote.getAddress());
        } else {
            joinedFrom.remove(slot);
        }
        if (seats == null || !codes.containsKey(slot)) {
            String code;
            do {
                final StringBuilder letters = new StringBuilder();
                for (int i = 0; i < CODE_LENGTH; i++) {
                    letters.append(CODE_LETTERS.charAt(random.nextInt(CODE_LETTERS.length())));
                }
                code = letters.toString();
                // Not another slot's, and not the one this slot had.
            } while (codes.containsValue(code));
            codes.put(slot, code);
            // A request that waits with the old code is answered that it has none.
            notifyAll();
        }
        return "http://" + addressFor(player) + ":" + port() + "/#" + codes.get(slot);
    }

    /** This machine's address on the way to the player. Connecting a datagram socket picks the route and sends nothing. */
    static String addressFor(final SocketAddress player) {
        if (player instanceof InetSocketAddress remote && remote.getAddress() != null) {
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.connect(remote);
                final InetAddress local = socket.getLocalAddress();
                if (!local.isAnyLocalAddress()) {
                    final String text = local.getHostAddress().replaceFirst("%.*", "");
                    return text.contains(":") ? "[" + text + "]" : text;
                }
            } catch (final IOException | RuntimeException e) {
                System.err.println("[match-host] no address found for the draft page: " + e);
            }
        }
        return "127.0.0.1";
    }

    /** @param seatOfSlot the seat, 0 or 1, of each of the two slots */
    synchronized void start(final Map<Integer, Integer> seatOfSlot, final List<String> namesBySeat) {
        seats = Map.copyOf(seatOfSlot);
        names = List.copyOf(namesBySeat);
        changed();
    }

    /** A connection change wakes long polls without changing the token for a pending move. */
    synchronized void lobbyStatus(final int slot, final int port, final LobbyStatus status) {
        lobbyPort = port;
        if (lobbyStatus.put(slot, status) != status) {
            changed();
        }
    }

    synchronized boolean over() {
        return draft.over();
    }

    synchronized List<PaperCard> pool(final int seat) {
        return draft.pool(seat);
    }

    void stop() {
        synchronized (this) {
            stopped = true;
            notifyAll();
        }
        http.stop(0);
    }

    /** Called holding the lock. */
    private void changed() {
        revision++;
        notifyAll();
    }

    private void handle(final HttpExchange ex) throws IOException {
        try {
            final String path = ex.getRequestURI().getPath();
            final String method = ex.getRequestMethod();
            if ("/".equals(path) && "GET".equals(method)) {
                // Pictures come from Scryfall. The page loads nothing else from another site.
                ex.getResponseHeaders().add("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
                        + "img-src https://*.scryfall.io; connect-src 'self' https://api.scryfall.com; base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
                ex.getResponseHeaders().add("Referrer-Policy", "no-referrer");
                write(ex, 200, "text/html; charset=utf-8", page);
                return;
            }
            final boolean state = "/state".equals(path) && "GET".equals(method);
            if (!state && !("/act".equals(path) && "POST".equals(method))) {
                json(ex, 404, Map.of("error", "GET /, GET /state and POST /act are the routes"));
                return;
            }
            final Integer slot = admit(ex);
            if (WAIT.equals(slot)) {
                json(ex, 429, Map.of("error", "Too many wrong codes from this device. Wait a minute, then try again."));
            } else if (slot == null) {
                refuse(ex);
            } else if (state) {
                final Map<String, Object> seen = state(ex, slot);
                if (seen == null) {
                    refuse(ex);
                } else {
                    json(ex, 200, seen);
                }
            } else {
                act(ex, slot);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final RuntimeException e) {
            e.printStackTrace();
            json(ex, 500, Map.of("error", e.toString()));
        } finally {
            // Not before the answer to an exception.
            ex.close();
        }
    }

    private void refuse(final HttpExchange ex) throws IOException {
        final String problem = ex.getRequestHeaders().getFirst("Authorization") == null
                ? "The host cannot tell which seat this device has." : "No seat has this code.";
        json(ex, 401, Map.of("error", problem + " The host sends each player theirs in the Forge lobby's chat."));
    }

    /**
     * The slot a new request is for, null when it has none, or {@link #WAIT}. A wrong code is counted against the
     * address it comes from. A right one does not clear the count, or a seated player could guess at the other seat's
     * code without end. A request with no code is not counted.
     */
    private synchronized Integer admit(final HttpExchange ex) {
        if (ex.getRequestHeaders().getFirst("Authorization") == null) {
            return slotOf(ex);
        }
        final InetAddress asks = ex.getRemoteAddress().getAddress();
        final Long until = refusedUntil.get(asks);
        if (until != null && until - System.nanoTime() > 0) {
            return WAIT;
        }
        refusedUntil.remove(asks);
        final Integer slot = slotOf(ex);
        if (slot == null && wrongCodes.merge(asks, 1, Integer::sum) >= WRONG_CODES) {
            wrongCodes.remove(asks);
            refusedUntil.put(asks, System.nanoTime() + refusedMillis * 1_000_000);
        }
        return slot;
    }

    private synchronized Integer slotOf(final HttpExchange ex) {
        final String given = ex.getRequestHeaders().getFirst("Authorization");
        if (given == null) {
            // No code: the slot of the player who joined from this address, unless two slots did.
            final InetAddress asks = ex.getRemoteAddress().getAddress();
            Integer found = null;
            for (final Map.Entry<Integer, InetAddress> e : joinedFrom.entrySet()) {
                if (e.getValue().equals(asks)) {
                    if (found != null) {
                        return null;
                    }
                    found = e.getKey();
                }
            }
            return found;
        }
        for (final Map.Entry<Integer, String> e : codes.entrySet()) {
            if (given != null && MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), ("Bearer " + e.getValue()).getBytes(StandardCharsets.UTF_8))) {
                return e.getKey();
            }
        }
        return null;
    }

    /** Null when the slot had a new code made while the request waited. */
    private synchronized Map<String, Object> state(final HttpExchange ex, final Integer slot) throws InterruptedException {
        final String query = ex.getRequestURI().getQuery();
        if (query != null && query.matches("after=\\d{1,18}")) {
            final long after = Long.parseLong(query.substring("after=".length()));
            final long until = System.nanoTime() + WAIT_MILLIS * 1_000_000;
            for (long left = WAIT_MILLIS; revision == after && !stopped && left > 0 && slot.equals(slotOf(ex)); left = (until - System.nanoTime()) / 1_000_000) {
                wait(left);
            }
        }
        return slot.equals(slotOf(ex)) ? view(slot) : null;
    }

    /**
     * The slot's page state for its copilot: the cards the page shows that seat, without its move token. Null
     * before the draft starts, once it is over or stopped, or when the slot does not draft under {@code name} or
     * both seats have that name.
     */
    synchronized JsonObject forCopilot(final int slot, final String name) {
        final Integer seat = seats == null ? null : seats.get(slot);
        if (stopped || seat == null || draft.over() || !name.equals(names.get(seat)) || name.equals(names.get(1 - seat))) {
            return null;
        }
        final Map<String, Object> state = view(slot);
        state.remove("at");
        return gson.toJsonTree(state).getAsJsonObject();
    }

    /** The slot's drafted cards, or null when the slot does not draft at this table. */
    synchronized List<PaperCard> poolOf(final int slot) {
        final Integer seat = seats == null ? null : seats.get(slot);
        return seat == null ? null : draft.pool(seat);
    }

    /** Called holding the lock. */
    private Map<String, Object> view(final int slot) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("revision", revision);
        m.put("format", format.title);
        m.put("variant", format.option());
        m.put("cube", cube);
        m.put("rules", rules);
        final Integer seat = seats == null ? null : seats.get(slot);
        m.put("started", seat != null);
        if (seat != null) {
            m.put("over", draft.over());
            if (lobbyStatus.containsKey(slot)) {
                m.put("lobbyStatus", lobbyStatus.get(slot).name());
                m.put("lobbyPort", lobbyPort);
            }
            m.put("you", names.get(seat));
            m.put("opponent", names.get(1 - seat));
            m.put("at", draft.at(seat));
            m.put("yourTurn", draft.at(seat) != null);
            m.putAll(draft.view(seat));
        }
        return m;
    }

    private void act(final HttpExchange ex, final Integer slot) throws IOException {
        final String body = new String(ex.getRequestBody().readNBytes(MAX_BODY), StandardCharsets.UTF_8);
        TableDraft.Move move = null;
        String at = null;
        try {
            final JsonObject given = gson.fromJson(body, JsonObject.class);
            if (given != null && given.has("action") && given.has("at")) {
                at = given.get("at").getAsString();
                move = new TableDraft.Move(given.get("action").getAsString(), names(given, "cards"), names(given, "give"));
            }
        } catch (final JsonParseException | IllegalStateException | UnsupportedOperationException | ClassCastException e) {
            move = null;
        }
        if (move == null) {
            json(ex, 400, Map.of("error", "send {\"action\", \"at\"}, with the at of the state the move was chosen from"));
            return;
        }
        int status = 200;
        Map<String, Object> answer = null;
        synchronized (this) {
            // The slot can have had a new code made while the body was on its way.
            final boolean held = slot.equals(slotOf(ex));
            final Integer seat = seats == null ? null : seats.get(slot);
            String problem = null;
            if (!held) {
                status = 401;
            } else if (seat == null) {
                problem = "The draft has not started.";
            } else if (draft.at(seat) == null) {
                problem = draft.over() ? "The draft is over." : "It is not your turn.";
            } else if (!at.equals(draft.at(seat))) {
                problem = "The draft has moved on.";
            }
            if (problem != null) {
                status = 409;
            } else if (held) {
                try {
                    draft.act(seat, move);
                    changed();
                } catch (final IllegalArgumentException e) {
                    problem = e.getMessage();
                    status = 400;
                }
            }
            if (held) {
                answer = view(slot);
                if (problem != null) {
                    answer.put("error", problem);
                }
            }
        }
        if (answer == null) {
            refuse(ex);
        } else {
            json(ex, status, answer);
        }
    }

    /** A list of card names, one entry per copy. Empty when the key is absent. */
    private static List<String> names(final JsonObject given, final String key) {
        final List<String> names = new ArrayList<>();
        if (given.has(key)) {
            given.getAsJsonArray(key).forEach(e -> names.add(e.getAsString()));
        }
        return names;
    }

    private void json(final HttpExchange ex, final int code, final Object payload) throws IOException {
        write(ex, code, "application/json; charset=utf-8", gson.toJson(payload).getBytes(StandardCharsets.UTF_8));
    }

    private static void write(final HttpExchange ex, final int code, final String type, final byte[] bytes) throws IOException {
        ex.getResponseHeaders().add("Content-Type", type);
        ex.getResponseHeaders().add("Cache-Control", "no-store");
        ex.getResponseHeaders().add("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
