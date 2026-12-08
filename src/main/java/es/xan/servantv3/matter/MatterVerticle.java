package es.xan.servantv3.matter;

import es.xan.servantv3.AbstractServantVerticle;
import es.xan.servantv3.Action;
import es.xan.servantv3.App;
import es.xan.servantv3.Constant;
import es.xan.servantv3.MessageBuilder;
import es.xan.servantv3.messages.MatterDeviceRequest;
import es.xan.servantv3.messages.MatterSwitchRequest;
import es.xan.servantv3.sensors.SensorReadingUtils;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.Message;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.WebSocket;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Client for the matter-server (ghcr.io/matter-js/matterjs-server), reached over its WebSocket
 * API at ws://host:port/ws (python-matter-server compatible), to switch already-commissioned
 * Matter/Thread devices on/off and read their last known OnOff state.
 *
 * Device names (used from Telegram, see Rules.MATTER_*) are resolved against the "devices"
 * block of this verticle's own config, which maps a short name to the device's Matter nodeId
 * and endpointId (both visible in the matter-server's own dashboard):
 *
 * "MatterVerticle": {
 *   "host": "localhost",
 *   "port": 5580,
 *   "devices": {
 *     "enchufe_salon": { "nodeId": 1, "endpointId": 1 },
 *     "alpstuga": { "nodeId": 26, "endpointId": 1, "room": "cocina" }
 *   }
 * }
 *
 * "room" is optional: when present, any catalogued attribute (see MatterUtils) read from that
 * device is also written to the shared sensor_readings table (see SensorReadingUtils), so it
 * can be looked up the same way as RF/Zigbee temperature readings regardless of technology.
 */
public class MatterVerticle extends AbstractServantVerticle {

    private static final Logger LOGGER = LoggerFactory.getLogger(MatterVerticle.class);

    // Only "on" is shown in the matter-server docs; "off" is assumed symmetric. If real-world
    // testing shows otherwise (e.g. "On"/"Off"), only these two constants need to change.
    private static final String ON_COMMAND = "on";
    private static final String OFF_COMMAND = "off";

    private static final int ONOFF_CLUSTER_ID = 6;
    private static final int ONOFF_ATTRIBUTE_ID = 0;

    private static final long COMMAND_TIMEOUT_MS = 10000;
    private static final long RECONNECT_DELAY_MS = 10000;

    // Package-private so tests can inject a "devices" config directly without going through start().
    JsonObject mConfig = new JsonObject();
    private WebSocket mSocket;

    private final AtomicLong mMessageIdSequence = new AtomicLong();
    final Map<String, Promise<JsonObject>> mPending = new ConcurrentHashMap<>();

    // Last known OnOff state per device, keyed by "nodeId/endpointId". Fed only by
    // attribute_updated events (see handleEvent); starts empty/unknown until the first one
    // arrives after start_listening.
    final Map<String, Boolean> mOnOffState = new ConcurrentHashMap<>();

    // Last known value of every other attribute seen, keyed by "nodeId/endpointId/clusterId/attributeId",
    // for a fast "estado" without touching the database. See MatterUtils for the persisted history.
    final Map<String, Object> mLastReading = new ConcurrentHashMap<>();

    public MatterVerticle() throws SQLException {
        super(Constant.MATTER_VERTICLE);

        initializeTable();
        SensorReadingUtils.ensureTable(App.connection);

        supportedActions(Actions.values());
    }

    private void initializeTable() throws SQLException {
        try (Statement statement = App.connection.createStatement()) {
            statement.executeUpdate("create table if not exists matter_readings (node_id INTEGER, endpoint_id INTEGER, cluster_id INTEGER, attribute_id INTEGER, value string, timestamp INTEGER)");
        }
    }

    public enum Actions implements Action {
        SWITCH_DEVICE(MatterSwitchRequest.class),
        GET_DEVICE_STATUS(MatterDeviceRequest.class),
        GET_DEVICE_HISTORY(MatterDeviceRequest.class),
        LIST_DEVICES(null),
        ;

        private final Class<?> mBeanClass;

        Actions(Class<?> beanClass) {
            this.mBeanClass = beanClass;
        }

        @Override
        public Class<?> getPayloadClass() {
            return mBeanClass;
        }
    }

    @Override
    public void start() {
        super.start();

        JsonObject config = Vertx.currentContext().config().getJsonObject("MatterVerticle");
        if (config != null) {
            this.mConfig = config;
            connect();
        } else {
            LOGGER.warn("No MatterVerticle configuration found, Matter integration will not be available");
        }

        LOGGER.info("Started MatterVerticle");
    }

    private void connect() {
        String host = mConfig.getString("host", "localhost");
        int port = mConfig.getInteger("port", 5580);

        HttpClient client = vertx.createHttpClient();
        client.webSocket(port, host, "/ws")
                .onSuccess(ws -> {
                    LOGGER.info("Connected to matter-server at [{}:{}]", host, port);
                    this.mSocket = ws;

                    ws.handler(this::handleIncoming);
                    ws.exceptionHandler(err -> LOGGER.warn("matter-server websocket error", err));
                    ws.closeHandler(v -> {
                        LOGGER.warn("matter-server connection closed, reconnecting in [{}] ms", RECONNECT_DELAY_MS);
                        this.mSocket = null;
                        vertx.setTimer(RECONNECT_DELAY_MS, id -> connect());
                    });

                    sendCommand("start_listening", null);
                })
                .onFailure(err -> {
                    LOGGER.warn("cannot connect to matter-server at [{}:{}], retrying in [{}] ms", host, port, RECONNECT_DELAY_MS, err);
                    vertx.setTimer(RECONNECT_DELAY_MS, id -> connect());
                });
    }

    private void handleIncoming(Buffer buffer) {
        JsonObject json;
        try {
            json = buffer.toJsonObject();
        } catch (Exception e) {
            LOGGER.warn("cannot parse matter-server message [{}]", buffer, e);
            return;
        }

        if (json.containsKey("event")) {
            handleEvent(json);
        } else if (json.containsKey("message_id")) {
            handleCommandResponse(json);
        } else {
            LOGGER.info("matter-server hello: [{}]", json.encode());
        }
    }

    void handleEvent(JsonObject json) {
        if (!"attribute_updated".equals(json.getString("event"))) {
            return;
        }

        var data = json.getJsonArray("data");
        if (data == null || data.size() < 3) {
            return;
        }

        String path = data.getString(1);
        String[] parts = path.split("/");
        if (parts.length != 3) {
            return;
        }

        int endpointId = Integer.parseInt(parts[0]);
        int clusterId = Integer.parseInt(parts[1]);
        int attributeId = Integer.parseInt(parts[2]);

        long nodeId = data.getLong(0);
        Object value = data.getValue(2);

        if (clusterId == ONOFF_CLUSTER_ID && attributeId == ONOFF_ATTRIBUTE_ID) {
            if (value instanceof Boolean) {
                mOnOffState.put(nodeId + "/" + endpointId, (Boolean) value);
            }
            return;
        }

        try {
            mLastReading.put(nodeId + "/" + endpointId + "/" + clusterId + "/" + attributeId, value);

            long timestamp = System.currentTimeMillis();
            if (App.connection != null) {
                MatterUtils.insertReading(App.connection, nodeId, endpointId, clusterId, attributeId, value, timestamp);
                insertIntoSensorReadings(nodeId, endpointId, clusterId, attributeId, value, timestamp);
            }
        } catch (Exception e) {
            LOGGER.warn("cannot handle matter attribute_updated event [{}]", json.encode(), e);
        }
    }

    /**
     * Feeds the shared sensor_readings table (see SensorReadingUtils) alongside matter_readings,
     * but only when both this attribute is catalogued with confidence (MatterUtils.scaledValue)
     * and the device that produced it has a "room" configured - otherwise a newly added device
     * without a room yet, or a not-yet-catalogued cluster (e.g. power/energy), still lands in
     * matter_readings as before without polluting the unified table.
     */
    private void insertIntoSensorReadings(long nodeId, int endpointId, long clusterId, long attributeId, Object value, long timestamp) {
        Double scaled = MatterUtils.scaledValue(clusterId, attributeId, value);
        if (scaled == null) {
            return;
        }

        JsonObject device = findDeviceEntry(nodeId, endpointId);
        String room = device == null ? null : device.getString("room");
        if (room == null) {
            return;
        }

        String metric = MatterUtils.metricOf(clusterId, attributeId);
        String unit = MatterUtils.unitOf(clusterId, attributeId);
        SensorReadingUtils.insertReading(App.connection, room, metric, scaled, unit, "matter", timestamp);
    }

    private JsonObject findDeviceEntry(long nodeId, int endpointId) {
        JsonObject devices = mConfig.getJsonObject("devices", new JsonObject());
        for (String name : devices.fieldNames()) {
            JsonObject device = devices.getJsonObject(name);
            if (device.getInteger("nodeId") == nodeId && device.getInteger("endpointId") == endpointId) {
                return device;
            }
        }
        return null;
    }

    void handleCommandResponse(JsonObject json) {
        String messageId = json.getString("message_id");
        Promise<JsonObject> promise = mPending.remove(messageId);
        if (promise == null) {
            return;
        }

        if (json.containsKey("error_code") || json.containsKey("error")) {
            promise.tryFail(json.getString("details", "Error desconocido del matter-server"));
            return;
        }

        // "result"'s exact shape isn't documented for every command (e.g. read_attribute); accept
        // anything instead of assuming it is always a JsonObject, which would throw on a bare
        // scalar and leave the caller hanging like the bug fixed in AbstractServantVerticle.
        Object result = json.getValue("result");
        if (result instanceof JsonObject) {
            promise.tryComplete((JsonObject) result);
        } else if (result == null) {
            promise.tryComplete(new JsonObject());
        } else {
            promise.tryComplete(new JsonObject().put("value", result));
        }
    }

    private Future<JsonObject> sendCommand(String command, JsonObject args) {
        Promise<JsonObject> promise = Promise.promise();

        if (mSocket == null) {
            promise.fail("No hay conexión con el matter-server");
            return promise.future();
        }

        String messageId = String.valueOf(mMessageIdSequence.incrementAndGet());
        JsonObject request = new JsonObject().put("message_id", messageId).put("command", command);
        if (args != null) {
            request.put("args", args);
        }

        mPending.put(messageId, promise);
        vertx.setTimer(COMMAND_TIMEOUT_MS, id -> {
            Promise<JsonObject> timedOut = mPending.remove(messageId);
            if (timedOut != null) {
                timedOut.tryFail("Timeout esperando respuesta del matter-server");
            }
        });

        mSocket.writeTextMessage(request.encode(), ar -> {
            if (ar.failed()) {
                Promise<JsonObject> failed = mPending.remove(messageId);
                if (failed != null) {
                    failed.tryFail(ar.cause().getMessage());
                }
            }
        });

        return promise.future();
    }

    /**
     * Reads one attribute directly from the matter-server (real round trip to the device, not a
     * cached assumption), using the same "endpoint/cluster/attribute" path format as the
     * attribute_updated events. The "value" key is how handleCommandResponse wraps a non-object
     * result.
     */
    private Future<Object> readAttribute(JsonObject device, int clusterId, int attributeId) {
        JsonObject args = new JsonObject()
                .put("node_id", device.getInteger("nodeId"))
                .put("attribute_path", device.getInteger("endpointId") + "/" + clusterId + "/" + attributeId);

        Promise<Object> promise = Promise.promise();
        sendCommand("read_attribute", args).onComplete(ar -> {
            if (ar.succeeded()) {
                promise.complete(ar.result().getValue("value"));
            } else {
                promise.fail(ar.cause());
            }
        });
        return promise.future();
    }

    private Future<Boolean> readOnOffState(JsonObject device) {
        Promise<Boolean> promise = Promise.promise();
        readAttribute(device, ONOFF_CLUSTER_ID, ONOFF_ATTRIBUTE_ID).onComplete(ar -> {
            if (ar.succeeded() && ar.result() instanceof Boolean) {
                promise.complete((Boolean) ar.result());
            } else {
                promise.fail(ar.failed() ? ar.cause() : new RuntimeException("respuesta inesperada del matter-server"));
            }
        });
        return promise.future();
    }

    public void switch_device(MatterSwitchRequest request, Message<Object> message) {
        MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();

        JsonObject device = resolveDevice(request.getDeviceName());
        if (device == null) {
            builder.setError();
            builder.setMessage("Dispositivo matter desconocido: " + request.getDeviceName());
            message.reply(builder.build());
            return;
        }

        boolean on = "on".equalsIgnoreCase(request.getNewStatus());
        String key = deviceKey(device);

        JsonObject args = new JsonObject()
                .put("node_id", device.getInteger("nodeId"))
                .put("endpoint_id", device.getInteger("endpointId"))
                .put("cluster_id", ONOFF_CLUSTER_ID)
                .put("command_name", on ? ON_COMMAND : OFF_COMMAND)
                .put("payload", new JsonObject());

        sendCommand("device_command", args).onComplete(ar -> {
            if (ar.failed()) {
                builder.setError();
                builder.setMessage("No se ha podido cambiar el estado de " + request.getDeviceName() + ": " + ar.cause().getMessage());
                message.reply(builder.build());
                return;
            }

            // The matter-server accepted the command, but that only confirms it was sent, not that
            // the device actually changed - read the attribute back instead of assuming "on"/"off".
            readOnOffState(device).onComplete(confirmAr -> {
                builder.setOk();
                if (confirmAr.succeeded()) {
                    mOnOffState.put(key, confirmAr.result());
                    builder.setMessage(request.getDeviceName() + ": " + describeState(confirmAr.result()));
                } else {
                    builder.setMessage(request.getDeviceName() + ": comando enviado, pero no se ha podido confirmar el estado real (" + confirmAr.cause().getMessage() + ")");
                }
                message.reply(builder.build());
            });
        });
    }

    public void get_device_status(MatterDeviceRequest request, Message<Object> message) {
        JsonObject device = resolveDevice(request.getDeviceName());
        if (device == null) {
            MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();
            builder.setError();
            builder.setMessage("Dispositivo matter desconocido: " + request.getDeviceName());
            message.reply(builder.build());
            return;
        }

        String key = deviceKey(device);
        Boolean cached = mOnOffState.get(key);
        if (cached != null) {
            replyDeviceStatus(request.getDeviceName(), device, cached, message);
            return;
        }

        // Nothing cached yet (no event has arrived since this device was last seen) - read the
        // real current value instead of reporting "desconocido" just because we haven't been told.
        readOnOffState(device).onComplete(ar -> {
            Boolean value = ar.succeeded() ? ar.result() : null;
            if (value != null) {
                mOnOffState.put(key, value);
            }
            replyDeviceStatus(request.getDeviceName(), device, value, message);
        });
    }

    private void replyDeviceStatus(String deviceName, JsonObject device, Boolean onOff, Message<Object> message) {
        StringBuilder output = new StringBuilder();
        output.append(deviceName).append(": ").append(describeState(onOff));

        String prefix = device.getInteger("nodeId") + "/" + device.getInteger("endpointId") + "/";
        for (Map.Entry<String, Object> entry : mLastReading.entrySet()) {
            if (!entry.getKey().startsWith(prefix)) {
                continue;
            }
            String[] clusterAndAttribute = entry.getKey().substring(prefix.length()).split("/");
            output.append("\n").append(MatterUtils.formatReading(
                    Long.parseLong(clusterAndAttribute[0]), Long.parseLong(clusterAndAttribute[1]), entry.getValue()));
        }

        MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();
        builder.setOk();
        builder.setMessage(output.toString());
        message.reply(builder.build());
    }

    public void get_device_history(MatterDeviceRequest request, Message<Object> message) {
        MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();

        JsonObject device = resolveDevice(request.getDeviceName());
        if (device == null) {
            builder.setError();
            builder.setMessage("Dispositivo matter desconocido: " + request.getDeviceName());
            message.reply(builder.build());
            return;
        }

        List<JsonObject> rows = MatterUtils.queryHistory(App.connection, device.getInteger("nodeId"), device.getInteger("endpointId"), 20);

        builder.setOk();
        builder.setMessage(MatterUtils.formatHistory(rows));

        message.reply(builder.build());
    }

    public void list_devices(Message<Object> message) {
        JsonObject devices = mConfig.getJsonObject("devices", new JsonObject());

        StringBuilder output = new StringBuilder();
        for (String name : devices.fieldNames()) {
            JsonObject device = devices.getJsonObject(name);
            Boolean onOff = mOnOffState.get(deviceKey(device));
            String prefix = device.getInteger("nodeId") + "/" + device.getInteger("endpointId") + "/";
            boolean hasOtherReadings = mLastReading.keySet().stream().anyMatch(k -> k.startsWith(prefix));

            String state = onOff != null ? describeState(onOff)
                    : hasOtherReadings ? "sensor (ver 'estado')" : describeState(null);

            output.append(name).append(": ").append(state).append("\n");
        }

        MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();
        builder.setOk();
        builder.setMessage(output.length() == 0 ? "No hay dispositivos matter configurados" : output.toString());

        message.reply(builder.build());
    }

    private JsonObject resolveDevice(String deviceName) {
        if (deviceName == null) {
            return null;
        }

        JsonObject device = mConfig.getJsonObject("devices", new JsonObject()).getJsonObject(deviceName);
        if (device == null) {
            LOGGER.warn("matter device [{}] is not configured, known devices: [{}]", deviceName,
                    mConfig.getJsonObject("devices", new JsonObject()).fieldNames());
        }

        return device;
    }

    private static String deviceKey(JsonObject device) {
        return device.getInteger("nodeId") + "/" + device.getInteger("endpointId");
    }

    private static String describeState(Boolean state) {
        return state == null ? "desconocido" : (state ? "on" : "off");
    }
}
