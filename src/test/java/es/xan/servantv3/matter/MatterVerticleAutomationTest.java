package es.xan.servantv3.matter;

import es.xan.servantv3.App;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.unit.Async;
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

    private static final int INITIAL_PRESS = 1;
    private static final int SHORT_RELEASE = 3;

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
                        .put("triggerNodeId", 30).put("triggerClusterId", 59)
                        .put("targetDevice", "grillplats").put("command", "toggle")));

        vertx.deployVerticle(verticle, context.asyncAssertSuccess());
    }

    @After
    public void after() throws SQLException {
        vertx.close();
        App.connection.close();
    }

    private static JsonObject nodeEvent(long nodeId, int endpointId, int clusterId, int eventId) {
        return new JsonObject().put("event", "node_event")
                .put("data", new JsonObject()
                        .put("node_id", nodeId).put("endpoint_id", endpointId)
                        .put("cluster_id", clusterId).put("event_id", eventId));
    }

    @Test
    public void handleEvent_initialPressFiresTheConfiguredAutomation(TestContext context) {
        Async async = context.async();

        verticle.handleEvent(nodeEvent(30, 6, 59, INITIAL_PRESS));

        vertx.setTimer(500, id -> {
            context.assertEquals(1, verticle.mAutomationMatches.get());
            async.complete();
        });
    }

    @Test
    public void handleEvent_anyButtonEndpointOnTheSameNodeFiresIt(TestContext context) {
        Async async = context.async();

        // The BILRESA has 3 identical buttons, one per endpoint (3, 6, 9) - all should trigger
        // since this automation has no triggerEndpointId.
        verticle.handleEvent(nodeEvent(30, 3, 59, INITIAL_PRESS));
        verticle.handleEvent(nodeEvent(30, 9, 59, INITIAL_PRESS));

        vertx.setTimer(500, id -> {
            context.assertEquals(2, verticle.mAutomationMatches.get());
            async.complete();
        });
    }

    @Test
    public void handleEvent_releaseAfterAPressDoesNotFireAgain(TestContext context) {
        Async async = context.async();

        // Real sequence confirmed from a BILRESA button press: InitialPress, then ShortRelease -
        // only InitialPress must trigger the automation.
        verticle.handleEvent(nodeEvent(30, 6, 59, INITIAL_PRESS));
        verticle.handleEvent(nodeEvent(30, 6, 59, SHORT_RELEASE));

        vertx.setTimer(500, id -> {
            context.assertEquals(1, verticle.mAutomationMatches.get());
            async.complete();
        });
    }

    @Test
    public void handleEvent_nonMatchingNodeDoesNotFireAnyAutomation(TestContext context) {
        Async async = context.async();

        verticle.handleEvent(nodeEvent(99, 6, 59, INITIAL_PRESS));

        vertx.setTimer(500, id -> {
            context.assertEquals(0, verticle.mAutomationMatches.get());
            async.complete();
        });
    }

    @Test
    public void handleEvent_unknownTargetDeviceDoesNotThrow(TestContext context) throws SQLException {
        verticle.mConfig.put("automations", new JsonArray().add(new JsonObject()
                .put("triggerNodeId", 30).put("triggerClusterId", 59)
                .put("targetDevice", "dispositivoQueNoExiste").put("command", "on")));

        Async async = context.async();

        verticle.handleEvent(nodeEvent(30, 6, 59, INITIAL_PRESS));

        vertx.setTimer(500, id -> {
            context.assertEquals(1, verticle.mAutomationMatches.get());
            async.complete();
        });
    }
}
