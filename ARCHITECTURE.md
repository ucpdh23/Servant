Arquitectura del proyecto "Servant"

Resumen
-------
Servant es una plataforma modular de asistente doméstico construida sobre Eclipse Vert.x. Está pensada como un conjunto de verticles (microservicios JVM ligeros) que se comunican de forma asíncrona mediante el Event Bus de Vert.x usando "acciones" (Action) y "eventos" (Event). Incluye integración con bases de datos (MongoDB, Neo4j, SQLite), protocolos IoT (MQTT, Zigbee2MQTT), Web (HTTP/SSE/SockJS) y capacidades MCP (Model Context Protocol) para integrarse con sistemas de agentes/LLM.

Componentes principales
----------------------
- App (src/main/java/es/xan/servantv3/App.java)
  - Punto de entrada: inicializa DB local (SQLite), despliega verticles según modo de ejecución y abre un puente TCP del Event Bus (puerto 7000).

- Verticles
  - Cada módulo es un verticle (clases que extienden AbstractServantVerticle o AbstractMongoVerticle). Lista completa a fecha de este documento (todas bajo es.xan.servantv3.*, Java salvo donde se indica Kotlin):
    - **Entrada/salida humana**: ParrotVerticle (Telegram/GTalk), STSVerticle (NLP/Rules), BrainVerticle (chatbot LLM), ScrumLeaderVerticle (Kotlin, orquesta chatbot/agentes), BossMessageVerticle (notificaciones al "boss")
    - **Web**: WebServerVerticle (Kotlin: HTTP, SSE, SockJS), MCPVerticle (servidor MCP)
    - **Hogar/IoT**: MqttVerticle, MatterVerticle (Matter/Thread, ver sección dedicada), ThermostatVerticle, LampVerticle, OutletVerticle (Kotlin) + OutletAgentVerticle (Kotlin), SensorVerticle (Kotlin), TemperatureVerticle, HomeVerticle, NightModeVerticle (Kotlin), SecurityModeVerticle (Kotlin), NetworkVerticle (Kotlin)
    - **Productividad/datos**: ShoppingListVerticle, CalendarVerticle, ProductivityVerticle (Hacker News), KnowledgeVerticle, WhiteboardVerticle, FolderVerticle, RoadVerticle, WeatherVerticle, EventsprocessorVerticle
    - **Integraciones externas**: GithubVerticle (Kotlin), AzureDevOpsVerticle (Kotlin), AWSVerticle, Neo4jVerticle, OpenIAVerticle, PiVerticle
    - **Desarrollo asistido por agentes**: ScrumMasterVerticle (Kotlin, buildgentic)

- Framework base
  - AbstractServantVerticle
    - Mapeo automático entre "Action/Event enums" y métodos Java/Kotlin por nombre. Si un verticle declara soportar acciones/ eventos, AbstractServantVerticle registra consumidores en el Event Bus y despacha llamadas a métodos.
    - Utilities para publicar acciones y eventos (publishAction, publishEvent, publishRawAction, etc.).
  - AbstractMongoVerticle
    - Extensión que añade cliente MongoDB compartido y helpers para save/query/aggregation.
  - State machine / Agent (src/main/kotlin/es/xan/servantv3/api/StateMachine.kt)
    - Implementación de máquinas de estados para comportamientos complejos dentro de verticles. Permite transiciones condicionadas, timeouts y publicación de acciones desde estados.

Puntos de entrada
-----------------
Esta sección describe los canales por los que usuario/sistemas externos pueden entrar en la plataforma y cómo se procesan los mensajes entrantes.

