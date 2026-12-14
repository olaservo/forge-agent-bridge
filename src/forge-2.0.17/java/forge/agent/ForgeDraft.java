package forge.agent;

import forge.card.DraftOptions;
import forge.gamemodes.limited.BoosterDraft;

/** The draft calls that differ between Forge versions, for Forge 2.0.17. */
final class ForgeDraft {

    private ForgeDraft() {
    }

    static DraftOptions.DoublePick defaultPicks(final BoosterDraft draft, final int pod) {
        return draft.getDefaultPicks(pod);
    }
}
