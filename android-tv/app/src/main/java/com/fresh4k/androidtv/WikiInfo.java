package com.fresh4k.androidtv;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of server.py wiki_info() and services.js wikiInfo(): fills the fields the portal left
 * empty on a detail screen, from Wikidata (and the English Wikipedia summary).
 */
final class WikiInfo {

    private static final String UA = "fresh4k/1.0 (home media box)";
    private static final String WD_API = "https://www.wikidata.org/w/api.php";
    private static final Set<String> FILM_TYPES = new HashSet<>(java.util.Arrays.asList(
        "Q11424", "Q5398426", "Q24862"));            // film, TV series, short film
    private static final Pattern BRACKETS = Pattern.compile("\\[[^\\]]*\\]|\\([^)]*\\)");
    private static final Pattern TAGS = Pattern.compile("\\b(PRE\\s*DVD|HDRip|DVDRip|FHD|UHD|HD|4K|SD)\\b",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern SIGNED_YEAR = Pattern.compile("^[+-]\\d{4}.*");

    /** server.py clean_title(): 'Party Animal (PREDVD) [HD]' -> 'Party Animal'. */
    static String cleanTitle(String name) {
        String s = BRACKETS.matcher(String.valueOf(name == null ? "" : name)).replaceAll(" ");
        s = TAGS.matcher(s).replaceAll(" ");
        return s.replaceAll("\\s+", " ").trim();
    }

    /** Returns the info object (possibly empty). Throws on network or lookup failure. */
    JSONObject lookup(String name, String year) throws IOException {
        String title = cleanTitle(name);
        String y = year == null ? "" : year.trim();
        if (y.length() > 4) y = y.substring(0, 4);
        JSONObject out = new JSONObject();
        if (title.isEmpty() || !y.matches("\\d{4}")) return out;

        JSONObject found = getJson(wdUrl(Portal.map("action", "wbsearchentities", "search", title,
            "language", "en", "type", "item", "limit", "10", "format", "json")));
        List<String> ids = new ArrayList<>();
        JSONArray search = found == null ? null : found.optJSONArray("search");
        if (search != null) for (int i = 0; i < search.length(); i++) ids.add(search.getJSONObject(i).optString("id"));
        if (ids.isEmpty()) return out;

        JSONObject got = getJson(wdUrl(Portal.map("action", "wbgetentities", "ids", join(ids, "|"),
            "props", "claims|sitelinks|labels", "languages", "en", "sitefilter", "enwiki", "format", "json")));
        JSONObject ents = got == null ? new JSONObject() : got.optJSONObject("entities");
        if (ents == null) ents = new JSONObject();
        JSONObject match = null;
        for (String id : ids) {
            JSONObject e = ents.optJSONObject(id);
            if (e == null) continue;
            String label = nested(e, "labels", "en", "value");
            String wiki = nested(e, "sitelinks", "enwiki", "title");
            String t = title.toLowerCase(Locale.ROOT);
            if (!t.equals(label.toLowerCase(Locale.ROOT)) && !t.equals(wiki.toLowerCase(Locale.ROOT))) continue;
            boolean film = false;
            for (String tp : claimIds(e, "P31")) if (FILM_TYPES.contains(tp)) film = true;
            if (!film) continue;
            if (!claimYears(e, "P577", "P580").contains(y)) continue;
            match = e;
            break;
        }
        if (match == null) return out;

        List<String> directors = first(claimIds(match, "P57"), 3);
        List<String> cast = first(claimIds(match, "P161"), 5);
        List<String> genres = first(claimIds(match, "P136"), 3);
        List<String> wanted = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (List<String> group : new List[] { directors, cast, genres }) {
            for (String id : group) if (seen.add(id)) wanted.add(id);
        }
        Map<String, String> labels = new LinkedHashMap<>();
        for (int from = 0; from < wanted.size(); from += 50) {
            List<String> chunk = wanted.subList(from, Math.min(wanted.size(), from + 50));
            JSONObject g = getJson(wdUrl(Portal.map("action", "wbgetentities", "ids", join(chunk, "|"),
                "props", "labels", "languages", "en", "languagefallback", "1", "format", "json")));
            JSONObject es = g == null ? null : g.optJSONObject("entities");
            if (es == null) continue;
            java.util.Iterator<String> keys = es.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                labels.put(k, nested(es.optJSONObject(k), "labels", "en", "value"));
            }
        }
        put(out, "year", y);
        put(out, "director", names(directors, labels));
        put(out, "actors", names(cast, labels));
        put(out, "genres", names(genres, labels));

        String wiki = nested(match, "sitelinks", "enwiki", "title");
        if (!wiki.isEmpty()) {
            String path = URLEncoder.encode(wiki.replace(' ', '_'), "UTF-8").replace("+", "%20");
            JSONObject sum = getJson("https://en.wikipedia.org/api/rest_v1/page/summary/" + path);
            if (sum != null && !sum.optString("extract", "").isEmpty()) put(out, "description", sum.getString("extract"));
        }
        return out;
    }

