package cc.sebay.bmwebmarkers;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;

/**
 * Pure geometry and ordering helpers for the Train / U-Bahn transit network.
 * Routes parallel transit lines sharing a corridor using Stuttgart SSB-style
 * octilinear bends, natural line sorting, and twist-free corridor orientation.
 */
final class TrainNetworkRouter {
    static final double DEFAULT_LINE_SPACING = 6.0;
    static final int DEFAULT_LINE_WIDTH = 4;
    static final String DEFAULT_ROUTE_STYLE = "octilinear";
    static final int MAX_ICON_COLORS = 8;

    private static final double MIN_SPACING = 1.0;
    private static final double MAX_SPACING = 50.0;
    private static final int MIN_WIDTH = 1;
    private static final int MAX_WIDTH = 12;
    private static final double EPS = 1e-6;
    private static final double DEDUP_DIST_SQ = 1e-6;

    private TrainNetworkRouter() {
    }

    record Point3d(double x, double y, double z) {
    }

    record TrainLine(String id, String name, String color, List<String> stations,
                     boolean loop, UUID owner, String username) {
    }

    record TrainSettings(double lineSpacing, int lineWidth, String routeStyle) {
        static TrainSettings defaults() {
            return new TrainSettings(DEFAULT_LINE_SPACING, DEFAULT_LINE_WIDTH, DEFAULT_ROUTE_STYLE);
        }

        static TrainSettings clamped(double lineSpacing, int lineWidth, String routeStyle) {
            double spacing = Double.isFinite(lineSpacing)
                    ? Math.max(MIN_SPACING, Math.min(MAX_SPACING, lineSpacing))
                    : DEFAULT_LINE_SPACING;
            int width = Math.max(MIN_WIDTH, Math.min(MAX_WIDTH, lineWidth));
            String style = "direct".equalsIgnoreCase(routeStyle) ? "direct" : DEFAULT_ROUTE_STYLE;
            return new TrainSettings(Math.round(spacing * 100.0) / 100.0, width, style);
        }
    }

    record TrainNetwork(Map<String, TrainLine> lines, TrainSettings settings) {
        static TrainNetwork empty(TrainSettings defaults) {
            return new TrainNetwork(new LinkedHashMap<>(), defaults == null ? TrainSettings.defaults() : defaults);
        }

        TrainNetwork copy() {
            Map<String, TrainLine> copiedLines = new LinkedHashMap<>();
            for (var entry : lines.entrySet()) {
                TrainLine l = entry.getValue();
                copiedLines.put(entry.getKey(), new TrainLine(
                        l.id(), l.name(), l.color(), new ArrayList<>(l.stations()),
                        l.loop(), l.owner(), l.username()
                ));
            }
            return new TrainNetwork(copiedLines, settings);
        }
    }

    private record DirectedEdge(String from, String to) {
    }

    private record EdgeAdj(String edgeKey, String lineId, int segIndex, boolean forwardInLine) {
    }

    private record OffsetSeg(Point3d a, Point3d b, double ux, double uz, double ox, double oz, double len) {
    }

    static final Comparator<TrainLine> LINE_COMPARATOR = TrainNetworkRouter::compareLines;

    static int compareLines(TrainLine a, TrainLine b) {
        int cmp = compareLineNames(a.name(), b.name());
        if (cmp != 0) return cmp;
        return nullSafe(a.id()).compareTo(nullSafe(b.id()));
    }

    /**
     * Natural alphanumeric comparator so S1 &lt; S2 &lt; U1 &lt; U2 &lt; U8 &lt; U12 &lt; U14.
     */
    static int compareLineNames(String a, String b) {
        String s1 = nullSafe(a);
        String s2 = nullSafe(b);
        int i = 0;
        int j = 0;
        int n1 = s1.length();
        int n2 = s2.length();

        while (i < n1 && j < n2) {
            char c1 = s1.charAt(i);
            char c2 = s2.charAt(j);
            boolean d1 = Character.isDigit(c1);
            boolean d2 = Character.isDigit(c2);

            if (d1 && d2) {
                int start1 = i;
                while (i < n1 && Character.isDigit(s1.charAt(i))) i++;
                int start2 = j;
                while (j < n2 && Character.isDigit(s2.charAt(j))) j++;

                int z1 = start1;
                while (z1 < i - 1 && s1.charAt(z1) == '0') z1++;
                int z2 = start2;
                while (z2 < j - 1 && s2.charAt(z2) == '0') z2++;

                int len1 = i - z1;
                int len2 = j - z2;
                if (len1 != len2) return Integer.compare(len1, len2);

                for (int k = 0; k < len1; k++) {
                    char dc1 = s1.charAt(z1 + k);
                    char dc2 = s2.charAt(z2 + k);
                    if (dc1 != dc2) return Character.compare(dc1, dc2);
                }
                int rawLenDiff = Integer.compare(i - start1, j - start2);
                if (rawLenDiff != 0) return rawLenDiff;
            } else {
                char lc1 = Character.toLowerCase(c1);
                char lc2 = Character.toLowerCase(c2);
                if (lc1 != lc2) return Character.compare(lc1, lc2);
                i++;
                j++;
            }
        }
        int lenCmp = Integer.compare(n1, n2);
        if (lenCmp != 0) return lenCmp;
        return s1.compareTo(s2);
    }

