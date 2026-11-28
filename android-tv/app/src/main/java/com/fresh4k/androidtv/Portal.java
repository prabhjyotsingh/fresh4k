package com.fresh4k.androidtv;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of tv/app/service/services.js (the LG TV's Node service), which is itself a port of
 * server.py's Stalker client. Same paths, same params, same JSON shapes for the page.
 *
 * Every method here is blocking and runs on a background thread (see MainActivity).
 */
final class Portal {

    static final class PortalError extends Exception {
        PortalError(String message) { super(message); }
    }

    private static final String AUTH = "AUTH";
    private static final long VOD_TTL_MS = 24L * 3600 * 1000;
    private static final int CACHE_MAX = 300, SUB_CACHE_MAX = 40, VOD_LIST_PAGES_CACHED = 5;
    private static final Pattern ADULT_TITLE = Pattern.compile("adult|18\\+|xxx|porn", Pattern.CASE_INSENSITIVE);
    private static final Pattern PREDVD = Pattern.compile("PRE\\s*DVD", Pattern.CASE_INSENSITIVE);

    private final JSONObject cfg;
    private final String base, endpoint;
    private volatile String token;
    private boolean adultUnlocked;

    // Caches, as in services.js. Everything is emptied every 24h or by the red button.
    private final LinkedHashMap<String, Object[]> vodCache = new LinkedHashMap<>();   // key -> {Long expires, Object data}
    private long cacheStarted = System.currentTimeMillis();
    private Map<String, Boolean> lockedCache, adultCache;
    final Subtitles subtitles;
    final WikiInfo wiki;

    Portal(JSONObject cfg) {
        this.cfg = cfg;
        String portal = cfg.optString("portal", "http://fresh4k.cc");
        this.base = portal.replaceAll("/+$", "");
        this.endpoint = base + cfg.optString("api_path", "/stalker_portal/server/load.php");
        this.subtitles = new Subtitles(cfg.optString("user_agent", ""));
        this.wiki = new WikiInfo();
    }

    // ------------------------------------------------------------- transport
    /** One request to the portal. Mirrors server.py Stalker._request(). */
    private Object request(Map<String, String> params) throws PortalError {
        Map<String, String> p = new java.util.LinkedHashMap<>(params);
        p.put("JsHttpRequest", "1-xml");
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", cfg.optString("user_agent", ""));
        headers.put("X-User-Agent", "Model: " + cfg.optString("model", "") + "; Link: " + cfg.optString("link", ""));
        headers.put("Referer", base + "/stalker_portal/c/");
        headers.put("Accept", "*/*");
        headers.put("Cookie", "mac=" + enc(cfg.optString("mac", "")) + "; stb_lang=en; timezone="
            + enc(cfg.optString("timezone", "")));
        if (token != null) headers.put("Authorization", "Bearer " + token);
        Http.Reply reply;
        try {
            reply = Http.get(endpoint + "?" + Http.query(p), headers, 20000);
        } catch (IOException e) {
            throw new PortalError(String.valueOf(e.getMessage()));
        }
        if (reply.code != 200) throw new PortalError("portal HTTP " + reply.code);
        if (reply.body.contains("Authorization failed")) throw new PortalError(AUTH);
        Object data;
        try {
            data = new JSONTokener(reply.body).nextValue();
        } catch (org.json.JSONException e) {
            throw new PortalError("portal returned non-JSON");
        }
        if (data instanceof JSONObject && ((JSONObject) data).has("js")) return ((JSONObject) data).opt("js");
        return data;
    }

    private static String enc(String s) {
        try { return java.net.URLEncoder.encode(s, "UTF-8"); } catch (java.io.UnsupportedEncodingException e) { return s; }
    }

    /** Handshake + get_profile, like server.py Stalker.login(). */
    private synchronized void login() throws PortalError {
        token = null;
        Object hs = request(map("type", "stb", "action", "handshake", "token", "", "prehash", "false"));
        String t = hs instanceof JSONObject ? ((JSONObject) hs).optString("token", "") : "";
        if (t.isEmpty()) throw new PortalError("handshake returned no token");
        token = t;
        Map<String, String> p = map("type", "stb", "action", "get_profile", "stb_type", cfg.optString("model", ""),
            "device_id", cfg.optString("device_id", ""), "device_id2", cfg.optString("device_id2", ""));
        for (String k : new String[] { "sn", "hw_version", "hw_version_2", "signature" }) {
            if (!cfg.optString(k, "").isEmpty()) p.put(k, cfg.optString(k, ""));
        }
        Object profile = request(p);
        JSONObject po = profile instanceof JSONObject ? (JSONObject) profile : new JSONObject();
        Object st = po.opt("status");
        String status = st == null ? "0" : String.valueOf(st);
        if (!"0".equals(status)) {
            throw new PortalError("login refused, status " + status + ": " + po.optString("msg", ""));
        }
    }

    /** Logged-in call: log in on first use, and once more if the token expired. */
    private Object call(Map<String, String> params) throws PortalError {
        if (token == null) login();
        try {
            return request(params);
        } catch (PortalError e) {
            if (!AUTH.equals(e.getMessage())) throw e;
            login();
            return request(params);
        }
    }

    // --------------------------------------------------------------- helpers
    static Map<String, String> map(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    /** server.py clean_cmd(): drop the "ffmpeg " style prefix. */
    static String cleanCmd(String cmd) {
        return String.valueOf(cmd == null ? "" : cmd).trim().replaceFirst("^(ffmpeg|ffrt\\d?|auto)\\s+", "");
    }

    String absUrl(String uri) {
        if (!Json.truthy(uri)) return "";
        if (uri.startsWith("http")) return uri;
        return base + (uri.startsWith("/") ? "" : "/") + uri;
    }

    /** server.py _vod_item(): the shape app.js expects. */
    JSONObject vodItem(JSONObject x) {
        String name = Json.str(x, "name");
        if (name.isEmpty()) name = Json.str(x, "o_name");
        JSONObject o = Json.obj();
        Json.put(o, "id", Json.raw(x, "id"));
        Json.put(o, "category_id", Json.str(x, "category_id"));
        Json.put(o, "warn", PREDVD.matcher(name).find() ? "PREDVD" : "");
        Json.put(o, "name", name);
        Json.put(o, "year", Json.str(x, "year"));
        String rating = Json.str(x, "rating_imdb");
        if (rating.isEmpty()) rating = Json.str(x, "rating_kinopoisk");
        Json.put(o, "rating", rating);
        Json.put(o, "genres", Json.str(x, "genres_str"));
        Json.put(o, "director", Json.str(x, "director"));
        Json.put(o, "actors", Json.str(x, "actors"));
        Json.put(o, "time", Json.str(x, "time"));
        Json.put(o, "description", Json.str(x, "description"));
        Json.put(o, "poster", absUrl(Json.str(x, "screenshot_uri")));
        Json.put(o, "cmd", Json.str(x, "cmd"));
        Object isSeries = x.opt("is_series");
        Json.put(o, "is_series", (isSeries == null ? "0" : String.valueOf(isSeries)).equals("1"));
        Json.put(o, "is_season", Json.truthy(x.opt("is_season")));
        Json.put(o, "is_episode", Json.truthy(x.opt("is_episode")));
        Json.put(o, "is_file", Json.truthy(x.opt("is_file")));
        Json.put(o, "series_number", Json.str(x, "series_number"));
        JSONArray series = x.optJSONArray("series");
        Json.put(o, "series", series != null ? series : Json.arr());
        return o;
    }

    /** server.py _page(): one page of results, with a mapper per item. */
    JSONObject pageOf(Object js, boolean rawMap, String kind) {
        JSONObject j = js instanceof JSONObject ? (JSONObject) js : new JSONObject();
        JSONArray data = j.optJSONArray("data");
        JSONArray items = Json.arr();
        if (data != null) {
            for (int i = 0; i < data.length(); i++) {
                JSONObject x = data.optJSONObject(i);
                if (x == null) continue;
                items.put(kind == null ? vodItem(x) : mapLiveChannel(x));
            }
        }
        JSONObject out = Json.obj();
        Json.put(out, "total", Json.intOr(j.opt("total_items"), 0));
        Json.put(out, "per_page", Json.intOr(j.opt("max_page_items"), 14));
        Json.put(out, "items", items);
        return out;
    }

    private JSONObject mapLiveChannel(JSONObject x) {
        JSONObject o = Json.obj();
        Json.put(o, "id", Json.raw(x, "id"));
        Json.put(o, "number", Json.str(x, "number"));
        Json.put(o, "name", Json.str(x, "name"));
        Json.put(o, "logo", absUrl(Json.str(x, "logo")));
        Json.put(o, "cmd", Json.str(x, "cmd"));
        return o;
    }

    // ---------------------------------------------------------------- caches
    private void expireIfDue() {
        if (System.currentTimeMillis() - cacheStarted >= VOD_TTL_MS) resetVodCache();
    }

    private synchronized Object cacheGet(String key) {
        Object[] hit = vodCache.get(key);
        if (hit != null && (Long) hit[0] > System.currentTimeMillis()) return hit[1];
        return null;
    }

    private synchronized void cachePut(String key, Object data) {
        if (vodCache.size() >= CACHE_MAX) {                  // full: drop what has expired first
            long now = System.currentTimeMillis();
            java.util.Iterator<Object[]> it = vodCache.values().iterator();
            while (it.hasNext()) if ((Long) it.next()[0] <= now) it.remove();
        }
        vodCache.remove(key);
        vodCache.put(key, new Object[] { System.currentTimeMillis() + VOD_TTL_MS, data });
        while (vodCache.size() > CACHE_MAX) {
            String first = vodCache.keySet().iterator().next();
            vodCache.remove(first);
        }
    }

    private static String vodKey(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : new TreeMap<>(params).entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private Object callVod(Map<String, String> params) throws PortalError {
        expireIfDue();
        String key = vodKey(params);
        Object hit = cacheGet(key);
        if (hit != null) return hit;
        Object js = call(params);
        cachePut(key, js);
        return js;
    }

    /** Empties every cache: catalog, lock and adult lists, and subtitles. */
    synchronized void resetVodCache() {
        vodCache.clear();
        subtitles.clear();
        lockedCache = null;
        adultCache = null;
        cacheStarted = System.currentTimeMillis();
    }

    JSONObject clearCache() {
        resetVodCache();
        return Json.put(Json.obj(), "ok", true);
    }

    // --------------------------------------------------------------- adult
    private synchronized boolean lockActive() {
        Object v = cfg.opt("adult_lock");
        boolean enabled = !Boolean.FALSE.equals(v);
        return enabled && !adultUnlocked;
    }

    /** Menu row to unlock or lock adult content; null unless adult_pin is set. */
    private JSONObject adultRow() {
        if (!Json.truthy(cfg.opt("adult_pin"))) return null;
        synchronized (this) {
            if (adultUnlocked) return Json.put(Json.put(Json.put(Json.obj(), "id", "adult-lock"), "title", "Lock adult content"), "adult", "lock");
        }
        return Json.put(Json.put(Json.put(Json.obj(), "id", "adult-unlock"), "title", "Adult content (PIN)"), "adult", "unlock");
    }

    private Map<String, Boolean> lockedFrom(JSONArray categories) {
        Map<String, Boolean> set = new HashMap<>();
        JSONArray extra = cfg.optJSONArray("locked_categories");
        if (extra != null) for (int i = 0; i < extra.length(); i++) set.put(String.valueOf(extra.opt(i)), true);
        if (categories != null) {
            for (int i = 0; i < categories.length(); i++) {
                JSONObject c = categories.optJSONObject(i);
                if (c == null) continue;
                if (ADULT_TITLE.matcher(Json.str(c, "title")).find()) set.put(Json.raw(c, "id"), true);
            }
        }
        return set;
    }

    private Map<String, Boolean> lockedSet() throws PortalError {
        if (!lockActive()) return new HashMap<>();
        synchronized (this) { if (lockedCache != null) return lockedCache; }
        Object js = callVod(map("type", "vod", "action", "get_categories"));
        Map<String, Boolean> set = lockedFrom(js instanceof JSONArray ? (JSONArray) js : null);
        synchronized (this) { lockedCache = set; }
        return set;
    }

    private Map<String, Boolean> adultIds() throws PortalError {
        if (Boolean.FALSE.equals(cfg.opt("adult_lock"))) return new HashMap<>();
        synchronized (this) { if (adultCache != null) return adultCache; }
        Object js = callVod(map("type", "vod", "action", "get_categories"));
        Map<String, Boolean> set = lockedFrom(js instanceof JSONArray ? (JSONArray) js : null);
        synchronized (this) { adultCache = set; }
        return set;
    }

    private synchronized void setAdult(boolean unlocked) {
        adultUnlocked = unlocked;
        lockedCache = null;
    }

    // ------------------------------------------------------------------ VOD
    private JSONArray vodCategoryList() throws PortalError {
        Object js = callVod(map("type", "vod", "action", "get_categories"));
        JSONArray cats = js instanceof JSONArray ? (JSONArray) js : new JSONArray();
        Map<String, Boolean> locked = lockActive() ? lockedFrom(cats) : new HashMap<>();
        synchronized (this) { lockedCache = locked; }
        Map<String, JSONObject> byId = new HashMap<>();
        JSONArray list = Json.arr();
        for (int i = 0; i < cats.length(); i++) {
            JSONObject c = cats.optJSONObject(i);
            if (c == null) continue;
            String id = Json.raw(c, "id");
            if ("*".equals(id) || Boolean.TRUE.equals(locked.get(id))) continue;
            JSONObject item = Json.put(Json.put(Json.obj(), "id", id), "title", c.optString("title", ""));
            list.put(item);
            byId.put(id, item);
        }
        // server.py vod_categories(): group under section headers, in config order.
        JSONArray groups = cfg.optJSONArray("vod_groups");
        if (groups != null && groups.length() > 0) {
            JSONArray out = Json.arr();
            for (int g = 0; g < groups.length(); g++) {
                JSONObject grp = groups.optJSONObject(g);
                if (grp == null) continue;
                JSONArray ids = grp.optJSONArray("ids");
                JSONArray members = Json.arr();
                if (ids != null) for (int i = 0; i < ids.length(); i++) {
                    JSONObject m = byId.get(String.valueOf(ids.opt(i)));
                    if (m != null) members.put(m);
                }
                if (members.length() == 0) continue;
                out.put(Json.put(Json.obj(), "header", grp.optString("title", "")));
                for (int i = 0; i < members.length(); i++) out.put(members.opt(i));
            }
            return out;
        }
        JSONArray wanted = cfg.optJSONArray("vod_categories");
        if (wanted != null && wanted.length() > 0) {
            JSONArray out = Json.arr();
            for (int i = 0; i < wanted.length(); i++) {
                JSONObject m = byId.get(String.valueOf(wanted.opt(i)));
                if (m != null) out.put(m);
            }
            return out;
        }
        return list;
    }

    JSONArray vodCategories() throws PortalError {
        JSONArray list = vodCategoryList();
        JSONObject row = adultRow();
        if (row != null) list.put(row);
        return list;
    }

    JSONObject vodList(String category, int page, String search) throws PortalError {
        Map<String, String> p = map("type", "vod", "action", "get_ordered_list",
            "category", category == null || category.isEmpty() ? "*" : category, "genre", "*",
            "p", String.valueOf(page <= 0 ? 1 : page), "sortby", "added", "fav", "0");
        if (search != null && !search.isEmpty()) p.put("search", search);
        // Only the first pages are cached; deeper pages always go to the portal.
        Object js = page > VOD_LIST_PAGES_CACHED ? call(p) : callVod(p);
        JSONObject res = pageOf(js, false, null);
        Map<String, Boolean> locked = lockedSet();
        Map<String, Boolean> adult = adultIds();
        JSONArray kept = Json.arr();
        JSONArray items = res.getJSONArray("items");
        for (int i = 0; i < items.length(); i++) {
            JSONObject x = items.getJSONObject(i);
            String cat = x.optString("category_id", "");
            if (Boolean.TRUE.equals(locked.get(cat))) continue;
            Json.put(x, "adult", Boolean.TRUE.equals(adult.get(cat)));
            kept.put(x);
        }
        Json.put(res, "items", kept);
        return res;
    }

    /** server.py vod_children(): seasons, episodes or files. Returns every page. */
    JSONObject vodChildren(String movieId, String seasonId, String episodeId) throws PortalError {
        JSONArray items = Json.arr();
        int page = 1, total = 1;
        while (true) {
            if (items.length() >= total || page > 20) return childrenResult(items);
            Map<String, String> p = map("type", "vod", "action", "get_ordered_list", "category", "*",
                "movie_id", movieId, "season_id", seasonId == null || seasonId.isEmpty() ? "0" : seasonId,
                "episode_id", episodeId == null || episodeId.isEmpty() ? "0" : episodeId,
                "fav", "0", "sortby", "added", "hd", "0", "not_ended", "0", "p", String.valueOf(page));
            JSONObject res = pageOf(callVod(p), false, null);
            JSONArray got = res.getJSONArray("items");
            if (got.length() == 0) return childrenResult(items);
            for (int i = 0; i < got.length(); i++) items.put(got.opt(i));
            total = res.getInt("total");
            page++;
        }
    }

    private static JSONObject childrenResult(JSONArray items) {
        JSONObject o = Json.obj();
        Json.put(o, "total", items.length());
        Json.put(o, "per_page", items.length());
        Json.put(o, "items", items);
        return o;
    }

    /** server.py vod_play(): title -> playable file -> stream link. */
    JSONObject vodPlay(String movieId, String seasonId, String episodeId, String series) throws PortalError {
        JSONArray items = vodChildren(movieId, seasonId, episodeId).getJSONArray("items");
        String fileId = null;
        for (int i = 0; i < items.length() && fileId == null; i++) {
            JSONObject f = items.getJSONObject(i);
            if (Json.truthy(f.opt("is_file"))) fileId = f.getString("id");
        }
        if (fileId == null) throw new PortalError("no playable file for this title");
        Object link = call(map("type", "vod", "action", "create_link", "cmd", "/media/file_" + fileId + ".mpg",
            "series", series == null ? "" : series, "forced_storage", "", "disable_ad", "0", "download", "0",
            "force_ch_link_check", "0"));
        String raw = link instanceof JSONObject ? Json.str((JSONObject) link, "cmd") : "";
        String url = cleanCmd(raw);
        if (url.isEmpty()) throw new PortalError("portal returned no stream URL");
        return Json.put(Json.put(Json.obj(), "url", url), "cmd", raw);
    }

    JSONObject adultUnlock(String pin) throws PortalError {
        String want = Json.str(cfg, "adult_pin");
        if (want.isEmpty()) throw new PortalError("no adult PIN set in config.json");
        if (!String.valueOf(pin).equals(want)) throw new PortalError("wrong PIN");
        setAdult(true);
        return Json.put(Json.obj(), "ok", true);
    }

    JSONObject adultLock() {
        setAdult(false);
        return Json.put(Json.obj(), "ok", true);
    }

    JSONObject vodRelease(String url) {
        try {
            call(map("type", "vod", "action", "del_link", "item", url == null ? "" : url));
        } catch (PortalError e) {
            // The stream slot is freed on the portal when it can be; the app goes on either way.
        }
        return Json.put(Json.obj(), "ok", true);
    }

    // ------------------------------------------------------------- Live TV
    JSONArray liveGenres(String group) throws PortalError {
        Object js = call(map("type", "itv", "action", "get_genres"));
        JSONArray genres = js instanceof JSONArray ? (JSONArray) js : new JSONArray();
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < genres.length(); i++) {
            JSONObject g = genres.optJSONObject(i);
            if (g == null) continue;
            String title = Json.str(g, "title");
            if (lockActive() && ADULT_TITLE.matcher(title).find()) continue;
            list.add(Json.put(Json.put(Json.obj(), "id", Json.raw(g, "id")), "title", g.optString("title", "")));
        }
        GroupedLive grouped = groupLive(list);
        if (group == null || group.isEmpty()) {
            JSONArray top = grouped.top;
            JSONObject row = adultRow();
            if (row != null) top.put(row);
            return top;
        }
        JSONArray out = Json.arr();
        out.put(Json.put(Json.put(Json.put(Json.obj(), "id", "back"), "title", "< All groups"), "back", true));
        JSONArray subs = grouped.subs.get(group);
        if (subs != null) for (int i = 0; i < subs.length(); i++) out.put(subs.opt(i));
        return out;
    }

    private static final class GroupedLive {
        final JSONArray top;
        final Map<String, JSONArray> subs;
        GroupedLive(JSONArray top, Map<String, JSONArray> subs) { this.top = top; this.subs = subs; }
    }

    /**
     * Same rule as server.py group_live(): All, then one row per group (from the first '|'
     * part). A group with one genre goes under OTHER.
     */
    private GroupedLive groupLive(List<JSONObject> genres) {
        JSONArray top = Json.arr();
        Map<String, List<Object[]>> groups = new LinkedHashMap<>();
        List<JSONObject> others = new ArrayList<>();
        Map<String, JSONArray> subs = new HashMap<>();
        for (JSONObject g : genres) {
            if ("*".equals(g.optString("id"))) { top.put(g); continue; }
            String[] parts = g.optString("title", "").split("\\|", -1);
            String key = parts[0].trim().toUpperCase();
            if (key.isEmpty()) key = "OTHER";
            List<Object[]> bucket = groups.get(key);
            if (bucket == null) { bucket = new ArrayList<>(); groups.put(key, bucket); }
            bucket.add(new Object[] { g, parts });
        }
        List<String> sortedKeys = new ArrayList<>(groups.keySet());
        Collections.sort(sortedKeys);
        for (String key : sortedKeys) {
            List<Object[]> items = groups.get(key);
            if (items.size() >= 2) {
                JSONArray arr = Json.arr();
                for (Object[] it : items) {
                    JSONObject g = (JSONObject) it[0];
                    String[] parts = (String[]) it[1];
                    StringBuilder rest = new StringBuilder();
                    for (int i = 1; i < parts.length; i++) {
                        if (i > 1) rest.append(" | ");
                        rest.append(parts[i].trim());
                    }
                    String title = rest.toString().trim();
                    arr.put(Json.put(Json.put(Json.obj(), "id", g.optString("id")), "title", title.isEmpty() ? key : title));
                }
                subs.put(key, arr);
            } else {
                for (Object[] it : items) others.add((JSONObject) it[0]);
            }
        }
        if (!others.isEmpty()) {
            JSONArray arr = subs.containsKey("OTHER") ? subs.get("OTHER") : Json.arr();
            for (JSONObject g : others) arr.put(g);
            subs.put("OTHER", arr);
        }
        for (JSONArray arr : subs.values()) sortByTitle(arr);
        List<String> keys = new ArrayList<>(sortedKeys);
        keys.add("OTHER");
        for (String key : keys) {
            JSONArray arr = subs.get(key);
            if (arr == null) continue;
            boolean present = false;
            for (int i = 0; i < top.length(); i++) {
                if (key.equals(top.optJSONObject(i) == null ? null : top.optJSONObject(i).optString("group", null))) present = true;
            }
            if (!present) {
                JSONObject row = Json.obj();
                Json.put(row, "id", "grp:" + key);
                Json.put(row, "title", key + " (" + arr.length() + ")  >");
                Json.put(row, "group", key);
                top.put(row);
            }
        }
        return new GroupedLive(top, subs);
    }

    private static void sortByTitle(JSONArray arr) {
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) list.add(arr.optJSONObject(i));
        Collections.sort(list, (a, b) -> a.optString("title", "").toUpperCase()
            .compareTo(b.optString("title", "").toUpperCase()));
        while (arr.length() > 0) arr.remove(arr.length() - 1);
        for (JSONObject o : list) arr.put(o);
    }

    JSONObject liveChannels(String genre, int page) throws PortalError {
        Object js = call(map("type", "itv", "action", "get_ordered_list", "genre", genre == null || genre.isEmpty() ? "*" : genre,
            "p", String.valueOf(page <= 0 ? 1 : page), "sortby", "number", "fav", "0"));
        return pageOf(js, false, "live");
    }

    /** server.py live_link(): channel -> stream URL. */
    JSONObject liveLink(String cmd) throws PortalError {
        Object js = call(map("type", "itv", "action", "create_link", "cmd", cmd == null ? "" : cmd,
            "forced_storage", "undefined", "disable_ad", "0"));
        String raw = js instanceof JSONObject ? Json.str((JSONObject) js, "cmd") : "";
        String url = cleanCmd(raw);
        if (url.isEmpty()) throw new PortalError("channel has no stream URL");
        return Json.put(Json.put(Json.obj(), "url", url), "cmd", raw);
    }

    // ----------------------------------------------------------- dispatcher
    /** Routes the page's /api/... paths. Returns a JSON value or throws PortalError. */
    Object route(String path, JSONObject q) throws PortalError {
        if (q == null) q = new JSONObject();
        switch (path == null ? "" : path) {
            case "/api/vod/categories": return vodCategories();
            case "/api/vod/list":
                return vodList(str(q, "category", "*"), Json.intOr(q.opt("page"), 1), str(q, "search", ""));
            case "/api/vod/children":
                return vodChildren(str(q, "movie_id", ""), str(q, "season_id", "0"), str(q, "episode_id", "0"));
            case "/api/vod/play":
                return vodPlay(str(q, "movie_id", ""), str(q, "season_id", "0"), str(q, "episode_id", "0"), str(q, "series", ""));
            case "/api/vod/subs": return subtitles.subs(str(q, "url", ""));
            case "/api/vod/subtitle":
                return subtitles.subtitle(str(q, "url", ""), str(q, "track", ""), parseShift(q.opt("shift")));
            case "/api/adult/unlock": return adultUnlock(str(q, "pin", ""));
            case "/api/adult/lock": return adultLock();
            case "/api/cache/clear": return clearCache();
            case "/api/vod/info":
                return vodInfo(str(q, "name", ""), str(q, "year", ""));
            case "/api/vod/release": return vodRelease(str(q, "url", ""));
            case "/api/live/genres":
                return liveGenres(q.has("group") ? str(q, "group", "") : null);
            case "/api/live/channels":
                return liveChannels(str(q, "genre", "*"), Json.intOr(q.opt("page"), 1));
            case "/api/live/link": return liveLink(str(q, "cmd", ""));
            default: throw new PortalError("unknown path: " + path);
        }
    }

    private static String str(JSONObject q, String k, String fallback) {
        Object v = q.opt(k);
        return Json.truthy(v) ? String.valueOf(v) : fallback;
    }

    private static double parseShift(Object v) {
        try { return v == null ? 0 : Double.parseDouble(String.valueOf(v)); } catch (NumberFormatException e) { return 0; }
    }

    /** server.py vod_info(): wiki details for the fields the portal left empty. Never fails. */
    JSONObject vodInfo(String name, String year) {
        expireIfDue();
        String key = "info|" + WikiInfo.cleanTitle(name) + "|" + (year == null ? "" : year);
        Object hit = cacheGet(key);
        if (hit != null) return (JSONObject) hit;
        try {
            JSONObject info = wiki.lookup(name, year);
            cachePut(key, info);
            return info;
        } catch (Exception e) {
            return Json.obj();      // not cached: tried again next time
        }
    }
}
