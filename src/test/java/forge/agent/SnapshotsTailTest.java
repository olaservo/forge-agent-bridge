package forge.agent;

import static org.testng.Assert.assertEquals;

import org.testng.annotations.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class SnapshotsTailTest {

    /** The game log is a CopyOnWriteArrayList, and the game adds to it while a request for the status reads it. */
    @Test
    public void theLastLinesAreReadWhileTheLogGrows() throws Exception {
        final List<Integer> log = new CopyOnWriteArrayList<>();
        final Thread game = new Thread(() -> {
            for (int i = 0; i < 20_000; i++) {
                log.add(i);
            }
        });
        game.setDaemon(true);
        game.start();
        while (game.isAlive()) {
            final List<Integer> tail = Snapshots.tail(log, 10);
            for (int i = 1; i < tail.size(); i++) {
                assertEquals(tail.get(i).intValue(), tail.get(i - 1) + 1);
            }
        }
        game.join();
        assertEquals(Snapshots.tail(log, 3), List.of(19_997, 19_998, 19_999));
        assertEquals(Snapshots.tail(List.of(1, 2), 10), List.of(1, 2));
    }
}
