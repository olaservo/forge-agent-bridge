package forge.agent;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * This seat's side of a {@link DraftTable}: follows what the seat sees and makes its moves, with the code the host
 * sent the seat in chat. A seat drafts here as a player does on the page, and sees the same.
 */
final class TableSeat {

    private static final Pattern LINK = Pattern.compile("http://.+:(\\d{1,5})/#(\\w{1,64})$");
    /** Longer than the table holds a request for a change. */
    private static final Duration ANSWER_WAIT = Duration.ofSeconds(40);
    private static final long RETRY_MILLIS = 2000;

    private final String base;
    private final String code;
    private final Runnable changed;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Thread follower = new Thread(this::follow, "Agent-Table");
    /** The newest state of the table, or null before the first. */
    private volatile JsonObject state;
    private volatile boolean stopped;

    private TableSeat(final String base, final String code, final Runnable changed) {
        this.base = base;
        this.code = code;
        this.changed = changed;
    }

    /**
     * The seat a line of the host gives, or null when the line gives none. Of the address only the port is used:
     * the table is on the machine the seat is connected to, so a line cannot send the bridge anywhere else.
     *
     * @param current the seat held now, which stays when the line gives the same one again
     */
    static TableSeat of(final String line, final String host, final TableSeat current, final Runnable changed) {
        if (line == null || host == null || !line.startsWith(MatchHost.TABLE_LINK)) {
            return null;
        }
        final Matcher m = LINK.matcher(line);
        if (!m.find()) {
            return null;
        }
        final String base = "http://" + (host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host) + ":" + m.group(1);
        if (current != null && current.base.equals(base) && current.code.equals(m.group(2)) && !current.stopped) {
            return current;
        }
        final TableSeat seat = new TableSeat(base, m.group(2), changed);
        seat.follower.setDaemon(true);
        seat.follower.start();
        return seat;
    }

    void stop() {
        stopped = true;
        follower.interrupt();
    }

    private void follow() {
        while (!stopped) {
            final JsonObject now = state;
            try {
                final HttpResponse<String> res = send(request("/state" + (now == null ? "" : "?after=" + now.get("revision").getAsLong())).GET());
                if (res.statusCode() == 401) {
                    // The host has made a new code for the slot, or is another one on the same port.
                    return;
                }
                if (res.statusCode() != 200) {
                    throw new IOException("the draft table answered " + res.statusCode());
                }
                if (take(parse(res))) {
                    changed.run();
                }
                if (isOver()) {
                    return;
                }
            } catch (final IOException | RuntimeException e) {
                try {
                    Thread.sleep(RETRY_MILLIS);
                } catch (final InterruptedException stop) {
                    return;
                }
            } catch (final InterruptedException e) {
                return;
            }
        }
    }

    /** Keeps a state unless it is older than the one held. True when it is newer. */
    private synchronized boolean take(final JsonObject next) {
        if (!next.has("revision") || (state != null && next.get("revision").getAsLong() <= state.get("revision").getAsLong())) {
            return false;
        }
        state = next;
        return true;
    }

    private boolean isOver() {
        final JsonObject now = state;
        return now != null && now.has("over") && now.get("over").getAsBoolean();
    }

    /** What {@code GET /status} says of the table. The cards are in {@link #view}. */
    Map<String, Object> summary() {
        final Map<String, Object> m = new LinkedHashMap<>();
        final JsonObject now = state;
        m.put("started", now != null && now.get("started").getAsBoolean());
        for (final String key : new String[] {"variant", "over", "progress", "at", "yourTurn", "prompt"}) {
            m.put(key, now == null ? null : now.get(key));
        }
        return m;
    }

    /** All the seat sees. */
    JsonObject view() {
        final JsonObject now = state;
        if (now == null) {
            throw new IllegalStateException("the host's draft table has not answered yet");
        }
        return now;
    }

    /**
     * Makes a move and returns the table after it. A move chosen from an earlier state is not made, and the answer
     * has {@code stale} and {@code problem}. One that the table refuses is an IllegalArgumentException.
     */
    JsonObject act(final JsonObject move) throws InterruptedException {
        final JsonObject body = new JsonObject();
        for (final String key : new String[] {"action", "at", "cards", "give"}) {
            final JsonElement value = move.get(key);
            if (value != null && !value.isJsonNull()) {
                body.add(key, value);
            }
        }
        final HttpResponse<String> res;
        final JsonObject answer;
        try {
            res = send(request("/act").POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)));
            answer = parse(res);
        } catch (final IOException | JsonParseException e) {
            throw new IllegalStateException("the draft table did not answer, and the move may have been made. Read GET /table before you move again: " + e);
        }
        final JsonObject shown = answer.deepCopy();
        shown.remove("error");
        if (shown.has("revision") && take(shown)) {
            changed.run();
        }
        if (res.statusCode() == 200) {
            return answer;
        }
        final String problem = answer.has("error") ? answer.get("error").getAsString() : "the draft table answered " + res.statusCode();
        if (res.statusCode() != 409) {
            throw new IllegalArgumentException(problem);
        }
        answer.remove("error");
        answer.addProperty("stale", true);
        answer.addProperty("problem", problem);
        return answer;
    }

    private HttpRequest.Builder request(final String path) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(ANSWER_WAIT).header("Authorization", "Bearer " + code);
    }

    private HttpResponse<String> send(final HttpRequest.Builder request) throws IOException, InterruptedException {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static JsonObject parse(final HttpResponse<String> res) {
        final JsonElement e = JsonParser.parseString(res.body());
        if (!e.isJsonObject()) {
            throw new JsonParseException("not an object");
        }
        return e.getAsJsonObject();
    }
}
