package es.xan.servantv3.matter;

import es.xan.servantv3.App;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import io.vertx.core.Promise;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MatterVerticleTest {

    @Before
    public void setUp() throws SQLException {
        App.connection = DriverManager.getConnection("jdbc:sqlite::memory:");
    }

    @After
    public void tearDown() throws SQLException {
        App.connection.close();
    }

    private MatterVerticle newVerticle() throws SQLException {
        return new MatterVerticle();
    }

    @Test
    public void handleEvent_tracksOnOffAttributeUpdates() throws SQLException {
        MatterVerticle verticle = newVerticle();

        // node 1, endpoint 1, OnOff cluster (6), OnOff attribute (0) -> true
        JsonObject event = new JsonObject()
                .put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("1/6/0").add(true));

        verticle.handleEvent(event);

        assertEquals(Boolean.TRUE, verticle.mOnOffState.get("1/1"));
    }

    @Test
    public void handleEvent_updatesToFalseOnSubsequentEvent() throws SQLException {
        MatterVerticle verticle = newVerticle();

        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("1/6/0").add(true)));
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("1/6/0").add(false)));

        assertEquals(Boolean.FALSE, verticle.mOnOffState.get("1/1"));
    }

    @Test
    public void handleEvent_ignoresAttributesOutsideTheOnOffCluster() throws SQLException {
        MatterVerticle verticle = newVerticle();

        // endpoint 1, cluster 8 (LevelControl), attribute 0 -> not OnOff, must not update mOnOffState
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("1/8/0").add(50)));

        assertTrue(verticle.mOnOffState.isEmpty());
    }

    @Test
    public void handleEvent_ignoresNonAttributeEvents() throws SQLException {
        MatterVerticle verticle = newVerticle();

        verticle.handleEvent(new JsonObject().put("event", "node_added").put("data", new JsonObject()));

        assertTrue(verticle.mOnOffState.isEmpty());
        assertTrue(verticle.mLastReading.isEmpty());
    }

    @Test
    public void handleEvent_ignoresMalformedData() throws SQLException {
        MatterVerticle verticle = newVerticle();

        verticle.handleEvent(new JsonObject().put("event", "attribute_updated").put("data", new JsonArray()));
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("not-a-valid-path").add(true)));

        assertTrue(verticle.mOnOffState.isEmpty());
        assertTrue(verticle.mLastReading.isEmpty());
    }

    @Test
    public void handleEvent_keysDifferentEndpointsOfTheSameNodeSeparately() throws SQLException {
        MatterVerticle verticle = newVerticle();

        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("1/6/0").add(true)));
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("2/6/0").add(false)));

        assertEquals(Boolean.TRUE, verticle.mOnOffState.get("1/1"));
        assertEquals(Boolean.FALSE, verticle.mOnOffState.get("1/2"));
    }

    @Test
    public void handleEvent_capturesNonOnOffAttributesIntoTheLiveCache() throws SQLException {
        MatterVerticle verticle = newVerticle();

        // node 26, endpoint 1, CO2 Concentration Measurement cluster (1037), MeasuredValue (0) -> 650 ppm
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(26).add("1/1037/0").add(650.0)));

        assertEquals(650.0, verticle.mLastReading.get("26/1/1037/0"));
    }

    @Test
    public void handleEvent_persistsNonOnOffAttributesToTheHistoryTable() throws SQLException {
        MatterVerticle verticle = newVerticle();

        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(26).add("1/1037/0").add(650.0)));

        List<JsonObject> history = MatterUtils.queryHistory(App.connection, 26, 1, 10);

        assertEquals(1, history.size());
        assertEquals(1037L, history.get(0).getLong("clusterId").longValue());
        assertEquals(0L, history.get(0).getLong("attributeId").longValue());
    }

    @Test
    public void handleEvent_onOffUpdatesAreNotDuplicatedIntoTheGenericCache() throws SQLException {
        MatterVerticle verticle = newVerticle();

        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("1/6/0").add(true)));

        assertTrue(verticle.mLastReading.isEmpty());
        assertTrue(MatterUtils.queryHistory(App.connection, 1, 1, 10).isEmpty());
    }

    @Test
    public void handleCommandResponse_passesThroughAnObjectResultUnchanged() throws SQLException {
        MatterVerticle verticle = newVerticle();
        Promise<JsonObject> promise = Promise.promise();
        verticle.mPending.put("1", promise);

        verticle.handleCommandResponse(new JsonObject().put("message_id", "1")
                .put("result", new JsonObject().put("value", true)));

        assertTrue(promise.future().succeeded());
        assertEquals(Boolean.TRUE, promise.future().result().getValue("value"));
    }

    @Test
    public void handleCommandResponse_wrapsABareScalarResultIntoAValueField() throws SQLException {
        // read_attribute's result shape isn't documented; a bare boolean/number must not be lost
        // or throw, unlike device_command's object-shaped result.
        MatterVerticle verticle = newVerticle();
        Promise<JsonObject> promise = Promise.promise();
        verticle.mPending.put("1", promise);

        verticle.handleCommandResponse(new JsonObject().put("message_id", "1").put("result", true));

        assertTrue(promise.future().succeeded());
        assertEquals(Boolean.TRUE, promise.future().result().getValue("value"));
    }

    @Test
    public void handleCommandResponse_failsThePromiseOnAnErrorResponse() throws SQLException {
        MatterVerticle verticle = newVerticle();
        Promise<JsonObject> promise = Promise.promise();
        verticle.mPending.put("1", promise);

        verticle.handleCommandResponse(new JsonObject().put("message_id", "1")
                .put("error_code", 1).put("details", "Node not reachable"));

        assertTrue(promise.future().failed());
        assertFalse(promise.future().succeeded());
    }
}
