# Building and testing

## Build

```
mvn -B package -Dforge.jar=<absolute path to the Forge jar-with-dependencies>
```

This writes `target/forge-agent-bridge-0.1.12.jar`. The jar reports the version in `pom.xml`. A prerelease passes its own with `-Dbridge.version=<version>`.

That builds for Forge 2.0.17, so far a daily snapshot. For the 2.0.16 release add `-Dforge.api=2.0.16`. The Forge calls that differ between the two are in `src/forge-2.0.16` and `src/forge-2.0.17`.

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
