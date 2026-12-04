# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Run Commands

```bash
# Compile
mvn compile

# Build fat JAR (all dependencies bundled)
mvn package

# Run via fat JAR (requires config.json one level above)
java -jar target/servantV3-0.0.1-SNAPSHOT-fat.jar

# Run tests
mvn test

# Run a single test class
mvn test -Dtest=SchedulerTest

# Run a single test method
mvn test -Dtest=TimeFactoryTest#testMethod
```

The fat JAR is built by `maven-shade-plugin` and output to `target/servantV3-0.0.1-SNAPSHOT-fat.jar`. The main entry point is `io.vertx.core.Launcher` with main verticle `es.xan.servantv3.App`.

## Architecture Overview

Servant is a home automation platform built on **Eclipse Vert.x 4.5** (Java 21 + Kotlin). Every subsystem is a **Verticle** — an isolated concurrent unit communicating exclusively through the Vert.x event bus.

### Core Abstraction: `AbstractServantVerticle`

All subsystem verticles extend `AbstractServantVerticle` (itself extends `AbstractVerticle`). The base class provides:

- **Action routing**: In each verticle constructor, call `supportedActions(Actions.values())`. The framework uses reflection to map each `Action` enum value by name to a `public void action_name_lowercase(...)` method on the verticle.
- **Event routing**: Call `supportedEvents(Events...)` to subscribe. Handler methods must match the event name in lowercase.
- **State machine support**: Optionally call `registerStateMachine(AgentState)` to route all incoming actions/events through an `Agent` state machine instead of direct method dispatch.

### Actions & Events

- **`Action`** (interface): Implemented by inner `Actions` enums inside each verticle. Each enum value declares a payload `Class<?>`. Action names map to handler methods by lowercasing the enum name.
- **`Events`** (global enum): System-wide events (`TEMPERATURE_RECEIVED`, `PERSON_AT_HOME`, etc.) broadcast on the `"event"` bus address. Any verticle may subscribe.
- **`Constant`**: Holds all verticle bus addresses (e.g., `"brain.verticle"`, `"mqtt.verticle"`). The address is derived from the class name pattern `.*([^.]*)Verticle.` → `lowercaseName.verticle`.

### Adding a New Verticle

1. Create `XxxVerticle extends AbstractServantVerticle` with constructor calling `super(Constant.XXX_VERTICLE)` and `supportedActions(Actions.values())`.
2. Define an inner `enum Actions implements Action` with payload classes.
3. Implement `public void action_name(PayloadType bean, Message<Object> msg)` methods (0–2 params).
4. Add the constant to `Constant.java`.
5. Deploy it in `App.initializeVerticles()`.

### Key Subsystems

| Package | Verticle | Purpose |
|---|---|---|
| `brain` | `BrainVerticle` | LLM agent (Google ADK + LangChain4j + OpenAI) — processes Telegram chatbot messages |
| `brain` | `STSVerticle` | NLP dispatcher — routes natural language messages to `Rules` actions |
| `mcp` | `MCPVerticle` | MCP server (Java SDK) — exposes Servant actions as MCP tools |
| `parrot` | `ParrotVerticle` | Telegram bot interface — receives/sends user messages |
| `mqtt` | `MqttVerticle` | MQTT bridge for IoT sensors/actuators (Zigbee2MQTT) |
| `temperature` | `TemperatureVerticle` | Temperature data from sensors, stored in MongoDB |
| `thermostat` | `ThermostatVerticle` | Boiler/heating control |
| `homeautomation` | `HomeVerticle` | Home status, door monitoring, person presence |
| `shoppinglist` | `ShoppingListVerticle` | Shopping list management |
| `calendar` | `CalendarVerticle` | Google Calendar integration |
| `pi` | `PiVerticle` | Raspberry Pi coding agent via MQTT |
| `brain/a2a` | `RemoteA2AAgent` | Agent-to-Agent (A2A) protocol integration |

### NLP Rule System (`brain/nlp/Rules.java`)

`Rules` is a central enum where each entry maps a natural language pattern to a Vert.x action. Each rule has:
- A predicate (keyword matching via `messageContains`, `messageStartsWith`, context checks)
- A function to extract a payload bean from tokens
- A response processor function
- A help string (also exposed as MCP tool description)

`STSVerticle` processes incoming Telegram messages through `Rules` to dispatch the matching action on the event bus.

### MCP Server

`MCPVerticle` implements `McpServerTransportProvider` and exposes selected `Rules` entries as MCP tools. The tool schema is auto-generated from the action's payload class via `SchemaConverter`. Transport is SSE-based via `WebServerVerticle`.

### Deployment Modes

`App.java` reads `config.App.mode` to determine which verticles to deploy:
- `complete` (default): all verticles
- `security`: security-focused subset
- `testing`: minimal set for development

### Configuration

`src/main/conf/conf.json` is the template. The actual runtime config is `config.json` (one directory above the fat JAR). Each verticle reads its own section from the config by class name (e.g., `BrainVerticle` reads `config.getJsonObject("BrainVerticle")`).

`BrainVerticle` config keys: `model`, `secret` (OpenAI API key), `mcpServerUrl`, `managerA2AHost`, `users` (array of `{email}`).

### Data Layer

- **MongoDB**: Used by `TemperatureVerticle`, `AbstractMongoVerticle`-based verticles.
- **SQLite** (`sample.db`): Initialized in `App.initializeLocalDatabase()`, used for audit/historical logs.
- **Neo4j**: Via `Neo4jVerticle`.

### Inter-Verticle Communication Pattern

```java
// Fire-and-forget
publishAction(SomeVerticle.Actions.DO_THING, new PayloadBean(...));

// Request-reply
publishAction(SomeVerticle.Actions.DO_THING, bean, reply -> {
    if (reply.succeeded()) { /* handle */ }
});

// Publish system event
publishEvent(Events.TEMPERATURE_RECEIVED, temperatureBean);
```
