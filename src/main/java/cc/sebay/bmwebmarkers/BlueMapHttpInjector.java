package cc.sebay.bmwebmarkers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.common.api.BlueMapAPIImpl;
import de.bluecolored.bluemap.common.plugin.Plugin;
import de.bluecolored.bluemap.common.web.RoutingRequestHandler;
import de.bluecolored.bluemap.common.web.http.HttpRequest;
import de.bluecolored.bluemap.common.web.http.HttpRequestHandler;
import de.bluecolored.bluemap.common.web.http.HttpResponse;
import de.bluecolored.bluemap.common.web.http.HttpStatusCode;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Injects the web editor assets (JS/CSS) into BlueMap's webroot and registers
 * the /api/bm-editor/* HTTP endpoints on BlueMap's integrated web server.
 */
public class BlueMapHttpInjector {

    private static final String SCRIPT_REL_PATH = "assets/bm-marker-editor.js";
    private static final String STYLE_REL_PATH = "assets/bm-marker-editor.css";
    private static final Pattern API_ROUTE_PATTERN = Pattern.compile("^api/bm-editor(?:/.*)?$");
    private static final Pattern ADMIN_ROUTE_PATTERN = Pattern.compile("^admin(?:/.*)?$");
    private static final Pattern USERS_ROUTE_PATTERN = Pattern.compile("^users(?:/.*)?$");
    private static final Pattern POI_ICON_PATTERN = Pattern.compile("^poi-icon/([0-9a-f]{6})\\.svg$");
    private static final Pattern STATION_ICON_PATTERN = Pattern.compile("^station-icon/([0-9a-f]{6}(?:-[0-9a-f]{6}){0,7}|none)\\.svg$");

    private final BlueMapWebMarkersPlugin plugin;
    private final MarkerStorageManager storageManager;
    private final EditorAccess access;

    public BlueMapHttpInjector(BlueMapWebMarkersPlugin plugin, MarkerStorageManager storageManager) {
        this.plugin = plugin;
        this.storageManager = storageManager;
        this.access = new EditorAccess(plugin);
    }

    public void attach(BlueMapAPI api) {
        try {
            Path webRoot = api.getWebApp().getWebRoot();
            Path assetsDir = webRoot.resolve("assets");
            Files.createDirectories(assetsDir);

            extractAsset("web/bm-marker-editor.js", webRoot.resolve(SCRIPT_REL_PATH));
            extractAsset("web/bm-marker-editor.css", webRoot.resolve(STYLE_REL_PATH));

            // Register via BlueMap WebApp API
            api.getWebApp().registerScript(assetUrl(SCRIPT_REL_PATH));
            api.getWebApp().registerStyle(assetUrl(STYLE_REL_PATH));

            // Make the same BlueMap viewer available at each editor entry point.
            patchSettingsJson(webRoot);
            patchIndexHtml(webRoot);
            writeEditorIndexHtml(webRoot, "admin");
            writeEditorIndexHtml(webRoot, "users");

            // Register HTTP routes on BlueMap's internal RoutingRequestHandler
            if (api instanceof BlueMapAPIImpl apiImpl) {
                Plugin bmPlugin = apiImpl.plugin();
                if (bmPlugin != null && bmPlugin.getWebRequestHandler() != null) {
                    registerRoutes(api, bmPlugin.getWebRequestHandler());
                    plugin.getLogger().info("Registered /admin, /users and /api/bm-editor/* on BlueMap webserver.");
                }
            }
        } catch (Throwable t) {
            plugin.getLogger().log(Level.SEVERE, "Failed to attach BlueMapWebMarkers HTTP injector: " + t.getMessage(), t);
        }
    }

    private void registerRoutes(BlueMapAPI api, RoutingRequestHandler routing) throws ReflectiveOperationException {
        try {
            // BlueMap 5.31+: RoutingRequestHandler replaced register()/getRoutes() with route()/mount().
            Method mount = RoutingRequestHandler.class.getMethod("mount", String.class, HttpRequestHandler.class);
            mount.invoke(routing, "/admin", (HttpRequestHandler) req -> handleEditorPageRequest(api, "admin"));
            mount.invoke(routing, "/users", (HttpRequestHandler) req -> handleEditorPageRequest(api, "users"));
            mount.invoke(routing, "/api/bm-editor", (HttpRequestHandler) req -> handleHttpRequest(api, req));
            return;
        } catch (NoSuchMethodException ignored) {
            // Fall back to BlueMap 5.29–5.30 RoutingRequestHandler API.
        }
        registerLegacyRoutes(api, routing);
    }

