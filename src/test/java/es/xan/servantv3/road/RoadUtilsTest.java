package es.xan.servantv3.road;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class RoadUtilsTest {

    // ---------------------------------------------------------------
    // decodeResponse
    // ---------------------------------------------------------------

    @Test
    public void decodeResponse_reversesTheBase64XorEncodingTheDgtApiUses() {
        String original = "{\"situationsRecords\":[]}";

        byte[] raw = original.getBytes(StandardCharsets.UTF_8);
        byte[] xored = new byte[raw.length];
        for (int i = 0; i < raw.length; i++) xored[i] = (byte) (raw[i] ^ 'f');
        String encoded = Base64.getEncoder().encodeToString(xored);

        assertEquals(original, RoadUtils.decodeResponse(encoded));
    }

    // ---------------------------------------------------------------
    // parseGeometry
    // ---------------------------------------------------------------

    @Test
    public void parseGeometry_parsesALineString() {
        String geoJson = "{\"type\":\"LineString\",\"coordinates\":[[-4.0,40.0],[-4.1,39.9]]}";

        List<RoadUtils.TrackPoint> points = RoadUtils.parseGeometry(geoJson);

        assertEquals(2, points.size());
        assertEquals(40.0, points.get(0).getLat(), 0.0001);
        assertEquals(-4.0, points.get(0).getLon(), 0.0001);
        assertEquals(39.9, points.get(1).getLat(), 0.0001);
    }

    @Test
    public void parseGeometry_flattensAMultiLineString() {
        String geoJson = "{\"type\":\"MultiLineString\",\"coordinates\":"
                + "[[[-4.0,40.0],[-4.0,39.9]],[[-4.0,39.8],[-4.0,39.7]]]}";

        List<RoadUtils.TrackPoint> points = RoadUtils.parseGeometry(geoJson);

        assertEquals(4, points.size());
        assertEquals(39.7, points.get(3).getLat(), 0.0001);
    }

    @Test
    public void parseGeometry_parsesAPoint() {
        // the DGT reports single-vehicle incidents ("Vehículo detenido") as a GeoJSON Point
        String geoJson = "{\"type\":\"Point\",\"coordinates\":[-5.63787,40.83994]}";

        List<RoadUtils.TrackPoint> points = RoadUtils.parseGeometry(geoJson);

        assertEquals(1, points.size());
        assertEquals(40.83994, points.get(0).getLat(), 0.0001);
        assertEquals(-5.63787, points.get(0).getLon(), 0.0001);
    }

    @Test
    public void parseGeometry_emptyForBlankInput() {
        assertTrue(RoadUtils.parseGeometry(null).isEmpty());
        assertTrue(RoadUtils.parseGeometry("").isEmpty());
    }

    // ---------------------------------------------------------------
    // groupStepsIntoSegments
    // ---------------------------------------------------------------

    @Test
    public void groupStepsIntoSegments_mergesConsecutiveStepsOnTheSameRoad() {
        RoadUtils.RoadStep a5Step1 = new RoadUtils.RoadStep("A-5", point(40.0, -4.0));
        RoadUtils.RoadStep a5Step2 = new RoadUtils.RoadStep("A-5", point(39.9, -4.0));
        RoadUtils.RoadStep a66Step = new RoadUtils.RoadStep("A-66", point(39.0, -6.0));

        List<RoadUtils.RouteSegment> segments = RoadUtils.groupStepsIntoSegments(
                Arrays.asList(a5Step1, a5Step2, a66Step));

        assertEquals(2, segments.size());
        assertEquals("A-5", segments.get(0).getCarretera());
        assertEquals(2, segments.get(0).getPoints().size());
        assertEquals("A-66", segments.get(1).getCarretera());
    }

    @Test
    public void groupStepsIntoSegments_breaksTheChainOnAnUnnamedStep() {
        RoadUtils.RoadStep before = new RoadUtils.RoadStep("A-5", point(40.0, -4.0));
        RoadUtils.RoadStep cityStreet = new RoadUtils.RoadStep("", point(40.0, -4.0));
        RoadUtils.RoadStep after = new RoadUtils.RoadStep("A-5", point(39.9, -4.0));

        List<RoadUtils.RouteSegment> segments = RoadUtils.groupStepsIntoSegments(
                Arrays.asList(before, cityStreet, after));

        // same road ref, but not merged because the city street in between broke the chain
        assertEquals(2, segments.size());
        assertEquals("A-5", segments.get(0).getCarretera());
        assertEquals("A-5", segments.get(1).getCarretera());
    }

    // ---------------------------------------------------------------
    // resolveIncidentsOnRoute: road + proximity + direction
    // ---------------------------------------------------------------

    @Test
    public void sameRoad_matchesOsrmsCollectorCarriagewayRefToTheDgtsPlainRoadName() {
        // OSRM tags Madrid's A-5 collector lanes "A-5R"; the DGT just reports incidents as "A-5"
        assertTrue(RoadUtils.sameRoad("A-5R", "A-5"));
        assertTrue(RoadUtils.sameRoad("A-5", "A-5R"));
        assertTrue(RoadUtils.sameRoad("A-5", "A-5"));
    }

    @Test
    public void sameRoad_doesNotMatchUnrelatedRoads() {
        assertFalse(RoadUtils.sameRoad("A-5", "A-4"));
        assertFalse(RoadUtils.sameRoad("A-66", "N-630"));
    }

    @Test
    public void resolveIncidentsOnRoute_excludesIncidentsOnADifferentRoad() {
        RoadUtils.RouteSegment segment = segmentOf("A-5", 40.0, 39.8, 39.6, 39.4);

        RoadUtils.DGTSituationRecord incident = incident("A-4", "both",
                "{\"type\":\"LineString\",\"coordinates\":[[-4.0,39.8],[-4.0,39.7]]}");

        List<RoadUtils.DGTSituationRecord> result = RoadUtils.resolveIncidentsOnRoute(
                Arrays.asList(segment), Arrays.asList(incident), 0.6);

        assertTrue(result.isEmpty());
    }

    @Test
    public void resolveIncidentsOnRoute_excludesIncidentsFarFromTheRoute() {
        RoadUtils.RouteSegment segment = segmentOf("A-5", 40.0, 39.8, 39.6, 39.4);

        RoadUtils.DGTSituationRecord incident = incident("A-5", "both",
                "{\"type\":\"LineString\",\"coordinates\":[[-10.0,39.8],[-10.0,39.7]]}");

        List<RoadUtils.DGTSituationRecord> result = RoadUtils.resolveIncidentsOnRoute(
                Arrays.asList(segment), Arrays.asList(incident), 0.6);

        assertTrue(result.isEmpty());
    }

    @Test
    public void resolveIncidentsOnRoute_includesABothSentidoIncidentOnOurRoadAndClose() {
        RoadUtils.RouteSegment segment = segmentOf("A-5", 40.0, 39.8, 39.6, 39.4);

        RoadUtils.DGTSituationRecord incident = incident("A-5", "both",
                "{\"type\":\"LineString\",\"coordinates\":[[-4.0,39.8],[-4.0,39.7]]}");

        List<RoadUtils.DGTSituationRecord> result = RoadUtils.resolveIncidentsOnRoute(
                Arrays.asList(segment), Arrays.asList(incident), 0.6);

        assertEquals(1, result.size());
    }

    @Test
    public void resolveIncidentsOnRoute_includesADirectedIncidentThatRunsTheSameWayAsOurRoute() {
        // our route travels south: 40.0 -> 39.8 -> 39.6 -> 39.4 (index increases southward)
        RoadUtils.RouteSegment segment = segmentOf("A-5", 40.0, 39.8, 39.6, 39.4);

        // this incident's own geometry also runs north->south: first point ~111m from route
        // index 1 (39.8), last point ~111m from route index 3 (39.4) - close enough to match
        // (within the 0.6km buffer) but still far enough apart that nearestIndex isn't ambiguous
        RoadUtils.DGTSituationRecord incident = incident("A-5", "positive",
                "{\"type\":\"LineString\",\"coordinates\":[[-4.0,39.799],[-4.0,39.401]]}");

        List<RoadUtils.DGTSituationRecord> result = RoadUtils.resolveIncidentsOnRoute(
                Arrays.asList(segment), Arrays.asList(incident), 0.6);

        assertEquals(1, result.size());
    }

    @Test
    public void resolveIncidentsOnRoute_excludesADirectedIncidentThatRunsTheOppositeWay() {
        RoadUtils.RouteSegment segment = segmentOf("A-5", 40.0, 39.8, 39.6, 39.4);

        // same physical spots as the previous test, but its geometry is stored south->north
        RoadUtils.DGTSituationRecord incident = incident("A-5", "positive",
                "{\"type\":\"LineString\",\"coordinates\":[[-4.0,39.401],[-4.0,39.799]]}");

        List<RoadUtils.DGTSituationRecord> result = RoadUtils.resolveIncidentsOnRoute(
                Arrays.asList(segment), Arrays.asList(incident), 0.6);

        assertTrue(result.isEmpty());
    }

    @Test
    public void resolveIncidentsOnRoute_includesADirectedIncidentWithNoDirectionSignal() {
        RoadUtils.RouteSegment segment = segmentOf("A-5", 40.0, 39.8, 39.6, 39.4);

        // single-point geometry: can't tell which way it runs, so we default to including it
        RoadUtils.DGTSituationRecord incident = incident("A-5", "negative",
                "{\"type\":\"LineString\",\"coordinates\":[[-4.0,39.8]]}");

        List<RoadUtils.DGTSituationRecord> result = RoadUtils.resolveIncidentsOnRoute(
                Arrays.asList(segment), Arrays.asList(incident), 0.6);

        assertEquals(1, result.size());
    }

    // ---------------------------------------------------------------
    // isSerious / filterSerious
    // ---------------------------------------------------------------

    @Test
    public void isSerious_trueForAnAccidentByCausa() {
        RoadUtils.DGTSituationRecord record = withId("1");
        record.causa = "Accidente";

        assertTrue(RoadUtils.isSerious(record));
    }

    @Test
    public void isSerious_trueForAnAccidentBySubcausaEvenUnderAnotherCausa() {
        RoadUtils.DGTSituationRecord record = withId("1");
        record.causa = "Otras incidencias";
        record.subcausa = "Accidente";

        assertTrue(RoadUtils.isSerious(record));
    }

    @Test
    public void isSerious_trueForACompleteRoadClosure() {
        RoadUtils.DGTSituationRecord record = withId("1");
        record.subtipoVialidad = "Carretera cortada";

        assertTrue(RoadUtils.isSerious(record));
    }

    @Test
    public void isSerious_falseForRoutineIncidents() {
        RoadUtils.DGTSituationRecord stoppedVehicle = withId("1");
        stoppedVehicle.causa = "Otras incidencias";
        stoppedVehicle.subcausa = "Vehículo detenido";
        assertFalse(RoadUtils.isSerious(stoppedVehicle));

        RoadUtils.DGTSituationRecord roadworks = withId("2");
        roadworks.causa = "Obras";
        roadworks.subtipoVialidad = "Estrechamiento";
        assertFalse(RoadUtils.isSerious(roadworks));

        RoadUtils.DGTSituationRecord oneLaneClosed = withId("3");
        oneLaneClosed.subtipoVialidad = "Sentido cortado";
        assertFalse(RoadUtils.isSerious(oneLaneClosed));
    }

    @Test
    public void filterSerious_keepsOnlyTheSeriousOnes() {
        RoadUtils.DGTSituationRecord accident = withId("1");
        accident.causa = "Accidente";

        RoadUtils.DGTSituationRecord stoppedVehicle = withId("2");
        stoppedVehicle.subcausa = "Vehículo detenido";

        List<RoadUtils.DGTSituationRecord> result = RoadUtils.filterSerious(Arrays.asList(accident, stoppedVehicle));

        assertEquals(1, result.size());
        assertEquals("1", result.get(0).situationId);
    }

    // ---------------------------------------------------------------
    // withinHorizon / remainingDistanceKm / distanceAheadKm
    // ---------------------------------------------------------------

    @Test
    public void withinHorizon_keepsOnlyWhatFitsInTheBudget() {
        // ~22.2km per gap (0.2 deg lat)
        RoadUtils.RouteSegment segment = segmentOf("A-5", 40.0, 39.8, 39.6, 39.4);

        List<RoadUtils.RouteSegment> result = RoadUtils.withinHorizon(Arrays.asList(segment), 30.0);

        assertEquals(1, result.size());
        // 1st gap (~22.2km) fits; the 2nd would push the total past 30km, so it's dropped
        assertEquals(2, result.get(0).getPoints().size());
    }

    @Test
    public void withinHorizon_stopsAcrossSegmentsOnceTheBudgetIsSpent() {
        RoadUtils.RouteSegment first = segmentOf("A-5", 40.0, 39.8); // ~22.2km
        RoadUtils.RouteSegment second = segmentOf("A-66", 39.8, 39.6); // another ~22.2km

        List<RoadUtils.RouteSegment> result = RoadUtils.withinHorizon(Arrays.asList(first, second), 30.0);

        // first segment fits whole; the budget runs out crossing into the second, which is kept
        // only as its starting point, so the caller still knows which road comes next
        assertEquals(2, result.size());
        assertEquals("A-5", result.get(0).getCarretera());
        assertEquals(2, result.get(0).getPoints().size());
        assertEquals("A-66", result.get(1).getCarretera());
        assertEquals(1, result.get(1).getPoints().size());
    }

    @Test
    public void withinHorizon_keepsEverythingWhenTheWholeRouteFits() {
        RoadUtils.RouteSegment segment = segmentOf("A-5", 40.0, 39.9);

        List<RoadUtils.RouteSegment> result = RoadUtils.withinHorizon(Arrays.asList(segment), 100.0);

        assertEquals(1, result.size());
        assertEquals(2, result.get(0).getPoints().size());
    }

    @Test
    public void remainingDistanceKm_sumsAcrossAllSegments() {
        RoadUtils.RouteSegment first = segmentOf("A-5", 40.0, 39.8); // ~22.2km
        RoadUtils.RouteSegment second = segmentOf("A-66", 39.8, 39.6, 39.4); // ~44.5km

        double result = RoadUtils.remainingDistanceKm(Arrays.asList(first, second));

        assertEquals(66.7, result, 1.0);
    }

    @Test
    public void distanceAheadKm_accumulatesDistanceToTheMatchedPoint() {
        // ~11.1km per gap (0.1 deg lat)
        RoadUtils.RouteSegment segment = segmentOf("A-5", 40.0, 39.9, 39.8, 39.7);
        RoadUtils.DGTSituationRecord record = incident("A-5", "both",
                "{\"type\":\"Point\",\"coordinates\":[-4.0,39.8]}"); // matches the 3rd point (index 2)

        double result = RoadUtils.distanceAheadKm(Arrays.asList(segment), record);

        assertEquals(22.2, result, 1.0);
    }

    @Test
    public void distanceAheadKm_sumsFullSegmentsBeforeTheMatchedOne() {
        RoadUtils.RouteSegment first = segmentOf("A-5", 40.0, 39.9); // ~11.1km, not the incident's road
        RoadUtils.RouteSegment second = segmentOf("A-66", 39.9, 39.8); // incident is right at its start
        RoadUtils.DGTSituationRecord record = incident("A-66", "both",
                "{\"type\":\"Point\",\"coordinates\":[-4.0,39.9]}");

        double result = RoadUtils.distanceAheadKm(Arrays.asList(first, second), record);

        assertEquals(11.1, result, 1.0);
    }

    // ---------------------------------------------------------------
    // advancePosition
    // ---------------------------------------------------------------

    @Test
    public void advancePosition_trimsTravelledPointsFromTheCurrentSegment() {
        RoadUtils.RouteSegment segment = segmentOf("A-5", 40.0, 39.8, 39.6, 39.4);
        List<RoadUtils.RouteSegment> segments = Arrays.asList(segment);

        // closest to index 1 (39.8)
        List<RoadUtils.RouteSegment> result = RoadUtils.advancePosition(
                segments, new RoadUtils.TrackPoint(39.799, -4.0), 3.0);

        assertEquals(1, result.size());
        assertEquals(3, result.get(0).getPoints().size());
        assertEquals(39.8, result.get(0).getPoints().get(0).getLat(), 0.0001);
    }

    @Test
    public void advancePosition_dropsSegmentsEntirelyBehindTheCurrentOne() {
        RoadUtils.RouteSegment first = segmentOf("A-5", 40.0, 39.8);
        RoadUtils.RouteSegment second = segmentOf("A-66", 39.0, 38.8);
        List<RoadUtils.RouteSegment> segments = Arrays.asList(first, second);

        // right on the second segment's first point
        List<RoadUtils.RouteSegment> result = RoadUtils.advancePosition(
                segments, new RoadUtils.TrackPoint(39.0, -4.0), 3.0);

        assertEquals(1, result.size());
        assertEquals("A-66", result.get(0).getCarretera());
        assertEquals(2, result.get(0).getPoints().size());
    }

    @Test
    public void advancePosition_ignoresAPingTooFarFromTheRoute() {
        RoadUtils.RouteSegment segment = segmentOf("A-5", 40.0, 39.8, 39.6, 39.4);
        List<RoadUtils.RouteSegment> segments = Arrays.asList(segment);

        // nowhere near the route (lon -20 instead of -4)
        List<RoadUtils.RouteSegment> result = RoadUtils.advancePosition(
                segments, new RoadUtils.TrackPoint(39.8, -20.0), 3.0);

        assertSame(segments, result);
    }

    // ---------------------------------------------------------------
    // speedKmh / recordSample / isDriving
    // ---------------------------------------------------------------

    @Test
    public void speedKmh_distanceOverTime() {
        RoadUtils.PositionSample from = new RoadUtils.PositionSample(new RoadUtils.TrackPoint(0, 0), 0L);
        RoadUtils.PositionSample to = new RoadUtils.PositionSample(new RoadUtils.TrackPoint(0, 1), 3_600_000L);

        assertEquals(111.19, RoadUtils.speedKmh(from, to), 0.5);
    }

    @Test
    public void speedKmh_zeroOrNegativeElapsedTimeIsZero() {
        RoadUtils.PositionSample from = new RoadUtils.PositionSample(new RoadUtils.TrackPoint(0, 0), 1000L);
        RoadUtils.PositionSample to = new RoadUtils.PositionSample(new RoadUtils.TrackPoint(0, 1), 1000L);

        assertEquals(0.0, RoadUtils.speedKmh(from, to), 0.0001);
    }

    @Test
    public void isDriving_falseUntilTwoConsecutiveFastGaps() {
        RoadUtils.SpeedTracker tracker = new RoadUtils.SpeedTracker();

        tracker = RoadUtils.recordSample(tracker, new RoadUtils.PositionSample(new RoadUtils.TrackPoint(0, 0), 0L), 20.0);
        assertFalse(RoadUtils.isDriving(tracker));

        // ~111km/h, 1st fast gap
        tracker = RoadUtils.recordSample(tracker, new RoadUtils.PositionSample(new RoadUtils.TrackPoint(0, 1), 3_600_000L), 20.0);
        assertFalse(RoadUtils.isDriving(tracker));

        // ~111km/h again, 2nd consecutive fast gap - now confirmed
        tracker = RoadUtils.recordSample(tracker, new RoadUtils.PositionSample(new RoadUtils.TrackPoint(0, 2), 7_200_000L), 20.0);
        assertTrue(RoadUtils.isDriving(tracker));
    }

    @Test
    public void isDriving_aSlowGapResetsTheStreak() {
        RoadUtils.SpeedTracker tracker = new RoadUtils.SpeedTracker();

        tracker = RoadUtils.recordSample(tracker, new RoadUtils.PositionSample(new RoadUtils.TrackPoint(0, 0), 0L), 20.0);
        tracker = RoadUtils.recordSample(tracker, new RoadUtils.PositionSample(new RoadUtils.TrackPoint(0, 1), 3_600_000L), 20.0); // fast
        // same spot almost instantly - ~0km/h, resets the streak
        tracker = RoadUtils.recordSample(tracker, new RoadUtils.PositionSample(new RoadUtils.TrackPoint(0, 1), 3_600_100L), 20.0);
        assertFalse(RoadUtils.isDriving(tracker));

        // fast again, but this is only the 1st consecutive fast gap since the reset
        tracker = RoadUtils.recordSample(tracker, new RoadUtils.PositionSample(new RoadUtils.TrackPoint(0, 2), 7_200_100L), 20.0);
        assertFalse(RoadUtils.isDriving(tracker));
    }

    // ---------------------------------------------------------------
    // describe()
    // ---------------------------------------------------------------

    @Test
    public void describe_buildsAReadableSummaryFromTheAvailableFields() {
        RoadUtils.DGTSituationRecord record = new RoadUtils.DGTSituationRecord();
        record.carretera = "A-5";
        record.pkIni = 90.3;
        record.pkFin = 92.0;
        record.municipioIni = "El Casar de Escalona";
        record.causa = "Otras incidencias";
        record.subcausa = "Vehículo detenido";
        record.hacia = "Badajoz";

        assertEquals("A-5 pk 90.3-92.0 (El Casar de Escalona): Vehículo detenido hacia Badajoz",
                record.describe());
    }

    // ---------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------

    private static List<RoadUtils.TrackPoint> point(double lat, double lon) {
        List<RoadUtils.TrackPoint> points = new ArrayList<>();
        points.add(new RoadUtils.TrackPoint(lat, lon));
        return points;
    }

    private static RoadUtils.RouteSegment segmentOf(String carretera, double... lats) {
        RoadUtils.RouteSegment segment = new RoadUtils.RouteSegment(carretera);
        for (double lat : lats) {
            segment.points.add(new RoadUtils.TrackPoint(lat, -4.0));
        }
        return segment;
    }

    private static RoadUtils.DGTSituationRecord incident(String carretera, String sentido, String geometria) {
        RoadUtils.DGTSituationRecord record = new RoadUtils.DGTSituationRecord();
        record.situationId = "test";
        record.carretera = carretera;
        record.sentido = sentido;
        record.geometria = geometria;
        return record;
    }

    private static RoadUtils.DGTSituationRecord withId(String id) {
        RoadUtils.DGTSituationRecord record = new RoadUtils.DGTSituationRecord();
        record.situationId = id;
        return record;
    }
}
