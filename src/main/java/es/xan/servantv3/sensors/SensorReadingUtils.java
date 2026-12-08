package es.xan.servantv3.sensors;

import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure helpers for sensor_readings: one shared, technology-agnostic table that every sensor
 * ingestion path (MQTT/RF, Zigbee, Matter, ...) feeds in parallel to its own per-technology
 * store, so any room/metric combination can be looked up the same way no matter which
 * technology produced it.
 */
public class SensorReadingUtils {

    private static final Logger LOGGER = LoggerFactory.getLogger(SensorReadingUtils.class);

    public static void ensureTable(Connection conn) throws SQLException {
        try (Statement statement = conn.createStatement()) {
            statement.executeUpdate("create table if not exists sensor_readings "
                    + "(room TEXT, metric TEXT, value REAL, unit TEXT, source TEXT, timestamp INTEGER)");
        }
    }

    public static void insertReading(Connection conn, String room, String metric, double value,
                                      String unit, String source, long timestamp) {
        String sql = "insert into sensor_readings (room, metric, value, unit, source, timestamp) values (?, ?, ?, ?, ?, ?)";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, room);
            stmt.setString(2, metric);
            stmt.setDouble(3, value);
            stmt.setString(4, unit);
            stmt.setString(5, source);
            stmt.setLong(6, timestamp);
            stmt.executeUpdate();
        } catch (SQLException e) {
            LOGGER.warn(e.getMessage(), e);
        }
    }

    public static List<JsonObject> querySeries(Connection conn, String room, String metric, long sinceMillis, int limit) {
        List<JsonObject> output = new ArrayList<>();
        String sql = "select value, unit, source, timestamp from sensor_readings"
                + " where room = ? and metric = ? and timestamp >= ? order by timestamp desc limit ?";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, room);
            stmt.setString(2, metric);
            stmt.setLong(3, sinceMillis);
            stmt.setInt(4, limit);

            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    output.add(new JsonObject()
                            .put("value", rs.getDouble(1))
                            .put("unit", rs.getString(2))
                            .put("source", rs.getString(3))
                            .put("timestamp", rs.getLong(4)));
                }
            }
        } catch (SQLException e) {
            LOGGER.warn(e.getMessage(), e);
        }

        return output;
    }
}
