package es.xan.servantv3.matter;

import io.vertx.core.json.JsonArray;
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

    @Test
    public void findMatchingAutomations_matchesWhenAllThreeTriggerFieldsAreEqual() {
        JsonArray automations = new JsonArray().add(new JsonObject()
                .put("triggerNodeId", 30).put("triggerEndpointId", 3).put("triggerClusterId", 59)
                .put("targetDevice", "grillplats").put("command", "on"));

        List<JsonObject> matches = MatterUtils.findMatchingAutomations(automations, 30, 3, 59);

        assertEquals(1, matches.size());
        assertEquals("grillplats", matches.get(0).getString("targetDevice"));
    }

    @Test
    public void findMatchingAutomations_doesNotMatchWhenAnyFieldDiffers() {
        JsonArray automations = new JsonArray().add(new JsonObject()
                .put("triggerNodeId", 30).put("triggerEndpointId", 3).put("triggerClusterId", 59)
                .put("targetDevice", "grillplats").put("command", "on"));

        assertTrue(MatterUtils.findMatchingAutomations(automations, 31, 3, 59).isEmpty());
        assertTrue(MatterUtils.findMatchingAutomations(automations, 30, 6, 59).isEmpty());
        assertTrue(MatterUtils.findMatchingAutomations(automations, 30, 3, 6).isEmpty());
    }

    @Test
    public void findMatchingAutomations_returnsEmptyForNullOrEmptyAutomations() {
        assertTrue(MatterUtils.findMatchingAutomations(null, 30, 3, 59).isEmpty());
        assertTrue(MatterUtils.findMatchingAutomations(new JsonArray(), 30, 3, 59).isEmpty());
    }

    @Test
    public void findMatchingAutomations_returnsOnlyTheEntriesThatMatchAmongSeveral() {
        JsonArray automations = new JsonArray()
                .add(new JsonObject().put("triggerNodeId", 30).put("triggerEndpointId", 3).put("triggerClusterId", 59)
                        .put("targetDevice", "grillplats").put("command", "on"))
                .add(new JsonObject().put("triggerNodeId", 30).put("triggerEndpointId", 6).put("triggerClusterId", 59)
                        .put("targetDevice", "otraLampara").put("command", "on"));

        List<JsonObject> matches = MatterUtils.findMatchingAutomations(automations, 30, 3, 59);

        assertEquals(1, matches.size());
        assertEquals("grillplats", matches.get(0).getString("targetDevice"));
    }

    @Test
    public void resolveOnOffCommand_passesToggleThrough() {
        assertEquals("toggle", MatterUtils.resolveOnOffCommand("toggle", "on", "off", "toggle"));
        assertEquals("toggle", MatterUtils.resolveOnOffCommand("TOGGLE", "on", "off", "toggle"));
    }

    @Test
    public void resolveOnOffCommand_mapsOnAndAnythingElseToOnOrOffCommand() {
        assertEquals("on", MatterUtils.resolveOnOffCommand("on", "on", "off", "toggle"));
        assertEquals("on", MatterUtils.resolveOnOffCommand("ON", "on", "off", "toggle"));
        assertEquals("off", MatterUtils.resolveOnOffCommand("off", "on", "off", "toggle"));
        assertEquals("off", MatterUtils.resolveOnOffCommand("anythingElse", "on", "off", "toggle"));
    }

    @Test
    public void findMatchingAutomations_matchesAnyEndpointWhenTriggerEndpointIdIsOmitted() {
        JsonArray automations = new JsonArray().add(new JsonObject()
                .put("triggerNodeId", 30).put("triggerClusterId", 59)
                .put("targetDevice", "grillplats").put("command", "toggle"));

        assertEquals(1, MatterUtils.findMatchingAutomations(automations, 30, 3, 59).size());
        assertEquals(1, MatterUtils.findMatchingAutomations(automations, 30, 6, 59).size());
        assertEquals(1, MatterUtils.findMatchingAutomations(automations, 30, 9, 59).size());
        assertTrue(MatterUtils.findMatchingAutomations(automations, 31, 3, 59).isEmpty());
    }
}
