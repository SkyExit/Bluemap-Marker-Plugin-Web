package cc.sebay.bmwebmarkers;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.gson.MarkerGson;
import de.bluecolored.bluemap.api.markers.DetailMarker;
import de.bluecolored.bluemap.api.markers.ExtrudeMarker;
import de.bluecolored.bluemap.api.markers.LineMarker;
import de.bluecolored.bluemap.api.markers.Marker;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import de.bluecolored.bluemap.api.markers.ShapeMarker;
import de.bluecolored.bluemap.api.math.Shape;
import de.bluecolored.bluemap.common.api.BlueMapAPIImpl;
import de.bluecolored.bluemap.common.plugin.Plugin;
import de.bluecolored.bluemap.common.web.MapRequestHandler;
import de.bluecolored.bluemap.common.web.RoutingRequestHandler;
import de.bluecolored.bluemap.common.web.http.HttpStatusCode;

import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static cc.sebay.bmwebmarkers.TrainNetworkRouter.Point3d;
import static cc.sebay.bmwebmarkers.TrainNetworkRouter.TrainLine;
import static cc.sebay.bmwebmarkers.TrainNetworkRouter.TrainNetwork;
import static cc.sebay.bmwebmarkers.TrainNetworkRouter.TrainSettings;

/** Owns the editable marker state and projects it into BlueMap's live marker sets. */
public class MarkerStorageManager {
    private static final Type MARKER_SET_MAP_TYPE = new TypeToken<Map<String, MarkerSet>>() {}.getType();
    private static final Type CLAIM_MAP_TYPE = new TypeToken<Map<String, Claim>>() {}.getType();
    private static final Gson GSON = new Gson();
    private static final Pattern COLOR = Pattern.compile("#[0-9a-fA-F]{6}");
    private static final Set<String> CLAIM_TYPES = Set.of("poi", "shape", "extrude", "line");
    private static final DateTimeFormatter SERVER_TIME = DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm:ss.SSS xxx", Locale.ROOT);
    private static final DateTimeFormatter DISPLAY_TIME = DateTimeFormatter
            .ofPattern("dd.MM.uuuu '·' HH:mm", Locale.ROOT);
    private static final long DEFAULT_MAX_REGION_AREA = 1_000_000;
    private static final int MAX_TEXT_LENGTH = 128;
    private static final int MAX_LINE_NAME_LENGTH = 32;
    private static final String DEFAULT_COLOR = "#3b82f6";
    static final String TRAIN_TRACK_PREFIX = "train-track-";
    static final String STATION_KIND = "station";
    static final String DEFAULT_TRAIN_SET_ID = "3";
    static final String DEFAULT_TRAIN_SET_LABEL = "Train";

    private final BlueMapWebMarkersPlugin plugin;
    private final Path markersDir;
    private final Map<String, MapState> cachedMaps = new HashMap<>();
    private volatile Set<String> protectedMarkers = Set.of();
    private volatile long maxRegionArea;

    public MarkerStorageManager(BlueMapWebMarkersPlugin plugin) {
        this.plugin = plugin;
        this.markersDir = plugin.getDataFolder().toPath().resolve("markers");
        reloadConfigValues();
    }

    public void reloadConfigValues() {
        Set<String> markers = new HashSet<>();
        markers.add("world:1:1");
        for (String item : plugin.getConfig().getStringList("protected-markers")) {
            if (item != null && !item.isBlank()) markers.add(item.trim().toLowerCase(Locale.ROOT));
        }
        protectedMarkers = Set.copyOf(markers);
        long configuredArea = plugin.getConfig().getLong("max-region-area", DEFAULT_MAX_REGION_AREA);
        maxRegionArea = configuredArea > 0 ? configuredArea : DEFAULT_MAX_REGION_AREA;
    }

    String trainSetId() {
        String id = plugin.getConfig().getString("default-sets.train.id", DEFAULT_TRAIN_SET_ID);
        return id == null || id.isBlank() ? DEFAULT_TRAIN_SET_ID : id.trim();
    }

    String trainSetLabel() {
        String label = plugin.getConfig().getString("default-sets.train.label", DEFAULT_TRAIN_SET_LABEL);
        return label == null || label.isBlank() ? DEFAULT_TRAIN_SET_LABEL : label.trim();
    }

    TrainSettings defaultTrainSettings() {
        double spacing = plugin.getConfig().getDouble("train.line-spacing", TrainNetworkRouter.DEFAULT_LINE_SPACING);
        int width = plugin.getConfig().getInt("train.line-width", TrainNetworkRouter.DEFAULT_LINE_WIDTH);
        String style = plugin.getConfig().getString("train.route-style", TrainNetworkRouter.DEFAULT_ROUTE_STYLE);
        return TrainSettings.clamped(spacing, width, style);
    }

    public long getMaxRegionArea() {
        return maxRegionArea;
    }

    public boolean isProtected(String mapId, String setId, String markerId) {
        return protectedMarkers.contains((mapId + ":" + setId + ":" + markerId).toLowerCase(Locale.ROOT));
    }

    public synchronized void syncWithBlueMap(BlueMapAPI api) {
        for (BlueMapMap map : api.getMaps()) {
            try {
                MapState state = loadState(map.getId());
                MapState updated = state.copy();
                boolean imported = false;
                for (var entry : map.getMarkerSets().entrySet()) {
                    String setId = entry.getKey();
                    MarkerSet original = state.sets().get(setId);
                    MarkerSet staged = original;
                    for (var marker : entry.getValue().getMarkers().entrySet()) {
                        String markerId = marker.getKey();
                        if (markerId.startsWith(TRAIN_TRACK_PREFIX)
                                || state.claims().containsKey(markerId)
                                || (original != null && original.getMarkers().containsKey(markerId))) continue;
                        if (staged == original) {
                            staged = cloneSet(original == null ? entry.getValue() : original);
                            if (original == null) staged.getMarkers().clear();
                            updated.sets().put(setId, staged);
                        }
                        staged.getMarkers().put(markerId, cloneMarker(marker.getValue()));
                        imported = true;
                    }
                    if (original == null && staged == null && entry.getValue().getMarkers().isEmpty()) {
                        updated.sets().put(setId, cloneSet(entry.getValue()));
                        imported = true;
                    }
                }
                if (imported) persist(map.getId(), updated);
                if (publish(map, updated)) saveAndBroadcast(api, map.getId());
            } catch (IOException | RuntimeException e) {
                plugin.getLogger().warning("Failed to sync markers for " + map.getId() + ": " + e.getMessage());
            }
        }
    }

    synchronized JsonObject listMarkers(BlueMapAPI api, EditorAccess.Identity actor, String mapId) throws IOException {
        BlueMapMap map = requireMap(api, mapId);
        MapState state = loadState(mapId);
        JsonObject sets = new JsonObject();
        if (actor.admin()) {
            for (var entry : map.getMarkerSets().entrySet()) {
                JsonObject set = editorSet(sets, entry.getKey(), entry.getValue().getLabel());
                for (var marker : entry.getValue().getMarkers().entrySet()) {
                    String markerId = marker.getKey();
                    if (!state.claims().containsKey(markerId) && !markerId.startsWith(TRAIN_TRACK_PREFIX)) {
                        set.getAsJsonObject("markers").add(markerId, markerJson(marker.getValue()));
                    }
                }
            }
        }
        for (var entry : state.claims().entrySet()) {
            Claim claim = entry.getValue();
            if (claim.deleted() || !canEdit(actor, claim)) continue;
            MarkerSet set = state.sets().get(claim.setId());
            if (set == null || !set.getMarkers().containsKey(entry.getKey())) continue;
            editorSet(sets, claim.setId(), set.getLabel()).getAsJsonObject("markers")
                    .add(entry.getKey(), claimJson(set.getMarkers().get(entry.getKey()), entry.getKey(), claim, state));
        }
        return sets;
    }

