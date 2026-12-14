package forge.agent;

import forge.card.DraftOptions;
import forge.gamemodes.limited.BoosterDraft;
import forge.gamemodes.net.NetworkEvent;
/** The draft calls that differ between Forge versions, for Forge 2.0.16. */
final class ForgeDraft {

    private ForgeDraft() {
    }

    static DraftOptions.DoublePick defaultPicks(final BoosterDraft draft, final int pod) {
        return NetworkEvent.defaultPicksFor(draft, pod);
    }
}
