package es.xan.servantv3.matter;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MatterVerticleTest {

    private MatterVerticle newVerticle() {
        return new MatterVerticle();
    }

    @Test
    public void handleEvent_tracksOnOffAttributeUpdates() {
        MatterVerticle verticle = newVerticle();

        // node 1, endpoint 1, OnOff cluster (6), OnOff attribute (0) -> true
        JsonObject event = new JsonObject()
                .put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("1/6/0").add(true));

        verticle.handleEvent(event);

        assertEquals(Boolean.TRUE, verticle.mOnOffState.get("1/1"));
    }

    @Test
    public void handleEvent_updatesToFalseOnSubsequentEvent() {
        MatterVerticle verticle = newVerticle();

        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("1/6/0").add(true)));
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("1/6/0").add(false)));

        assertEquals(Boolean.FALSE, verticle.mOnOffState.get("1/1"));
    }

    @Test
    public void handleEvent_ignoresAttributesOutsideTheOnOffCluster() {
        MatterVerticle verticle = newVerticle();

        // endpoint 1, cluster 8 (LevelControl), attribute 0 -> not OnOff, must be ignored
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("1/8/0").add(50)));

        assertTrue(verticle.mOnOffState.isEmpty());
    }

    @Test
    public void handleEvent_ignoresNonAttributeEvents() {
        MatterVerticle verticle = newVerticle();

        verticle.handleEvent(new JsonObject().put("event", "node_added").put("data", new JsonObject()));

        assertTrue(verticle.mOnOffState.isEmpty());
    }

    @Test
    public void handleEvent_ignoresMalformedData() {
        MatterVerticle verticle = newVerticle();

        verticle.handleEvent(new JsonObject().put("event", "attribute_updated").put("data", new JsonArray()));
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("not-a-valid-path").add(true)));

        assertTrue(verticle.mOnOffState.isEmpty());
    }

    @Test
    public void handleEvent_keysDifferentEndpointsOfTheSameNodeSeparately() {
        MatterVerticle verticle = newVerticle();

        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("1/6/0").add(true)));
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(1).add("2/6/0").add(false)));

        assertEquals(Boolean.TRUE, verticle.mOnOffState.get("1/1"));
        assertEquals(Boolean.FALSE, verticle.mOnOffState.get("1/2"));
    }
}
