package forge.agent;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

import forge.game.GameEntityView;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.event.GameEvent;
import forge.game.event.GameEventGameOutcome;
import forge.game.player.DelayedReveal;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbilityView;
import forge.gamemodes.net.server.RemoteClient;
import forge.gui.interfaces.IGuiGame;
import forge.localinstance.skin.FSkinProp;
import forge.util.FSerializableFunction;
import forge.util.ITriggerEvent;

/**
 * Records when a two-player host offers input to a remote seat. Each call still runs on Forge's
 * normal GUI, including the copilot when installed. No prompt, choices, player name or answer
 * goes to the timing log. A repeated display counts as a display, not necessarily a new action.
 */
class PromptGui extends HostGuiGame {
    private volatile Consumer<String> timing;

    PromptGui(final RemoteClient client) {
        super(client);
    }

    static void install(final RemoteClient client, final Consumer<String> log) {
        final PromptGui gui = client.getGui() instanceof PromptGui existing ? existing : new PromptGui(client);
        gui.timing = log;
    }

    private void mark(final String kind) {
        final Consumer<String> log = timing;
        if (log == null) {
            return;
        }
        try {
            final GameView game = getGameView();
            // Opening decisions can be simultaneous. Start measuring once turns begin.
            if (game != null && game.getTurn() > 0 && (!game.isGameOver() || "end".equals(kind))) {
                log.accept("MATCH_INPUT at=" + System.currentTimeMillis() + " slot=" + getClient().getIndex()
                        + " turn=" + game.getTurn() + " kind=" + kind);
            }
        } catch (final RuntimeException ignored) {
            // A timing failure must never prevent the seat from seeing the next input.
        }
    }

    @Override
    public void showPromptMessage(final PlayerView player, final String message, final CardView card) {
        // InputLockUI uses a null owner for the waiting message. A cleared prompt has no text.
        if (player != null && message != null && !message.isBlank()) {
            mark("prompt");
        }
        super.showPromptMessage(player, message, card);
    }

    @Override
    public void handleGameEvents(final List<GameEvent> events) {
        // The outcome arrives before either player dismisses the end screen.
        for (final GameEvent event : events) {
            if (event instanceof GameEventGameOutcome) {
                mark("end");
                break;
            }
        }
        super.handleGameEvents(events);
    }

    @Override
    public SpellAbilityView getAbilityToPlay(final CardView hostCard, final List<SpellAbilityView> abilities, final ITriggerEvent triggerEvent) {
        mark("decision");
        return super.getAbilityToPlay(hostCard, abilities, triggerEvent);
    }

    @Override
    public Map<CardView, Integer> assignCombatDamage(final CardView attacker, final List<CardView> blockers, final int damage, final GameEntityView defender, final boolean overrideOrder, final boolean maySkip) {
        mark("decision");
        return super.assignCombatDamage(attacker, blockers, damage, defender, overrideOrder, maySkip);
    }

    @Override
    public Map<Object, Integer> assignGenericAmount(final CardView effectSource, final Map<Object, Integer> targets, final int amount, final boolean atLeastOne, final String amountLabel) {
        mark("decision");
        return super.assignGenericAmount(effectSource, targets, amount, atLeastOne, amountLabel);
    }

    @Override
    public boolean showConfirmDialog(final String message, final String title, final String yesButtonText, final String noButtonText, final boolean defaultYes) {
        mark("decision");
        return super.showConfirmDialog(message, title, yesButtonText, noButtonText, defaultYes);
    }

    @Override
    public int showOptionDialog(final String message, final String title, final FSkinProp icon, final List<String> options, final int defaultOption) {
        mark("decision");
        return super.showOptionDialog(message, title, icon, options, defaultOption);
    }

    @Override
    public String showInputDialog(final String message, final String title, final FSkinProp icon, final String initialInput, final List<String> inputOptions, final boolean isNumeric) {
        mark("decision");
        return super.showInputDialog(message, title, icon, initialInput, inputOptions, isNumeric);
    }

    @Override
    public boolean confirm(final CardView c, final String question, final boolean defaultIsYes, final List<String> options) {
        mark("decision");
        return super.confirm(c, question, defaultIsYes, options);
    }

    @Override
    public <T> List<T> getChoices(final String message, final int min, final int max, final List<T> choices, final List<T> selected, final FSerializableFunction<T, String> display) {
        mark("decision");
        return super.getChoices(message, min, max, choices, selected, display);
    }

    @Override
    public <T> IGuiGame.OrderResult<T> order(final String title, final String top, final int remainingObjectsMin, final int remainingObjectsMax, final List<T> sourceChoices, final List<T> destChoices, final CardView referenceCard, final boolean sideboardingMode, final boolean showRememberCheckbox) {
        mark("decision");
        return super.order(title, top, remainingObjectsMin, remainingObjectsMax, sourceChoices, destChoices, referenceCard, sideboardingMode, showRememberCheckbox);
    }

    @Override
    public GameEntityView chooseSingleEntityForEffect(final String title, final List<? extends GameEntityView> optionList, final DelayedReveal delayedReveal, final boolean isOptional) {
        mark("decision");
        return super.chooseSingleEntityForEffect(title, optionList, delayedReveal, isOptional);
    }

    @Override
    public List<GameEntityView> chooseEntitiesForEffect(final String title, final List<? extends GameEntityView> optionList, final int min, final int max, final DelayedReveal delayedReveal) {
        mark("decision");
        return super.chooseEntitiesForEffect(title, optionList, min, max, delayedReveal);
    }

    @Override
    List<CardView> arrange(final String title, final Iterable<CardView> manipulable, final Supplier<List<CardView>> call) {
        mark("decision");
        return call.get();
    }
}