    synchronized JsonObject getTrainData(BlueMapAPI api, EditorAccess.Identity actor, String mapId) throws IOException {
        requireMap(api, mapId);
        MapState state = loadState(mapId);
        return buildTrainDataJson(state, actor);
    }

    synchronized JsonObject getPublicTrainData(BlueMapAPI api, String mapId) throws IOException {
        requireMap(api, mapId);
        MapState state = loadState(mapId);

        JsonObject trainJson = new JsonObject();
        trainJson.addProperty("mapId", mapId);
        trainJson.addProperty("setId", trainSetId());
        trainJson.addProperty("setLabel", trainSetLabel());

        TrainSettings settings = state.train().settings();
        JsonObject settingsJson = new JsonObject();
        settingsJson.addProperty("lineSpacing", settings.lineSpacing());
        settingsJson.addProperty("lineWidth", settings.lineWidth());
        settingsJson.addProperty("routeStyle", settings.routeStyle());
        trainJson.add("settings", settingsJson);

        Map<String, Point3d> stationPositions = activeStationPositions(state);
        List<TrainLine> sortedLines = new ArrayList<>(state.train().lines().values());
        sortedLines.sort(TrainNetworkRouter.LINE_COMPARATOR);

        JsonArray linesArr = new JsonArray();
        for (TrainLine line : sortedLines) {
            JsonObject obj = new JsonObject();
            obj.addProperty("id", line.id());
            obj.addProperty("name", line.name());
            obj.addProperty("color", line.color());
            obj.addProperty("loop", line.loop());
            JsonArray stationsArr = new JsonArray();
            for (String stId : line.stations()) {
                if (stationPositions.containsKey(stId)) stationsArr.add(stId);
            }
            obj.add("stations", stationsArr);
            linesArr.add(obj);
        }
        trainJson.add("lines", linesArr);

        JsonArray stationsArr = new JsonArray();
        List<Map.Entry<String, Claim>> activeStations = new ArrayList<>();
        for (var entry : state.claims().entrySet()) {
            Claim claim = entry.getValue();
            if (!claim.deleted() && STATION_KIND.equals(claim.kind()) && stationPositions.containsKey(entry.getKey())) {
                activeStations.add(entry);
            }
        }
        activeStations.sort(Comparator.comparing(e -> e.getValue().name(), String.CASE_INSENSITIVE_ORDER));
        for (var entry : activeStations) {
            String stId = entry.getKey();
            Claim claim = entry.getValue();
            Point3d pos = stationPositions.get(stId);
            JsonObject stObj = new JsonObject();
            stObj.addProperty("id", stId);
            stObj.addProperty("name", claim.name());
            stObj.addProperty("x", pos.x());
            stObj.addProperty("y", pos.y());
            stObj.addProperty("z", pos.z());
            JsonArray serving = new JsonArray();
            for (TrainLine line : linesServingStation(state.train(), stId)) {
                serving.add(line.id());
            }
            stObj.add("lines", serving);
            stationsArr.add(stObj);
        }
        trainJson.add("stations", stationsArr);
        return trainJson;
    }

    private JsonObject buildTrainDataJson(MapState state, EditorAccess.Identity actor) {
        JsonObject trainJson = new JsonObject();
        trainJson.addProperty("setId", trainSetId());
        trainJson.addProperty("setLabel", trainSetLabel());

        TrainSettings settings = state.train().settings();
        JsonObject settingsJson = new JsonObject();
        settingsJson.addProperty("lineSpacing", settings.lineSpacing());
        settingsJson.addProperty("lineWidth", settings.lineWidth());
        settingsJson.addProperty("routeStyle", settings.routeStyle());
        trainJson.add("settings", settingsJson);

        Map<String, Point3d> stationPositions = activeStationPositions(state);
        List<TrainLine> sortedLines = new ArrayList<>(state.train().lines().values());
        sortedLines.sort(TrainNetworkRouter.LINE_COMPARATOR);

        JsonArray linesArr = new JsonArray();
        for (TrainLine line : sortedLines) {
            JsonObject obj = new JsonObject();
            obj.addProperty("id", line.id());
            obj.addProperty("name", line.name());
            obj.addProperty("color", line.color());
            obj.addProperty("loop", line.loop());
            obj.addProperty("username", line.username() == null ? "Admin" : line.username());
            obj.addProperty("canDelete", actor != null && (actor.admin() || Objects.equals(actor.playerId(), line.owner())));
            JsonArray stationsArr = new JsonArray();
            for (String stId : line.stations()) {
                if (stationPositions.containsKey(stId)) stationsArr.add(stId);
            }
            obj.add("stations", stationsArr);
            linesArr.add(obj);
        }
        trainJson.add("lines", linesArr);

        JsonArray stationsArr = new JsonArray();
        List<Map.Entry<String, Claim>> activeStations = new ArrayList<>();
        for (var entry : state.claims().entrySet()) {
            Claim claim = entry.getValue();
            if (!claim.deleted() && STATION_KIND.equals(claim.kind()) && stationPositions.containsKey(entry.getKey())) {
                activeStations.add(entry);
            }
        }
        activeStations.sort(Comparator.comparing(e -> e.getValue().name(), String.CASE_INSENSITIVE_ORDER));
        for (var entry : activeStations) {
            String stId = entry.getKey();
            Claim claim = entry.getValue();
            Point3d pos = stationPositions.get(stId);
            JsonObject stObj = new JsonObject();
            stObj.addProperty("id", stId);
            stObj.addProperty("name", claim.name());
            stObj.addProperty("setId", claim.setId());
            stObj.addProperty("x", pos.x());
            stObj.addProperty("y", pos.y());
            stObj.addProperty("z", pos.z());
            stObj.addProperty("username", claim.username());
            JsonArray serving = new JsonArray();
            for (TrainLine line : linesServingStation(state.train(), stId)) {
                serving.add(line.id());
            }
            stObj.add("lines", serving);
            stationsArr.add(stObj);
        }
        trainJson.add("stations", stationsArr);
        return trainJson;
    }

