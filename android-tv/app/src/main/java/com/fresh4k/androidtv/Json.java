package com.fresh4k.androidtv;

import org.json.JSONArray;
import org.json.JSONObject;

/** Small helpers that behave like the JavaScript they replace in tv/app/service/services.js. */
final class Json {
    private Json() {}

    /** JavaScript truthiness: null, false, 0, "" and missing are false. */
    static boolean truthy(Object v) {
        if (v == null || v == JSONObject.NULL) return false;
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).doubleValue() != 0;
        if (v instanceof String) return !((String) v).isEmpty();
        return true;
    }

    /** String(x.k || ''): the value as a string, or "" when missing or falsy. */
    static String str(JSONObject o, String k) {
        Object v = o == null ? null : o.opt(k);
        return truthy(v) ? String.valueOf(v) : "";
    }

    /** String(x.k) with no fallback: "null" for JSON null, as in JavaScript. */
    static String raw(JSONObject o, String k) {
        Object v = o == null ? null : o.opt(k);
        return v == null ? "undefined" : String.valueOf(v);
    }

    /** parseInt(v, 10) || fallback. */
    static int intOr(Object v, int fallback) {
        int n = 0;
        if (v instanceof Number) {
            n = ((Number) v).intValue();
        } else if (v instanceof String) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*([+-]?\\d+)").matcher((String) v);
            if (m.find()) {
                try { n = Integer.parseInt(m.group(1)); } catch (NumberFormatException e) { n = 0; }
            }
        }
        return n == 0 ? fallback : n;
    }

    static JSONObject obj() { return new JSONObject(); }

    static JSONArray arr() { return new JSONArray(); }

    static JSONObject put(JSONObject o, String k, Object v) {
        try { o.put(k, v); } catch (org.json.JSONException e) { throw new IllegalStateException(e); }
        return o;
    }
}