    static String stationIconSpec(List<TrainLine> servingLines) {
        if (servingLines == null || servingLines.isEmpty()) return "none";
        int count = Math.min(MAX_ICON_COLORS, servingLines.size());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append('-');
            String color = servingLines.get(i).color().toLowerCase(Locale.ROOT);
            if (color.startsWith("#")) color = color.substring(1);
            sb.append(color);
        }
        return sb.toString();
    }

    static int[] stationIconSize(int colorCount) {
        if (colorCount <= 0) return new int[]{24, 24};
        if (colorCount == 1) return new int[]{22, 22};
        int clamped = Math.min(MAX_ICON_COLORS, colorCount);
        return new int[]{16 + clamped * 10, 22};
    }

    static String badgeTextColor(String hex) {
        String clean = hex != null && hex.startsWith("#") ? hex.substring(1) : nullSafe(hex);
        if (clean.length() != 6) return "#ffffff";
        int value = Integer.parseInt(clean, 16);
        int r = (value >> 16) & 255;
        int g = (value >> 8) & 255;
        int b = value & 255;
        double luminance = 0.299 * r + 0.587 * g + 0.114 * b;
        return luminance > 155.0 ? "#111827" : "#ffffff";
    }

    static List<String> insertStationCheapest(List<String> currentOrder, String newStationId,
                                              Map<String, Point3d> positions) {
        List<String> result = new ArrayList<>();
        if (currentOrder != null) {
            for (String id : currentOrder) {
                if (!id.equals(newStationId)) result.add(id);
            }
        }
        Point3d newPos = positions.get(newStationId);
        if (result.size() < 2 || newPos == null) {
            result.add(newStationId);
            return result;
        }

        // Check appending first so exact ties prefer adding at the end.
        Point3d lastPos = positions.get(result.get(result.size() - 1));
        int bestIndex = result.size();
        double bestCost = lastPos == null ? Double.POSITIVE_INFINITY : distXZ(lastPos, newPos);

        // Prepending at index 0.
        Point3d firstPos = positions.get(result.get(0));
        if (firstPos != null) {
            double prependCost = distXZ(newPos, firstPos);
            if (prependCost < bestCost - EPS) {
                bestCost = prependCost;
                bestIndex = 0;
            }
        }

        // Inserting between consecutive stations.
        for (int i = 0; i < result.size() - 1; i++) {
            Point3d a = positions.get(result.get(i));
            Point3d b = positions.get(result.get(i + 1));
            if (a == null || b == null) continue;
            double delta = distXZ(a, newPos) + distXZ(newPos, b) - distXZ(a, b);
            if (delta < bestCost - EPS) {
                bestCost = delta;
                bestIndex = i + 1;
            }
        }

        result.add(bestIndex, newStationId);
        return result;
    }

    static List<String> autoOrderStations(List<String> stationIds, Map<String, Point3d> positions) {
        List<String> valid = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String id : stationIds) {
            if (!seen.add(id)) continue;
            if (positions.containsKey(id)) valid.add(id);
            else missing.add(id);
        }

        if (valid.size() <= 2) {
            valid.addAll(missing);
            return valid;
        }

        // Try nearest-neighbor open path from every possible starting station.
        List<String> bestOrder = null;
        double bestLength = Double.POSITIVE_INFINITY;
        int n = valid.size();

        for (int start = 0; start < n; start++) {
            boolean[] used = new boolean[n];
            List<String> candidate = new ArrayList<>(n);
            int current = start;
            used[current] = true;
            candidate.add(valid.get(current));
            double total = 0;

            for (int step = 1; step < n; step++) {
                int next = -1;
                double nextDist = Double.POSITIVE_INFINITY;
                Point3d curPos = positions.get(valid.get(current));
                for (int j = 0; j < n; j++) {
                    if (used[j]) continue;
                    double d = distXZ(curPos, positions.get(valid.get(j)));
                    if (d < nextDist) {
                        nextDist = d;
                        next = j;
                    }
                }
                used[next] = true;
                candidate.add(valid.get(next));
                total += nextDist;
                current = next;
            }

            if (total < bestLength - EPS) {
                bestLength = total;
                bestOrder = candidate;
            }
        }

        // Improve with 2-opt open-path reversals until convergence.
        boolean improved = true;
        int guard = 0;
        while (improved && guard++ < 200) {
            improved = false;
            for (int i = 0; i < n - 1; i++) {
                for (int k = i + 1; k < n; k++) {
                    double before = 0;
                    double after = 0;
                    if (i > 0) {
                        before += distXZ(positions.get(bestOrder.get(i - 1)), positions.get(bestOrder.get(i)));
                        after += distXZ(positions.get(bestOrder.get(i - 1)), positions.get(bestOrder.get(k)));
                    }
                    if (k < n - 1) {
                        before += distXZ(positions.get(bestOrder.get(k)), positions.get(bestOrder.get(k + 1)));
                        after += distXZ(positions.get(bestOrder.get(i)), positions.get(bestOrder.get(k + 1)));
                    }
                    if (after < before - EPS) {
                        Collections.reverse(bestOrder.subList(i, k + 1));
                        improved = true;
                    }
                }
            }
        }

        bestOrder.addAll(missing);
        return bestOrder;
    }

    static Map<String, List<Point3d>> buildTrackPolylines(Map<String, Point3d> stationPositions,
                                                          TrainNetwork network) {
        Map<String, List<Point3d>> result = new LinkedHashMap<>();
        if (network == null || network.lines().isEmpty() || stationPositions.isEmpty()) return result;

        TrainSettings settings = network.settings() == null ? TrainSettings.defaults() : network.settings();
        double spacing = settings.lineSpacing();
        boolean octilinear = !"direct".equalsIgnoreCase(settings.routeStyle());

        // Sort all lines naturally for deterministic lane ordering.
        List<TrainLine> sortedLines = new ArrayList<>(network.lines().values());
        sortedLines.sort(LINE_COMPARATOR);

        Map<String, List<DirectedEdge>> lineEdges = new LinkedHashMap<>();
        Map<String, List<TrainLine>> edgeLines = new LinkedHashMap<>();
        Map<String, Set<String>> edgeLineIds = new HashMap<>();
        Map<String, List<EdgeAdj>> vertexEdges = new HashMap<>();

        for (TrainLine line : sortedLines) {
            List<String> validStations = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String stId : line.stations()) {
                if (stationPositions.containsKey(stId) && seen.add(stId)) {
                    validStations.add(stId);
                }
            }
            if (validStations.size() < 2) continue;

            List<DirectedEdge> edges = new ArrayList<>();
            for (int i = 0; i < validStations.size() - 1; i++) {
                edges.add(new DirectedEdge(validStations.get(i), validStations.get(i + 1)));
            }
            if (line.loop() && validStations.size() >= 3) {
                edges.add(new DirectedEdge(validStations.get(validStations.size() - 1), validStations.get(0)));
            }
            lineEdges.put(line.id(), edges);

            for (int i = 0; i < edges.size(); i++) {
                DirectedEdge de = edges.get(i);
                String key = edgeKey(de.from(), de.to());
                edgeLines.computeIfAbsent(key, k -> new ArrayList<>());
                Set<String> ids = edgeLineIds.computeIfAbsent(key, k -> new HashSet<>());
                if (ids.add(line.id())) {
                    edgeLines.get(key).add(line);
                }
                vertexEdges.computeIfAbsent(de.from(), k -> new ArrayList<>())
                        .add(new EdgeAdj(key, line.id(), i, true));
                vertexEdges.computeIfAbsent(de.to(), k -> new ArrayList<>())
                        .add(new EdgeAdj(key, line.id(), i, false));
            }
        }

        if (lineEdges.isEmpty()) return result;

        for (List<TrainLine> linesOnEdge : edgeLines.values()) {
            linesOnEdge.sort(LINE_COMPARATOR);
        }

        // BFS corridor orientation propagation so shared bundles never twist.
        Map<String, String[]> canonicalOrientation = new HashMap<>();
        Map<String, Integer> lineRank = new HashMap<>();
        for (int i = 0; i < sortedLines.size(); i++) {
            lineRank.put(sortedLines.get(i).id(), i);
        }

        Queue<String> queue = new ArrayDeque<>();
        for (var entry : edgeLines.entrySet()) {
            String seedKey = entry.getKey();
            if (canonicalOrientation.containsKey(seedKey)) continue;

            TrainLine primary = entry.getValue().get(0);
            DirectedEdge seedEdge = findFirstEdge(lineEdges.get(primary.id()), seedKey);
            canonicalOrientation.put(seedKey, new String[]{seedEdge.from(), seedEdge.to()});
            queue.add(seedKey);

            while (!queue.isEmpty()) {
                String currentKey = queue.poll();
                String[] currentOrient = canonicalOrientation.get(currentKey);
                String curFrom = currentOrient[0];
                String curTo = currentOrient[1];

                // Inspect both endpoints of the oriented edge.
                propagateFromVertex(curTo, currentKey, curFrom, curTo, true,
                        lineEdges, vertexEdges, lineRank, canonicalOrientation, queue);
                propagateFromVertex(curFrom, currentKey, curFrom, curTo, false,
                        lineEdges, vertexEdges, lineRank, canonicalOrientation, queue);
            }
        }

        // Build offset segments and stitch polylines for each line.
        for (TrainLine line : sortedLines) {
            List<DirectedEdge> edges = lineEdges.get(line.id());
            if (edges == null || edges.isEmpty()) continue;

            List<OffsetSeg> offsetSegs = new ArrayList<>();
            for (DirectedEdge de : edges) {
                String key = edgeKey(de.from(), de.to());
                String[] orient = canonicalOrientation.get(key);
                String cFrom = orient[0];
                String cTo = orient[1];
                boolean forward = de.from().equals(cFrom);

                List<TrainLine> corridorLines = edgeLines.get(key);
                int k = corridorLines.size();
                int laneIndex = 0;
                for (int i = 0; i < k; i++) {
                    if (corridorLines.get(i).id().equals(line.id())) {
                        laneIndex = i;
                        break;
                    }
                }
                double laneOffset = (laneIndex - (k - 1) / 2.0) * spacing;

                Point3d pFrom = stationPositions.get(cFrom);
                Point3d pTo = stationPositions.get(cTo);
                List<Point3d> waypoints = canonicalWaypoints(pFrom, pTo, octilinear);

                if (forward) {
                    for (int i = 0; i < waypoints.size() - 1; i++) {
                        OffsetSeg seg = makeOffsetSeg(waypoints.get(i), waypoints.get(i + 1), laneOffset, false);
                        if (seg != null) offsetSegs.add(seg);
                    }
                } else {
                    for (int i = waypoints.size() - 2; i >= 0; i--) {
                        OffsetSeg seg = makeOffsetSeg(waypoints.get(i), waypoints.get(i + 1), laneOffset, true);
                        if (seg != null) offsetSegs.add(seg);
                    }
                }
            }

            if (offsetSegs.isEmpty()) continue;
            List<Point3d> polyline = stitchSegments(offsetSegs, line.loop(), spacing);
            if (polyline.size() >= 2) {
                result.put(line.id(), polyline);
            }
        }

        return result;
    }

    private static void propagateFromVertex(String vertex, String currentKey, String curFrom, String curTo,
                                            boolean atEnd, Map<String, List<DirectedEdge>> lineEdges,
                                            Map<String, List<EdgeAdj>> vertexEdges,
                                            Map<String, Integer> lineRank,
                                            Map<String, String[]> canonicalOrientation,
                                            Queue<String> queue) {
        List<EdgeAdj> incident = vertexEdges.get(vertex);
        if (incident == null) return;

        // Find all adjacent unoriented edge keys sharing this vertex.
        Map<String, int[]> bestRankByNeighbor = new HashMap<>();
        Map<String, String[]> bestOrientByNeighbor = new HashMap<>();

        for (EdgeAdj curAdj : incident) {
            if (!curAdj.edgeKey().equals(currentKey)) continue;
            List<DirectedEdge> edges = lineEdges.get(curAdj.lineId());
            if (edges == null) continue;
            DirectedEdge curEdge = edges.get(curAdj.segIndex());
            // dirE = +1 if this line traverses currentKey along canonical curFrom -> curTo.
            int dirE = curEdge.from().equals(curFrom) && curEdge.to().equals(curTo) ? 1 : -1;
            int rank = lineRank.getOrDefault(curAdj.lineId(), Integer.MAX_VALUE);

            for (int delta : new int[]{-1, 1}) {
                int nIdx = curAdj.segIndex() + delta;
                if (nIdx < 0 || nIdx >= edges.size()) continue;
                DirectedEdge nextEdge = edges.get(nIdx);
                String nKey = edgeKey(nextEdge.from(), nextEdge.to());
                if (canonicalOrientation.containsKey(nKey)) continue;
                // Only consider edges that actually touch `vertex`.
                boolean touches = nextEdge.from().equals(vertex) || nextEdge.to().equals(vertex);
                if (!touches) continue;
                if (atEnd && curEdge.to().equals(vertex) || !atEnd && curEdge.from().equals(vertex)) {
                    int[] prevRank = bestRankByNeighbor.get(nKey);
                    if (prevRank == null || rank < prevRank[0]) {
                        bestRankByNeighbor.put(nKey, new int[]{rank});
                        String[] nOrient = dirE > 0
                                ? new String[]{nextEdge.from(), nextEdge.to()}
                                : new String[]{nextEdge.to(), nextEdge.from()};
                        bestOrientByNeighbor.put(nKey, nOrient);
                    }
                }
            }
        }

        for (var entry : bestOrientByNeighbor.entrySet()) {
            String nKey = entry.getKey();
            if (!canonicalOrientation.containsKey(nKey)) {
                canonicalOrientation.put(nKey, entry.getValue());
                queue.add(nKey);
            }
        }
    }

    private static DirectedEdge findFirstEdge(List<DirectedEdge> edges, String key) {
        for (DirectedEdge de : edges) {
            if (edgeKey(de.from(), de.to()).equals(key)) return de;
        }
        return edges.get(0);
    }

    private static List<Point3d> canonicalWaypoints(Point3d pFrom, Point3d pTo, boolean octilinear) {
        if (!octilinear) return List.of(pFrom, pTo);
        double dx = pTo.x() - pFrom.x();
        double dz = pTo.z() - pFrom.z();
        double ax = Math.abs(dx);
        double az = Math.abs(dz);
        if (Math.min(ax, az) < 2.0 || Math.abs(ax - az) < 2.0) {
            return List.of(pFrom, pTo);
        }

        double straight;
        double qx;
        double qz;
        double diag;
        if (ax > az) {
            straight = ax - az;
            diag = az * Math.sqrt(2.0);
            qx = pFrom.x() + Math.signum(dx) * straight;
            qz = pFrom.z();
        } else {
            straight = az - ax;
            diag = ax * Math.sqrt(2.0);
            qx = pFrom.x();
            qz = pFrom.z() + Math.signum(dz) * straight;
        }
        double total = straight + diag;
        double t = total > EPS ? straight / total : 0.5;
        double qy = pFrom.y() + (pTo.y() - pFrom.y()) * t;
        return List.of(pFrom, new Point3d(qx, qy, qz), pTo);
    }

    private static OffsetSeg makeOffsetSeg(Point3d cA, Point3d cB, double laneOffset, boolean reverse) {
        double dx = cB.x() - cA.x();
        double dz = cB.z() - cA.z();
        double len = Math.hypot(dx, dz);
        if (len < EPS) return null;
        double cux = dx / len;
        double cuz = dz / len;
        // Right-hand perpendicular normal in XZ plane for canonical direction.
        double ox = -cuz * laneOffset;
        double oz = cux * laneOffset;
        if (!reverse) {
            return new OffsetSeg(cA, cB, cux, cuz, ox, oz, len);
        }
        return new OffsetSeg(cB, cA, -cux, -cuz, ox, oz, len);
    }

    private static List<Point3d> stitchSegments(List<OffsetSeg> segs, boolean loop, double spacing) {
        List<Point3d> out = new ArrayList<>();
        int count = segs.size();
        boolean closed = loop && count >= 3;

        if (closed) {
            List<Point3d> closeJoin = joinPoints(segs.get(count - 1), segs.get(0), spacing);
            addUnique(out, closeJoin.get(closeJoin.size() - 1));
            for (int i = 0; i < count - 1; i++) {
                for (Point3d pt : joinPoints(segs.get(i), segs.get(i + 1), spacing)) {
                    addUnique(out, pt);
                }
            }
            for (Point3d pt : closeJoin) {
                addUnique(out, pt);
            }
        } else {
            OffsetSeg first = segs.get(0);
            addUnique(out, offsetPoint(first.a(), first.ox(), first.oz()));
            for (int i = 0; i < count - 1; i++) {
                for (Point3d pt : joinPoints(segs.get(i), segs.get(i + 1), spacing)) {
                    addUnique(out, pt);
                }
            }
            OffsetSeg last = segs.get(count - 1);
            addUnique(out, offsetPoint(last.b(), last.ox(), last.oz()));
        }
        return out;
    }

    private static List<Point3d> joinPoints(OffsetSeg prev, OffsetSeg next, double spacing) {
        Point3d p = prev.b();
        double cross = prev.ux() * next.uz() - prev.uz() * next.ux();
        double dot = prev.ux() * next.ux() + prev.uz() * next.uz();
        double offsetDiff = Math.hypot(prev.ox() - next.ox(), prev.oz() - next.oz());

        if (Math.abs(cross) < 0.05 && dot > 0) {
            if (offsetDiff > 0.05) {
                double t = Math.min(spacing * 1.5, 0.25 * Math.min(prev.len(), next.len()));
                Point3d p1 = new Point3d(
                        p.x() - prev.ux() * t + prev.ox(),
                        p.y(),
                        p.z() - prev.uz() * t + prev.oz()
                );
                Point3d p2 = new Point3d(
                        p.x() + (prev.ox() + next.ox()) * 0.5,
                        p.y(),
                        p.z() + (prev.oz() + next.oz()) * 0.5
                );
                Point3d p3 = new Point3d(
                        p.x() + next.ux() * t + next.ox(),
                        p.y(),
                        p.z() + next.uz() * t + next.oz()
                );
                return List.of(p1, p2, p3);
            }
            return List.of(offsetPoint(p, next.ox(), next.oz()));
        }

        // Exact 2D XZ intersection of (P + o_prev) + t1 * u_prev = (P + o_next) + t2 * u_next.
        if (Math.abs(cross) > EPS) {
            double rx = next.ox() - prev.ox();
            double rz = next.oz() - prev.oz();
            double t1 = (rx * next.uz() - rz * next.ux()) / cross;
            double t2 = (rx * prev.uz() - rz * prev.ux()) / cross;
            double mx = p.x() + prev.ox() + prev.ux() * t1;
            double mz = p.z() + prev.oz() + prev.uz() * t1;
            double miterDist = Math.hypot(mx - p.x(), mz - p.z());
            double maxOffset = Math.max(Math.hypot(prev.ox(), prev.oz()), Math.hypot(next.ox(), next.oz()));
            double miterLimit = Math.max(2.5 * spacing, 2.5 * maxOffset);

            if (Double.isFinite(miterDist) && miterDist <= miterLimit
                    && Math.abs(t1) <= 0.4 * prev.len()
                    && Math.abs(t2) <= 0.4 * next.len()) {
                return List.of(new Point3d(mx, p.y(), mz));
            }
        }

        // Bevel fallback for sharp turns or very short segments.
        return List.of(
                offsetPoint(p, prev.ox(), prev.oz()),
                offsetPoint(p, next.ox(), next.oz())
        );
    }

    private static Point3d offsetPoint(Point3d p, double ox, double oz) {
        return new Point3d(p.x() + ox, p.y(), p.z() + oz);
    }

    private static void addUnique(List<Point3d> out, Point3d pt) {
        if (!out.isEmpty()) {
            Point3d prev = out.get(out.size() - 1);
            double dx = pt.x() - prev.x();
            double dy = pt.y() - prev.y();
            double dz = pt.z() - prev.z();
            if (dx * dx + dy * dy + dz * dz < DEDUP_DIST_SQ) return;
        }
        out.add(pt);
    }

    private static String edgeKey(String a, String b) {
        return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
    }

    private static double distXZ(Point3d a, Point3d b) {
        return Math.hypot(b.x() - a.x(), b.z() - a.z());
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }
}