1) Parrot (canal humano — Telegram / GTalk)
- Componente: ParrotVerticle (src/main/java/es/xan/servantv3/parrot/ParrotVerticle.java)
- Servicios: TelegramService (Telegram) y GTalkService (XMPP, parcialmente implementado).
- Qué hace: actúa como el principal punto de interacción humano-sistema mediante chat. TelegramService registra un bot, mantiene un mapa "conversations" (config) que asocia chatId ↔ usuario lógico, y entrega actualizaciones a ParrotVerticle.
- Tipos de entrada soportados:
  - Texto: se publica un evento Events.PARROT_MESSAGE_RECEIVED con payload ParrotMessageReceived(user, message).
  - Archivos / Fotos: ParrotUtils descarga la foto y Parrot publica Events.PARROT_FILE_RECEIVED (VideoMessage con filepath/caption).
  - Mensajes de voz: TelegramService descarga el audio, ParrotUtils lo convierte a mp3 y transcribe vía Wit.ai; el texto resultante se trata como mensaje de texto.
- Eventos emitidos por ParrotVerticle:
  - PARRONT_AVAILABLE (evento de disponibilidad al arrancar)
  - PARROT_MESSAGE_RECEIVED
  - PARROT_FILE_RECEIVED
- Acciones expuestas por ParrotVerticle (para que otros verticles puedan responder al usuario):
  - CREATE_CHAT(OpenChat)
  - SEND(TextMessage)
  - SEND_VIDEO(VideoMessage)
  (AbstractServantVerticle mapea los métodos create_chat, send, send_video)

2) STS (Sistema de Transformación Semántica)
- Componente: STSVerticle (src/main/java/es/xan/servantv3/brain/STSVerticle.java)
- Qué hace: consume los eventos generados por Parrot (principalmente PARROT_MESSAGE_RECEIVED). Mantiene un UserContext cacheado por usuario (incluye el campo "attention" que representa el modo o contexto activo del usuario, p.ej. "Chatbot" o "Shopping").
- Pipeline de procesamiento:
  1. STS recibe ParrotMessageReceived.
  2. Llama OperationFacade.translate(text, userContext), que:
     - Extrae información temporal (TimeFactory) para delays o programación.
     - Recorre Rules (es.xan.servantv3.brain.nlp.Rules) y aplica sus predicados (predicates) para encontrar una regla que coincida.
     - Si encuentra una regla, construye un payload usando la función asociada y asigna la acción destino (Action enum de otro verticle).
  3. Si hay una acción mapeada:
     - STS publica la acción correspondiente con el payload. Si la operación produce una respuesta inmediata, STS reencamina la respuesta al usuario mediante ParrotVerticle.Actions.SEND.
     - Muchas reglas incluyen una función de post-procesado (getResponseProcessor) que transforma la respuesta del verticle destino en el texto final para el usuario.
  4. Si no hay una regla coincidente, STS delega la interacción al componente de chatbot agente publicando ScrumLeaderVerticle.Actions.INVOKE_CHATBOT con un Chatbot message.
- Importante: las reglas pueden establecer o leer el contexto de usuario (userContext.setAttention("Chatbot") o "Shopping"). Esto define modos conversacionales.

3) Modos / "attention"
- UserContext almacena un campo "attention" por usuario (UserContext.setAttention/getAttention).
- Reglas usan predicados como isContext("Chatbot") o isContext("Shopping") para activar comportamiento dependiente del modo.
  - START_CHATBOT y END_CHATBOT (Rules) colocan/quitan la atención "Chatbot".
  - START_SHOPPING_LIST, CONTINUE_SHOPPING_LIST, END_SHOPPING_LIST y ADD_TO_SHOPPING_LIST usan la atención "Shopping" para gestionar la lista de la compra en modo conversacional.
- En resumen: el flujo conversacional soporta modos (chatbot vs. gestión de lista) que cambian cómo se interpretan los mensajes.

4) Chatbot agente y herramientas IA
- Si STS no detecta una acción explícita por Rules, se publica un mensaje para invocar el chatbot agente (ScrumLeaderVerticle / BrainVerticle según configuración).
- BrainVerticle crea sesiones LLM (LlmAgent) y usa herramientas (MCP tools, A2A agents) para procesar conversaciones más complejas. Las respuestas del agente se devuelven al usuario final vía ParrotVerticle.Actions.SEND.

