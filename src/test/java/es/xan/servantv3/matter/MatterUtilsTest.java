package es.xan.servantv3.matter;

import io.vertx.core.json.JsonObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MatterUtilsTest {

    private Connection connection;

    @Before
    public void setUp() throws SQLException {
        connection = DriverManager.getConnection("jdbc:sqlite::memory:");

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("create table matter_readings (node_id INTEGER, endpoint_id INTEGER, cluster_id INTEGER, attribute_id INTEGER, value string, timestamp INTEGER)");
        }
    }

    @After
    public void tearDown() throws SQLException {
        connection.close();
    }

    @Test
    public void formatReading_usesTheCatalogLabelAndUnitForKnownClusters() {
        // CO2 Concentration Measurement (1037), MeasuredValue (0), already in ppm, no scaling
        assertEquals("CO2: 650.0 ppm", MatterUtils.formatReading(1037, 0, 650.0));
    }

    @Test
    public void formatReading_scalesTemperatureFromHundredthsOfADegree() {
        // Temperature Measurement cluster reports hundredths of a degree
        assertEquals("Temperatura: 21.5 °C", MatterUtils.formatReading(1026, 0, 2150));
    }

    @Test
    public void formatReading_fallsBackToRawClusterAndAttributeWhenUnknown() {
        // Electrical Power Measurement is not in the catalog on purpose (see MatterVerticle's class doc)
        assertEquals("cluster 144/attr 5: 23000", MatterUtils.formatReading(144, 5, 23000));
    }

    @Test
    public void insertReadingThenQueryHistory_roundTripsAndOrdersMostRecentFirst() {
        MatterUtils.insertReading(connection, 26, 1, 1037, 0, 500.0, 1000L);
        MatterUtils.insertReading(connection, 26, 1, 1037, 0, 650.0, 2000L);

        List<JsonObject> history = MatterUtils.queryHistory(connection, 26, 1, 10);

        assertEquals(2, history.size());
        assertEquals(2000L, history.get(0).getLong("timestamp").longValue());
        assertEquals(1000L, history.get(1).getLong("timestamp").longValue());
    }

    @Test
    public void queryHistory_isScopedToTheGivenNodeAndEndpoint() {
        MatterUtils.insertReading(connection, 26, 1, 1037, 0, 500.0, 1000L);
        MatterUtils.insertReading(connection, 24, 1, 1037, 0, 999.0, 1000L);

        List<JsonObject> history = MatterUtils.queryHistory(connection, 26, 1, 10);

        assertEquals(1, history.size());
    }

    @Test
    public void formatHistory_returnsAPlaceholderWhenThereIsNoneYet() {
        assertEquals("Todavía no hay histórico para ese dispositivo", MatterUtils.formatHistory(List.of()));
    }

    @Test
    public void formatHistory_formatsEachStoredRowUsingTheCatalog() {
        MatterUtils.insertReading(connection, 26, 1, 1037, 0, 650.0, 1000L);

        String output = MatterUtils.formatHistory(MatterUtils.queryHistory(connection, 26, 1, 10));

        assertTrue(output.contains("CO2: 650.0 ppm"));
    }

    @Test
    public void scaledValue_appliesTheCatalogScaleForAKnownAttribute() {
        assertEquals(21.5, MatterUtils.scaledValue(1026, 0, 2150), 0.001);
    }

    @Test
    public void scaledValue_doesNotScaleWhenTheCatalogScaleIsOne() {
        assertEquals(650.0, MatterUtils.scaledValue(1037, 0, 650.0), 0.001);
    }

    @Test
    public void scaledValue_isNullForAnUncatalogedAttribute() {
        assertEquals(null, MatterUtils.scaledValue(144, 5, 23000));
    }

    @Test
    public void scaledValue_isNullWhenTheRawValueIsNotNumeric() {
        assertEquals(null, MatterUtils.scaledValue(1037, 0, "not a number"));
    }

    @Test
    public void metricOf_returnsTheCatalogSlugForAKnownAttributeAndNullOtherwise() {
        assertEquals("co2", MatterUtils.metricOf(1037, 0));
        assertEquals(null, MatterUtils.metricOf(144, 5));
    }

    @Test
    public void unitOf_returnsTheCatalogUnitForAKnownAttributeAndNullOtherwise() {
        assertEquals("°C", MatterUtils.unitOf(1026, 0));
        assertEquals(null, MatterUtils.unitOf(144, 5));
    }
}
