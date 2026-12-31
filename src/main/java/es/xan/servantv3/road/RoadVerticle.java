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

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Monitors a single car trip - there's only ever one, not one per user (see TripState) - through
 * three phases:
 *
 * 1. WAITING_FOR_DEPARTURE: route just registered. Live-location pings are watched for a sign of
 *    actually driving (speed, see RoadUtils.isDriving); once confirmed, or after
 *    DEPARTURE_TIMEOUT_MILLIS with no such sign either way, the trip moves to VIAJE.
 * 2. VIAJE: every check (checkTripProgress) looks only HORIZON_KM ahead, not the whole remaining
 *    route. A serious incident (accident/full closure) within SERIOUS_INCIDENT_RANGE_KM triggers
 *    a phone call instead of waiting; otherwise a Telegram status message goes out every
 *    HEARTBEAT_INTERVAL_MILLIS regardless of whether anything changed - no more silent "nothing
 *    to report" the way the old new-incident-only notifications worked.
 * 3. Arrival (remainingDistanceKm <= ARRIVAL_RANGE_KM): one phone call with a trip summary, then
 *    the trip is dropped - no explicit "untrack" needed.
 *
 * Deliberately NOT built on registerStateMachine/Agent (see SecurityModeVerticle for that
 * pattern): nearly every transition here needs blocking network I/O (DGT, OSRM, the Maps link),
 * and Agent's Then runs synchronously on the event loop - fine for toggling a lamp, not for an
 * HTTP call. Each network-touching step below kicks off vertx.executeBlocking itself instead.
 */
public class RoadVerticle extends AbstractServantVerticle {
    private static final Logger LOGGER = LoggerFactory.getLogger(RoadVerticle.class);

    /** Telegram caps messages at 4096 chars; this leaves headroom while still fitting several incidents. */
    private static final int MAX_NOTIFICATION_LENGTH = 3500;
    /** How long to wait for a live-location ping to confirm driving before giving up and moving on anyway. */
    private static final long DEPARTURE_TIMEOUT_MILLIS = TimeUnit.MINUTES.toMillis(15);
    /** How far ahead incidents are even looked at - not the whole remaining route. */
    private static final double HORIZON_KM = 100.0;
    /** Cadence of the "still going, here's the state of the road" Telegram message. */
    private static final long HEARTBEAT_INTERVAL_MILLIS = TimeUnit.MINUTES.toMillis(30);
    /** A serious incident this close or closer gets a phone call instead of waiting for the next heartbeat. */
    private static final double SERIOUS_INCIDENT_RANGE_KM = 50.0;
    /** This close to the destination, call with a trip summary and stop monitoring. */
    private static final double ARRIVAL_RANGE_KM = 15.0;
    /** A phone call interrupts driving, so it only happens at most this often - shared by the departure, serious-incident and arrival calls. */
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

    /** The one trip being tracked, or null if none. */
    RoadUtils.TripState trip;

    public enum Actions implements Action {
        START_MONITORING(TextMessage.class),
        STOP_MONITORING(null),
        CHECK_MONITORING(null),
        GET_STATUS(null)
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
        if (trip == null || !trip.user.equals(location.getUser())) return;

        RoadUtils.TrackPoint point = new RoadUtils.TrackPoint(location.getLat(), location.getLon());
        trip.segments = RoadUtils.advancePosition(trip.segments, point);

        if (trip.phase == RoadUtils.TripState.Phase.WAITING_FOR_DEPARTURE) {
            RoadUtils.PositionSample sample = new RoadUtils.PositionSample(point, System.currentTimeMillis());
            trip.speedTracker = RoadUtils.recordSample(trip.speedTracker, sample, RoadUtils.DEFAULT_DRIVING_SPEED_KMH);

            if (RoadUtils.isDriving(trip.speedTracker)) {
                confirmDeparture(true);
            }
        }
    }

    public void check_monitoring() {
        if (trip == null) return;

        if (trip.phase == RoadUtils.TripState.Phase.WAITING_FOR_DEPARTURE
                && System.currentTimeMillis() >= trip.departureDeadlineAtMillis) {
            LOGGER.info("Departure not confirmed by speed within the timeout; moving to VIAJE without a call");
            confirmDeparture(false);
            return;
        }

        if (trip.phase == RoadUtils.TripState.Phase.VIAJE) {
            checkTripProgress();
        }
    }

    private void confirmDeparture(boolean withCall) {
        trip.phase = RoadUtils.TripState.Phase.VIAJE;
        trip.tripStartedAtMillis = System.currentTimeMillis();

        if (!withCall) return;

        vertx.executeBlocking((promise) -> {
            try {
                List<RoadUtils.DGTSituationRecord> incidents = fetchOnHorizon();
                callUser("Ya estás en marcha. " + describeSituation(incidents));
                trip.lastCallAtMillis = System.currentTimeMillis();
            } catch (Exception e) {
                LOGGER.warn(e.getMessage(), e);
            }
        });
    }