5) Otros puntos de entrada importantes
- WebServerVerticle: HTTP endpoints, SSE y SockJS (/eventbus/*). Clientes web pueden enviar/recibir eventos y usar SSE para recibir notificaciones.
- MCPVerticle: exposición de herramientas MCP que agentes externos/LLMs pueden invocar. Estas herramientas traducen llamadas a acciones internas y devuelven resultados estructurados.
- Puente TCP EventBus (App): puerto 7000 expone el Event Bus para clientes remotos que quieran publicar acciones/eventos directamente.
- MQTT (MqttVerticle): entrada desde dispositivos IoT (sensores/actuadores) a través de un broker MQTT.

Comunicación interna
--------------------
- Event Bus (Vert.x)
  - Mecanismo principal para comunicación entre verticles.
  - Acciones: mensaje dirigido a la "cola" del verticle destino (ej. "shoppinglist.verticle") con un JSON { action: "NAME", bean: {...} }.
  - Eventos: publicados en una dirección genérica (Constant.EVENT == "event") y contienen { action: "NAME", bean: {...} }.
  - Mapeo de nombres: resolveVerticleName extrae el nombre del paquete/enum para determinar la dirección del event bus (ej: Actions enums en package *.shoppinglist.* → "shoppinglist.verticle").

- Puente TCP del Event Bus
  - App inicializa TcpEventBusBridge escuchando en el puerto 7000 para permitir conexiones remotas al event bus.

- WebSockets / SockJS / SSE
  - WebServerVerticle monta rutas HTTP y puente SockJS en /eventbus/* para clientes JS.
  - SSE (Server-Sent Events) para empujar eventos MCP u otros mensajes al navegador.

MCP (Model Context Protocol)
----------------------------
- MCPVerticle implementa un proveedor de transporte para el servidor MCP (io.modelcontextprotocol.server).
- Cada tool MCP es, 1:1, una entrada de `Rules` (es.xan.servantv3.brain.nlp.Rules) registrada con `addTool(asyncServer, Rules.XXX)`: nombre = `rule.name()`, descripción = `rule.getHelpMessage()`, JSON schema derivado automáticamente de la clase de payload de la acción (SchemaConverter). La invocación hace `publishAction(action, arguments, handler)` y formatea la respuesta con `rule.getResponseProcessor()`.
  - Importante: esto usa un timeout de event-bus corto/por defecto, no la lambda de parsing NLP de la regla (esa solo se ejecuta desde Telegram). Por eso una Action que tarda (p.ej. generar un resumen con LLM) necesita una variante asíncrona dedicada (ver ProductivityVerticle más abajo) en vez de reutilizar la síncrona con timeout largo que usa el endpoint web.
  - Tools registradas actualmente: TEMPERATURE, TEMPERATURE_AGGREGATION, SHOW_SHOPPING, ADD_TO_SHOPPING_LIST, SHOW_SHOPPING_HISTORY, SHOW_SHOPPING_BY_DATE, NEXT_EVENTS, NOTIFY_BOSS, HN_SEARCH, HN_GET_SUMMARY, HN_GENERATE_SUMMARY.
  - Las reglas de Matter (MATTER_ON/OFF/STATUS/HISTORY/LIST) todavía no están expuestas como tools MCP.
- Sirve de interfaz entre agentes/LLMs y las capacidades internas (shopping list, temperatura, notificaciones, etc.). El propio chatbot interno (BrainVerticle, ver más abajo) consume estas mismas tools vía su propio endpoint MCP.

Matter / Thread (MatterVerticle)
---------------------------------
- Cliente del matter-server (ghcr.io/matter-js/matterjs-server) por WebSocket (`ws://host:port/ws`, protocolo tipo python-matter-server): `{"message_id","command","args"}` para peticiones, `{"message_id","result"}`/`{"message_id","error_code",...}` para respuestas, y eventos push sin message_id.
- Dos formas de evento push confirmadas contra el matter-server real:
  - `{"event":"attribute_updated","data":[nodeId,"endpoint/cluster/attribute",value]}` - usado para OnOff, Temperature/Humidity/CO2 (catalogados en MatterUtils.CATALOG) y como fallback genérico (se persiste en `matter_readings` aunque el clúster no esté catalogado).
  - `{"event":"node_event","data":{"node_id","endpoint_id","cluster_id","event_id",...}}` - usado por el clúster Switch (59, mandos/botones tipo IKEA BILRESA). `event_id`: 1=InitialPress, 2=LongPress, 3=ShortRelease, 4=LongRelease, 5=MultiPressOngoing, 6=MultiPressComplete. Solo InitialPress dispara una automatización (es el único que ocurre exactamente una vez por pulsación, sea corta o larga).
- "devices" en la config (`MatterVerticle.devices`) mapea un nombre corto a `{nodeId, endpointId, room?}`; `room` opcional hace que las lecturas catalogadas de ese dispositivo también se escriban en la tabla unificada `sensor_readings` (ver sección siguiente).
- "automations" en la config dispara Actions a partir de pulsaciones de botón (clúster Switch), ver siguiente sección - es el único sitio de la plataforma donde un verticle publica y consume su propio Event.

Patrón: automatizaciones vía Events + Actions (no llamadas directas)
----------------------------------------------------------------------
Cuando una automatización necesita "al ocurrir X en un verticle, haz Y en otro (o el mismo) verticle", el patrón establecido en este proyecto - requisito explícito, no solo preferencia de estilo - es:

1. El verticle que detecta el hecho publica un **Event** sin decidir nada (`publishEvent(Events.ALGO_PASO, payload)`), igual que `Events.WATER_LEAK_STATUS_CHANGED` o `Events.HN_SUMMARY_READY`.
2. Cualquier verticle interesado (incluido el mismo que publicó, vía `supportedEvents(...)` en su constructor - `publishEvent` hace un `publish()` de broadcast, no un envío dirigido) reacciona en un método `algo_paso(Payload)` y decide, normalmente mirando config, si dispara una **Action** (`publishAction(Actions.HAZ_ALGO, payload, handler)`).

Ejemplo real: `MatterVerticle` publica `Events.MATTER_SWITCH_TRIGGERED` (DTO `MatterTrigger`) desde `handleNodeEvent` ante cualquier InitialPress del clúster Switch; se autoconsume en `matter_switch_triggered`, que mira `mConfig.getJsonArray("automations")` (matching puro en `MatterUtils.findMatchingAutomations`, testable sin WebSocket) y dispara `Actions.SWITCH_DEVICE` reutilizando `switch_device` tal cual - con su confirmación de estado real incluida gratis, sin código WebSocket nuevo. Precedente más elaborado (con máquina de estados) para mandos físicos: `Events.REMOTE_CONTROL` publicado por `MqttRules`, consumido por `NightModeVerticle`.

Persistencia unificada de sensores (sensor_readings)
------------------------------------------------------
- Tabla SQLite `sensor_readings (room, metric, value, unit, source, timestamp)`, gestionada por la clase pura `es.xan.servantv3.sensors.SensorReadingUtils` (`ensureTable`/`insertReading`/`querySeries`) - pensada para consultar/graficar sin importar la tecnología de origen.
- Alimentada por dos sitios, de forma puramente aditiva (no sustituye los almacenes previos por tecnología):
  - `TemperatureVerticle.onSaved()` (RF/Zigbee vía MQTT, Mongo) - metric="temperature", source="mqtt", tras su throttle de 45s/habitación existente.
  - `MatterVerticle.handleEvent` - solo para atributos catalogados con confianza (`MatterUtils.scaledValue/metricOf/unitOf`) y solo si el dispositivo origen tiene `"room"` configurado; source="matter".
- Pendiente (no implementado): sustituir las tools MCP TEMPERATURE/TEMPERATURE_AGGREGATION (hoy solo Mongo) por una única tool respaldada por `sensor_readings`.

Chatbot interno (BrainVerticle)
---------------------------------
- Implementación real del chatbot (no un sistema externo): Google ADK (`LlmAgent`, agente "servant_assistant") envolviendo un `OpenAiChatModel` (API compatible con OpenAI) de langchain4j, cargado con las tools MCP del propio MCPVerticle de este proceso (vía `McpToolset`/SSE) más un `A2ATool`. Se construye una vez, ~15s después de `start()`.
- Activación desde Telegram: "comenzar chatbot" → `userContext.setAttention("Chatbot")` (ver Rules.START_CHATBOT); mientras esa atención esté activa, cada mensaje se enruta a `Actions.PROCESS_MESSAGE`.
- `process_message` antepone la fecha/hora real (`LocalDateTime.now()`) a cada mensaje, recalculada en cada turno (nunca baked en la instrucción estática del agente, que se construye una sola vez al arrancar y quedaría desactualizada en un proceso de larga duración) - corrige un bug real donde el LLM asumía una fecha fija y desalineaba búsquedas "de hoy/ayer".
- Generación de resumen de Hacker News: `ProductivityVerticle.REQUEST_SUMMARY_ASYNC` (ack inmediato + `Events.HN_SUMMARY_READY` al terminar, consumido por `HomeVerticle` para notificar al boss) es la variante usada tanto desde MCP (`HN_GENERATE_SUMMARY`) como desde el chatbot, precisamente para no necesitar el timeout largo de 10 minutos que sí usa el endpoint web síncrono (`SUMMARIZE_HN_COMMENTS`).

Desarrollo y testing
---------------------
- `bash scripts/run-tests.sh` (no `mvn test` directo) - ver el skill `servant-test` y el propio script: en este sandbox Termux/Android hace falta un workaround para la librería nativa de sqlite-jdbc; en cualquier otra máquina es un passthrough transparente a `mvn test`.
- Patrón de testabilidad: lógica pura (sin I/O) vive en una clase `*Utils` junto al verticle (`MatterUtils`, `SensorReadingUtils`, `ProductivityUtils`...) específicamente para poder testearla sin desplegar Vert.x ni abrir conexiones reales.
- La mayoría de tests de verticle instancian la clase directamente (`new MatterVerticle()`) sin desplegar - válido mientras el código bajo test no llame a `publishEvent`/`publishAction` (que necesitan `vertx` real). Cuando sí hace falta (confirmar un ciclo Event→Action de principio a fin), se despliega de verdad con `@RunWith(VertxUnitRunner.class)` + `vertx.deployVerticle(...)` (ver `WhiteboardTest` como ejemplo mínimo, `MatterVerticleAutomationTest` como ejemplo con un contador `AtomicInteger` package-private que el test sondea).

Persistencia
------------
- SQLite
  - App crea/abre sample.db vía JDBC (Driver org.sqlite.JDBC). Parece usarse para datos locales o caché.

- MongoDB
  - AbstractMongoVerticle crea un MongoClient compartido usando la sección "mongodb" del fichero de configuración.
  - Verticles como Temperature y Eventsprocessor extienden AbstractMongoVerticle para guardar/consultar datos.

- Neo4j
  - Existe Neo4jVerticle con integración hacia una base de grafos (configurable en conf.json).

Integraciones externas
----------------------
- MQTT (MqttVerticle): ingesta y publicación de mensajes IoT.
- OpenAI / OpenIA (OpenIAVerticle): integración con APIs LLM (clave en conf).
- Telegram / ParrotVerticle: interfaz de chat/bot (parrot module).
- GitHub / Azure DevOps (AzureDevOpsVerticle, GithubVerticle).
- Google Calendar (CalendarVerticle) para programación y triggers.
- AWS (AWSVerticle) y otras integraciones incluidas.

Configuración
-------------
- Archivo principal de configuración: src/main/conf/conf.json
  - Define parámetros para verticles (puertos HTTP, credenciales OpenAI, MongoDB URI, Neo4j, etc.).
- App lee configuraciones por nombre de verticle (Vertx.currentContext().config()).

Despliegue y ejecución
----------------------
- Requisitos: Java 21, Maven.
- Build: mvn compile (o mvn package).
- Ejecución: arrancar vertx con la clase App o usar el empaquetado producido por Maven. App despliega los verticles según el parámetro "App.mode" en la configuración (complete, security, testing).
- Puertos/Endpoints importantes:
  - HTTP: por defecto WebServerVerticle.port (conf.json)
  - Event Bus TCP: 7000 (bridge)
  - WebSocket/SockJS: /eventbus/*

Extensibilidad (cómo añadir nuevas funcionalidades)
--------------------------------------------------
1. Crear un nuevo verticle que extienda AbstractServantVerticle o AbstractMongoVerticle.
2. Declarar el nombre del verticle (usar el mismo patrón de paquetes para que resolveVerticleName produzca <modulo>.verticle).
3. Definir un enum que implemente Action y listar los payload classes si procede.
4. En el constructor del verticle llamar supportedActions(...) y/o supportedEvents(...).
5. Añadir métodos públicos cuyo nombre coincida con la acción/ evento en minúsculas. AbstractServantVerticle enlazará automáticamente.
6. Desplegar el verticle desde App.java (añadir vertx.deployVerticle) o desplegar dinámicamente según configuración.

Patrones y convenciones
----------------------
- Convention over configuration: mapeo por nombres (acciones → métodos) y paquetes → direcciones del event bus.
- Separación por responsabilidades: cada verticle encapsula un dominio (temperatura, calendario, shopping list, etc.).
- State machines para lógica compleja: usar Agent/AgentState para workflows con transiciones/tiempos.

Diagramas (texto)
------------------
- Cliente Web (SSE/SockJS/HTTP) ↔ WebServerVerticle ↔ Event Bus ↔ Verticles (shoppinglist, mqtt, thermostat, etc.) ↔ Persistencia (MongoDB/Neo4j/SQLite)
- MCP Client ↔ MCPVerticle (tools) ↔ Event Bus ↔ Verticles
- Dispositivos IoT ↔ MQTT Broker ↔ MqttVerticle ↔ Event Bus

Archivos relevantes
------------------
- src/main/java/es/xan/servantv3/App.java (inicio, despliegue verticles, bridge TCP Event Bus)
- src/main/java/es/xan/servantv3/AbstractServantVerticle.java (core dispatcher de acciones/eventos)
- src/main/java/es/xan/servantv3/AbstractMongoVerticle.java (helpers MongoDB)
- src/main/kotlin/es/xan/servantv3/api/StateMachine.kt (Agente / state machine)
- src/main/kotlin/es/xan/servantv3/webservice/WebServerVerticle.kt (HTTP, SSE, SockJS)
- src/main/java/es/xan/servantv3/mcp/MCPVerticle.java (MCP server integration)
- src/main/java/es/xan/servantv3/matter/MatterVerticle.java (Matter/Thread, automatizaciones Event+Action)
- src/main/java/es/xan/servantv3/sensors/SensorReadingUtils.java (tabla unificada sensor_readings)
- src/main/java/es/xan/servantv3/brain/BrainVerticle.java (chatbot LLM real)
- src/main/java/es/xan/servantv3/brain/nlp/Rules.java (reglas NLP Telegram + definición de tools MCP)
- scripts/run-tests.sh (ejecutar tests, con el workaround de sqlite-jdbc en Termux/Android)
- src/main/conf/conf.json (configuración)

Pendiente / próximos pasos conocidos
-------------------------------------
- Sustituir las tools MCP TEMPERATURE/TEMPERATURE_AGGREGATION (solo Mongo) por una única tool respaldada por `sensor_readings`.
- Verificación real en el Raspberry Pi de cada cambio hecho sobre Matter (endpoint_id reales, forma de evento) antes de asumir que una automatización funciona - este repo no tiene acceso al matter-server real.
- Documentar el contrato de acciones y eventos (nombres, payloads) para cada módulo que todavía no lo tenga en su propio javadoc.
- Diagramas (PlantUML) de los flujos más importantes: inicio → despliegue → comunicación entre módulos.
