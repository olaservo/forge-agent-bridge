package forge.agent;

import com.google.gson.Gson;
import forge.Singletons;
import forge.deck.DeckSection;
import forge.gui.framework.FScreen;
import forge.item.PaperCard;
import forge.model.FModel;
import forge.screens.deckeditor.CDeckEditorUI;
import forge.screens.deckeditor.controllers.CEditorLimited;
import forge.screens.deckeditor.controllers.CEditorNetworkDraft;
import forge.util.ItemPool;
import javax.swing.SwingUtilities;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.FutureTask;

/** Optional -javaagent for the unmodified desktop client. No class transformation. Only the parent launcher owns the two pipes. */
public final class DesktopCopilot {
    private static Object field(Object target, String name) throws ReflectiveOperationException {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    final Map<String, Object> view = new LinkedHashMap<>();
    final Map<String, String> text = new TreeMap<>();

    void cards(String key, ItemPool<PaperCard> pool) {
        Map<String, Integer> counts = new TreeMap<>();
        if (pool != null) for (var entry : pool) {
            PaperCard card = entry.getKey();
            var rules = card.getRules();
            counts.merge(card.getName(), entry.getValue(), Integer::sum);
            text.put(card.getName(), rules.getManaCost() + " " + rules.getType()
                    + (rules.getPower() == null ? "" : " " + rules.getPower() + "/" + rules.getToughness())
                    + " " + Snapshots.oracle(rules));
        }
        view.put(key, counts);
        view.put(key + "Count", counts.values().stream().mapToInt(Integer::intValue).sum());
    }

    // Run only on the Swing event thread. Never walk another player's data or a saved deck folder.
    Map<String, Object> snapshot() throws ReflectiveOperationException {
        var idle = Map.<String, Object>of("phase", "idle");
        var control = Singletons.getControl();
        if (control == null) return idle;
        var screen = control.getCurrentScreen();
        boolean building = screen == FScreen.DECK_EDITOR_DRAFT || screen == FScreen.DECK_EDITOR_SEALED;
        if (screen != FScreen.DRAFTING_PROCESS && !building) return idle;
        var editor = CDeckEditorUI.SINGLETON_INSTANCE.getCurrentEditorController();
        if (screen == FScreen.DRAFTING_PROCESS && editor instanceof CEditorNetworkDraft draft) {
            if ((boolean) field(draft, "draftComplete")) return idle;
            view.put("phase", "draft");
            view.put("packNumber", field(draft, "currentPackNumber"));
            view.put("pickNumber", field(draft, "currentPickNumber"));
            cards("pack", draft.getCatalogManager().getPool());
            cards("picks", draft.getDeckManager().getPool());
        } else if (building && editor instanceof CEditorLimited<?> limited) {
            var controller = limited.getDeckController();
            if (field(controller, "rootFolder") != FModel.getDecks().getNetworkEventDecks()) return idle;
            var deck = controller.getCurrentDeckInEditor();
            if (deck == null) return idle;
            view.put("phase", "deck");
            cards("main", deck.get(DeckSection.Main));
            cards("sideboard", deck.get(DeckSection.Sideboard));
        } else return idle;
        view.put("cardText", text);
        return view;
    }

    public static void premain(String ignoredArgs) {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        var output = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        System.setOut(System.err);
        System.setIn(InputStream.nullInputStream());
        Thread reader = new Thread(() -> {
            var gson = new Gson();
            try {
                String request;
                while ((request = input.readLine()) != null) {
                    if (!request.equals("view")) continue;
                    var task = new FutureTask<>(() -> new DesktopCopilot().snapshot());
                    SwingUtilities.invokeLater(task);
                    try {
                        output.println(gson.toJson(task.get()));
                    } catch (Exception e) {
                        e.printStackTrace();
                        output.println("{\"phase\":\"error\"}");
                    }
                }
            } catch (IOException ignored) { /* parent closed */ }
        }, "Forge advice reader");
        reader.setDaemon(true);
        reader.start();
        output.println("COPILOT_EDITOR_READY");
    }
}
