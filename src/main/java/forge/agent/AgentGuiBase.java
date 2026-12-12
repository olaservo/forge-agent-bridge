package forge.agent;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import forge.GuiDesktop;
import forge.gamemodes.match.HostedMatch;
import forge.localinstance.skin.FSkinProp;
import forge.util.FSerializableFunction;

/**
 * GuiDesktop without Swing threading. Protocol calls that the desktop runs on the EDT run here on
 * one worker thread, in arrival order, so blocking prompts park that thread while the host waits
 * for the reply, the same way a modal dialog parks the desktop.
 */
final class AgentGuiBase extends GuiDesktop {

    /** Answers Forge's dialogs for a host that sets up an event. Null everywhere else, where the desktop's dialogs are left as they are. */
    volatile DialogScript script;

    private volatile Thread worker;
    private final ExecutorService edt = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "Agent-EDT");
        t.setDaemon(true);
        worker = t;
        return t;
    });

    @Override
    public void invokeInEdtNow(final Runnable proc) {
        proc.run();
    }

    @Override
    public void invokeInEdtLater(final Runnable proc) {
        edt.execute(proc);
    }

    @Override
    public void invokeInEdtAndWait(final Runnable proc) {
        if (isGuiThread()) {
            proc.run();
            return;
        }
        final Future<?> f = edt.submit(proc);
        try {
            f.get();
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public boolean isGuiThread() {
        return Thread.currentThread() == worker;
    }

    /** The desktop registers the match with its Swing singletons; there are none here. Used by the in-process tests that host. */
    @Override
    public HostedMatch hostMatch() {
        return new HostedMatch();
    }

    @Override
    public <T> List<T> getChoices(final String message, final int min, final int max, final Collection<T> choices,
            final Collection<T> selected, final FSerializableFunction<T, String> display) {
        final DialogScript answers = script;
        return answers == null ? super.getChoices(message, min, max, choices, selected, display) : answers.choose(message, min, choices, display);
    }

    @Override
    public int showOptionDialog(final String message, final String title, final FSkinProp icon, final List<String> options, final int defaultOption) {
        final DialogScript answers = script;
        if (answers == null) {
            return super.showOptionDialog(message, title, icon, options, defaultOption);
        }
        answers.message(message);
        return defaultOption;
    }

    @Override
    public String showInputDialog(final String message, final String title, final FSkinProp icon, final String initialInput,
            final List<String> inputOptions, final boolean isNumeric) {
        final DialogScript answers = script;
        return answers == null ? super.showInputDialog(message, title, icon, initialInput, inputOptions, isNumeric) : answers.input(message);
    }
}
