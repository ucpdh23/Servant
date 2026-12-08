package es.xan.servantv3.sensors;

import io.vertx.core.json.JsonObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class SensorReadingUtilsTest {

    private Connection connection;

    @Before
    public void setUp() throws SQLException {
        connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        SensorReadingUtils.ensureTable(connection);
    }

    @After
    public void tearDown() throws SQLException {
        connection.close();
    }

    @Test
    public void insertReadingThenQuerySeries_roundTripsAndOrdersMostRecentFirst() {
        SensorReadingUtils.insertReading(connection, "cocina", "co2", 500.0, "ppm", "matter", 1000L);
        SensorReadingUtils.insertReading(connection, "cocina", "co2", 650.0, "ppm", "matter", 2000L);

        List<JsonObject> series = SensorReadingUtils.querySeries(connection, "cocina", "co2", 0L, 10);

        assertEquals(2, series.size());
        assertEquals(2000L, series.get(0).getLong("timestamp").longValue());
        assertEquals(650.0, series.get(0).getDouble("value"), 0.001);
        assertEquals(1000L, series.get(1).getLong("timestamp").longValue());
    }

    @Test
    public void querySeries_isScopedToTheGivenRoomAndMetric() {
        SensorReadingUtils.insertReading(connection, "cocina", "co2", 500.0, "ppm", "matter", 1000L);
        SensorReadingUtils.insertReading(connection, "salon", "co2", 400.0, "ppm", "matter", 1000L);
        SensorReadingUtils.insertReading(connection, "cocina", "temperature", 21.5, "°C", "matter", 1000L);

        List<JsonObject> series = SensorReadingUtils.querySeries(connection, "cocina", "co2", 0L, 10);

        assertEquals(1, series.size());
        assertEquals(500.0, series.get(0).getDouble("value"), 0.001);
    }

    @Test
    public void querySeries_excludesReadingsOlderThanTheGivenTimestamp() {
        SensorReadingUtils.insertReading(connection, "cocina", "co2", 500.0, "ppm", "matter", 1000L);
        SensorReadingUtils.insertReading(connection, "cocina", "co2", 650.0, "ppm", "matter", 2000L);

        List<JsonObject> series = SensorReadingUtils.querySeries(connection, "cocina", "co2", 1500L, 10);

        assertEquals(1, series.size());
        assertEquals(2000L, series.get(0).getLong("timestamp").longValue());
    }

    @Test
    public void querySeries_tracksTheSourceOfEachReading() {
        SensorReadingUtils.insertReading(connection, "SnTH_1", "temperature", 19.0, "°C", "mqtt", 1000L);

        List<JsonObject> series = SensorReadingUtils.querySeries(connection, "SnTH_1", "temperature", 0L, 10);

        assertEquals("mqtt", series.get(0).getString("source"));
    }

    @Test
    public void querySeries_returnsEmptyWhenNothingMatches() {
        List<JsonObject> series = SensorReadingUtils.querySeries(connection, "unknown", "co2", 0L, 10);

        assertTrue(series.isEmpty());
    }

    @Test
    public void ensureTable_isIdempotent() throws SQLException {
        SensorReadingUtils.ensureTable(connection);
        SensorReadingUtils.ensureTable(connection);

        SensorReadingUtils.insertReading(connection, "cocina", "co2", 500.0, "ppm", "matter", 1000L);
        assertEquals(1, SensorReadingUtils.querySeries(connection, "cocina", "co2", 0L, 10).size());
    }
}