    // ---------------------------------------------------------------- JSON
    /** GET a JSON URL. A 404 gives null; other failures throw. */
    private static JSONObject getJson(String target) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", UA);
        headers.put("Accept", "application/json");
        Http.Reply r = Http.get(target, headers, 10000);
        if (r.code == 404) return null;
        if (r.code != 200) throw new IOException("HTTP " + r.code);
        try {
            Object v = new JSONTokener(r.body).nextValue();
            return v instanceof JSONObject ? (JSONObject) v : null;
        } catch (org.json.JSONException e) {
            throw new IOException("bad JSON");
        }
    }

    private static String wdUrl(Map<String, String> params) {
        return WD_API + "?" + Http.query(params);
    }

    /** Walks nested keys; "" when any step is missing. */
    private static String nested(JSONObject o, String... keys) {
        Object cur = o;
        for (String k : keys) {
            if (!(cur instanceof JSONObject)) return "";
            cur = ((JSONObject) cur).opt(k);
        }
        return cur instanceof String ? (String) cur : "";
    }

    private static Object dig(JSONObject o, String... keys) {
        Object cur = o;
        for (String k : keys) {
            if (!(cur instanceof JSONObject)) return null;
            cur = ((JSONObject) cur).opt(k);
        }
        return cur;
    }

    private static List<String> claimIds(JSONObject entity, String prop) {
        List<String> out = new ArrayList<>();
        JSONObject claims = entity.optJSONObject("claims");
        JSONArray st = claims == null ? null : claims.optJSONArray(prop);
        if (st == null) return out;
        for (int i = 0; i < st.length(); i++) {
            Object v = dig(st.optJSONObject(i), "mainsnak", "datavalue", "value");
            if (v instanceof JSONObject && ((JSONObject) v).has("id")) out.add(((JSONObject) v).optString("id"));
        }
        return out;
    }

    private static Set<String> claimYears(JSONObject entity, String... props) {
        Set<String> years = new HashSet<>();
        JSONObject claims = entity.optJSONObject("claims");
        if (claims == null) return years;
        for (String prop : props) {
            JSONArray st = claims.optJSONArray(prop);
            if (st == null) continue;
            for (int i = 0; i < st.length(); i++) {
                Object v = dig(st.optJSONObject(i), "mainsnak", "datavalue", "value");
                if (!(v instanceof JSONObject)) continue;
                String t = ((JSONObject) v).optString("time", "");
                if (SIGNED_YEAR.matcher(t).matches()) years.add(t.substring(1, 5));
            }
        }
        return years;
    }

    private static List<String> first(List<String> ids, int n) {
        return new ArrayList<>(ids.subList(0, Math.min(n, ids.size())));
    }

    private static String names(List<String> ids, Map<String, String> labels) {
        List<String> out = new ArrayList<>();
        for (String id : ids) {
            String l = labels.get(id);
            if (l != null && !l.isEmpty()) out.add(l);
        }
        return join(out, ", ");
    }

    private static String join(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (sb.length() > 0) sb.append(sep);
            sb.append(p);
        }
        return sb.toString();
    }

    private static void put(JSONObject o, String k, String v) {
        if (v == null || v.isEmpty()) return;      // drop empty fields, as the Node service does
        try { o.put(k, v); } catch (org.json.JSONException e) { throw new IllegalStateException(e); }
    }
}