    synchronized JsonObject saveClaim(BlueMapAPI api, EditorAccess.Identity actor, String mapId, String setId,
                                      String markerId, Long revision, UUID requestId, JsonObject input,
                                      String color, String setLabel, String kind, List<String> trainLines) throws IOException {
        BlueMapMap map = requireMap(api, mapId);
        MapState state = loadState(mapId);
        Claim previous = null;
        if (markerId == null) {
            if (revision != null || requestId == null) {
                throw new IllegalArgumentException("A new claim requires a request ID.");
            }
            for (var entry : state.claims().entrySet()) {
                Claim claim = entry.getValue();
                if (requestId.equals(claim.requestId()) && Objects.equals(actor.playerId(), claim.owner())) {
                    if (claim.deleted()) throw revisionConflict();
                    publishAndBroadcast(api, map, state);
                    return result(mapId, entry.getKey(), state, claim);
                }
            }
            do {
                markerId = "claim-" + UUID.randomUUID();
            } while (state.claims().containsKey(markerId) || hasMarker(state.sets(), markerId)
                    || hasMarker(map.getMarkerSets(), markerId) || isProtected(mapId, setId, markerId));
        } else {
            previous = requireClaim(state, actor, markerId, revision);
        }
        validateSet(map, state, actor, setId, previous);
        if (isProtected(mapId, setId, markerId)
                && (previous == null || !setId.equals(previous.setId()))) {
            throw new IllegalArgumentException("This marker location is protected.");
        }

        if (kind != null && !STATION_KIND.equals(kind)) {
            throw new IllegalArgumentException("Unsupported claim kind.");
        }
        String type = input.get("type").getAsString();
        if (STATION_KIND.equals(kind) && !"poi".equals(type)) {
            throw new IllegalArgumentException("A train station must be a POI marker.");
        }

        UUID owner = previous == null ? actor.playerId() : previous.owner();
        String username = previous == null || !actor.admin() ? actor.username() : previous.username();
        String name = requiredName(input, previous);
        String chosenColor = color == null
                ? (previous == null ? Objects.requireNonNullElse(actor.defaultColor(), DEFAULT_COLOR) : previous.color())
                : color;
        if (!COLOR.matcher(chosenColor).matches()) throw new IllegalArgumentException("Invalid plot color.");
        chosenColor = chosenColor.toLowerCase(Locale.ROOT);
        String time = OffsetDateTime.now().format(SERVER_TIME);
        Claim claim = new Claim(setId, owner, username, previous == null ? 1 : previous.revision() + 1,
                time, name, chosenColor, previous == null ? requestId : previous.requestId(), false, kind);

        Marker marker = buildClaimMarker(input, claim, !actor.admin());
        Marker previousMarker = previous == null ? null : state.sets().get(previous.setId()).getMarkers().get(markerId);
        validateRegionArea(marker, previousMarker, input);
        validateIconLength(marker, previousMarker);
        MapState updated = state.copy();
        if (previous != null && !previous.setId().equals(setId)) {
            MarkerSet oldSet = cloneSet(state.sets().get(previous.setId()));
            oldSet.getMarkers().remove(markerId);
            updated.sets().put(previous.setId(), oldSet);
        }
        MarkerSet target = copyTargetSet(map, state, setId, actor.admin() ? setLabel : null);
        target.getMarkers().put(markerId, marker);
        updated.sets().put(setId, target);
        updated.claims().put(markerId, claim);

        boolean wasStation = previous != null && STATION_KIND.equals(previous.kind());
        boolean isStation = STATION_KIND.equals(kind);
        if (isStation) {
            if (trainLines != null) {
                Map<String, Point3d> stationPositions = activeStationPositions(updated);
                Set<String> selected = new LinkedHashSet<>(trainLines);
                for (String lineId : selected) {
                    if (!updated.train().lines().containsKey(lineId)) {
                        throw new IllegalArgumentException("Unknown train line ID: " + lineId);
                    }
                }
                Map<String, TrainLine> newLines = updated.train().lines();
                for (var entry : new ArrayList<>(newLines.entrySet())) {
                    TrainLine line = entry.getValue();
                    boolean has = line.stations().contains(markerId);
                    boolean want = selected.contains(line.id());
                    if (want && !has) {
                        List<String> nextStations = TrainNetworkRouter.insertStationCheapest(
                                line.stations(), markerId, stationPositions);
                        newLines.put(line.id(), new TrainLine(line.id(), line.name(), line.color(),
                                nextStations, line.loop(), line.owner(), line.username()));
                    } else if (!want && has) {
                        List<String> nextStations = new ArrayList<>(line.stations());
                        nextStations.remove(markerId);
                        newLines.put(line.id(), new TrainLine(line.id(), line.name(), line.color(),
                                nextStations, line.loop(), line.owner(), line.username()));
                    }
                }
            }
            rebuildTrainNetwork(updated);
        } else if (wasStation) {
            removeStationFromLines(updated.train(), markerId);
            rebuildTrainNetwork(updated);
        }

        persist(mapId, updated);
        MarkerSet liveTarget = map.getMarkerSets().get(setId);
        if (actor.admin() && liveTarget != null && setLabel != null) liveTarget.setLabel(target.getLabel());
        publishAndBroadcast(api, map, updated);
        return result(mapId, markerId, updated, claim);
    }

    synchronized void deleteClaim(BlueMapAPI api, EditorAccess.Identity actor, String mapId,
                                  String markerId, Long revision) throws IOException {
        BlueMapMap map = requireMap(api, mapId);
        MapState state = loadState(mapId);
        Claim claim = requireClaim(state, actor, markerId, revision);
        MapState updated = state.copy();
        MarkerSet target = cloneSet(state.sets().get(claim.setId()));
        target.getMarkers().remove(markerId);
        updated.sets().put(claim.setId(), target);
        updated.claims().put(markerId, claim.asDeleted());
        if (STATION_KIND.equals(claim.kind())) {
            removeStationFromLines(updated.train(), markerId);
            rebuildTrainNetwork(updated);
        }
        persist(mapId, updated);
        publishAndBroadcast(api, map, updated);
    }

    synchronized JsonObject saveTrainLine(BlueMapAPI api, EditorAccess.Identity actor, String mapId,
                                          String lineId, String name, String color, Boolean loop,
                                          List<String> stations, boolean autoOrder) throws IOException {
        BlueMapMap map = requireMap(api, mapId);
        MapState state = loadState(mapId);
        MapState updated = state.copy();
        TrainLine existing = null;
        if (lineId != null) {
            existing = updated.train().lines().get(lineId);
            if (existing == null) {
                throw new EditorRequestException(HttpStatusCode.NOT_FOUND, "line_missing", "Train line not found.");
            }
        }

        String lineName = name == null ? (existing == null ? null : existing.name()) : name.trim();
        if (lineName == null || lineName.isBlank() || lineName.length() > MAX_LINE_NAME_LENGTH
                || lineName.codePoints().anyMatch(cp -> Character.isISOControl(cp)
                || Character.getType(cp) == Character.LINE_SEPARATOR
                || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR)) {
            throw new IllegalArgumentException("Enter a train line name (1-" + MAX_LINE_NAME_LENGTH + " chars) on a single line.");
        }
        for (TrainLine other : updated.train().lines().values()) {
            if (existing != null && other.id().equals(existing.id())) continue;
            if (other.name().equalsIgnoreCase(lineName)) {
                throw new IllegalArgumentException("A train line named \"" + lineName + "\" already exists.");
            }
        }

        String lineColor = color == null
                ? (existing == null ? DEFAULT_COLOR : existing.color())
                : color.trim();
        if (!COLOR.matcher(lineColor).matches()) {
            throw new IllegalArgumentException("Invalid train line color.");
        }
        lineColor = lineColor.toLowerCase(Locale.ROOT);

        boolean lineLoop = loop != null ? loop : (existing != null && existing.loop());
        Map<String, Point3d> stationPositions = activeStationPositions(updated);

        List<String> nextStations;
        if (stations != null) {
            nextStations = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String stId : stations) {
                if (stId != null && stationPositions.containsKey(stId) && seen.add(stId)) {
                    nextStations.add(stId);
                }
            }
        } else {
            nextStations = existing == null ? new ArrayList<>() : new ArrayList<>(existing.stations());
            nextStations.removeIf(stId -> !stationPositions.containsKey(stId));
        }

        if (autoOrder && nextStations.size() >= 2) {
            nextStations = TrainNetworkRouter.autoOrderStations(nextStations, stationPositions);
        }

        String finalId = lineId;
        if (finalId == null) {
            do {
                finalId = "line-" + UUID.randomUUID().toString().substring(0, 8);
            } while (updated.train().lines().containsKey(finalId));
        }