    private void registerLegacyRoutes(BlueMapAPI api, RoutingRequestHandler routing) {
        routing.getRoutes().removeIf(r -> {
            String p = r.getRoutePattern().pattern();
            return p.equals(API_ROUTE_PATTERN.pattern()) || p.equals(ADMIN_ROUTE_PATTERN.pattern())
                    || p.equals(USERS_ROUTE_PATTERN.pattern());
        });
        routing.register(ADMIN_ROUTE_PATTERN, "$0", req -> handleEditorPageRequest(api, "admin"));
        routing.register(USERS_ROUTE_PATTERN, "$0", req -> handleEditorPageRequest(api, "users"));
        routing.register(API_ROUTE_PATTERN, "$0", req -> handleHttpRequest(api, req));
    }

    private void extractAsset(String resourcePath, Path targetPath) throws IOException {
        try (InputStream in = plugin.getResource(resourcePath)) {
            if (in != null) {
                Files.copy(in, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private void patchSettingsJson(Path webRoot) {
        Path settingsPath = webRoot.resolve("settings.json");
        if (!Files.exists(settingsPath)) return;
        try {
            String raw = Files.readString(settingsPath, StandardCharsets.UTF_8);
            JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
            boolean scriptsChanged = updateAssetList(obj, "scripts", SCRIPT_REL_PATH);
            boolean stylesChanged = updateAssetList(obj, "styles", STYLE_REL_PATH);
            if (scriptsChanged || stylesChanged) {
                Files.writeString(settingsPath, obj.toString(), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Could not patch settings.json: " + e.getMessage());
        }
    }

    private void patchIndexHtml(Path webRoot) {
        Path indexPath = webRoot.resolve("index.html");
        if (!Files.exists(indexPath)) return;
        try {
            String original = Files.readString(indexPath, StandardCharsets.UTF_8);
            String html = versionAssetReference(versionAssetReference(original, SCRIPT_REL_PATH), STYLE_REL_PATH);
            StringBuilder injection = new StringBuilder();
            if (!html.contains(assetUrl(STYLE_REL_PATH))) {
                injection.append("\n      <link rel=\"stylesheet\" href=\"./").append(assetUrl(STYLE_REL_PATH)).append("\">");
            }
            if (!html.contains(assetUrl(SCRIPT_REL_PATH))) {
                injection.append("\n      <script type=\"module\" src=\"./").append(assetUrl(SCRIPT_REL_PATH)).append("\"></script>");
            }
            if (!injection.isEmpty()) html = html.replace("</head>", injection + "\n    </head>");
            if (!html.equals(original)) {
                Files.writeString(indexPath, html, StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Could not patch index.html: " + e.getMessage());
        }
    }

    void clearSessions() {
        access.clearSessions();
    }

    EditorAccess.Login issueInGameSession(UUID playerId, String username, boolean admin) throws IOException {
        return access.issueInGameSession(playerId, username, admin);
    }

    void pruneExpiredSessions() {
        access.pruneExpiredSessions();
    }

    private String buildEditorHtml(Path webRoot, String mode) throws IOException {
        Path indexPath = webRoot.resolve("index.html");
        String html = Files.readString(indexPath, StandardCharsets.UTF_8);
        return html.replaceFirst("<head>", "<head>\n      <base href=\"/\">\n"
                + "      <script>window.__BM_EDITOR_MODE = '" + mode + "';</script>");
    }

    private void writeEditorIndexHtml(Path webRoot, String mode) {
        try {
            Path directory = webRoot.resolve(mode);
            Files.createDirectories(directory);
            Files.writeString(directory.resolve("index.html"), buildEditorHtml(webRoot, mode), StandardCharsets.UTF_8);
        } catch (Exception e) {
            plugin.getLogger().warning("Could not write " + mode + "/index.html: " + e.getMessage());
        }
    }

    private HttpResponse handleEditorPageRequest(BlueMapAPI api, String mode) {
        try {
            String html = buildEditorHtml(api.getWebApp().getWebRoot(), mode);
            HttpResponse resp = new HttpResponse(HttpStatusCode.OK);
            applyStandardHeaders(resp);
            resp.setHeader("Content-Type", "text/html; charset=UTF-8");
            resp.setBody(html);
            return resp;
        } catch (Exception e) {
            HttpResponse resp = new HttpResponse(HttpStatusCode.INTERNAL_SERVER_ERROR);
            resp.setBody("Failed to load the BlueMap editor.");
            return resp;
        }
    }

    private String assetUrl(String path) {
        return path + "?v=" + plugin.getPluginMeta().getVersion();
    }

    private String versionAssetReference(String html, String path) {
        String pattern = "(?<=[\"'])(?:\\./)?" + Pattern.quote(path) + "(?:\\?[^\"']*)?(?=[\"'])";
        return html.replaceAll(pattern, Matcher.quoteReplacement("./" + assetUrl(path)));
    }

    private boolean updateAssetList(JsonObject settings, String key, String path) {
        JsonArray original = settings.has(key) && settings.get(key).isJsonArray()
                ? settings.getAsJsonArray(key) : new JsonArray();
        JsonArray updated = new JsonArray();
        Pattern sameAsset = Pattern.compile("^(?:\\./)?" + Pattern.quote(path) + "(?:\\?.*)?$");
        for (JsonElement element : original) {
            if (element.isJsonPrimitive() && sameAsset.matcher(element.getAsString()).matches()) continue;
            updated.add(element);
        }
        updated.add(assetUrl(path));
        if (updated.equals(original)) return false;
        settings.add(key, updated);
        return true;
    }

    private HttpResponse handleHttpRequest(BlueMapAPI api, HttpRequest req) {
        if (!plugin.isEnabled()) {
            return error(HttpStatusCode.SERVICE_UNAVAILABLE, "editor_unavailable", "The marker editor is unavailable.");
        }
        String method = req.getMethod();
        String path = req.getPath().replaceFirst("^/", "").replaceFirst("^api/bm-editor/", "");
        try {
            if ("GET".equals(method)) {
                if (path.equals("status")) return handleStatus(api);
                if (path.equals("public/train")) {
                    return success(storageManager.getPublicTrainData(api, requestMap(req)));
                }
                if (path.equals("session")) return success(identity(access.authenticate(req)));
                var pin = POI_ICON_PATTERN.matcher(path);
                if (pin.matches()) return handlePoiIcon(pin.group(1));
                var stIcon = STATION_ICON_PATTERN.matcher(path);
                if (stIcon.matches()) return handleStationIcon(stIcon.group(1));
                if (path.equals("claims")) {
                    EditorAccess.Identity actor = access.authenticate(req);
                    String mapId = requestMap(req);
                    JsonObject result = new JsonObject();
                    result.addProperty("mapId", mapId);
                    result.add("sets", storageManager.listMarkers(api, actor, mapId));
                    result.add("train", storageManager.getTrainData(api, actor, mapId));
                    return success(result);
                }
                if (path.equals("markers")) {
                    requireAdmin(access.authenticate(req));
                    return jsonResponse(HttpStatusCode.OK, storageManager.exportMarkers(api, requestMap(req)));
                }
            } else if ("POST".equals(method)) {
                switch (path) {
                    case "verify":
                        if (!access.verifyAdmin(req)) {
                            return error(HttpStatusCode.UNAUTHORIZED, "invalid_token", "Invalid admin token.");
                        }
                        return success(identity(access.authenticate(req)));
                    case "login":
                        EditorAccess.Login login = access.login(requiredString(readPayload(req), "username"));
                        JsonObject session = identity(login.identity());
                        session.addProperty("session", login.session());
                        return success(session);
                    case "logout":
                        access.logout(req);
                        return success(new JsonObject());
                    case "upsert":
                        return handleUpsertMarker(api, req);
                    case "delete":
                        return handleDeleteMarker(api, req);
                    case "train/line/upsert":
                        return handleUpsertTrainLine(api, req);
                    case "train/line/delete":
                        return handleDeleteTrainLine(api, req);
                    case "train/settings":
                        return handleSaveTrainSettings(api, req);
                    default:
                        break;
                }
            }
            return error(HttpStatusCode.NOT_FOUND, "unknown_endpoint", "Unknown editor endpoint or HTTP method.");
        } catch (EditorRequestException e) {
            return error(e.status, e.code, e.getMessage());
        } catch (IllegalArgumentException | IllegalStateException | JsonParseException e) {
            return error(HttpStatusCode.BAD_REQUEST, "invalid_request", e.getMessage());
        } catch (Exception e) {
            plugin.getLogger().warning("Editor API error on /" + path + ": " + e);
            return error(HttpStatusCode.INTERNAL_SERVER_ERROR, "internal_error", "Could not read or save marker data.");
        }
    }

    private HttpResponse handleStatus(BlueMapAPI api) {
        JsonObject res = new JsonObject();
        res.addProperty("version", plugin.getPluginMeta().getVersion());
        res.addProperty("defaultMap", defaultMap());

        JsonArray maps = new JsonArray();
        for (BlueMapMap map : api.getMaps()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", map.getId());
            entry.addProperty("name", map.getName());
            maps.add(entry);
        }
        res.add("maps", maps);

        JsonObject defaultSets = new JsonObject();
        for (String type : new String[]{"poi", "shape", "extrude", "line", "train"}) {
            boolean poi = "poi".equals(type);
            boolean train = "train".equals(type);
            JsonObject set = new JsonObject();
            String defaultId = train ? MarkerStorageManager.DEFAULT_TRAIN_SET_ID : poi ? "1" : "2";
            String defaultLabel = train ? MarkerStorageManager.DEFAULT_TRAIN_SET_LABEL : poi ? "SPAWN" : "Bases";
            set.addProperty("id", plugin.getConfig().getString("default-sets." + type + ".id", defaultId));
            set.addProperty("label", plugin.getConfig().getString("default-sets." + type + ".label", defaultLabel));
            defaultSets.add(type, set);
        }
        res.add("defaultSets", defaultSets);
        TrainNetworkRouter.TrainSettings trainDefaults = storageManager.defaultTrainSettings();
        JsonObject trainDefaultsJson = new JsonObject();
        trainDefaultsJson.addProperty("lineSpacing", trainDefaults.lineSpacing());
        trainDefaultsJson.addProperty("lineWidth", trainDefaults.lineWidth());
        trainDefaultsJson.addProperty("routeStyle", trainDefaults.routeStyle());
        res.add("trainDefaults", trainDefaultsJson);
        JsonArray protectedMarkers = new JsonArray();
        plugin.getConfig().getStringList("protected-markers").forEach(protectedMarkers::add);
        res.add("protectedMarkers", protectedMarkers);
        JsonArray icons = new JsonArray();
        discoverIcons(api.getWebApp().getWebRoot()).forEach(icons::add);
        res.add("icons", icons);

        JsonObject integration = new JsonObject();
        integration.addProperty("plugin", "bluemap-web-markers");
        integration.addProperty("apiVersion", 1);
        integration.addProperty("maxRegionArea", storageManager.getMaxRegionArea());
        boolean channelAuth = plugin.isClientChannelAuthEnabled();
        JsonArray authModes = new JsonArray();
        authModes.add("token");
        authModes.add("whitelist");
        if (channelAuth) authModes.add("channel-auth");
        integration.add("authModes", authModes);
        JsonArray capabilities = new JsonArray();
        capabilities.add("public-train");
        if (channelAuth) capabilities.add("channel-auth");
        capabilities.add("poi");
        capabilities.add("area");
        capabilities.add("train-station");
        integration.add("capabilities", capabilities);
        res.add("integration", integration);
        return success(res);
    }

    private List<String> discoverIcons(Path webRoot) {
        List<String> icons = new ArrayList<>();
        try (Stream<Path> rootFiles = Files.list(webRoot)) {
            rootFiles.filter(Files::isRegularFile).forEach(p -> {
                String name = p.getFileName().toString();
                if (name.endsWith(".png") || name.endsWith(".svg") || name.endsWith(".jpg") || name.endsWith(".webp")) {
                    icons.add(name);
                }
            });
        } catch (IOException ignored) {
        }
        if (!icons.contains("spawn.png")) icons.add(0, "spawn.png");
        if (!icons.contains("assets/poi.svg")) icons.add("assets/poi.svg");
        return icons;
    }

    private HttpResponse handleUpsertMarker(BlueMapAPI api, HttpRequest req) throws IOException {
        EditorAccess.Identity actor = access.authenticate(req);
        JsonObject payload = readPayload(req);
        String mapId = requiredString(payload, "mapId");
        String setId = requiredString(payload, "setId");
        String markerId = optionalString(payload, "markerId");
        String setLabel = optionalString(payload, "setLabel");
        if (!payload.has("marker") || !payload.get("marker").isJsonObject()) {
            throw new IllegalArgumentException("A marker object is required.");
        }
        JsonObject marker = payload.getAsJsonObject("marker");
        requiredString(marker, "type");

        JsonObject result;
        if (isLegacy(payload)) {
            requireAdmin(actor);
            result = storageManager.saveLegacyMarker(api, mapId, setId, requiredString(payload, "markerId"), setLabel, marker);
        } else {
            String requestId = optionalString(payload, "requestId");
            String kind = optionalString(payload, "kind");
            List<String> trainLines = optionalStringList(payload, "trainLines");
            result = storageManager.saveClaim(api, actor, mapId, setId, markerId, revision(payload),
                    requestId == null ? null : UUID.fromString(requestId), marker, optionalString(payload, "color"),
                    setLabel, kind, trainLines);
        }
        return success(result);
    }

    private HttpResponse handleDeleteMarker(BlueMapAPI api, HttpRequest req) throws IOException {
        EditorAccess.Identity actor = access.authenticate(req);
        JsonObject payload = readPayload(req);
        String mapId = requiredString(payload, "mapId");
        String markerId = requiredString(payload, "markerId");
        if (isLegacy(payload)) {
            requireAdmin(actor);
            storageManager.deleteLegacyMarker(api, mapId, requiredString(payload, "setId"), markerId);
        } else {
            storageManager.deleteClaim(api, actor, mapId, markerId, revision(payload));
        }
        return success(new JsonObject());
    }

    private HttpResponse handlePoiIcon(String color) {
        HttpResponse response = new HttpResponse(HttpStatusCode.OK);
        response.setHeader("Content-Type", "image/svg+xml; charset=UTF-8");
        response.setHeader("Cache-Control", "public, max-age=86400");
        response.setBody("""
                <svg xmlns="http://www.w3.org/2000/svg" width="24" height="28" viewBox="0 0 24 28">
                  <path fill="#%s" stroke="#fff" stroke-width="2"
                    d="M12 1C6 1 1 5 1 11c0 6 6 12 11 16 5-4 11-10 11-16C23 5 18 1 12 1Z"/>
                  <circle cx="12" cy="11" r="3" fill="#fff"/>
                </svg>
                """.formatted(color));
        return response;
    }

    private HttpResponse handleUpsertTrainLine(BlueMapAPI api, HttpRequest req) throws IOException {
        EditorAccess.Identity actor = access.authenticate(req);
        JsonObject payload = readPayload(req);
        String mapId = requiredString(payload, "mapId");
        String lineId = optionalString(payload, "lineId");
        String name = optionalString(payload, "name");
        String color = optionalString(payload, "color");
        Boolean loop = optionalBoolean(payload, "loop");
        List<String> stations = optionalStringList(payload, "stations");
        boolean autoOrder = Boolean.TRUE.equals(optionalBoolean(payload, "autoOrder"));
        return success(storageManager.saveTrainLine(api, actor, mapId, lineId, name, color, loop, stations, autoOrder));
    }

    private HttpResponse handleDeleteTrainLine(BlueMapAPI api, HttpRequest req) throws IOException {
        EditorAccess.Identity actor = access.authenticate(req);
        JsonObject payload = readPayload(req);
        String mapId = requiredString(payload, "mapId");
        String lineId = requiredString(payload, "lineId");
        return success(storageManager.deleteTrainLine(api, actor, mapId, lineId));
    }

    private HttpResponse handleSaveTrainSettings(BlueMapAPI api, HttpRequest req) throws IOException {
        EditorAccess.Identity actor = access.authenticate(req);
        JsonObject payload = readPayload(req);
        String mapId = requiredString(payload, "mapId");
        Double lineSpacing = optionalDouble(payload, "lineSpacing");
        Integer lineWidth = optionalInt(payload, "lineWidth");
        String routeStyle = optionalString(payload, "routeStyle");
        return success(storageManager.saveTrainSettings(api, actor, mapId, lineSpacing, lineWidth, routeStyle));
    }

    private HttpResponse handleStationIcon(String spec) {
        HttpResponse response = new HttpResponse(HttpStatusCode.OK);
        response.setHeader("Content-Type", "image/svg+xml; charset=UTF-8");
        response.setHeader("Cache-Control", "public, max-age=86400");
        if ("none".equals(spec)) {
            response.setBody("""
                    <svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24">
                      <circle cx="12" cy="12" r="10.5" fill="#18181b" stroke="#ffffff" stroke-width="2"/>
                      <text x="12" y="16.5" text-anchor="middle" fill="#ffffff" font-family="system-ui,sans-serif" font-size="13" font-weight="800">U</text>
                    </svg>
                    """);
            return response;
        }
        String[] colors = spec.split("-");
        if (colors.length == 1) {
            response.setBody("""
                    <svg xmlns="http://www.w3.org/2000/svg" width="22" height="22" viewBox="0 0 22 22">
                      <circle cx="11" cy="11" r="10" fill="#111827"/>
                      <circle cx="11" cy="11" r="8.5" fill="#%s"/>
                      <circle cx="11" cy="11" r="4.5" fill="#ffffff"/>
                    </svg>
                    """.formatted(colors[0]));
            return response;
        }
        int count = colors.length;
        int width = 16 + count * 10;
        StringBuilder dots = new StringBuilder();
        for (int i = 0; i < count; i++) {
            int cx = 13 + i * 10;
            dots.append("  <circle cx=\"").append(cx).append("\" cy=\"11\" r=\"4.2\" fill=\"#").append(colors[i]).append("\"/>\n");
        }
        response.setBody("""
                <svg xmlns="http://www.w3.org/2000/svg" width="%d" height="22" viewBox="0 0 %d 22">
                  <rect x="1.5" y="1.5" width="%d" height="19" rx="9.5" fill="#ffffff" stroke="#111827" stroke-width="2.5"/>
                %s</svg>
                """.formatted(width, width, width - 3, dots));
        return response;
    }

    private static void requireAdmin(EditorAccess.Identity actor) {
        if (!actor.admin()) {
            throw new EditorRequestException(HttpStatusCode.FORBIDDEN, "admin_required", "Admin access is required.");
        }
    }

    private static JsonObject identity(EditorAccess.Identity actor) {
        JsonObject info = new JsonObject();
        info.addProperty("role", actor.admin() ? "admin" : "guest");
        info.addProperty("username", actor.username());
        info.addProperty("defaultColor", actor.defaultColor());
        return info;
    }

    private static JsonObject readPayload(HttpRequest req) {
        byte[] body = readRequestBody(req);
        // On BlueMap 5.29 the HTTP header reader can buffer the body before it is read.
        // The studio sends its JSON in a header with an empty POST body on that server.
        if (body == null || body.length == 0) {
            String encoded = EditorAccess.header(req, "X-BM-Payload");
            if (encoded != null) body = Base64.getDecoder().decode(encoded);
        }
        if (body == null || body.length == 0) throw new IllegalArgumentException("A JSON request body is required.");
        JsonElement json = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
        if (!json.isJsonObject()) throw new IllegalArgumentException("Expected a JSON object.");
        return json.getAsJsonObject();
    }

    private static byte[] readRequestBody(HttpRequest req) {
        try {
            // BlueMap 5.29 returns byte[], BlueMap 5.31+ returns InputStream.
            Object body = HttpRequest.class.getMethod("getBody").invoke(req);
            if (body instanceof byte[] bytes) return bytes;
            if (body instanceof InputStream in) return in.readAllBytes();
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean isLegacy(JsonObject payload) {
        JsonElement legacy = payload.get("legacy");
        return legacy != null && legacy.isJsonPrimitive() && legacy.getAsJsonPrimitive().isBoolean() && legacy.getAsBoolean();
    }

    private static Long revision(JsonObject payload) {
        JsonElement revision = payload.get("revision");
        if (revision == null || revision.isJsonNull()) return null;
        if (!revision.isJsonPrimitive() || !revision.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("The revision must be an integer.");
        }
        return Long.parseLong(revision.getAsString());
    }

    private static String optionalString(JsonObject payload, String key) {
        JsonElement value = payload.get(key);
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected a string for " + key + ".");
        }
        String text = value.getAsString().trim();
        if (text.isEmpty()) throw new IllegalArgumentException("Empty " + key + ".");
        return text;
    }

    private static String requiredString(JsonObject payload, String key) {
        String value = optionalString(payload, key);
        if (value == null) throw new IllegalArgumentException("Missing " + key + ".");
        return value;
    }

    private static Boolean optionalBoolean(JsonObject payload, String key) {
        JsonElement value = payload.get(key);
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("Expected a boolean for " + key + ".");
        }
        return value.getAsBoolean();
    }

    private static Double optionalDouble(JsonObject payload, String key) {
        JsonElement value = payload.get(key);
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected a number for " + key + ".");
        }
        double d = value.getAsDouble();
        if (!Double.isFinite(d)) throw new IllegalArgumentException("Expected a finite number for " + key + ".");
        return d;
    }

    private static Integer optionalInt(JsonObject payload, String key) {
        Double d = optionalDouble(payload, key);
        return d == null ? null : (int) Math.round(d);
    }

    private static List<String> optionalStringList(JsonObject payload, String key) {
        JsonElement value = payload.get(key);
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonArray()) {
            throw new IllegalArgumentException("Expected an array for " + key + ".");
        }
        List<String> list = new ArrayList<>();
        for (JsonElement elem : value.getAsJsonArray()) {
            if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Expected string entries for " + key + ".");
            }
            String s = elem.getAsString().trim();
            if (!s.isEmpty()) list.add(s);
        }
        return list;
    }

    private String defaultMap() {
        return plugin.getConfig().getString("default-map", "world");
    }

    private String requestMap(HttpRequest req) {
        String map = queryParam(req, "map");
        return map == null || map.isBlank() ? defaultMap() : map;
    }

    private static String queryParam(HttpRequest req, String key) {
        String raw = req.getRawQueryString();
        if (raw == null || raw.isBlank()) return null;
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq >= 0 ? pair.substring(0, eq) : pair, StandardCharsets.UTF_8);
            if (key.equals(k)) {
                return eq >= 0 ? URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8) : "";
            }
        }
        return null;
    }

    private HttpResponse success(JsonObject json) {
        json.addProperty("ok", true);
        return jsonResponse(HttpStatusCode.OK, json);
    }

    private HttpResponse error(HttpStatusCode status, String code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("ok", false);
        error.addProperty("code", code);
        error.addProperty("error", message);
        return jsonResponse(status, error);
    }

    private HttpResponse jsonResponse(HttpStatusCode status, JsonObject json) {
        HttpResponse resp = new HttpResponse(status);
        applyStandardHeaders(resp);
        resp.setHeader("Content-Type", "application/json; charset=UTF-8");
        resp.setBody(json.toString());
        return resp;
    }

    private void applyStandardHeaders(HttpResponse resp) {
        resp.setHeader("Cache-Control", "no-store, no-cache, must-revalidate");
        resp.setHeader("Cloudflare-CDN-Cache-Control", "no-store");
        resp.setHeader("CDN-Cache-Control", "no-store");
        resp.setHeader("Surrogate-Control", "no-store");
        resp.setHeader("Referrer-Policy", "no-referrer");
    }
}
