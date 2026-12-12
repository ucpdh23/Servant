# Servant

Home-automation platform on Eclipse Vert.x (Java + Kotlin). See `README.md` for the product
pitch and `ARCHITECTURE.md` for the full architecture writeup; this file is the quick
reference for working in the code.

## Build & test

```bash
mvn -q -o compile          # fast compile check while iterating
bash scripts/run-tests.sh  # full test suite - see the servant-test skill for why "bash", not ./
bash scripts/run-tests.sh -Dtest=MatterUtilsTest   # a single test class
```

Never run a bare `mvn test` in this sandbox - see `scripts/run-tests.sh` / the `servant-test`
skill for why (sqlite-jdbc's native library doesn't load under Termux/Android without it).

Java 21, Maven. `App.java` picks what to deploy via `App.mode` in the config (`complete`
[default], `security`, `testing` - each a different verticle subset).

## The Action/Event bus, in one page

Every module is a **verticle** (`AbstractServantVerticle` or, for Mongo-backed ones,
`AbstractMongoVerticle`) that talks to the rest of the app only through Vert.x's event bus,
via two enums it declares:

- **Action** (an enum implementing `Action`, listing a payload class per value) - a directed
  request a *caller* sends to *this* verticle. `supportedActions(Actions.values())` in the
  constructor registers them; a method named in snake_case of the enum value
  (`Actions.SWITCH_DEVICE` -> `switch_device(...)`) gets invoked by reflection. A 1-arg method
  `(Bean bean)` gets an automatic empty-OK reply; a 2-arg method `(Bean bean, Message<Object>
  message)` must call `message.reply(...)` itself. Call `publishAction(SomeAction, payload,
  handler)` (request/reply) or the no-handler overloads when nobody needs the result.
- **Event** (an enum in `Events.java`, one payload class per value) - a *broadcast* fact,
  published with `publishEvent(Events.SOME_EVENT, payload)`. Every verticle that called
  `supportedEvents(Events.SOME_EVENT)` receives it via a `some_event(...)` method (same
  snake_case convention) - including the verticle that published it, if it subscribed to its
  own event. This is the standard way to react to something without the publisher deciding
  what should happen (see `MatterVerticle`: `handleEvent`/`handleNodeEvent` publish
  `MATTER_SWITCH_TRIGGERED` unconditionally; `matter_switch_triggered` decides what to do about
  it, config-driven, and fires an `Action` back at `switch_device`).

**When building a new "X triggers Y" feature: model it as Event-out / Action-in, not as a
direct Java method call between verticles** - this was an explicit, firm requirement from the
project owner when the Matter button automation was built, not just a style preference.

A verticle's event-bus address comes from its package name (`resolveVerticleName`), e.g. an
`Action` enum under `es.xan.servantv3.shoppinglist` resolves to `shoppinglist.verticle`.

## Conventions

- Convention over configuration throughout: method names mirror enum value names in
  snake_case; package name decides the event-bus address.
- Config is read per-verticle by class simple name from the root JSON config
  (`Vertx.currentContext().config().getJsonObject("MatterVerticle")`, etc). Real production
  config (`app.json`, credentials, device IDs/rooms) lives outside this repo, on the Pi.
- Pure, I/O-free logic goes in a `*Utils` class next to the verticle (`MatterUtils`,
  `ProductivityUtils`, `SensorReadingUtils`...) specifically so it's unit-testable without a
  deployed Vert.x instance or a real external connection (WebSocket/MongoDB/SQLite).
- Most verticle tests instantiate the class directly (`new MatterVerticle()`) and call its
  package-private methods - no Vert.x deployment needed, since `vertx`/the event bus are only
  touched by `publishEvent`/`publishAction`. A test that *does* need those (e.g. an
  Event-published-and-self-consumed round trip) deploys for real with `@RunWith
  (VertxUnitRunner.class)` + `vertx.deployVerticle(...)` - see `WhiteboardTest` (simplest
  example) or `MatterVerticleAutomationTest` (event/action round trip, with a package-private
  `AtomicInteger` counter the test polls to confirm the action fired).
- No dead code / half-finished abstractions: when a trigger mechanism turns out wrong (as
  happened twice building the Matter button automation - first `attribute_updated`, then
  `node_event`), the old pure helper and its tests get deleted, not left "just in case".

## Workflow with the project owner

- Never `git commit` or `git push` without an explicit go-ahead in that turn (e.g. "sí, hazlo")
  - a prior green test run or an earlier approval does not carry over to a new change.
  - Exception: once given a go-ahead that explicitly covers "when done" ("cuando termines, si
    está todo ok, commit y push"), act on it without asking again for that specific change.
- The owner mostly writes in Spanish; match that in explanations back to them. Code, comments,
  commit messages and this file stay in English, matching the existing codebase.
- Real devices (Matter nodes, Zigbee sensors, the matter-server) live on a Raspberry Pi outside
  this sandbox - verify logic with unit tests here, but final confirmation (a button press, a
  sensor placement, a device's real endpoint_id) is always the owner's to do and report back.
