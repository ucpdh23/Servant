package es.xan.servantv3.road;

import com.google.common.collect.Lists;
import es.xan.servantv3.JsonUtils;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.impl.URIDecoder;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.http.Header;
import org.apache.http.HttpEntity;
import org.apache.http.client.config.CookieSpecs;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.entity.EntityBuilder;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.utils.URIBuilder;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Resolves a shared Google Maps route into the sequence of DGT-tracked roads it uses, and
 * fetches/filters the DGT's "etraffic" live situations feed against that route.
 *
 * The DGT retired its old infocar.dgt.es/etraffic/BuscarElementos endpoint (it now just
 * redirects to a new SPA at etraffic.dgt.es/etrafficWEB/); the real data now comes from
 * POST https://etraffic.dgt.es/etrafficWEB/api/cache/getFilteredData, whose response body is
 * base64 + a trivial fixed-key XOR (not real security, just light obfuscation against casual
 * scraping - reversed by {@link #decodeResponse(String)}).
 */
public class RoadUtils {
    private static final Logger LOGGER = LoggerFactory.getLogger(RoadUtils.class);

    private static CloseableHttpClient sHttpClient = null;

    static {
        RoadUtils.sHttpClient = HttpClients.custom()
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setCookieSpec(CookieSpecs.STANDARD)
                        .build())
                .build();
    }

    /** Within this distance an incident's geometry counts as "on our route", not just on the same road. */
    public static final double DEFAULT_BUFFER_KM = 0.6;

    /** A live-location ping further than this from any point of the route is treated as noise/off-route, not progress. */
    public static final double MAX_POSITION_JUMP_KM = 3.0;

    /** Speed between two consecutive live-location pings above this counts towards "driving", not still parked. */
    public static final double DEFAULT_DRIVING_SPEED_KMH = 20.0;

    /** How many consecutive above-threshold gaps are needed before departure counts as confirmed - avoids a single noisy/fast GPS jump right after sharing location triggering it. */
    private static final int DRIVING_CONFIRMATION_SAMPLES = 2;

    private static final String DGT_FILTERED_DATA_URL = "https://etraffic.dgt.es/etrafficWEB/api/cache/getFilteredData";
    private static final List<String> FILTROS_VIA = Arrays.asList(
            "Carreteras cortadas", "Tráfico lento", "Circulación restringida",
            "Desvíos y embolsamientos", "Otras vialidades");
    private static final List<String> FILTROS_CAUSA = Arrays.asList(
            "Obras", "Accidente", "Meteorológicos", "Restricciones de circulación", "Otras incidencias");
    private static final int XOR_KEY = 'f';

    // ---------------------------------------------------------------------
    // Entry point: shared Google Maps link -> ordered list of road segments
    // ---------------------------------------------------------------------

    public static List<RouteSegment> composeRoute(String message) throws IOException, URISyntaxException {
        String gMapURL = _extractRequest(message);
        LOGGER.info("extracted [{}]", gMapURL);

        if (gMapURL == null) return null;

        Pair<TrackPoint, TrackPoint> extremes = _resolveSourceAndOrigin(gMapURL);
        if (extremes == null) return null;

        List<RoadStep> steps = resolveRouteSteps(extremes.getLeft(), extremes.getRight());
        LOGGER.info("route resolved into [{}] steps", steps.size());

        List<RouteSegment> segments = groupStepsIntoSegments(steps);
        LOGGER.info("grouped into [{}] road segments: {}", segments.size(),
                segments.stream().map(it -> it.carretera).distinct().collect(Collectors.toList()));

        return segments;
    }

    private static String toLonLat(TrackPoint point) {
        return Double.toString(point.lon) + "," + Double.toString(point.lat);
    }

    static List<RoadStep> resolveRouteSteps(TrackPoint from, TrackPoint to) throws URISyntaxException, IOException {
        List<RoadStep> output = new ArrayList<>();

        URI uri = new URIBuilder("https://routing.openstreetmap.de/routed-car/route/v1/driving/"
                + toLonLat(from) + ";" + toLonLat(to))
                .addParameter("overview", "false")
                .addParameter("geometries", "geojson")
                .addParameter("steps", "true")
                .build();

        HttpGet request = new HttpGet(uri);
        request.addHeader("Accept", "application/json");

        try (CloseableHttpResponse response = sHttpClient.execute(request)) {
            int statusCode = response.getStatusLine().getStatusCode();
            LOGGER.info("resolveRouteSteps status code: [{}]", statusCode);

            HttpEntity entity = response.getEntity();
            if (entity == null || statusCode != 200) return output;

            JsonObject root = new JsonObject(EntityUtils.toString(entity));
            if (!"Ok".equals(root.getString("code"))) return output;

            JsonArray steps = root.getJsonArray("routes").getJsonObject(0)
                    .getJsonArray("legs").getJsonObject(0)
                    .getJsonArray("steps");

            for (int i = 0; i < steps.size(); i++) {
                JsonObject step = steps.getJsonObject(i);
                String ref = step.getString("ref", "");

                JsonArray coordinates = step.getJsonObject("geometry").getJsonArray("coordinates");
                List<TrackPoint> points = toTrackPoints(coordinates);

                output.add(new RoadStep(ref, points));
            }
        }

        return output;
    }

    /** Merges consecutive steps that share the same road ref into one segment; unnamed/unreferenced steps (city streets) break the chain. */
    static List<RouteSegment> groupStepsIntoSegments(List<RoadStep> steps) {
        List<RouteSegment> output = new ArrayList<>();

        RouteSegment current = null;
        for (RoadStep step : steps) {
            if (step.ref == null || step.ref.isEmpty()) {
                current = null;
                continue;
            }

            if (current == null || !current.carretera.equals(step.ref)) {
                current = new RouteSegment(step.ref);
                output.add(current);
            }

            current.points.addAll(step.points);
        }

        return output;
    }

    // ---------------------------------------------------------------------
    // DGT live situations feed
    // ---------------------------------------------------------------------

    public static List<DGTSituationRecord> fetchActiveIncidents() throws IOException {
        HttpPost request = new HttpPost(DGT_FILTERED_DATA_URL);
        request.addHeader("Accept", "application/json, text/plain, */*");
        request.addHeader("Origin", "https://etraffic.dgt.es");
        request.addHeader("Referer", "https://etraffic.dgt.es/etrafficWEB/");

        JsonObject body = new JsonObject();
        body.put("filtrosVia", FILTROS_VIA);
        body.put("filtrosCausa", FILTROS_CAUSA);
        request.setEntity(EntityBuilder.create()
                .setText(body.encode())
                .setContentType(ContentType.APPLICATION_JSON)
                .build());

        try (CloseableHttpResponse response = sHttpClient.execute(request)) {
            int statusCode = response.getStatusLine().getStatusCode();
            LOGGER.info("fetchActiveIncidents status code: [{}]", statusCode);

            HttpEntity entity = response.getEntity();
            if (entity == null || statusCode != 200) return new ArrayList<>();

            String decoded = decodeResponse(EntityUtils.toString(entity));
            FilteredDataResponse parsed = JsonUtils.toBean(decoded, FilteredDataResponse.class);

            return parsed != null && parsed.situationsRecords != null ? parsed.situationsRecords : new ArrayList<>();
        }
    }

    /** Reverses the DGT API's response obfuscation: base64, then XOR every byte with a fixed key. */
    static String decodeResponse(String base64Body) {
        byte[] decoded = Base64.getDecoder().decode(base64Body.trim());
        byte[] xored = new byte[decoded.length];
        for (int i = 0; i < decoded.length; i++) {
            xored[i] = (byte) (decoded[i] ^ XOR_KEY);
        }
        return new String(xored, StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------------
    // Filtering: which incidents actually affect our route
    // ---------------------------------------------------------------------

    public static List<DGTSituationRecord> resolveIncidentsOnRoute(List<RouteSegment> segments, List<DGTSituationRecord> allIncidents) {
        return resolveIncidentsOnRoute(segments, allIncidents, DEFAULT_BUFFER_KM);
    }

    static List<DGTSituationRecord> resolveIncidentsOnRoute(List<RouteSegment> segments, List<DGTSituationRecord> allIncidents, double bufferKm) {
        Map<String, DGTSituationRecord> output = new LinkedHashMap<>();

        for (RouteSegment segment : segments) {
            for (DGTSituationRecord record : allIncidents) {
                if (output.containsKey(record.situationId)) continue;

                if (isRelevant(record, segment, bufferKm)) {
                    output.put(record.situationId, record);
                }
            }
        }

        return new ArrayList<>(output.values());
    }

    static boolean isRelevant(DGTSituationRecord record, RouteSegment segment, double bufferKm) {
        if (!sameRoad(segment.carretera, record.carretera)) return false;

        List<TrackPoint> incidentPoints = parseGeometry(record.geometria);
        if (incidentPoints.isEmpty()) return false;

        double minDistance = Double.MAX_VALUE;
        for (TrackPoint incidentPoint : incidentPoints) {
            for (TrackPoint routePoint : segment.points) {
                minDistance = Math.min(minDistance, distanceKm(incidentPoint, routePoint));
            }
        }

        if (minDistance > bufferKm) return false;

        return isSameDirection(record, incidentPoints, segment.points);
    }

    /**
     * OSRM sometimes tags a stretch as e.g. "A-5R" (a collector/frontage carriageway) where the
     * DGT just calls the whole thing "A-5" - comparing refs with a trailing letter stripped
     * catches that without hardcoding every such pair. The proximity check that follows is what
     * actually keeps this safe: a mismatched-but-similar ref only matches if its incident's
     * geometry is genuinely within bufferKm of our route.
     */
    static boolean sameRoad(String routeRef, String incidentRef) {
        if (routeRef == null || incidentRef == null) return false;
        if (routeRef.equals(incidentRef)) return true;
        return stripTrailingLetter(routeRef).equals(stripTrailingLetter(incidentRef));
    }

    private static String stripTrailingLetter(String ref) {
        return ref.replaceAll("[A-Za-z]$", "");
    }

    /**
     * On a divided road, "sentido" tells us which carriageway the incident affects. The DGT
     * doesn't expose a separate "this is the forward/backward point" flag, so instead we compare
     * the order in which OUR route visits the incident's own geometry endpoints: if we reach its
     * first point before its last point, we're travelling the same way that geometry was recorded
     * (assumed to be consistently pkIni-end -> pkFin-end), so it affects us. When that can't be
     * determined (single-point geometry, or both ends equally close to the same spot) we default
     * to including it rather than silently hiding a possible warning.
     */
    static boolean isSameDirection(DGTSituationRecord record, List<TrackPoint> incidentPoints, List<TrackPoint> routePoints) {
        String sentido = record.sentido;
        if (sentido == null || "both".equals(sentido) || "unknown".equals(sentido)) return true;
        if (incidentPoints.size() < 2) return true;

        int idxStart = nearestIndex(incidentPoints.get(0), routePoints);
        int idxEnd = nearestIndex(incidentPoints.get(incidentPoints.size() - 1), routePoints);
        if (idxStart == idxEnd) return true;

        return idxStart < idxEnd;
    }

    static int nearestIndex(TrackPoint point, List<TrackPoint> routePoints) {
        int best = 0;
        double bestDistance = Double.MAX_VALUE;

        for (int i = 0; i < routePoints.size(); i++) {
            double distance = distanceKm(point, routePoints.get(i));
            if (distance < bestDistance) {
                bestDistance = distance;
                best = i;
            }
        }

        return best;
    }

    static List<TrackPoint> parseGeometry(String geoJson) {
        List<TrackPoint> output = new ArrayList<>();
        if (geoJson == null || geoJson.isEmpty()) return output;

        JsonObject root = new JsonObject(geoJson);
        String type = root.getString("type");
        JsonArray coordinates = root.getJsonArray("coordinates");

        if ("MultiLineString".equals(type)) {
            for (int i = 0; i < coordinates.size(); i++) {
                output.addAll(toTrackPoints(coordinates.getJsonArray(i)));
            }
        } else if ("LineString".equals(type)) {
            output.addAll(toTrackPoints(coordinates));
        } else if ("Point".equals(type)) {
            output.add(new TrackPoint(coordinates.getDouble(1), coordinates.getDouble(0)));
        }

        return output;
    }

    private static List<TrackPoint> toTrackPoints(JsonArray lonLatPairs) {
        List<TrackPoint> output = new ArrayList<>();
        for (int i = 0; i < lonLatPairs.size(); i++) {
            JsonArray pair = lonLatPairs.getJsonArray(i);
            output.add(new TrackPoint(pair.getDouble(1), pair.getDouble(0)));
        }
        return output;
    }

    static double distanceKm(TrackPoint a, TrackPoint b) {
        final int R = 6371;
        double lat1 = Math.toRadians(a.lat);
        double lon1 = Math.toRadians(a.lon);
        double lat2 = Math.toRadians(b.lat);
        double lon2 = Math.toRadians(b.lon);

        double dLat = lat2 - lat1;
        double dLon = lon2 - lon1;

        double sinLat = Math.sin(dLat / 2);
        double sinLon = Math.sin(dLon / 2);

        double h = sinLat * sinLat + Math.cos(lat1) * Math.cos(lat2) * sinLon * sinLon;
        double c = 2 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));

        return R * c;
    }

    // ---------------------------------------------------------------------
    // Advancing along the route as live-location pings come in from Telegram
    // ---------------------------------------------------------------------

    /**
     * Finds the route point closest to a live-location ping and drops everything behind it -
     * whole segments already travelled, and the already-travelled part of the current one - so
     * later checks stop re-scanning (and re-notifying about) ground already covered. A ping too
     * far from the route (GPS noise, or really off the planned route) is ignored rather than
     * trusted to truncate anything.
     */
    public static List<RouteSegment> advancePosition(List<RouteSegment> segments, TrackPoint currentLocation) {
        return advancePosition(segments, currentLocation, MAX_POSITION_JUMP_KM);
    }

    static List<RouteSegment> advancePosition(List<RouteSegment> segments, TrackPoint currentLocation, double maxDistanceKm) {
        int bestSegmentIdx = -1;
        int bestPointIdx = -1;
        double bestDistance = Double.MAX_VALUE;

        for (int s = 0; s < segments.size(); s++) {
            List<TrackPoint> points = segments.get(s).points;
            for (int p = 0; p < points.size(); p++) {
                double distance = distanceKm(currentLocation, points.get(p));
                if (distance < bestDistance) {
                    bestDistance = distance;
                    bestSegmentIdx = s;
                    bestPointIdx = p;
                }
            }
        }

        if (bestSegmentIdx == -1 || bestDistance > maxDistanceKm) return segments;

        RouteSegment current = segments.get(bestSegmentIdx);
        RouteSegment trimmedCurrent = new RouteSegment(current.carretera);
        trimmedCurrent.points.addAll(current.points.subList(bestPointIdx, current.points.size()));

        List<RouteSegment> output = new ArrayList<>();
        output.add(trimmedCurrent);
        output.addAll(segments.subList(bestSegmentIdx + 1, segments.size()));

        return output;
    }

    // ---------------------------------------------------------------------
    // Detecting that the trip has actually started, from live-location speed
    // ---------------------------------------------------------------------

    public static class PositionSample {
        final TrackPoint point;
        final long atMillis;

        public PositionSample(TrackPoint point, long atMillis) {
            this.point = point;
            this.atMillis = atMillis;
        }
    }

    /** consecutiveFastSamples counts above-threshold gaps seen so far - see DRIVING_CONFIRMATION_SAMPLES. */
    public static class SpeedTracker {
        final PositionSample last;
        final int consecutiveFastSamples;

        public SpeedTracker() {
            this(null, 0);
        }

        private SpeedTracker(PositionSample last, int consecutiveFastSamples) {
            this.last = last;
            this.consecutiveFastSamples = consecutiveFastSamples;
        }
    }

    public static SpeedTracker recordSample(SpeedTracker tracker, PositionSample sample, double thresholdKmh) {
        if (tracker.last == null) return new SpeedTracker(sample, 0);

        double speed = speedKmh(tracker.last, sample);
        int streak = speed >= thresholdKmh ? tracker.consecutiveFastSamples + 1 : 0;

        return new SpeedTracker(sample, streak);
    }

    public static boolean isDriving(SpeedTracker tracker) {
        return tracker.consecutiveFastSamples >= DRIVING_CONFIRMATION_SAMPLES;
    }

    static double speedKmh(PositionSample from, PositionSample to) {
        double hours = (to.atMillis - from.atMillis) / 3_600_000.0;
        if (hours <= 0) return 0;

        return distanceKm(from.point, to.point) / hours;
    }

    // ---------------------------------------------------------------------
    // Limiting how far ahead we look, and how far ahead something is
    // ---------------------------------------------------------------------

    /** Cuts the route down to at most maxKm ahead, walking its own points - not a straight line. */
    public static List<RouteSegment> withinHorizon(List<RouteSegment> segments, double maxKm) {
        List<RouteSegment> output = new ArrayList<>();
        double consumedKm = 0;

        for (RouteSegment segment : segments) {
            List<TrackPoint> points = segment.points;
            if (points.isEmpty()) continue;

            List<TrackPoint> kept = new ArrayList<>();
            kept.add(points.get(0));

            for (int i = 1; i < points.size(); i++) {
                double stepKm = distanceKm(points.get(i - 1), points.get(i));
                if (consumedKm + stepKm > maxKm) {
                    output.add(new RouteSegment(segment.carretera, kept));
                    return output;
                }

                consumedKm += stepKm;
                kept.add(points.get(i));
            }

            output.add(new RouteSegment(segment.carretera, kept));
        }

        return output;
    }

    /** Total length, in km, of what's left of the route - segments already behind us are assumed already dropped (see advancePosition). */
    public static double remainingDistanceKm(List<RouteSegment> segments) {
        double total = 0;

        for (RouteSegment segment : segments) {
            List<TrackPoint> points = segment.points;
            for (int i = 1; i < points.size(); i++) {
                total += distanceKm(points.get(i - 1), points.get(i));
            }
        }

        return total;
    }

    /**
     * How far ahead (in km, along the route) a matched incident is - walks the route's own
     * segments/points accumulating distance until it reaches the point nearest the incident's
     * geometry. Assumes the incident already passed isRelevant against these same segments;
     * returns the full remaining distance if it can't be located (e.g. empty geometry), which
     * errs towards treating it as further away rather than as immediately ahead.
     */
    public static double distanceAheadKm(List<RouteSegment> segments, DGTSituationRecord record) {
        List<TrackPoint> incidentPoints = parseGeometry(record.geometria);
        double cumulativeKm = 0;

        for (RouteSegment segment : segments) {
            List<TrackPoint> points = segment.points;
            if (!incidentPoints.isEmpty() && sameRoad(segment.carretera, record.carretera)) {
                int bestIdx = -1;
                double bestDistance = Double.MAX_VALUE;

                for (int i = 0; i < points.size(); i++) {
                    for (TrackPoint incidentPoint : incidentPoints) {
                        double distance = distanceKm(points.get(i), incidentPoint);
                        if (distance < bestDistance) {
                            bestDistance = distance;
                            bestIdx = i;
                        }
                    }
                }

                if (bestIdx != -1 && bestDistance <= DEFAULT_BUFFER_KM) {
                    for (int i = 1; i <= bestIdx; i++) {
                        cumulativeKm += distanceKm(points.get(i - 1), points.get(i));
                    }
                    return cumulativeKm;
                }
            }

            for (int i = 1; i < points.size(); i++) {
                cumulativeKm += distanceKm(points.get(i - 1), points.get(i));
            }
        }

        return cumulativeKm;
    }

    // ---------------------------------------------------------------------
    // Serious enough to call, not just message: accidents and full road closures
    // ---------------------------------------------------------------------

    public static boolean isSerious(DGTSituationRecord record) {
        return "Accidente".equals(record.causa) || "Accidente".equals(record.subcausa)
                || "Carretera cortada".equals(record.subtipoVialidad);
    }

    public static List<DGTSituationRecord> filterSerious(List<DGTSituationRecord> incidents) {
        return incidents.stream().filter(RoadUtils::isSerious).collect(Collectors.toList());
    }

    // ---------------------------------------------------------------------
    // Resolving the shared Google Maps link into origin/destination coordinates
    // ---------------------------------------------------------------------

    private static Pair<TrackPoint, TrackPoint> _resolveSourceAndOrigin(String gMapURL) throws IOException, URISyntaxException {
        HttpGet request = new HttpGet(gMapURL);

        CloseableHttpClient instance = HttpClients.custom().disableRedirectHandling().build();

        try (CloseableHttpResponse response = instance.execute(request)) {
            int statusCode = response.getStatusLine().getStatusCode();
            LOGGER.info("_resolveSourceAndOrigin response status code: [{}]", statusCode);

            if (statusCode == 302) {
                Header[] locations = response.getHeaders("location");
                String destination = locations[0].getValue();

                String start = null;
                String end = null;
                boolean processing = false;
                for (String part : destination.split("/")) {
                    if ("dir".equals(part)) {
                        processing = true;
                    } else if (processing) {
                        if (start == null) start = part;
                        else if (end == null) end = part;
                        else break;
                    }
                }

                List<TrackPoint> trackPoints = resolveTrackPonts(Lists.newArrayList(start, end));
                LOGGER.info("track from [{}] to [{}]", trackPoints.get(0), trackPoints.get(1));

                return Pair.of(trackPoints.get(0), trackPoints.get(1));
            } else {
                LOGGER.warn("unexpected statusCode [{}] resolving the shared link", statusCode);
            }
        }

        return null;
    }

    private static List<TrackPoint> resolveTrackPonts(List<String> extremes) throws URISyntaxException, IOException {
        List<TrackPoint> output = new ArrayList<>();
        for (String extreme : extremes) {
            TrackPoint coordinate = resolveCoordinate(extreme);

            if (coordinate == null) {
                LOGGER.info("resolving location from end [{}]", extreme);

                extreme = URIDecoder.decodeURIComponent(extreme);
                HttpGet request = new HttpGet("https://nominatim.openstreetmap.org/search");
                URI uri = new URIBuilder(request.getURI())
                        .addParameter("q", extreme)
                        .addParameter("format", "json")
                        .addParameter("viewbox", "-11.634521484375,36.10237644873644,5.614013671875001,43.6599240747891")
                        .build();

                request.setURI(uri);

                try (CloseableHttpResponse response = sHttpClient.execute(request)) {
                    HttpEntity entity = response.getEntity();
                    if (entity != null) {
                        JsonObject jsonObject = null;
                        String jsonString = EntityUtils.toString(entity);
                        if (jsonString.startsWith("[")) {
                            var jsonArray = new JsonArray(jsonString);
                            jsonObject = jsonArray.getJsonObject(0);
                        } else if (jsonString.startsWith("{")) {
                            jsonObject = new JsonObject(jsonString);
                        }

                        LOGGER.debug("[{}]", jsonObject);
                        coordinate = new TrackPoint(Double.parseDouble(jsonObject.getString("lat")), Double.parseDouble(jsonObject.getString("lon")));
                    }
                }
            }

            if (coordinate != null) {
                output.add(coordinate);
            }
        }

        return output;
    }

    private static TrackPoint resolveCoordinate(String extreme) {
        Pattern compile = Pattern.compile("(-?(\\d+(.\\d+)?)),(-?(\\d+(.\\d+)?))");
        Matcher matcher = compile.matcher(extreme);
        if (matcher.matches()) {
            String lat = matcher.group(1);
            String lon = matcher.group(4);

            return new TrackPoint(Double.parseDouble(lat), Double.parseDouble(lon));
        }

        return null;
    }

    private static String _extractRequest(String input) {
        String regex = "\\bhttps://[\\w\\-]+(\\.[\\w\\-]+)+[/\\w\\-\\.@?^=%&:/~\\+#]*[\\w\\-\\@?^=%&/~\\+#]";
        Pattern pattern = Pattern.compile(regex);
        Matcher matcher = pattern.matcher(input);

        while (matcher.find()) {
            return matcher.group();
        }

        return null;
    }

    // ---------------------------------------------------------------------
    // Model
    // ---------------------------------------------------------------------

    public static class TrackPoint {
        final double lat;
        final double lon;

        public TrackPoint(double lat, double lon) {
            this.lat = lat;
            this.lon = lon;
        }

        public double getLat() { return lat; }
        public double getLon() { return lon; }

        @Override
        public String toString() {
            return lat + "," + lon;
        }
    }

    static class RoadStep {
        final String ref;
        final List<TrackPoint> points;

        RoadStep(String ref, List<TrackPoint> points) {
            this.ref = ref;
            this.points = points;
        }
    }

    public static class RouteSegment {
        final String carretera;
        final List<TrackPoint> points = new ArrayList<>();

        RouteSegment(String carretera) {
            this.carretera = carretera;
        }

        RouteSegment(String carretera, List<TrackPoint> points) {
            this.carretera = carretera;
            this.points.addAll(points);
        }

        public String getCarretera() { return carretera; }
        public List<TrackPoint> getPoints() { return points; }
    }

    /** Everything about the one trip RoadVerticle may be tracking at a time - see its own doc for why only one. */
    public static class TripState {
        public enum Phase { WAITING_FOR_DEPARTURE, VIAJE }

        public final String user;
        public List<RouteSegment> segments;
        public final double totalRouteKm;
        public final long departureDeadlineAtMillis;

        public Phase phase = Phase.WAITING_FOR_DEPARTURE;
        public SpeedTracker speedTracker = new SpeedTracker();
        public long tripStartedAtMillis;
        public long lastHeartbeatAtMillis = 0;
        public long lastCallAtMillis = 0;

        public TripState(String user, List<RouteSegment> segments, double totalRouteKm, long departureTimeoutMillis) {
            this.user = user;
            this.segments = segments;
            this.totalRouteKm = totalRouteKm;
            this.departureDeadlineAtMillis = System.currentTimeMillis() + departureTimeoutMillis;
        }
    }

    private static class FilteredDataResponse {
        List<DGTSituationRecord> situationsRecords;
    }

    /** One row of the DGT's live "situationsRecords" feed - see the class doc for the endpoint. */
    public static class DGTSituationRecord {
        public String situationId;
        public String carretera;
        public String sentido;
        public Double pkIni;
        public Double pkFin;
        public String causa;
        public String subcausa;
        public String subtipoVialidad;
        public String municipioIni;
        public String hacia;
        public String geometria;

        public String describe() {
            StringBuilder sb = new StringBuilder();
            sb.append(carretera != null ? carretera : "?");

            if (pkIni != null) {
                sb.append(" pk ").append(pkIni);
                if (pkFin != null && !pkFin.equals(pkIni)) {
                    sb.append("-").append(pkFin);
                }
            }

            if (municipioIni != null && !municipioIni.isEmpty()) {
                sb.append(" (").append(municipioIni).append(")");
            }

            sb.append(": ");
            sb.append(subcausa != null && !subcausa.isEmpty() ? subcausa : causa);

            if (hacia != null && !hacia.isEmpty()) {
                sb.append(" hacia ").append(hacia);
            }

            return sb.toString();
        }
    }
}
