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

For another Forge version, build from source as [Building and testing](docs/developing.md) describes.

## Run

From the folder that holds Forge's `res` (in a source checkout, `forge-gui`), with the bridge jar first on the classpath. Use `;` between the jars on Windows and `:` elsewhere.

```
java -Djava.awt.headless=true -Dfile.encoding=UTF-8 -Dio.netty.tryReflectionSetAccessible=true -Xmx2048m -cp "<bridge jar>;<forge jar>" forge.agent.AgentMain --port 36744
```

It prints `AGENT_BRIDGE_READY port=36744 forge=<Forge build> bridge=<version>` once the card database has loaded, about 30 to 40 seconds. The Forge build is the one in Forge's jar, such as `2.0.17-SNAPSHOT-12.18` for a daily snapshot.

With `--exit-with-parent` the bridge exits when the process that started it ends, including when that process is killed. A program that spawns the bridge passes it so the bridge does not stay behind on its port. It watches its direct parent. When a shell starts `java`, that is the shell. With no parent left when it starts, it exits at once.

## Host a game

`MatchHost`, in the same jar, is a Forge host with no window and no seat of its own. People join it from a Forge desktop or mobile client, and bridge seats join it as they join any host.

```
java -Djava.awt.headless=true -Dfile.encoding=UTF-8 -Dio.netty.tryReflectionSetAccessible=true -Xmx2048m -cp "<bridge jar>;<forge jar>" forge.agent.MatchHost --port 36743 --seats 2
```

It prints `MATCH_HOST_READY port=36743 games=1 forge=<Forge build> bridge=<version>` once the card database has loaded, and tells each player who joins which Forge build it runs, since every player needs the same one. It listens on every network interface and has no password, so host on a network you trust. [Hosting](docs/hosting.md) has the rest: AI seats, best-of-three matches, draft and sealed events, two-player drafts on a web page, and a copilot view.

## More

- [Hosting](docs/hosting.md): every `MatchHost` option, events, the draft page and what has been run.
- [HTTP API](docs/http-api.md): the routes, auto-pass, stops and yields, and auto-join.
- [Building and testing](docs/developing.md): building against a Forge version and running the tests.

## License

GPL-3.0, the same licence as Forge, because the bridge is built on Forge's code. Copyright (c) 2026 Carbon-Based Content LLC. See [LICENSE](LICENSE).
