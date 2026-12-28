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
    // resolveNewIncidents
    // ---------------------------------------------------------------

    @Test
    public void resolveNewIncidents_onFirstCheckEverythingIsNew() {
        RoadUtils.DGTSituationRecord a = withId("1");
        RoadUtils.DGTSituationRecord b = withId("2");

        List<RoadUtils.DGTSituationRecord> result = RoadUtils.resolveNewIncidents(
                new ArrayList<>(), Arrays.asList(a, b));

        assertEquals(2, result.size());
    }

    @Test
    public void resolveNewIncidents_onlyReportsIdsNotSeenBefore() {
        RoadUtils.DGTSituationRecord a = withId("1");
        RoadUtils.DGTSituationRecord b = withId("2");

        List<RoadUtils.DGTSituationRecord> result = RoadUtils.resolveNewIncidents(
                Arrays.asList(a), Arrays.asList(a, b));

        assertEquals(1, result.size());
        assertEquals("2", result.get(0).situationId);
    }

    @Test
    public void resolveNewIncidents_nothingNewWhenTheSnapshotIsUnchanged() {
        RoadUtils.DGTSituationRecord a = withId("1");

        List<RoadUtils.DGTSituationRecord> result = RoadUtils.resolveNewIncidents(
                Arrays.asList(a), Arrays.asList(a));

        assertTrue(result.isEmpty());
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
