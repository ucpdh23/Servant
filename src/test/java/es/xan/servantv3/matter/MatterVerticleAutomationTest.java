package es.xan.servantv3.matter;

import es.xan.servantv3.App;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.unit.TestContext;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * Unlike MatterVerticleTest (which calls handleEvent directly on a plain, non-deployed
 * instance), this exercises the real Events.MATTER_SWITCH_TRIGGERED -> matter_switch_triggered
 * -> Actions.SWITCH_DEVICE round trip through a real Vert.x event bus (same pattern as
 * WhiteboardTest), since publishEvent/publishAction need a deployed verticle to work at all.
 * There's no real WebSocket here, so the resulting SWITCH_DEVICE attempt fails internally
 * (no connection) exactly like it would if switch_device were called directly without one -
 * what this confirms is that the automation is actually triggered, not that the device command
 * succeeds (that part is already covered, as far as it can be without a real matter-server, by
 * the existing handleCommandResponse/switch_device code paths).
 */
@RunWith(VertxUnitRunner.class)
public class MatterVerticleAutomationTest {

    private Vertx vertx;
    private MatterVerticle verticle;

    @Before
    public void before(TestContext context) throws SQLException {
        App.connection = DriverManager.getConnection("jdbc:sqlite::memory:");

        this.vertx = Vertx.vertx();
        this.verticle = new MatterVerticle();
        this.verticle.mConfig = new JsonObject()
                .put("devices", new JsonObject().put("grillplats", new JsonObject().put("nodeId", 24).put("endpointId", 1)))
                .put("automations", new JsonArray().add(new JsonObject()
                        .put("triggerNodeId", 30).put("triggerEndpointId", 6).put("triggerClusterId", 59)
                        .put("targetDevice", "grillplats").put("command", "toggle")));

        vertx.deployVerticle(verticle, context.asyncAssertSuccess());
    }

    @After
    public void after() throws SQLException {
        vertx.close();
        App.connection.close();
    }

    @Test
    public void handleEvent_matchingSwitchPressFiresTheConfiguredAutomation(TestContext context) {
        io.vertx.ext.unit.Async async = context.async();

        // Real shape confirmed from a BILRESA button press: CurrentPosition (attribute 1) -> 1
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(30).add("6/59/1").add(1)));

        vertx.setTimer(500, id -> {
            context.assertEquals(1, verticle.mAutomationMatches.get());
            async.complete();
        });
    }

    @Test
    public void handleEvent_releaseAfterAPressDoesNotFireAgain(TestContext context) {
        io.vertx.ext.unit.Async async = context.async();

        // Real sequence confirmed from a BILRESA button press: CurrentPosition 0 -> 1 (press),
        // then 1 -> 0 (release) - only the press edge must trigger the automation.
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(30).add("6/59/1").add(1)));
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(30).add("6/59/1").add(0)));

        vertx.setTimer(500, id -> {
            context.assertEquals(1, verticle.mAutomationMatches.get());
            async.complete();
        });
    }

    @Test
    public void handleEvent_nonMatchingEndpointDoesNotFireAnyAutomation(TestContext context) {
        io.vertx.ext.unit.Async async = context.async();

        // Same node/cluster, but a different endpoint (e.g. a rotary wheel, not the button)
        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(30).add("4/59/1").add(1)));

        vertx.setTimer(500, id -> {
            context.assertEquals(0, verticle.mAutomationMatches.get());
            async.complete();
        });
    }

    @Test
    public void handleEvent_unknownTargetDeviceDoesNotThrow(TestContext context) throws SQLException {
        verticle.mConfig.put("automations", new JsonArray().add(new JsonObject()
                .put("triggerNodeId", 30).put("triggerEndpointId", 6).put("triggerClusterId", 59)
                .put("targetDevice", "dispositivoQueNoExiste").put("command", "on")));

        io.vertx.ext.unit.Async async = context.async();

        verticle.handleEvent(new JsonObject().put("event", "attribute_updated")
                .put("data", new JsonArray().add(30).add("6/59/1").add(1)));

        vertx.setTimer(500, id -> {
            context.assertEquals(1, verticle.mAutomationMatches.get());
            async.complete();
        });
    }
}