    private void checkTripProgress() {
        vertx.executeBlocking((promise) -> {
            try {
                RoadUtils.TripState current = this.trip;
                if (current == null) return;

                List<RoadUtils.DGTSituationRecord> horizonIncidents = fetchOnHorizon();
                long now = System.currentTimeMillis();

                List<RoadUtils.DGTSituationRecord> seriousNearby = horizonIncidents.stream()
                        .filter(RoadUtils::isSerious)
                        .filter(record -> RoadUtils.distanceAheadKm(current.segments, record) <= SERIOUS_INCIDENT_RANGE_KM)
                        .collect(Collectors.toList());

                if (!seriousNearby.isEmpty() && now - current.lastCallAtMillis >= CALL_COOLDOWN_MILLIS) {
                    String callText = "Incidencia grave en tu ruta: " + seriousNearby.stream()
                            .map(RoadUtils.DGTSituationRecord::describe)
                            .collect(Collectors.joining(". "));
                    callUser(callText);
                    current.lastCallAtMillis = now;
                }

                double remainingKm = RoadUtils.remainingDistanceKm(current.segments);

                if (remainingKm <= ARRIVAL_RANGE_KM) {
                    long minutes = TimeUnit.MILLISECONDS.toMinutes(now - current.tripStartedAtMillis);
                    double travelledKm = current.totalRouteKm - remainingKm;
                    String summary = String.format(
                            "Has llegado. Viaje de %d min, %.0f km recorridos, %d incidencia(s) en la ruta.",
                            minutes, travelledKm, seriousNearby.size());
                    callUser(summary);
                    this.trip = null;
                    return;
                }

                if (now - current.lastHeartbeatAtMillis >= HEARTBEAT_INTERVAL_MILLIS) {
                    String text = String.format("Quedan %.0f km. %s", remainingKm, describeSituation(horizonIncidents));
                    sendText(current.user, text);
                    current.lastHeartbeatAtMillis = now;
                }
            } catch (Exception e) {
                LOGGER.warn(e.getMessage(), e);
            }
        });
    }

    private List<RoadUtils.DGTSituationRecord> fetchOnHorizon() throws Exception {
        RoadUtils.TripState current = this.trip;
        if (current == null) return List.of();

        List<RoadUtils.RouteSegment> horizon = RoadUtils.withinHorizon(current.segments, HORIZON_KM);
        List<RoadUtils.DGTSituationRecord> allIncidents = RoadUtils.fetchActiveIncidents();
        return RoadUtils.resolveIncidentsOnRoute(horizon, allIncidents);
    }

    private static String describeSituation(List<RoadUtils.DGTSituationRecord> incidents) {
        if (incidents.isEmpty()) return "Sin incidencias en los próximos " + (int) HORIZON_KM + " km.";

        boolean anySerious = incidents.stream().anyMatch(RoadUtils::isSerious);
        String prefix = anySerious ? "Incidencias (alguna grave, ya avisada por llamada): " : "Incidencias leves: ";

        return prefix + incidents.stream().map(RoadUtils.DGTSituationRecord::describe).collect(Collectors.joining(". "));
    }

    private void sendText(String user, String text) {
        String truncated = text.length() > MAX_NOTIFICATION_LENGTH
                ? text.substring(0, MAX_NOTIFICATION_LENGTH) + "..."
                : text;

        publishAction(ParrotVerticle.Actions.SEND, new TextMessage(user, truncated));
    }

    private void callUser(String text) {
        if (trip == null) return;
        publishAction(HomeVerticle.Actions.PHONE_CALL, new PhoneCallRequest(text));
    }

    public void start_monitoring(TextMessage message, final Message<Object> msg) {
        String user = message.getUser();

        vertx.executeBlocking((promise) -> {
            try {
                LOGGER.info("Adding monitoring for [{},{}]", message.getUser(), message.getMessage());
                List<RoadUtils.RouteSegment> segments = RoadUtils.composeRoute(message.getMessage());
                double totalKm = RoadUtils.remainingDistanceKm(segments);

                this.trip = new RoadUtils.TripState(user, segments, totalKm, DEPARTURE_TIMEOUT_MILLIS);

                String roads = segments.stream().map(RoadUtils.RouteSegment::getCarretera).distinct()
                        .collect(Collectors.joining(", "));
                sendText(user, "Starting monitor: " + roads);
            } catch (Exception e) {
                // Used to fail in total silence - a timed-out "Registering monitor..." with no
                // follow-up and nothing in Telegram to explain why.
                LOGGER.warn(e.getMessage(), e);
                sendText(user, "No se ha podido arrancar el monitoring: " + e.getMessage());
            }
        });

        MessageBuilder.ReplyBuilder builderOn = MessageBuilder.createReply();
        builderOn.setOk();
        builderOn.setMessage("Registering monitor...");
        msg.reply(builderOn.build());
    }

    public void stop_monitoring(final Message<Object> msg) {
        MessageBuilder.ReplyBuilder builderOn = MessageBuilder.createReply();

        if (trip != null) {
            trip = null;
            builderOn.setOk();
            builderOn.setMessage("removed track info");
        } else {
            builderOn.setError();
            builderOn.setMessage("cannot remove info");
        }

        msg.reply(builderOn.build());
    }

    public void get_status(final Message<Object> msg) {
        if (trip == null) {
            MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();
            builder.setError();
            builder.setMessage("No hay ningún viaje en marcha.");
            msg.reply(builder.build());
            return;
        }

        vertx.executeBlocking((promise) -> {
            MessageBuilder.ReplyBuilder builder = MessageBuilder.createReply();

            try {
                RoadUtils.TripState current = this.trip;
                if (current == null) {
                    builder.setError();
                    builder.setMessage("No hay ningún viaje en marcha.");
                } else {
                    List<RoadUtils.DGTSituationRecord> incidents = fetchOnHorizon();
                    double remainingKm = RoadUtils.remainingDistanceKm(current.segments);

                    builder.setOk();
                    builder.setMessage(String.format("Quedan %.0f km. %s", remainingKm, describeSituation(incidents)));
                }
            } catch (Exception e) {
                LOGGER.warn(e.getMessage(), e);
                builder.setError();
                builder.setMessage(e.getMessage());
            }

            msg.reply(builder.build());
        });
    }
}
