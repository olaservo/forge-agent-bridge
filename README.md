# forge-agent-bridge

A headless [Forge](https://github.com/Card-Forge/forge) network client behind a local HTTP JSON API. It joins a Forge host's online lobby as an ordinary remote player, and a program drives the seat through HTTP: connect, ready up, draft, and play a match. [forge-mcp-server](https://github.com/olaservo/forge-mcp-server) uses it to give an AI agent a seat.

This project is independent. It is not affiliated with, endorsed by or sponsored by Card-Forge, Wizards of the Coast or Hasbro. Magic: The Gathering is a trademark of Wizards of the Coast LLC.

## How it fits together

The bridge is a small jar that runs beside Forge's own jar on the Java classpath. It uses Forge's classes and does not change them, so no custom Forge build is needed. It does not contain Forge.

One bridge is one seat. It listens on `127.0.0.1` only and has no authentication, so any program on the machine can drive the seat. A web page cannot: a request with an `Origin` header, or with a `Host` other than `127.0.0.1`, `localhost` or `[::1]`, gets 403.

## Requirements

- Java 17 or newer. To build from source, a JDK and Maven.
- A Forge desktop build: its `forge-gui-desktop-<version>-jar-with-dependencies.jar` and the folder that holds Forge's `res`.
- The bridge calls Forge's internal classes, which change between versions. Use a jar built against the Forge version you will run, and have the host run that version too.

## Download

The [releases page](https://github.com/olaservo/forge-agent-bridge/releases) has a jar for each Forge version it was built against. The file name ends with that version: `forge-agent-bridge-0.1.12-forge-2.0.16.jar` goes with the [Forge 2.0.16](https://github.com/Card-Forge/forge/releases/tag/forge-2.0.16) desktop release. Each release's notes say what was run against it.

For another Forge version, build from source.

## Build

```
mvn -B package -Dforge.jar=<absolute path to the Forge jar-with-dependencies>
```

This writes `target/forge-agent-bridge-0.1.12.jar`. The jar reports the version in `pom.xml`. A prerelease passes its own with `-Dbridge.version=<version>`.

That builds for Forge 2.0.17, so far a daily snapshot. For the 2.0.16 release add `-Dforge.api=2.0.16`. The Forge calls that differ between the two are in `src/forge-2.0.16` and `src/forge-2.0.17`.

## Run

From the folder that holds Forge's `res` (in a source checkout, `forge-gui`), with the bridge jar first on the classpath. Use `;` between the jars on Windows and `:` elsewhere.

```
java -Djava.awt.headless=true -Dfile.encoding=UTF-8 -Dio.netty.tryReflectionSetAccessible=true -Xmx2048m -cp "<bridge jar>;<forge jar>" forge.agent.AgentMain --port 36744
```

It prints `AGENT_BRIDGE_READY port=36744 forge=<Forge build> bridge=<version>` once the card database has loaded, about 30 to 40 seconds. The Forge build is the one in Forge's jar, such as `2.0.17-SNAPSHOT-12.18` for a daily snapshot.

With `--exit-with-parent` the bridge exits when the process that started it ends, including when that process is killed. A program that spawns the bridge passes it so the bridge does not stay behind on its port. It watches its direct parent. When a shell starts `java`, that is the shell. With no parent left when it starts, it exits at once.

## Auto-pass

Forge has a per-player setting that passes priority for a player who has no available actions. The bridge sends it to the host for its seat, in one of three modes:

- `opponent-turns` (default): on during opponents' turns, off during the seat's own turn and from the opponent's end step. Off that early, the setting has reached the host before the seat's main phase. The host then asks in that end step, and the bridge presses OK itself when the host lists no card the seat could play (`actionable` is empty), so the seat is asked there only when it could act. The summary shows `waiting: true` for a prompt the bridge is answering.
- `always`: on for the whole game.
- `off`: never.

Start with `--auto-pass <mode>`, or switch during a game with `POST /game/yield {"autoPass": "<mode>"}`. The game summary reports `autoPass` (the mode) and `autoPassNow` (what the host was last told).

`always` is not safe. Forge decides "no available actions" by looking at the hand, the battlefield and flashback cards (`forge.ai.AvailableActions`). It does not look at other graveyard casts or abilities, and it does not count mana from a graveyard ability. In a live game on 2026-11-11 that skipped the seat's main phase while it could cast a card with disturb from its graveyard. On an opponent's turn the same gap can still hide an instant-speed play from the graveyard. Declaring attackers and blockers and answering choices are separate prompts and are still asked in every mode.

## Stops and yields

A Forge client tells the host where its player wants to stop, and the host passes priority for that player everywhere else while the stack is empty. The bridge sends the host its stops when a game opens, as the desktop client does:

- `default`: Forge's desktop defaults. On the seat's own turn it is asked in main 1, after blockers are declared, and in main 2. On an opponent's turn it is asked at beginning of combat, after attackers are declared, after blockers are declared, and in the end step. Auto-pass above removes those when the seat has nothing to play.
- `all`: every phase, as the bridge did up to 0.1.9. Start with `--stops all`.

The game summary reports `stops` as `default`, `all` or `custom`. A phase with something on the stack is always asked, and so are declaring attackers and blockers and answering choices.

A seat changes its stops with `POST /game/stops {"own": [...], "opponent": [...]}`, as a player does by clicking a phase label on the desktop. Each list is the whole set of steps for the seat's own turn or for an opponent's, by the names `phase` has in the game summary (`UPKEEP`, `DRAW`, `MAIN1`, `COMBAT_BEGIN`, `COMBAT_DECLARE_ATTACKERS`, `COMBAT_DECLARE_BLOCKERS`, `COMBAT_FIRST_STRIKE_DAMAGE`, `COMBAT_DAMAGE`, `COMBAT_END`, `MAIN2`, `END_OF_TURN`, `CLEANUP`). A list left out stays as it is. `GET /game/stops` and the answer to the POST give `stops`, `own` and `opponent`.

- In a game each change goes to the host at once. If the seat has a priority prompt up, with an empty stack, in a step that is no longer a stop, the host passes that prompt, as it does on the desktop.
- `own` must include `MAIN1`. Without it the seat is not asked in its first main phase and cannot play a land.
- The sets stay for later games in the same bridge process.
- `AgentStopsTest` removes two stops on the host's turn, keeps one, and adds the seat's own upkeep.

`POST /game/act` uses Forge's yields in three places:

- `ok` on the priority prompt, with the seat's own spell or ability on top of the stack, yields until the stack is empty. The host passes for the seat until then and stops when an opponent adds to the stack or attacks. `"once": true` passes one time.
- `endTurn` yields until the end of the turn, which is what the End Turn button does. It works whatever the Cancel button reads. With `ok` on another prompt, such as declaring attackers, `"endTurn": true` answers that prompt and yields the rest of the turn. With an action that casts a spell or activates an ability, `"endTurn": true` yields the rest of the turn once the seat's own item is on the stack, so the spell resolves and the turn ends in one call. An action the host refuses puts nothing on the stack and ends nothing, also when an earlier item of the seat's is on the stack.
- `"pass": true` on any action passes afterwards if the action put the seat's own spell or ability on top of the stack, with the same yield. The bridge compares the stack before and after the action. `AgentRefusedClickTest` plays a refused click with `pass` and with `endTurn` over a spell cast before it.

A yield never passes over an opponent's response. When an opponent adds to the stack or attacks the seat, the yield ends and the host asks the seat before anything resolves. After `endTurn` on its own turn the bridge also switches auto-pass on, as after the End Turn button, so the host then asks only a seat with something it could play. `AgentInterruptTest` plays both against a host that counters the seat's spell.

A yield starts only when every item on the stack is the seat's. Forge's yield until the stack is empty also passes an item that was already under the seat's. With an opponent's item under the seat's own, `ok`, `"pass": true` and `"endTurn": true` on a cast pass one time. The seat's item resolves and the host asks the seat again with the opponent's item on top. `AgentSecondResponseTest` plays this with `pass`.

The bridge sets the yield preferences it relies on after the stops: a yield ends on an opponent's spell or attack, and the host does not offer its own yield suggestions. The other yield preferences come from the Forge profile on the bridge's machine. That profile's auto-yields and automatic trigger answers are switched off for the seat before the seed, so the host asks the seat about those abilities and triggers. Forge's yield until the stack is empty and its end of turn yield do not read that switch.

## Auto-join

Off by default. With `--auto-join <host>:<port>` the bridge checks the host's port every 5 seconds and sits down when a lobby appears there: it connects as `--auto-join-name` (default `Agent`), sends the deck given by `--auto-join-deck` and readies. The deck is a path to a `.dck` file, or a name looked up in Forge's `constructed` and `network-events` deck folders, which belong to the user's profile. A relative path is read from the folder that holds `res`, so a deck that ships with Forge works on any install, for example `res/quest/precons/Azorius Advance.dck`. Without a deck it takes the seat and stays unready, so the caller picks a deck and readies.

```
... forge.agent.AgentMain --port 36744 --auto-join 127.0.0.1:36743 --auto-join-name Claude --auto-join-deck "My Deck"
```

- It takes the first Open slot, whoever that slot was meant for. Leave it off when another player is joining.
- It tries once per lobby. After the seat ends, or the host refuses it because the lobby is full or a match is running, it waits until the host's port has closed before it tries again. A seat that leaves is not put back while the same lobby stays up.
- It readies only when it sits down. After a match the host unreadies every seat, and readying for the next match is the caller's choice.
- A seat taken through `POST /connect` or `POST /sit` is left alone.
- Each check while a lobby is up and the bridge is not seated opens and closes a connection, which the host logs as an unregistered peer.

## Hosting without a Forge client

`MatchHost` is a Forge host with no window and no seat of its own, in the same jar. Every slot is open unless `--ai` gives some to Forge's AI, so the players are whoever joins: bridge seats, and people in a Forge desktop or mobile client who connect to this machine's address and the port. It starts a match once every slot is taken and each seat is ready with a deck, and when the players have left the match it waits for them to ready up again.

```
java -Djava.awt.headless=true -Dfile.encoding=UTF-8 -Dio.netty.tryReflectionSetAccessible=true -Xmx2048m -cp "<bridge jar>;<forge jar>" forge.agent.MatchHost --port 36743 --seats 2
```

It prints `MATCH_HOST_READY port=36743 games=1 forge=<Forge build> bridge=<version>` once the card database has loaded, and tells each player who joins the Forge build in chat, since every player needs the same one. `--seats` is the number of players, 2 by default and 8 at most. `--limited` puts the lobby in Limited mode, for 40-card decks. `--games` is the games per match: 1 by default, or 3 or 5 for the best of that many. Without it the host sets 1 whatever the machine's Forge preference says, and Forge's own default there is 3. `--exit-with-parent` works as it does for the bridge.

Forge 2.0.16 takes the games per match from the preference `UI_MATCHES_PER_GAME` of the machine that hosts (`HostedMatch.getDefaultRules`). The host sets it for its own process and does not save the preferences file. After a game that does not decide the match, the next game starts when every seat has sent `continue`, as it does when each player of a Forge client presses Next Game.

`--ai N` gives the last N slots to Forge's AI, 0 by default. `--seats` counts them, and one slot at least stays open. Each `--ai-deck` names the deck of the next AI slot: a path to a `.dck` file, or the name of a deck in `network-events`, `constructed` or Forge's precons (`res/quest/precons`). An AI slot with no deck plays a precon that is legal in Constructed, picked at random. A deck that is not found, or breaks the lobby's deck rules, stops the host with exit code 2 and a line that says why. So does `--ai` with `--limited`.

The host sets an AI slot up as Forge's desktop lobby does: the slot's type is AI, with a generated name and the deck, and Forge reads an AI slot as ready. The match starts when every open slot is taken and ready, as before. The AI uses the AI profile of the host machine's Forge preferences. Before the ready line the host prints `MATCH_HOST_AI slot=1 name=<AI name> deck=<deck name>` for each AI slot, and the ready line has ` ai=N` after the games. A bridge seat sees the AI in `lobby.slots`, with `type` `AI` and its `deckName`, and each player who joins is told the AI's name and deck in chat. In a best of three or five the AI is not asked to continue: Forge waits for the human players only.

- It listens on every network interface, as a Forge host does, and has no password. Anyone who can reach the port can take a seat.
- The first player to join takes slot 0, which a desktop host keeps for itself, and Forge marks that player's chat lines "(Host)".
- A deck that breaks the lobby's deck rules is refused with a chat line that names the seat and the problem, and the match waits for another deck. Forge's "enforce deck legality" preference turns this off, as it does for a desktop host.
- It hosts plain Constructed or Limited matches, and a draft or sealed event before them (see below). Variants and a format restriction are not set up.
- Run against bridge seats only. A Forge client as a player, and a player who disconnects during a game, have not been run.
- An AI seat has been run with one bridge seat and one AI. More than one AI seat, and a player who disconnects from a game against the AI, have not been run.

### Draft and sealed events

With `--draft` or `--sealed` the host runs that event for its seats before the matches, in a Limited lobby. It sets the event up and starts it through the same Forge classes as the desktop host's event panel (`ServerGameLobby.createEvent`, `configureEvent`, `startDraftEvent`, `startSealedEvent`), so a seat sees what it sees on a desktop host.

```
... forge.agent.MatchHost --port 36743 --seats 4 --draft --cube "Best of Innistrad" --timer 90
```

The product is one of:

- `--set <code>`: every pack is from that set, three for a draft and six for sealed. The host finds the block that holds the set in Forge's `res/blockdata/blocks.txt`. `--choose` is refused with it. For packs from more than one set use `--pool block`.
- `--cube <name>`: a cube, by the `Name` of its `.draft` file in Forge's `res/draft`. For sealed the name is that of a `.sealed` file in `res/sealed`, and Forge then asks how many boosters each player opens, so add `--choose <n>` with 3 to 12. A cube that gives out each card once can run out, and the host refuses one that does not hold a pool for every seat.
- `--pool <type>` with one `--choose <text>` for each choice Forge then asks for, in order. The types are Forge's own: `full` (every card in Forge), `block`, `fantasy`, `cube`, `chaos` (draft only), `cubecobra` and `prerelease` (sealed only). For `block` the choices are the block's name and then the packs, as `DKA/ISD/ISD` for a draft. For `chaos` it is the theme, for `cubecobra` the cube's id or URL and for sealed then the number of boosters, 3 to 12, and for sealed from `full` the number of boosters.

With `--variant <name>` and `--cube <name>` the draft is a two-player draft from one pack at a time, dealt from the cube: `glimpse`, `1-2-1` or `pancake`. The pod is the two seats, which are two players or one player and `--ai 1`.

```
... forge.agent.MatchHost --port 36743 --seats 2 --draft --cube "Best of Innistrad" --variant glimpse
```

- `SequenceDraft` has the packs and the order of picks. It is a `BoosterDraft` that Forge's lobby runs as it runs a booster draft, so a seat is sent the pack when it is its turn and picks one card, in a Forge client or through the bridge. When the next card is the same seat's, it is sent the same pack again with one card fewer.
- On paper both players open a pack of Glimpse or Pancake at the same time and swap them. Here there is one pack at a time, with the same picks and burns from each.
- Basic lands are left out of the deal, and so are cards that act during a draft, such as Cogwork Librarian and Agent of Acquisitions: Forge applies those as the card is picked, which the fixed order of picks here has no room for. The host prints the names it left out. The rest of the cube's cards are shuffled and the draft's number dealt. A cube with fewer stops the host with exit code 2. A card the cube lists twice is dealt as two cards. Conspiracies are left out too, since a deck built from the pool has no place for them, and so is a name in the cube's list that Forge has no card for.
- The host's line to a player who joins is also `lobby.event.notice` in a bridge seat's status, until the event's pool arrives or the seat disconnects. Chat keeps its last 20 lines.
- A Forge client shows a pack to the seat whose turn it is and to no one else. So Rochester, where both players see every pick, is drafted on the web page.
- In Glimpse and Pancake a seat picks the cards it burns like any others. The host takes each out of the seat's pool as it is picked. A Forge client keeps its own list of the seat's picks and shows them there until the pool arrives.
- A two-player draft takes no `--timer`. The same pack comes back to a seat, and Forge's pick message names a card and no place in the pack. So a pick that reached the host after its clock had picked would be taken as the seat's next pick from that pack, which in Glimpse or Pancake can be a burn. `--grace` still applies: Forge picks for a seat that left and did not come back in time.
- The event's product reads `Two-player draft, <name>: <cube>`, as in `Two-player draft, Glimpse: Best of Innistrad`, in a Forge client's lobby and in a bridge seat's `lobby.event.product`. Forge begins every product of its own with the kind of pool, as in `Custom Cube: Best of Innistrad`, so a product that begins `Two-player draft, ` is one of these whatever a cube is called.
- The rules of each two-player draft are written down in forge-mcp-server, one file for each in [`skills/forge-drafter/drafts`](https://github.com/olaservo/forge-mcp-server/tree/main/skills/forge-drafter/drafts). With `--rules <text>` the host says that text in chat to each player who joins, and the draft page shows it. `forge_host` passes it. Without it the host gives the file's address. The `MATCH_HOST_EVENT` line has ` variant=<name>` before the product.
- `scripts/two-player-draft.ps1 -Variant glimpse -Cube "Best of Innistrad"` runs this host on Windows for two people in Forge clients, with `-Ai` for one person against Forge's AI. It takes Forge's folder from `-ForgeHome` or `FORGE_HOME` and the jar from `-BridgeJar`, `FORGE_BRIDGE_JAR` or `target`.
- `--variant` also takes `rochester`, `double-rochester`, `grid`, `winston`, `winchester`, `solomon`, `backdraft`, `glide`, `twisted` and `shared-sealed`. Forge's draft screen cannot show them: their moves are not picks of one card from a pack, or both players see every pick. They are drafted on a web page this host serves (next section).
- `AgentSequenceDraftTest` drafts all three with two bridge seats and checks who was sent each pack and what each pool holds. `AgentHostedEventTest` drafts 1-2-1 against an AI seat on this host and starts the match. A Forge client has not drafted one.

#### The draft page

```
... forge.agent.MatchHost --port 36743 --seats 2 --draft --cube "Best of Innistrad" --variant winston
```

- Where the written rules of a format leave something open, the host decides it: in Winston the last pile cannot be passed when the stock has fewer than two cards, so that each turn gives a card. The priority in Glide, the order of picks from a Backdraft pack, the size of the Twisted stack and the picking order of Shared Sealed are this host's as well.
- Two players join the lobby from Forge clients or bridge seats and ready up as for any draft. The host sends each of them, in chat and to that player only, the address of the draft's page with the seat's code after the `#`. The page works in any browser that reaches the host, so it does not have to be on the machine that runs the Forge client.
- The page listens on all of the host's network addresses, on the port after `--port`, or on a free one when that is taken. After the default port that is 36745, since 36744 is a bridge's own default. The `MATCH_HOST_READY` line has it as ` table=<port>`. Whoever has a seat's address can see and make that seat's moves. The page is served over plain HTTP.
- The page shows a player what that seat may see: the cards on the table, the last moves, its own pool, and of the other pool the cards it saw taken and the number of the rest. Cards a seat may not see are not sent to its page. There is no clock. A page that is closed or reloaded goes on where the draft is.
- The card pictures come from Scryfall, which the browser asks by card name. Without internet a card is shown as its text. Scryfall picks the printing, so it can differ from the cube's.
- After the last move each player is sent the pool in Forge, which opens its deck editor on it, and the match follows as after any draft. A player whose Forge client has lost the connection during the draft keeps the slot and goes on drafting in the browser. When the draft is over the host waits `--grace` seconds for that client before it sends the pools. A player who is not back by then gets none, and the slot opens.
- `--ai` and `--timer` are refused with it.
- `TableDraft` is what a format has to answer and lists the formats. `OpenDraft` (Rochester and Double Rochester), `GridDraft`, `PileDraft` (Winston), `OpenPileDraft` (Winchester), `SplitDraft` (Solomon), `BackDraft`, `GlideDraft`, `StackDraft` (Twisted) and `SharedDraft` have the rules. `DraftTable` is the page's server: `GET /`, `GET /state` (with `?after=<revision>` it waits up to 25 seconds for a change) and `POST /act` with `{"action": "row 1", "at": "3:2"}`, and `cards` and `give` for a move that names cards. The last two take the code as `Authorization: Bearer <code>`. `at` names the move the state was waiting for, and a move for another one is refused, so one sent twice is made once.
- A bridge seat takes the table's port and its code from the host's line and plays there without a browser (`GET /table` and `POST /table/act` in the HTTP API). It asks only the machine it is connected to.
- `AgentDraftTableTest` plays the rules of each format, random drafts of each to the end, the routes, a Grid draft on the pages to the start of the match, and a Solomon draft through two bridges. A Forge client has not been sent a pool from one.

Forge asks for a product in dialogs. The host answers them from these options and shows none. A choice Forge does not offer stops the host with exit code 2 and a line that names the dialog and lists up to 12 of the choices it offered, those that contain the given text first.

- `--pod <n>` is the number of drafters, 2 to 8 and at least `--seats`. Forge's AI drafts in the seats no player takes and does not play afterwards. Without it the pod is the size Forge recommends for the product, 8 for most, or `--seats` if that is more.
- `--timer <seconds>` is the pick clock, 0 by default for none. When it runs out Forge picks the first card of the pack for the seat.
- `--grace <seconds>`, 120 by default, is how long a player who lost the connection has to come back before Forge picks for them.
- `draft.awayDuringDraft` in the status is true once the seat's connection broke during the draft. `MatchHost` sends the lobby when a draft starts, so `lobby.event.phase` reads `DRAFTING` and a seat that has had no pack yet is marked too. A client of Forge's own host still reads `LOBBY_GATHER` in a draft. There a seat that has had no pack is marked when Forge's draft host says it is back. Forge tells a seat nothing of the cards it picked for it while it was gone, so `picks` and `autoPicks` can then lack cards, and the pool at the end has them all. The pack the seat held stops waiting for a pick until the host sends it again.
- A new client that sits under a drafter's name within the grace gets that seat back, as after the drafter's program was started again. The host sends it the lobby, which Forge does not. It starts with no picks listed and `awayDuringDraft` false, since it was not there before. A bridge that still holds the pool of an earlier event drops it when the lobby shows another event.
- A bridge seat that comes back within the grace keeps its seat and is told the event again, with "It is under way." Forge 2.0.16's client ends a reconnect only when the host sends a game's view, which a draft host does not send. So the client asks for its seat again 5 seconds after the host gave it back and loses it. The bridge ends the reconnect on the draft host's line that the seat is back, or on a pack. A seat that changed its name during the draft comes back under the new one. Once the pools are out the host opens the slot of a player whose connection breaks, and the bridge's client joins as a new player. The bridge ends that reconnect on Forge's line that the player joined, which Forge does not send for the first slot, or on `MatchHost`'s line about the event. The seat keeps its pool. It has to send its deck and ready again, and another player can have taken the slot first. Observed with a bridge seat before that change. A Forge desktop client runs the same client code and was not tried.
- `--ai <n>` gives the last slots to Forge's AI as before. In an event those AI seats draft or open a pool like the players, build a deck from it and play it. `--ai-deck` is refused with an event.
- `--tables <n>`, 0 to 4, opens that many more lobbies for two players, on the first free ports from `--port` plus 10. Each is a `MatchHost` in a process of its own, started with the event and ended with this host. When the event is over the host tells every player the address and port of each table. A player leaves the lobby, joins a table and readies with the deck from the event. After a match either player can leave and another drafter can take the seat. A table the host starts is `--limited --event-id <id>`: its matches take only decks that carry that event's id, and it names the event to Forge's desktop client, which lists no event decks without it. All tables play `--games` games per match. The `MATCH_HOST_READY` line has the number of tables as ` tables=<n>`.

How it runs:

- Before the ready line the host prints `MATCH_HOST_EVENT format=draft id=<event id> pod=<n> timer=<seconds> product=<Forge's description>`, without `pod` and `timer` for sealed, and the ready line has ` event=draft` or ` event=sealed` after the games and AI seats.
- Each player who joins is told in chat what the event is and when it starts.
- The event starts 3 seconds after every open slot is taken and ready. No deck is needed to ready.
- When every pool is out the host unreadies each player and says so in chat. A player builds a deck of at least 40 cards and readies again.
- A match after the event is between two. It starts when two seats are left in the lobby, one of them a player, and both are ready with a legal deck from the event. A player's deck has to carry the event's id, which a deck built from the pool does. The host refuses another deck in chat. It does not check the cards against the pool, and neither does Forge's own lobby. A slot whose player has left is not waited for. A player who lost the connection during the draft and was not back when it ended has no pool: the host opens that slot and says so in chat. One who is back before that is sent the pool, which Forge sends only once. A player who takes a slot that opened during the draft does not draft: Forge picks for that seat and sends them its pool when the draft ends. It does the same between matches for a slot whose player has no connection. A player who joins after the event is told that it is over. Forge has no pairings and puts everyone in a lobby in one game, so with more than two players the host starts none, and says so in chat once all of them are ready. AI seats leave until two seats are left.
- Some cards ask their drafter a question during a draft, such as Cogwork Librarian. Forge asks it in a dialog on the host. This host has nobody to ask, so it answers No to a yes or no, cancels any other question where Forge allows that, takes the first choice where it does not, and logs it. `--set` leaves out the Conspiracy blocks. A cube may hold such cards.
- If Forge fails while it starts the event or opens the pools, or ends a draft without sending them, the host stops.
- Forge 2.0.16 leaves a finished draft in the phase `DRAFTING`, and while an event is in that phase a player who leaves keeps the slot. The host moves the event to `POOL_DISTRIBUTION` when the draft is finished, the phase a sealed event ends in, and a player who leaves then frees the slot.
- `AgentHostedEventTest` drafts with three bridge seats and one AI drafter and plays the match between two of them, and plays sealed against an AI seat. A cube was set up and not drafted. A Forge client as a player has not been run.

`--copilot <seat name>` has the host watch one seat for an agent that advises the player in it. The seat is named by its lobby name. Without the option the host does none of this.

- The host opens a second port on 127.0.0.1, any free one or the one `--copilot-port` gives, and the ready line ends with them: `MATCH_HOST_READY port=36743 games=1 copilotPort=<n> copilot=<seat name>`, with ` ai=N` before them when the host has AI seats.
- `GET /copilot` on that port returns `seat` and `watching`, and `stage` once the seat is in an event or a game. The host reads all of it from its own state, so it holds whatever client the player uses.
- `stage: "draft"`, in a draft Forge runs: `pack`, the cards in front of the seat as `GET /draft/pack` gives them, `packSize`, `packsWaiting`, and the picks so far as name to count in `picks` with `picksCount`.
- `stage: "table"`, in a draft at a web page: `table`, what the seat's page shows it, without the token a move needs.
- `stage: "deck"`, after the draft or in a sealed event: `pool` and `poolCount` after a draft, `ready`, and once the seat is ready the deck it readied with as `main` and `sideboard` with their counts. `cards` has each card named there once. The host never sees edits the player has not readied with, nor a sealed pool before the player readies.
- `stage: "match"`, during a game, with `watching` true. It adds what the seat is shown: `prompt`, `promptCount`, `waiting`, `buttons`, `selection`, the `dialog` the game is waiting on, `lastAnswer`, `lastReveal`, the turn, players, zones and stack with the keys of `GET /game`, and `logCount` with the last 40 lines of the game log in `log`. `revision` goes up on each change.
- It lists what that player may see. A card the player may not see has an id and no name, and the other player's hand is a count.
- The port is read-only. There is no route that acts for the seat.
- Each player in the lobby gets one chat line: "<name> has a copilot: an AI assistant that sees <name>'s packs, picks, deck, hand and prompts and can advise <name>."
- The watched player is the first one seated under the name. When two seats carry the name at the start of a game, the host watches neither, says so in chat, and `GET /copilot` gives the `reason`.
- The program that reads this port must not also hold a seat in the game. The host cannot tell which client is the reader's, so the reader has to refuse: forge-mcp-server does.
- A request needs `Authorization: Bearer <token>`, with the token the host was given in the environment variable `FORGE_COPILOT_TOKEN`. Any other request gets 401. Without the variable the host makes a random token and prints it nowhere, so the port answers nobody.
- `--copilot-session <file>` writes `{"url", "token", "seat"}` to the file once the port is open, for a reader the host does not start, such as `forge-mcp-server copilot`. The host deletes the file when it stops, unless another host has written it since. On Windows the file is as private as the folder it is in.

## HTTP API

All routes answer JSON. Errors are `{"error": "..."}` with a 4xx or 5xx status.

- `GET /status`: everything about the seat. `build` has the bridge's version as `bridge` and the Forge build it runs as `forge`. `GET /wait?since=<revision>&timeout=<seconds>` blocks until the revision passes `since`. While Forge's client retries a dropped connection, `connection.connected` stays true and `connection.reconnectState` is `RECONNECTING`. Once it stops, or the host closes the connection, `connected` is false, `closeReason` says why and `lobby` holds only `mySlot: -1`.
- `POST /connect {host, port, name}`, `POST /disconnect`
- `POST /sit {host, port, name, deck}`, `{..., deckFile}` or `{..., dck}`: connect, wait for the slot and, with a deck, send it and ready. `deck` is a name, `deckFile` a path to a `.dck` file, `dck` the file's text. Answers like `/status`, with the slot assigned. An unknown deck fails before a seat is taken.
- `POST /lobby/ready {ready}`, `POST /lobby/avatar {index}`, `POST /lobby/name {name}`, `POST /lobby/deck {name}` or `{dck}`. `name` renames the seated player, so a seat taken by auto-join under a placeholder name can be named later.
- `POST /chat {text}`. `chat` in the status holds the last 20 lines as `{from, text}`, with `from` null for a line from the host itself, and `chatCount` counts them all.
- `GET /draft/pack`, `POST /draft/pick {card}`, `GET /draft/pool`. `packNumber` and `pickNumber` count from 1. `secondsLeft` is sent while a pick is waiting and the host set a pick clock. `at` names the pack waiting for a pick, as `pack:pick`. `POST /draft/pick {card, at}` with it picks only from that pack: when another pack is waiting, or none, nothing is sent and the answer is `{stale: true, at}` with the pack waiting now. The pool of a sealed event arrives the same way, with no packs before it.
- `GET /table`, `POST /table/act {action, at, cards, give}`: the seat at the table of a two-player draft with moves of its own (see The draft page). `GET /table` has `zones`, what lies on the table, with no `cards` for a zone the seat may only count, and a null where a card has left. `moves` are the ones open to the seat. With `from` a move takes `min` to `max` cards of that zone, named in `cards`, and with `give` it costs that many cards of the seat's pool, named in `give`. `log` is the record of the draft. A move for another `at` than the current one is not made, and the answer has `stale: true`, the `problem` and the table. `table` in the status has `at`, `yourTurn`, `progress` and `prompt`, and the revision goes up when the table changes. It is absent in a lobby with no table.
- `POST /draft/deck {main, lands, landSet}`: builds the deck for the match from the pool, sends it to the host and saves it over the pool file, as the desktop's deck editor does. `main` lists pool card names, one entry per copy. `lands` maps basic land names to counts. `landSet` is the set code for the lands and defaults to the set most of the pool comes from. Cards left in the pool become the sideboard. `problem` is null when the deck is legal for Limited. `lobby.myDeck` in the status then shows the deck's name and sizes, because the host does not send a seat's deck back.
- `GET /game`, `GET /game/log?since=<n>`, `POST /game/act {action, id, color}`, `POST /game/decide {id, choices, text}` or `{id, amounts}`, `POST /game/yield {autoPass}`, `GET /game/stops`, `POST /game/stops {own, opponent}`, `GET /game/sideboard`
- `POST /game/act` also takes `once`, `endTurn` and `pass` (see Stops and yields), `"pay": "auto"`, which presses Auto when the action leads to the prompt that pays a cost, and `at`, a `promptCount`. When `at` is not the current count the action is not sent and the answer has `stale: true`. While `waiting` is true, `ok`, `cancel`, `endTurn`, `alphaStrike`, `useMana` and the selects are answered with 400 and not sent, since they would answer whichever prompt the host sends next. `cancel` is still sent on the prompt that says the seat is yielding, where it ends the yield. `undo` and `concede` are sent at any time. `quit`, `continue` and `newMatch` are sent once a game has ended, as said below. A select without `id` and `useMana` without `color` are answered with 400. The answer to `selectCard`, `selectPlayer` or `selectStack` has `unchanged: true` when nothing in `GET /game` but `promptCount` differs from before the click. The host ignores a click it has no use for, such as a creature that cannot block the chosen attacker, and tells a network client nothing. A host that takes more than a few seconds to react reads the same way.
- `messageCount` counts the game's `messages` and `logCount` the lines of the game log, so a caller can ask for what is new. Forge 2.0.16's client keeps one game log through the games of a match, so in a later game the log starts with the earlier games' lines. From 2.0.17 each game has a log of its own, and the count starts over. `logStart` is the number of lines it held when this game opened. `gamesOpened` goes up each time the host opens a game for the seat: a new match, the next game of a match, and a game sent again after a reconnect. A second match in the same lobby is game 1 of its match like the first, and `gamesOpened` tells them apart. In `GET /game` each player has `mana`, the mana floating in its pool by colour letter (`W`, `U`, `B`, `R`, `G`, `C`), and each stack item has `targets`, cards as `name#id`, players by name, and another stack item by the name of its source. `stack` is listed from the top down. Each `combat` entry has `attacker`, `attackerId`, `defender`, `blockers` and `blocked`. `blocked` is true once the block is final. While it is false, `blocksFinal` tells an unblocked attacker (true) from one whose defender has not finished declaring blockers (false), and `blockers` then lists the ones planned so far. An attacker made blocked by an effect with no blocker (Forge's `Combat.setBlocked`) reads as unblocked: Forge's `CombatView` lists no blockers for either.

What the seat is asked comes in four forms in the game state:

- `buttons` and `prompt`: answer with the `ok` and `cancel` actions.
- `promptCount` goes up with each prompt the host sends, so a prompt with the same text as the last one is still seen as new. One case keeps its count: the prompt that is up, shown again with the same text while OK is enabled and the bridge has sent no click or answer since it arrived. Forge's `InputAttack` shows the attack prompt twice when it starts, and an action with the first count as `at` was refused as stale. The priority prompt always counts, since the host can pass it for the seat. `waiting` is true from the end of one of the seat's inputs until the host's next prompt, while `prompt` reads "Waiting for ...". `hasPriority` is false while `waiting` is true, since the host's player view can say the seat holds priority for a moment after it passed. Once `gameOver` is true, `prompt` reads "Game over. Winner: <name>" and `waiting`, `priorityPrompt` and `hasPriority` are false. `priorityPrompt` is true while the prompt is the one that offers priority. The host sends prompts and button labels as text in its own language, and the bridge recognises that prompt and the End Turn button by comparing with Forge's English text, as Forge's own clients compare with their translation. Taken from Forge's code (`InputBase`, `VPrompt`); a host in another language has not been run.
- `actionable`: the host's list of cards that can act at this prompt: playable cards with priority, creatures that can attack or block while declaring, mana sources while paying. Each entry is `id` and `name`. It is Forge's highlight hint, so a card missing from it may still be usable.
- `selection`: the prompt accepts cards (`cards`, answered with `selectCard`) or players (`players`, answered with `selectPlayer`). A prompt that takes a spell or ability on the stack as a target, as a counterspell's does, lists those under `stack` with the `id` of the stack entry, answered with `selectStack`. Forge 2.0.16 asks a network client to pick these in its stack view, and a card click at such a prompt is refused. `chosen` lists what is picked so far, and the attacker being blocked while declaring blockers. Picking the card that reaches `max` answers the prompt without OK. Forge sends a prompt and its buttons before its selection. A new prompt with no button enabled is shown once its selection has arrived, or after 250 ms without one, and the seat reads the state from before it until then.
- `pendingDecision`: answer with `/game/decide`. While it is there, `prompt` is the decision's prompt and `waiting` and `priorityPrompt` are false. `choices` holds option indices. For kind `assign`, which splits combat damage or a divided amount, send one number per option in `amounts`, or the same as comma-separated `text`; they must add up to the decision's `amount`. A split that breaks a rule is replaced by the bridge's `default` and a line in `messages` says so. Like `/game/act`, it answers once the host has reacted and gone quiet.

The bridge forgets the game when its connection ends: on `/disconnect`, when the host goes away, and while Forge's client is reconnecting. `inGame` is then false, the prompt is empty and `messages` is cleared. When the client gets its seat back the host sends the game again.

`concede` first cancels an open prompt that selects cards or targets. Forge's target prompt asks again without end once the game is over, and the host's game thread died with a StackOverflowError when a seat conceded with one open.

`match` in the game state says where the match stands: `gamesPerMatch`, `game` (this game's number, from 1), `wins` (games won, by player name) and `over`. `over` is set as a game ends and is true when that game decided the match. All four are what the host sends a client: the game view's `NumGamesInMatch`, `NumPlayedGamesInMatch` and `MatchOver`, and the score text of `GameEventGameOutcome`, which the game log also shows. `wins` is null when that text does not name the players of the game.

Once `gameOver` is true the actions `quit`, `continue` and `newMatch` send Forge's `NextGameDecision`. `continue` starts the next game once every seat has sent it. When the match is over it is refused, as Forge's clients disable Next Game then. `quit` from any seat ends the match for everyone.

The three are refused while a game is running, with an error that says nothing was sent. Forge's host acts on them whenever they arrive (`HostedMatch.addNextGameDecision`): during a game `quit` ends the match for everyone with no result, and `continue` ends the game and starts another once every human player has sent it, which is at once when the other seats are AI. Forge's clients offer them only on the screen that ends a game. A seat that wants to leave a running game concedes first, or disconnects. `continue` and `newMatch` are sent once per finished game, and a second one is refused the same way.

A seat can sideboard between the games of a match. From the second game on, Forge's host asks each player for its main deck while it sets the game up, after every player has continued (`Match.prepareAllZones`, `ProtocolMethod.sideboard`). It sends the main deck and the sideboard as they stand and waits for the answer with no time limit, so the bridge answers at once and the seat gives its change beforehand, with `continue`:

- `match.sideboarding` is true after a game that did not end the match, when the seat has a sideboard or a main deck above the format's minimum. `GET /game/sideboard` then has `open: true`, `main` and `sideboard` as card names with counts, and the limits `minMain` and `maxSideboard`. The sideboard's entries also say what each card is.
- `POST /game/act {action: "continue", in, out}` moves the cards named in `in` from the sideboard to the main deck and those in `out` the other way, one entry per copy. The change is checked first: each card has to be where the seat says it is, the main deck keeps at least `minMain` cards (the format's minimum, or its size now if that is smaller) and the sideboard at most `maxSideboard` (15 in Constructed, no maximum in Limited). These are the limits Forge's host checks. A change that fails is an error and the seat has not continued.
- `continue` without `in` and `out` keeps the deck. After the seat has continued, a `continue` with other cards replaces its choice and one without withdraws it. Neither goes to the host again, which holds the seat's answer. A `continue` that would change nothing is refused.
- The host takes any card a client names in its answer, so the bridge answers only with the seat's own cards. If the decks the host sends do not allow the change after all, the deck stays as it is and a line in `messages` says so.
- The bridge takes the seat's deck at the start of a match from the deck it sent to the lobby, and after that from what the host sends with each sideboard prompt. A seat whose deck the bridge did not send has `sideboarding` false after the first game.

## Test

The tests host a draft and a match in-process and drive the bridge over HTTP. They need Forge's `res` folder as the working directory and they open Forge's network port, so do not run them while a Forge host is running on the same machine.

```
mvn -B test -DskipTests=false -Dforge.jar=<forge jar> -Dforge.home=<folder that holds res>
```

They also record the bridge's responses under `target/agent-fixtures`, which forge-mcp-server uses as test fixtures.

`DraftHost` in the test sources is an older host for drafts, from before `MatchHost` ran events. It hosts a booster draft from one set, starts it when the expected seats are ready, fills the pod with Forge's AI drafters, and then starts the match with the deck its own AI seat drafted. It takes `--port`, `--block`, `--set`, `--pod`, `--timer`, `--seats` and `--no-match`. Run it from the folder that holds `res`, after `mvn test-compile`:

```
java -cp "target/test-classes;target/classes;<forge jar>" forge.agent.DraftHost --port 36743 --block "Magic 2011" --set M11 --pod 4 --timer 60
```

`AgentSoakTest` is off unless asked for. It plays games with random decks on both seats and compares the bridge's game state with the host's own at every prompt. It fails if they disagree, if the host waits on the seat while the bridge shows nothing to answer, or if a card offered in `selection` is refused. It writes `target/agent-soak/report.json`, which also lists the host inputs and decision kinds the games reached. A game takes two to four minutes.

```
mvn -B test -DskipTests=false -Dtest=AgentSoakTest -Dagent.soak.games=3 -Dforge.jar=<forge jar> -Dforge.home=<folder that holds res>
```

## License

GPL-3.0, the same licence as Forge, because the bridge is built on Forge's code. Copyright (c) 2026 Carbon-Based Content LLC. See [LICENSE](LICENSE).