        UUID owner = existing == null ? actor.playerId() : existing.owner();
        String username = existing == null ? actor.username() : existing.username();
        TrainLine saved = new TrainLine(finalId, lineName, lineColor, nextStations, lineLoop, owner, username);
        updated.train().lines().put(finalId, saved);
        rebuildTrainNetwork(updated);
        persist(mapId, updated);
        publishAndBroadcast(api, map, updated);

        JsonObject response = new JsonObject();
        response.addProperty("lineId", finalId);
        response.add("train", buildTrainDataJson(updated, actor));
        return response;
    }

    synchronized JsonObject deleteTrainLine(BlueMapAPI api, EditorAccess.Identity actor, String mapId,
                                            String lineId) throws IOException {
        BlueMapMap map = requireMap(api, mapId);
        MapState state = loadState(mapId);
        TrainLine existing = state.train().lines().get(lineId);
        if (existing == null) {
            throw new EditorRequestException(HttpStatusCode.NOT_FOUND, "line_missing", "Train line not found.");
        }
        if (!actor.admin() && !Objects.equals(actor.playerId(), existing.owner())) {
            throw new EditorRequestException(HttpStatusCode.FORBIDDEN, "not_owner",
                    "Only the line creator or an admin can delete this train line.");
        }
        MapState updated = state.copy();
        updated.train().lines().remove(lineId);
        rebuildTrainNetwork(updated);
        persist(mapId, updated);
        publishAndBroadcast(api, map, updated);

        JsonObject response = new JsonObject();
        response.add("train", buildTrainDataJson(updated, actor));
        return response;
    }

    synchronized JsonObject saveTrainSettings(BlueMapAPI api, EditorAccess.Identity actor, String mapId,
                                              Double lineSpacing, Integer lineWidth, String routeStyle) throws IOException {
        BlueMapMap map = requireMap(api, mapId);
        MapState state = loadState(mapId);
        TrainSettings current = state.train().settings();
        TrainSettings next = TrainSettings.clamped(
                lineSpacing != null ? lineSpacing : current.lineSpacing(),
                lineWidth != null ? lineWidth : current.lineWidth(),
                routeStyle != null ? routeStyle : current.routeStyle()
        );
        MapState updated = new MapState(
                new LinkedHashMap<>(state.sets()),
                new LinkedHashMap<>(state.claims()),
                new TrainNetwork(state.train().copy().lines(), next)
        );
        rebuildTrainNetwork(updated);
        persist(mapId, updated);
        publishAndBroadcast(api, map, updated);

        JsonObject response = new JsonObject();
        response.add("train", buildTrainDataJson(updated, actor));
        return response;
    }

    synchronized JsonObject saveLegacyMarker(BlueMapAPI api, String mapId, String setId, String markerId,
                                             String setLabel, JsonObject input) throws IOException {
        BlueMapMap map = requireMap(api, mapId);
        MapState state = loadState(mapId);
        Marker previous = requireLegacy(map, state, setId, markerId);
        JsonObject merged = markerJson(previous);
        if (!Objects.equals(previous.getType(), input.get("type").getAsString())) {
            merged = new JsonObject();
        }
        for (var entry : input.entrySet()) merged.add(entry.getKey(), entry.getValue());
        Marker marker = readMarker(merged);
        validateRegionArea(marker, previous, merged);
        validateTextLength(marker.getLabel(), previous.getLabel(), "The marker name");
        if (marker instanceof DetailMarker detail) {
            validateTextLength(detail.getDetail(), previous instanceof DetailMarker old ? old.getDetail() : null,
                    "The marker description");
        }
        validateIconLength(marker, previous);

        MapState updated = state.copy();
        MarkerSet target = copyTargetSet(map, state, setId, setLabel);
        target.getMarkers().put(markerId, marker);
        updated.sets().put(setId, target);
        persist(mapId, updated);

        MarkerSet live = map.getMarkerSets().get(setId);
        if (live != null) {
            live.setLabel(target.getLabel());
            live.getMarkers().put(markerId, cloneMarker(marker));
        }
        publishAndBroadcast(api, map, updated);
        JsonObject result = new JsonObject();
        result.addProperty("mapId", mapId);
        result.addProperty("setId", setId);
        result.addProperty("markerId", markerId);
        result.add("marker", markerJson(marker));
        return result;
    }

    synchronized void deleteLegacyMarker(BlueMapAPI api, String mapId, String setId, String markerId) throws IOException {
        BlueMapMap map = requireMap(api, mapId);
        MapState state = loadState(mapId);
        requireLegacy(map, state, setId, markerId);
        MapState updated = state.copy();
        MarkerSet target = copyTargetSet(map, state, setId, null);
        target.getMarkers().remove(markerId);
        updated.sets().put(setId, target);
        persist(mapId, updated);
        MarkerSet live = map.getMarkerSets().get(setId);
        if (live != null) live.getMarkers().remove(markerId);
        publishAndBroadcast(api, map, updated);
    }

    synchronized JsonObject exportMarkers(BlueMapAPI api, String mapId) {
        return MarkerGson.INSTANCE.toJsonTree(requireMap(api, mapId).getMarkerSets(), MARKER_SET_MAP_TYPE).getAsJsonObject();
    }

    private Marker requireLegacy(BlueMapMap map, MapState state, String setId, String markerId) {
        if (state.claims().containsKey(markerId) || markerId.startsWith(TRAIN_TRACK_PREFIX)) throw revisionConflict();
        if (isProtected(map.getId(), setId, markerId)) {
            throw new EditorRequestException(HttpStatusCode.FORBIDDEN, "protected_marker", "This marker is protected.");
        }
        MarkerSet set = map.getMarkerSets().get(setId);
        Marker marker = set == null ? null : set.getMarkers().get(markerId);
        if (marker == null) throw new EditorRequestException(HttpStatusCode.NOT_FOUND, "marker_missing", "Marker not found.");
        return marker;
    }

    private Claim requireClaim(MapState state, EditorAccess.Identity actor, String markerId, Long revision) {
        Claim claim = state.claims().get(markerId);
        if (claim == null || claim.deleted()) throw revisionConflict();
        if (!canEdit(actor, claim)) {
            throw new EditorRequestException(HttpStatusCode.FORBIDDEN, "not_owner", "This claim belongs to another player.");
        }
        if (revision == null || revision != claim.revision()) throw revisionConflict();
        return claim;
    }

    private static boolean canEdit(EditorAccess.Identity actor, Claim claim) {
        return actor.admin() || Objects.equals(actor.playerId(), claim.owner());
    }

    private EditorRequestException revisionConflict() {
        // BlueMap 5.29's internal HTTP status enum has no 409.
        return new EditorRequestException(HttpStatusCode.BAD_REQUEST, "revision_conflict",
                "This claim changed or was deleted. Reload the claim list.");
    }

    private void validateSet(BlueMapMap map, MapState state, EditorAccess.Identity actor, String setId, Claim previous) {
        if ("1".equals(setId) || "2".equals(setId) || trainSetId().equals(setId)) return;
        if (previous != null && previous.setId().equals(setId)) return;
        if (actor.admin() && (map.getMarkerSets().containsKey(setId) || state.sets().containsKey(setId)
                || CLAIM_TYPES.stream().anyMatch(type -> setId.equals(plugin.getConfig().getString("default-sets." + type + ".id")))
                || setId.equals(plugin.getConfig().getString("default-sets.train.id")))) {
            return;
        }
        throw new IllegalArgumentException("Unknown or unavailable marker set.");
    }

    private MarkerSet copyTargetSet(BlueMapMap map, MapState state, String setId, String setLabel) {
        MarkerSet original = state.sets().get(setId);
        if (original == null) original = map.getMarkerSets().get(setId);
        MarkerSet result = original == null ? MarkerSet.builder().label(defaultSetLabel(setId)).build() : cloneSet(original);
        if (setLabel != null && !setLabel.isBlank()) {
            String label = setLabel.trim();
            validateTextLength(label, result.getLabel(), "The marker set label");
            result.setLabel(label);
        }
        return result;
    }

    private String defaultSetLabel(String setId) {
        if ("1".equals(setId)) return plugin.getConfig().getString("default-sets.poi.label", "SPAWN");
        if ("2".equals(setId)) return plugin.getConfig().getString("default-sets.shape.label", "Bases");
        if (trainSetId().equals(setId)) return trainSetLabel();
        for (String type : new String[]{"poi", "shape", "extrude", "line", "train"}) {
            if (setId.equals(plugin.getConfig().getString("default-sets." + type + ".id"))) {
                return plugin.getConfig().getString("default-sets." + type + ".label", setId);
            }
        }
        return setId;
    }

    private static BlueMapMap requireMap(BlueMapAPI api, String mapId) {
        return api.getMap(mapId).orElseThrow(() -> new IllegalArgumentException("Unknown BlueMap map ID."));
    }

    private static boolean hasMarker(Map<String, MarkerSet> sets, String markerId) {
        return sets.values().stream().anyMatch(set -> set.getMarkers().containsKey(markerId));
    }

    private static String requiredName(JsonObject marker, Claim previous) {
        JsonElement element = marker.get("label");
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("A plot name is required.");
        }
        String name = element.getAsString().trim();
        validateTextLength(name, previous == null ? null : previous.name(), "The plot name");
        if (name.isBlank() || name.codePoints().anyMatch(cp -> Character.isISOControl(cp)
                || Character.getType(cp) == Character.LINE_SEPARATOR || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR)) {
            throw new IllegalArgumentException("Enter a plot name on a single line.");
        }
        return name;
    }

    private static void validateTextLength(String text, String previous, String field) {
        if (text != null && text.length() > MAX_TEXT_LENGTH && !text.equals(previous)) {
            throw new IllegalArgumentException(field + " must be at most " + MAX_TEXT_LENGTH + " characters long.");
        }
    }

    private static void validateIconLength(Marker marker, Marker previous) {
        if (marker instanceof POIMarker poi) {
            validateTextLength(poi.getIconAddress(), previous instanceof POIMarker old ? old.getIconAddress() : null,
                    "The icon path or URL");
        }
    }

    private void validateRegionArea(Marker marker, Marker previous, JsonObject input) {
        Shape shape = regionShape(marker);
        if (shape == null || shape.equals(regionShape(previous))) return;

        long limit = maxRegionArea;
        if (regionAreaExceeds(input.getAsJsonArray("shape"), limit)) {
            throw new EditorRequestException(HttpStatusCode.BAD_REQUEST, "region_too_large",
                    "The selected area exceeds the limit of " + limit + " square blocks.");
        }
    }

    private static Shape regionShape(Marker marker) {
        return switch (marker) {
            case ShapeMarker shape -> shape.getShape();
            case ExtrudeMarker extrude -> extrude.getShape();
            case null, default -> null;
        };
    }

    private static boolean regionAreaExceeds(JsonArray points, long limit) {
        JsonObject first = points.get(0).getAsJsonObject();
        double originX = first.get("x").getAsDouble();
        double originZ = first.get("z").getAsDouble();
        Path2D.Double outline = new Path2D.Double(Path2D.WIND_NON_ZERO, points.size());
        outline.moveTo(0, 0);
        for (int i = 1; i < points.size(); i++) {
            JsonObject point = points.get(i).getAsJsonObject();
            outline.lineTo(point.get("x").getAsDouble() - originX, point.get("z").getAsDouble() - originZ);
        }
        outline.closePath();
        var bounds = outline.getBounds2D();
        double boundsArea = bounds.getWidth() * bounds.getHeight();
        if (!Double.isFinite(boundsArea)) return true;
        if (boundsArea <= limit) return false;

        // Normalize crossed edges, then sum each contour relative to its starting point.
        double twiceArea = 0;
        double startX = 0, startZ = 0, previousX = 0, previousZ = 0;
        double[] point = new double[2];
        for (var contour = new Area(outline).getPathIterator(null); !contour.isDone(); contour.next()) {
            switch (contour.currentSegment(point)) {
                case PathIterator.SEG_MOVETO -> {
                    startX = previousX = point[0];
                    startZ = previousZ = point[1];
                }
                case PathIterator.SEG_LINETO -> {
                    twiceArea += (previousX - startX) * (point[1] - startZ)
                            - (point[0] - startX) * (previousZ - startZ);
                    previousX = point[0];
                    previousZ = point[1];
                }
            }
        }
        return !Double.isFinite(twiceArea) || Math.abs(twiceArea) / 2 > limit;
    }

    private static Marker buildClaimMarker(JsonObject input, Claim claim, boolean guest) {
        JsonObject marker = input.deepCopy();
        String type = marker.get("type").getAsString();
        if (!CLAIM_TYPES.contains(type)) throw new IllegalArgumentException("Unsupported marker type.");
        if ("poi".equals(type)) {
            if (claim.owner() != null) {
                marker.addProperty("icon", "api/bm-editor/poi-icon/" + claim.color().substring(1) + ".svg");
                JsonObject anchor = new JsonObject();
                anchor.addProperty("x", 12);
                anchor.addProperty("y", 28);
                marker.add("anchor", anchor);
            }
            if (guest) marker.remove("classes");
        } else {
            marker.remove("link");
            marker.addProperty("newTab", false);
            if (!marker.has("lineColor") || marker.get("lineColor").isJsonNull()) {
                marker.add("lineColor", rgba(claim.color(), 1));
            }
            if (!"line".equals(type) && (!marker.has("fillColor") || marker.get("fillColor").isJsonNull())) {
                marker.add("fillColor", rgba(claim.color(), 0.35));
            }
        }

        marker.addProperty("label", claim.name());
        marker.addProperty("detail", claimDetail(claim));
        Marker result = readMarker(marker);
        if (!(result instanceof DetailMarker)) throw new IllegalArgumentException("Unsupported marker type.");
        return result;
    }

    private static String claimDetail(Claim claim) {
        return popupRow("Name:", claim.name()) + popupRow("User:", claim.username())
                + popupRow("Created:", formatDisplayTime(claim.created()));
    }

    private static String stationDetail(Claim claim, List<TrainLine> servingLines) {
        StringBuilder html = new StringBuilder();
        html.append(popupRow("Station:", claim.name()));
        if (servingLines != null && !servingLines.isEmpty()) {
            StringBuilder badges = new StringBuilder();
            for (TrainLine line : servingLines) {
                badges.append(lineBadgeHtml(line)).append(' ');
            }
            html.append("<div class=\"bm-editor-popup-row\"><strong>Lines:</strong> ")
                    .append(badges.toString().trim()).append("</div>");
        }
        html.append(popupRow("User:", claim.username()));
        html.append(popupRow("Created:", formatDisplayTime(claim.created())));
        return html.toString();
    }

    private static String trainLineDetail(TrainLine line, Map<String, String> stationNames) {
        StringBuilder html = new StringBuilder();
        html.append("<div class=\"bm-editor-popup-row\">").append(lineBadgeHtml(line)).append("</div>");
        List<String> names = new ArrayList<>();
        for (String stId : line.stations()) {
            String n = stationNames.get(stId);
            if (n != null) names.add(escapeHtml(n));
        }
        if (!names.isEmpty()) {
            String sep = " \u2192 ";
            String route = String.join(sep, names);
            if (line.loop() && names.size() >= 3) route += " \u21BA";
            html.append("<div class=\"bm-editor-popup-row\"><strong>Route:</strong> ").append(route).append("</div>");
        }
        return html.toString();
    }

    private static String lineBadgeHtml(TrainLine line) {
        String fg = TrainNetworkRouter.badgeTextColor(line.color());
        return "<span class=\"bm-train-badge\" style=\"background:" + escapeHtml(line.color())
                + ";color:" + fg + ";\">" + escapeHtml(line.name()) + "</span>";
    }

    private static String formatDisplayTime(String created) {
        try {
            return OffsetDateTime.parse(created, SERVER_TIME).format(DISPLAY_TIME);
        } catch (DateTimeParseException ignored) {
            return created;
        }
    }

    private static Map<String, Point3d> activeStationPositions(MapState state) {
        Map<String, Point3d> positions = new LinkedHashMap<>();
        for (var entry : state.claims().entrySet()) {
            Claim claim = entry.getValue();
            if (claim.deleted() || !STATION_KIND.equals(claim.kind())) continue;
            MarkerSet set = state.sets().get(claim.setId());
            if (set == null) continue;
            Marker marker = set.getMarkers().get(entry.getKey());
            if (marker instanceof POIMarker poi) {
                JsonObject json = markerJson(poi);
                if (json.has("position") && json.get("position").isJsonObject()) {
                    JsonObject pos = json.getAsJsonObject("position");
                    positions.put(entry.getKey(), new Point3d(
                            pos.get("x").getAsDouble(),
                            pos.get("y").getAsDouble(),
                            pos.get("z").getAsDouble()
                    ));
                }
            }
        }
        return positions;
    }

    private static List<TrainLine> linesServingStation(TrainNetwork network, String stationId) {
        List<TrainLine> serving = new ArrayList<>();
        for (TrainLine line : network.lines().values()) {
            if (line.stations().contains(stationId)) serving.add(line);
        }
        serving.sort(TrainNetworkRouter.LINE_COMPARATOR);
        return serving;
    }

    private static void removeStationFromLines(TrainNetwork network, String stationId) {
        for (var entry : new ArrayList<>(network.lines().entrySet())) {
            TrainLine line = entry.getValue();
            if (line.stations().contains(stationId)) {
                List<String> next = new ArrayList<>(line.stations());
                next.remove(stationId);
                network.lines().put(line.id(), new TrainLine(line.id(), line.name(), line.color(),
                        next, line.loop(), line.owner(), line.username()));
            }
        }
    }

    private void rebuildTrainNetwork(MapState state) {
        Map<String, Point3d> stationPositions = activeStationPositions(state);
        Map<String, String> stationNames = new HashMap<>();
        for (var entry : state.claims().entrySet()) {
            Claim claim = entry.getValue();
            if (!claim.deleted() && STATION_KIND.equals(claim.kind()) && stationPositions.containsKey(entry.getKey())) {
                stationNames.put(entry.getKey(), claim.name());
            }
        }

        // Prune deleted/missing station IDs from every train line.
        for (var entry : new ArrayList<>(state.train().lines().entrySet())) {
            TrainLine line = entry.getValue();
            List<String> valid = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String stId : line.stations()) {
                if (stationPositions.containsKey(stId) && seen.add(stId)) valid.add(stId);
            }
            if (valid.size() != line.stations().size()) {
                state.train().lines().put(line.id(), new TrainLine(line.id(), line.name(), line.color(),
                        valid, line.loop(), line.owner(), line.username()));
            }
        }

        // Refresh station POI icons, anchors, and popups.
        Map<String, MarkerSet> clonedSets = new HashMap<>();
        for (var entry : state.claims().entrySet()) {
            Claim claim = entry.getValue();
            if (claim.deleted() || !STATION_KIND.equals(claim.kind())) continue;
            if (!stationPositions.containsKey(entry.getKey())) continue;
            MarkerSet originalSet = state.sets().get(claim.setId());
            if (originalSet == null) continue;
            MarkerSet workingSet = clonedSets.computeIfAbsent(claim.setId(), id -> {
                MarkerSet c = cloneSet(originalSet);
                state.sets().put(id, c);
                return c;
            });
            Marker marker = workingSet.getMarkers().get(entry.getKey());
            if (marker instanceof POIMarker poi) {
                List<TrainLine> serving = linesServingStation(state.train(), entry.getKey());
                String spec = TrainNetworkRouter.stationIconSpec(serving);
                int[] size = TrainNetworkRouter.stationIconSize(serving.size());
                poi.setIcon("api/bm-editor/station-icon/" + spec + ".svg", size[0] / 2, size[1] / 2);
                poi.setDetail(stationDetail(claim, serving));
            }
        }

        // Remove all existing auto-generated track markers across all sets.
        for (var entry : new ArrayList<>(state.sets().entrySet())) {
            String setId = entry.getKey();
            MarkerSet set = entry.getValue();
            boolean hasTrack = set.getMarkers().keySet().stream().anyMatch(k -> k.startsWith(TRAIN_TRACK_PREFIX));
            if (!hasTrack) continue;
            MarkerSet workingSet = clonedSets.computeIfAbsent(setId, id -> {
                MarkerSet c = cloneSet(set);
                state.sets().put(id, c);
                return c;
            });
            workingSet.getMarkers().keySet().removeIf(k -> k.startsWith(TRAIN_TRACK_PREFIX));
        }

        // Route parallel lines and insert generated LineMarkers into the Train set.
        Map<String, List<Point3d>> polylines = TrainNetworkRouter.buildTrackPolylines(stationPositions, state.train());
        if (polylines.isEmpty()) return;

        String tSetId = trainSetId();
        MarkerSet target = clonedSets.get(tSetId);
        if (target == null) {
            MarkerSet existing = state.sets().get(tSetId);
            target = existing == null ? MarkerSet.builder().label(trainSetLabel()).build() : cloneSet(existing);
            state.sets().put(tSetId, target);
            clonedSets.put(tSetId, target);
        }

        int lineWidth = state.train().settings().lineWidth();
        for (var entry : polylines.entrySet()) {
            TrainLine line = state.train().lines().get(entry.getKey());
            if (line == null) continue;
            List<Point3d> pts = entry.getValue();
            if (pts.size() < 2) continue;
            JsonObject trackJson = new JsonObject();
            trackJson.addProperty("type", "line");
            trackJson.addProperty("label", line.name());
            trackJson.addProperty("detail", trainLineDetail(line, stationNames));
            trackJson.addProperty("lineWidth", lineWidth);
            trackJson.add("lineColor", rgba(line.color(), 1.0));
            trackJson.addProperty("depthTest", false);
            trackJson.addProperty("listed", true);
            trackJson.addProperty("minDistance", 0.0);
            trackJson.addProperty("maxDistance", 10000000.0);
            JsonArray linePts = new JsonArray();
            for (Point3d pt : pts) {
                JsonObject pObj = new JsonObject();
                pObj.addProperty("x", pt.x());
                pObj.addProperty("y", pt.y());
                pObj.addProperty("z", pt.z());
                linePts.add(pObj);
            }
            trackJson.add("line", linePts);
            Marker track = readMarker(trackJson);
            target.getMarkers().put(TRAIN_TRACK_PREFIX + line.id(), track);
        }
    }

    private static String popupRow(String label, String value) {
        return "<div class=\"bm-editor-popup-row\"><strong>" + label + "</strong> " + escapeHtml(value) + "</div>";
    }

    private static JsonObject rgba(String hex, double alpha) {
        int value = Integer.parseInt(hex.substring(1), 16);
        JsonObject rgba = new JsonObject();
        rgba.addProperty("r", value >> 16);
        rgba.addProperty("g", (value >> 8) & 255);
        rgba.addProperty("b", value & 255);
        rgba.addProperty("a", alpha);
        return rgba;
    }

    private static Marker readMarker(JsonObject json) {
        String type = json.get("type").getAsString();
        if (CLAIM_TYPES.contains(type)) {
            String pointsKey = "line".equals(type) ? "line" : "shape";
            if (json.has("position") && !json.get("position").isJsonNull()) {
                validateCoordinates(json.getAsJsonObject("position"), "x", "y", "z");
            } else if ("poi".equals(type)) {
                throw new IllegalArgumentException("A POI requires a position.");
            }
            if (!"poi".equals(type)) {
                int minimum = "line".equals(type) ? 2 : 3;
                if (!json.has(pointsKey) || json.getAsJsonArray(pointsKey).size() < minimum) {
                    throw new IllegalArgumentException("Add at least " + minimum + " points.");
                }
                for (JsonElement point : json.getAsJsonArray(pointsKey)) {
                    if ("line".equals(type)) validateCoordinates(point.getAsJsonObject(), "x", "y", "z");
                    else validateCoordinates(point.getAsJsonObject(), "x", "z");
                }
            }
            if ("shape".equals(type)) validateCoordinates(json, "shapeY");
            if ("extrude".equals(type)) validateCoordinates(json, "shapeMinY", "shapeMaxY");
        }
        Marker marker = MarkerGson.INSTANCE.fromJson(json, Marker.class);
        if (marker == null) throw new IllegalArgumentException("Invalid marker.");
        if (!json.has("position") || !json.get("position").isJsonObject()) {
            if (marker instanceof ShapeMarker shape) shape.centerPosition();
            if (marker instanceof ExtrudeMarker extrude) extrude.centerPosition();
            if (marker instanceof LineMarker line) line.centerPosition();
        }
        if (marker instanceof ExtrudeMarker extrude && extrude.getShapeMinY() > extrude.getShapeMaxY()) {
            throw new IllegalArgumentException("The upper height must be at least the lower height.");
        }
        return marker;
    }

    private static void validateCoordinates(JsonObject point, String... axes) {
        for (String axis : axes) {
            JsonElement value = point.get(axis);
            if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                    || !Double.isFinite(value.getAsDouble())) {
                throw new IllegalArgumentException("Coordinate " + axis + " must be a finite number.");
            }
        }
    }

    private static String escapeHtml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static JsonObject editorSet(JsonObject sets, String id, String label) {
        if (!sets.has(id)) {
            JsonObject entry = new JsonObject();
            entry.addProperty("label", label);
            entry.add("markers", new JsonObject());
            sets.add(id, entry);
        }
        return sets.getAsJsonObject(id);
    }

    private static JsonObject result(String mapId, String markerId, MapState state, Claim claim) {
        MarkerSet set = state.sets().get(claim.setId());
        JsonObject result = new JsonObject();
        result.addProperty("mapId", mapId);
        result.addProperty("setId", claim.setId());
        result.addProperty("markerId", markerId);
        result.add("marker", claimJson(set.getMarkers().get(markerId), markerId, claim, state));
        return result;
    }

    private static JsonObject claimJson(Marker marker, String markerId, Claim claim, MapState state) {
        JsonObject json = markerJson(marker);
        JsonObject details = new JsonObject();
        details.addProperty("revision", claim.revision());
        details.addProperty("username", claim.username());
        details.addProperty("created", claim.created());
        details.addProperty("color", claim.color());
        details.addProperty("playerOwned", claim.owner() != null);
        if (claim.kind() != null) {
            details.addProperty("kind", claim.kind());
            if (STATION_KIND.equals(claim.kind())) {
                JsonArray serving = new JsonArray();
                for (TrainLine line : linesServingStation(state.train(), markerId)) {
                    serving.add(line.id());
                }
                details.add("trainLines", serving);
            }
        }
        json.add("claim", details);
        return json;
    }

    private static JsonObject markerJson(Marker marker) {
        return MarkerGson.INSTANCE.toJsonTree(marker, Marker.class).getAsJsonObject();
    }

    private static Marker cloneMarker(Marker marker) {
        return MarkerGson.INSTANCE.fromJson(markerJson(marker), Marker.class);
    }

    private static MarkerSet cloneSet(MarkerSet set) {
        return MarkerGson.INSTANCE.fromJson(MarkerGson.INSTANCE.toJsonTree(set, MarkerSet.class), MarkerSet.class);
    }

    private MapState loadState(String mapId) throws IOException {
        MapState cached = cachedMaps.get(mapId);
        if (cached != null) return cached;
        Path file = markersDir.resolve(mapId + ".json");
        MapState state = new MapState(new LinkedHashMap<>(), new LinkedHashMap<>(),
                TrainNetwork.empty(defaultTrainSettings()));
        if (Files.exists(file)) {
            try {
                JsonObject root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                if (root.has("format") && root.get("format").isJsonPrimitive()) {
                    if (root.get("format").getAsInt() != 1) throw new IllegalArgumentException("Unknown marker file format.");
                    state.sets().putAll(MarkerGson.INSTANCE.fromJson(root.get("sets"), MARKER_SET_MAP_TYPE));
                    state.claims().putAll(GSON.fromJson(root.get("claims"), CLAIM_MAP_TYPE));
                    if (root.has("train") && root.get("train").isJsonObject()) {
                        TrainNetwork loaded = readTrainNetwork(root.getAsJsonObject("train"));
                        state = new MapState(state.sets(), state.claims(), loaded);
                    }
                    boolean hasTrainData = !state.train().lines().isEmpty();
                    for (var entry : state.claims().entrySet()) {
                        Claim claim = entry.getValue();
                        if (STATION_KIND.equals(claim.kind())) hasTrainData = true;
                        MarkerSet set = state.sets().get(claim.setId());
                        if (!claim.deleted() && set != null && set.getMarkers().get(entry.getKey()) instanceof DetailMarker marker) {
                            marker.setDetail(claimDetail(claim));
                        }
                    }
                    if (hasTrainData) {
                        rebuildTrainNetwork(state);
                    }
                } else {
                    state.sets().putAll(MarkerGson.INSTANCE.fromJson(root, MARKER_SET_MAP_TYPE));
                }
            } catch (RuntimeException e) {
                throw new IOException("Cannot read marker state for " + mapId, e);
            }
        }
        cachedMaps.put(mapId, state);
        return state;
    }

    private TrainNetwork readTrainNetwork(JsonObject obj) {
        TrainSettings defaults = defaultTrainSettings();
        TrainSettings settings = defaults;
        if (obj.has("settings") && obj.get("settings").isJsonObject()) {
            JsonObject s = obj.getAsJsonObject("settings");
            double spacing = s.has("lineSpacing") && s.get("lineSpacing").isJsonPrimitive()
                    ? s.get("lineSpacing").getAsDouble() : defaults.lineSpacing();
            int width = s.has("lineWidth") && s.get("lineWidth").isJsonPrimitive()
                    ? s.get("lineWidth").getAsInt() : defaults.lineWidth();
            String style = s.has("routeStyle") && s.get("routeStyle").isJsonPrimitive()
                    ? s.get("routeStyle").getAsString() : defaults.routeStyle();
            settings = TrainSettings.clamped(spacing, width, style);
        }
        Map<String, TrainLine> lines = new LinkedHashMap<>();
        if (obj.has("lines") && obj.get("lines").isJsonObject()) {
            for (var entry : obj.getAsJsonObject("lines").entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                TrainLine line = GSON.fromJson(entry.getValue(), TrainLine.class);
                if (line != null && line.id() != null && line.name() != null && line.color() != null) {
                    List<String> stations = line.stations() == null ? new ArrayList<>() : new ArrayList<>(line.stations());
                    lines.put(entry.getKey(), new TrainLine(line.id(), line.name(), line.color(),
                            stations, line.loop(), line.owner(), line.username()));
                }
            }
        }
        return new TrainNetwork(lines, settings);
    }

    private void persist(String mapId, MapState state) throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("format", 1);
        root.add("sets", MarkerGson.INSTANCE.toJsonTree(state.sets(), MARKER_SET_MAP_TYPE));
        root.add("claims", GSON.toJsonTree(state.claims(), CLAIM_MAP_TYPE));
        root.add("train", GSON.toJsonTree(state.train()));
        writeAtomically(markersDir.resolve(mapId + ".json"), root.toString());
        cachedMaps.put(mapId, state);
    }

    static void writeAtomically(Path file, String json) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "bm-markers-", ".tmp");
        try {
            Files.writeString(temporary, json, StandardCharsets.UTF_8);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void publishAndBroadcast(BlueMapAPI api, BlueMapMap map, MapState state) {
        publish(map, state);
        saveAndBroadcast(api, map.getId());
    }

    private boolean publish(BlueMapMap map, MapState state) {
        boolean changed = false;
        Map<String, MarkerSet> liveSets = map.getMarkerSets();
        for (var entry : liveSets.entrySet()) {
            String setId = entry.getKey();
            MarkerSet storedSet = state.sets().get(setId);
            for (String markerId : new ArrayList<>(entry.getValue().getMarkers().keySet())) {
                if (markerId.startsWith(TRAIN_TRACK_PREFIX)) {
                    if (storedSet == null || !storedSet.getMarkers().containsKey(markerId)) {
                        entry.getValue().getMarkers().remove(markerId);
                        changed = true;
                    }
                    continue;
                }
                Claim claim = state.claims().get(markerId);
                if (claim != null && (claim.deleted() || !claim.setId().equals(setId))) {
                    entry.getValue().getMarkers().remove(markerId);
                    changed = true;
                }
            }
        }
        for (var entry : state.sets().entrySet()) {
            String setId = entry.getKey();
            MarkerSet stored = entry.getValue();
            MarkerSet live = liveSets.get(setId);
            if (live == null) {
                liveSets.put(setId, cloneSet(stored));
                changed = true;
                continue;
            }
            for (var marker : stored.getMarkers().entrySet()) {
                Marker existing = live.getMarkers().get(marker.getKey());
                boolean managed = state.claims().containsKey(marker.getKey())
                        || marker.getKey().startsWith(TRAIN_TRACK_PREFIX);
                if (existing == null || (managed && !marker.getValue().equals(existing))) {
                    live.getMarkers().put(marker.getKey(), cloneMarker(marker.getValue()));
                    changed = true;
                }
            }
            if ((live.getLabel() == null || live.getLabel().equals(setId)) && !Objects.equals(stored.getLabel(), live.getLabel())) {
                live.setLabel(stored.getLabel());
                changed = true;
            }
        }
        return changed;
    }

    private record MapState(Map<String, MarkerSet> sets, Map<String, Claim> claims, TrainNetwork train) {
        MapState copy() {
            return new MapState(new LinkedHashMap<>(sets), new LinkedHashMap<>(claims),
                    train == null ? TrainNetwork.empty(TrainSettings.defaults()) : train.copy());
        }
    }

    private record Claim(String setId, UUID owner, String username, long revision, String created, String name,
                         String color, UUID requestId, boolean deleted, String kind) {
        Claim asDeleted() {
            return new Claim(setId, owner, username, revision + 1, created, name, color, requestId, true, kind);
        }
    }

    /**
     * Triggers BlueMap's saveMarkerStates() and flushes the LiveDataSupplierBroadcaster cache
     * so both the disk file (bluemap/web/maps/<map>/live/markers.json) and live HTTP/SSE endpoints
     * reflect the changes immediately.
     */
    public void saveAndBroadcast(BlueMapAPI api, String mapId) {
        try {
            if (api instanceof BlueMapAPIImpl apiImpl) {
                Plugin bmPlugin = apiImpl.plugin();
                if (bmPlugin != null) {
                    bmPlugin.saveMarkerStates();
                    flushBroadcasterCache(bmPlugin);
                }
            }
            // Also write directly to webroot/maps/<mapId>/live/markers.json if present
            Optional<BlueMapMap> optMap = api.getMap(mapId);
            if (optMap.isPresent()) {
                Path liveMarkersPath = api.getWebApp().getWebRoot().resolve("maps").resolve(mapId).resolve("live").resolve("markers.json");
                if (Files.exists(liveMarkersPath.getParent())) {
                    String json = MarkerGson.INSTANCE.toJson(optMap.get().getMarkerSets(), MARKER_SET_MAP_TYPE);
                    Files.writeString(liveMarkersPath, json, StandardCharsets.UTF_8);
                }
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Error while broadcasting marker state for " + mapId + ": " + e.getMessage());
        }
    }

    private void flushBroadcasterCache(Plugin bmPlugin) {
        try {
            RoutingRequestHandler routing = bmPlugin.getWebRequestHandler();
            if (routing == null) return;
            for (Object handler : registeredHandlers(routing)) {
                if (handler instanceof MapRequestHandler mapHandler) {
                    Field broadcasterField = MapRequestHandler.class.getDeclaredField("markerDataBroadcaster");
                    broadcasterField.setAccessible(true);
                    Object broadcaster = broadcasterField.get(mapHandler);
                    if (broadcaster != null) {
                        Field lastUpdateField = broadcaster.getClass().getDeclaredField("lastUpdate");
                        lastUpdateField.setAccessible(true);
                        lastUpdateField.setLong(broadcaster, -1L);

                        Method updateMethod = broadcaster.getClass().getDeclaredMethod("update");
                        updateMethod.setAccessible(true);
                        updateMethod.invoke(broadcaster);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static List<Object> registeredHandlers(RoutingRequestHandler routing) {
        List<Object> handlers = new ArrayList<>();
        try {
            // BlueMap 5.31+: handlers live in mounts / routes maps.
            Field mountsField = RoutingRequestHandler.class.getDeclaredField("mounts");
            mountsField.setAccessible(true);
            if (mountsField.get(routing) instanceof Map<?, ?> mounts) {
                handlers.addAll(mounts.values());
            }
            return handlers;
        } catch (NoSuchFieldException ignored) {
        } catch (Throwable ignored) {
            return handlers;
        }
        try {
            // BlueMap 5.29–5.30: handlers live in getRoutes().
            for (RoutingRequestHandler.Route route : routing.getRoutes()) {
                handlers.add(route.getHandler());
            }
        } catch (Throwable ignored) {
        }
        return handlers;
    }

}
