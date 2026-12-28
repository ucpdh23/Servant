package es.xan.servantv3.road;

import es.xan.servantv3.*;
import es.xan.servantv3.homeautomation.HomeVerticle;
import es.xan.servantv3.messages.LocationReceived;
import es.xan.servantv3.messages.PhoneCallRequest;
import es.xan.servantv3.messages.TextMessage;
import es.xan.servantv3.parrot.ParrotVerticle;

import io.vertx.core.eventbus.Message;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class RoadVerticle extends AbstractServantVerticle {
    private static final Logger LOGGER = LoggerFactory.getLogger(RoadVerticle.class);
    /** Telegram caps messages at 4096 chars; this leaves headroom while still fitting several incidents. */
    private static final int MAX_NOTIFICATION_LENGTH = 3500;
    /** A phone call interrupts driving, so accidents/closures only get one at most this often. */
    private static final long CALL_COOLDOWN_MILLIS = TimeUnit.MINUTES.toMillis(30);

    public RoadVerticle() {
        super(Constant.ROAD_VERTICLE);

        supportedActions(Actions.values());
        supportedEvents(Events.PARROT_LOCATION_RECEIVED);
    }

    @Override
    public void start() {
        LOGGER.debug("starting road...");
        super.start();

        vertx.setPeriodic(TimeUnit.MINUTES.toMillis(1), id -> publishAction(Actions.CHECK_MONITORING));

        LOGGER.info("started road");
    }

    Map<String, RoadUtils.TrackingInfo> monitoring_list = new HashMap<>();

    public enum Actions implements Action {
        START_MONITORING(TextMessage.class),
        CHECK_MONITORING(null),
        STOP_MONITORING(TextMessage.class)
        ;

        private Class<?> mBeanClass;

        private Actions (Class<?> beanClass) {
            this.mBeanClass = beanClass;
        }

        @Override
        public Class<?> getPayloadClass() {
            return this.mBeanClass;
        }

    }

    public void parrot_location_received(LocationReceived location) {
        RoadUtils.TrackingInfo trackingInfo = this.monitoring_list.get(location.getUser());
        if (trackingInfo == null) return;

        trackingInfo.segments = RoadUtils.advancePosition(
                trackingInfo.segments, new RoadUtils.TrackPoint(location.getLat(), location.getLon()));
    }

    public void check_monitoring() throws IOException {
        for (String user : this.monitoring_list.keySet()) {
            check_monitoring_user(user);
        }
    }

    private void check_monitoring_user(String user) throws IOException {
        LOGGER.info("Checking for user [{}]...", user);

        RoadUtils.TrackingInfo trackingInfo = this.monitoring_list.get(user);

        List<RoadUtils.DGTSituationRecord> allIncidents = RoadUtils.fetchActiveIncidents();
        List<RoadUtils.DGTSituationRecord> onRoute = RoadUtils.resolveIncidentsOnRoute(trackingInfo.segments, allIncidents);

        List<RoadUtils.DGTSituationRecord> newIncidents = RoadUtils.resolveNewIncidents(trackingInfo.knownIncidents, onRoute);
        trackingInfo.knownIncidents = onRoute;

        if (!newIncidents.isEmpty()) {
            StringBuilder body = new StringBuilder("Nuevas incidencias en tu ruta:\n");
            for (RoadUtils.DGTSituationRecord record : newIncidents) {
                body.append(record.describe()).append("\n");
            }

            String text = body.length() > MAX_NOTIFICATION_LENGTH
                    ? body.substring(0, MAX_NOTIFICATION_LENGTH) + "..."
                    : body.toString();

            TextMessage message = new TextMessage(user, text);
            publishAction(ParrotVerticle.Actions.SEND, message);
        }

        List<RoadUtils.DGTSituationRecord> seriousNew = RoadUtils.filterSerious(newIncidents);
        if (!seriousNew.isEmpty() && System.currentTimeMillis() - trackingInfo.lastCallAtMillis >= CALL_COOLDOWN_MILLIS) {
            String callText = "Alerta en tu ruta: " + seriousNew.stream()
                    .map(RoadUtils.DGTSituationRecord::describe)
                    .collect(Collectors.joining(". "));

            publishAction(HomeVerticle.Actions.PHONE_CALL, new PhoneCallRequest(callText));
            trackingInfo.lastCallAtMillis = System.currentTimeMillis();
        }
    }

    public void start_monitoring(TextMessage message, final Message<Object> msg) throws Exception {
        String user = message.getUser();

        LOGGER.info("start_monitoring_1");
        vertx.executeBlocking((promise) -> {
            try {
                LOGGER.info("Adding monitoring for [{},{}]", message.getUser(), message.getMessage());
                List<RoadUtils.RouteSegment> segments = RoadUtils.composeRoute(message.getMessage());

                RoadUtils.TrackingInfo trackingInfo = new RoadUtils.TrackingInfo();
                trackingInfo.segments = segments;

                this.monitoring_list.put(user, trackingInfo);

                String roads = segments.stream().map(RoadUtils.RouteSegment::getCarretera).distinct()
                        .collect(Collectors.joining(", "));
                TextMessage response = new TextMessage(user, "Starting monitor: " + roads);
                publishAction(ParrotVerticle.Actions.SEND, response);
            } catch (Exception e) {
                LOGGER.warn(e.getMessage(), e);
                throw new ServantException(e);
            }

        });
        LOGGER.info("start_monitoring_2");

        MessageBuilder.ReplyBuilder builderOn = MessageBuilder.createReply();
        builderOn.setOk();
        builderOn.setMessage("Registering monitor...");
        msg.reply(builderOn.build());
    }

    public void stop_monitoring(TextMessage message, final Message<Object> msg) {
        String user = message.getUser();
        Object current = this.monitoring_list.remove(user);

        MessageBuilder.ReplyBuilder builderOn = MessageBuilder.createReply();
        if (current != null) {
            builderOn.setOk();
            builderOn.setMessage("removed track info");
        } else {
            builderOn.setError();
            builderOn.setMessage("cannot remove info");
        }

        msg.reply(builderOn.build());
    }



}
