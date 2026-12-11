package es.xan.servantv3.matter;

import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure helpers for matter_readings: a catalog of the few cluster/attribute pairs this
 * integration can confidently name (see MatterVerticle's class doc for why the list is kept
 * short on purpose), formatting, and the SQLite persistence/query for the readings history.
 */
public class MatterUtils {

    private static final Logger LOGGER = LoggerFactory.getLogger(MatterUtils.class);

    private static final Map<String, AttributeInfo> CATALOG = new HashMap<>();

    static {
        CATALOG.put(key(1026, 0), new AttributeInfo("Temperatura", "temperature", "°C", 0.01));
        CATALOG.put(key(1029, 0), new AttributeInfo("Humedad", "humidity", "%", 0.01));
        CATALOG.put(key(1037, 0), new AttributeInfo("CO2", "co2", "ppm", 1.0));
    }

    private static String key(long clusterId, long attributeId) {
        return clusterId + "/" + attributeId;
    }

    public static String formatReading(long clusterId, long attributeId, Object value) {
        AttributeInfo info = CATALOG.get(key(clusterId, attributeId));
        Double scaled = scaledValue(clusterId, attributeId, value);

        if (info != null && scaled != null) {
            return info.label + ": " + round(scaled) + " " + info.unit;
        }

        return "cluster " + clusterId + "/attr " + attributeId + ": " + value;
    }

    /**
     * The real-world value (already scaled, e.g. degrees instead of hundredths of a degree) for
     * an attribute this catalog knows with confidence, or null when the cluster/attribute isn't
     * catalogued yet or the raw value isn't numeric - used to feed the unified sensor_readings
     * table (see SensorReadingUtils) only with readings we can label with a stable metric name.
     */
    public static Double scaledValue(long clusterId, long attributeId, Object value) {
        AttributeInfo info = CATALOG.get(key(clusterId, attributeId));
        if (info == null || !(value instanceof Number)) {
            return null;
        }

        return ((Number) value).doubleValue() * info.scale;
    }

    public static String metricOf(long clusterId, long attributeId) {
        AttributeInfo info = CATALOG.get(key(clusterId, attributeId));
        return info == null ? null : info.metric;
    }

    public static String unitOf(long clusterId, long attributeId) {
        AttributeInfo info = CATALOG.get(key(clusterId, attributeId));
        return info == null ? null : info.unit;
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    public static void insertReading(Connection conn, long nodeId, int endpointId, long clusterId,
                                      long attributeId, Object value, long timestamp) {
        String sql = "insert into matter_readings (node_id, endpoint_id, cluster_id, attribute_id, value, timestamp) values (?, ?, ?, ?, ?, ?)";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, nodeId);
            stmt.setInt(2, endpointId);
            stmt.setLong(3, clusterId);
            stmt.setLong(4, attributeId);
            stmt.setString(5, Json.encode(value));
            stmt.setLong(6, timestamp);
            stmt.executeUpdate();
        } catch (SQLException e) {
            LOGGER.warn(e.getMessage(), e);
        }
    }

    public static List<JsonObject> queryHistory(Connection conn, long nodeId, int endpointId, int limit) {
        List<JsonObject> output = new ArrayList<>();
        String sql = "select cluster_id, attribute_id, value, timestamp from matter_readings"
                + " where node_id = ? and endpoint_id = ? order by timestamp desc limit ?";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, nodeId);
            stmt.setInt(2, endpointId);
            stmt.setInt(3, limit);

            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    output.add(new JsonObject()
                            .put("clusterId", rs.getLong(1))
                            .put("attributeId", rs.getLong(2))
                            .put("value", rs.getString(3))
                            .put("timestamp", rs.getLong(4)));
                }
            }
        } catch (SQLException e) {
            LOGGER.warn(e.getMessage(), e);
        }

        return output;
    }

    public static String formatHistory(List<JsonObject> rows) {
        if (rows.isEmpty()) {
            return "Todavía no hay histórico para ese dispositivo";
        }

        StringBuilder output = new StringBuilder();
        for (JsonObject row : rows) {
            Object decoded = decode(row.getString("value"));
            output.append(localTimezone(new Date(row.getLong("timestamp")))).append(" ")
                    .append(formatReading(row.getLong("clusterId"), row.getLong("attributeId"), decoded))
                    .append("\n");
        }

        return output.toString();
    }

    private static Object decode(String json) {
        try {
            return Json.decodeValue(json);
        } catch (Exception e) {
            return json;
        }
    }

    private static String localTimezone(Date date) {
        return new SimpleDateFormat("dd/MM/yyyy HH:mm:ss").format(date);
    }

    /**
     * Which configured "automations" (see MatterVerticle's class doc) are triggered by a given
     * node/endpoint/cluster - pure matching, no I/O, so it's testable without a WebSocket.
     */
    public static List<JsonObject> findMatchingAutomations(JsonArray automations, long nodeId, int endpointId, long clusterId) {
        List<JsonObject> matches = new ArrayList<>();
        if (automations == null) {
            return matches;
        }

        for (int i = 0; i < automations.size(); i++) {
            JsonObject automation = automations.getJsonObject(i);
            Integer triggerNodeId = automation.getInteger("triggerNodeId");
            Integer triggerEndpointId = automation.getInteger("triggerEndpointId");
            Integer triggerClusterId = automation.getInteger("triggerClusterId");

            if (triggerNodeId != null && triggerNodeId == nodeId
                    && triggerEndpointId != null && triggerEndpointId == endpointId
                    && triggerClusterId != null && triggerClusterId == clusterId) {
                matches.add(automation);
            }
        }

        return matches;
    }

    /**
     * Which OnOff command_name to send for a given requested status: "toggle" is passed through
     * as-is (the matter-server flips the device's real current state itself), anything else is
     * mapped to onCommand/offCommand depending on whether it means "on" - pure, so it's testable
     * without a WebSocket.
     */
    public static String resolveOnOffCommand(String requestedStatus, String onCommand, String offCommand, String toggleCommand) {
        if (toggleCommand.equalsIgnoreCase(requestedStatus)) {
            return toggleCommand;
        }

        return "on".equalsIgnoreCase(requestedStatus) ? onCommand : offCommand;
    }

    /**
     * Whether a Switch cluster's CurrentPosition value means "pressed" (confirmed from a real
     * IKEA BILRESA button: CurrentPosition goes 0 -&gt; 1 on press, back 1 -&gt; 0 on release, both
     * as plain attribute_updated events) - pure, so the press/release edge can be tested without
     * a WebSocket.
     */
    public static boolean isSwitchPressed(Object currentPositionValue) {
        return currentPositionValue instanceof Number && ((Number) currentPositionValue).intValue() != 0;
    }

    private static class AttributeInfo {
        final String label;
        final String metric;
        final String unit;
        final double scale;

        AttributeInfo(String label, String metric, String unit, double scale) {
            this.label = label;
            this.metric = metric;
            this.unit = unit;
            this.scale = scale;
        }
    }
}
