package com.fresh4k.androidtv;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of the subtitle part of tv/app/service/services.js (and server.py): read the stream's
 * HLS subtitle tracks, merge their WebVTT segments, shift the timing, return WebVTT.
 */
final class Subtitles {

    private static final int SUB_CACHE_MAX = 40;
    private static final Pattern NAME = Pattern.compile("NAME=\"([^\"]*)\"");
    private static final Pattern LANG = Pattern.compile("LANGUAGE=\"([^\"]*)\"");
    private static final Pattern URI = Pattern.compile("URI=\"([^\"]*)\"");
    private static final Pattern MAP = Pattern.compile(
        "X-TIMESTAMP-MAP=.*MPEGTS:(\\d+).*LOCAL:(\\d{2}):(\\d{2}):(\\d{2})[.,](\\d{3})");
    private static final Pattern TIME = Pattern.compile("(?:(\\d+):)?(\\d{2}):(\\d{2})[.,](\\d{3})");
    private static final Pattern TAG = Pattern.compile("<[^>]+>");

    private static final class Track {
        final String name, lang, uri;
        Track(String name, String lang, String uri) { this.name = name; this.lang = lang; this.uri = uri; }
    }

    static final class Cue {
        final double start, end;
        final String text;
        Cue(double start, double end, String text) { this.start = start; this.end = end; this.text = text; }
    }

    private final String userAgent;
    private final LinkedHashMap<String, List<Cue>> cache = new LinkedHashMap<>();

    Subtitles(String userAgent) { this.userAgent = userAgent; }

    synchronized void clear() { cache.clear(); }

    /** server.py vod_subs(): subtitle track names for the menu. Errors give an empty list. */
    JSONArray subs(String streamUrl) {
        JSONArray out = new JSONArray();
        List<Track> tracks;
        try {
            tracks = fromMaster(fetchText(streamUrl));
        } catch (IOException | RuntimeException e) {
            return out;
        }
        // Start loading the first track in the background, so Green opens fast.
        if (!tracks.isEmpty()) {
            final String first = tracks.get(0).name;
            new Thread(new Runnable() {
                @Override public void run() {
                    try { cues(streamUrl, first); } catch (Exception e) { /* the menu call will show the error */ }
                }
            }).start();
        }
        for (Track t : tracks) {
            try {
                out.put(new JSONObject().put("name", t.name).put("lang", t.lang));
            } catch (org.json.JSONException e) {
                throw new IllegalStateException(e);
            }
        }
        return out;
    }

    /** server.py vod_subtitle_srt(), returned as WebVTT: { vtt: "..." }. */
    JSONObject subtitle(String streamUrl, String track, double shift) throws Portal.PortalError {
        try {
            List<Cue> cues = cues(streamUrl, track);
            return new JSONObject().put("vtt", toVtt(cues, shift));
        } catch (IOException e) {
            throw new Portal.PortalError(String.valueOf(e.getMessage()));
        } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    // -------------------------------------------------------------- loading
    /** All cues of one track. Cached (40 tracks at most). */
    private List<Cue> cues(String streamUrl, String track) throws IOException {
        String key = streamUrl.split("\\?", 2)[0] + "|" + track;
        synchronized (this) {
            List<Cue> hit = cache.get(key);
            if (hit != null) return hit;
        }
        List<Cue> loaded = loadCues(streamUrl, track);
        synchronized (this) {
            cache.remove(key);
            cache.put(key, loaded);
            while (cache.size() > SUB_CACHE_MAX) cache.remove(cache.keySet().iterator().next());
        }
        return loaded;
    }

    private List<Cue> loadCues(String streamUrl, String track) throws IOException {
        List<Track> subs = fromMaster(fetchText(streamUrl));
        if (subs.isEmpty()) return new ArrayList<>();
        Track chosen = null;                       // first track matching the name/lang, else the first
        for (Track t : subs) {
            if (chosen == null && (track.isEmpty() || track.equals(t.name) || track.equals(t.lang))) chosen = t;
        }
        if (chosen == null) chosen = subs.get(0);
        String base = streamUrl.substring(0, streamUrl.lastIndexOf('/') + 1);
        String playlist = resolve(base, chosen.uri);
        String pl = fetchText(playlist);
        String segBase = playlist.substring(0, playlist.lastIndexOf('/') + 1);
        List<String> segs = new ArrayList<>();
        for (String l : pl.split("\r?\n")) {
            if (!l.isEmpty() && l.charAt(0) != '#') segs.add(resolve(segBase, l));
        }
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<List<Cue>>> parts = new ArrayList<>();
            for (final String seg : segs) {
                parts.add(pool.submit(new Callable<List<Cue>>() {
                    @Override public List<Cue> call() {
                        try { return parseVtt(fetchText(seg)); } catch (IOException e) { return new ArrayList<Cue>(); }
                    }
                }));
            }
            List<Cue> cues = new ArrayList<>();
            for (Future<List<Cue>> f : parts) {
                try { cues.addAll(f.get()); } catch (InterruptedException | ExecutionException e) { /* skip this segment */ }
            }
            return cues;
        } finally {
            pool.shutdownNow();
        }
    }

    private String fetchText(String target) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", userAgent);
        Http.Reply r = Http.get(target, headers, 20000);
        if (r.code != 200) throw new IOException("HTTP " + r.code);
        return r.body;
    }

    private static String resolve(String base, String spec) throws IOException {
        return new URL(new URL(base), spec).toString();
    }

    /** server.py _subs_from_master(). */
    static List<Track> fromMaster(String text) {
        List<Track> out = new ArrayList<>();
        for (String ln : text.split("\r?\n")) {
            if (ln.indexOf("TYPE=SUBTITLES") < 0) continue;
            Matcher uri = URI.matcher(ln);
            if (!uri.find()) continue;
            Matcher name = NAME.matcher(ln), lang = LANG.matcher(ln);
            String n = name.find() ? name.group(1) : "";
            String l = lang.find() ? lang.group(1) : "";
            String label = !n.isEmpty() ? n : (!l.isEmpty() ? l : "Subtitles");
            out.add(new Track(label, l, uri.group(1)));
        }
        return out;
    }

    private static double secs(Matcher m) {
        int h = m.group(1) == null ? 0 : Integer.parseInt(m.group(1));
        return h * 3600.0 + Integer.parseInt(m.group(2)) * 60.0 + Integer.parseInt(m.group(3))
            + Integer.parseInt(m.group(4)) / 1000.0;
    }

    /** server.py _parse_vtt(): cues with the MPEG-TS offset applied. */
    static List<Cue> parseVtt(String text) {
        String[] lines = text.split("\r?\n", -1);
        double offset = 0;
        for (int i = 0; i < Math.min(6, lines.length); i++) {
            Matcher m = MAP.matcher(lines[i]);
            if (m.find()) {
                double local = Integer.parseInt(m.group(2)) * 3600.0 + Integer.parseInt(m.group(3)) * 60.0
                    + Integer.parseInt(m.group(4)) + Integer.parseInt(m.group(5)) / 1000.0;
                offset = Long.parseLong(m.group(1)) / 90000.0 - local;
            }
        }
        List<Cue> cues = new ArrayList<>();
        int n = lines.length;
        for (int i = 0; i < n; i++) {
            if (lines[i].indexOf("-->") < 0) continue;
            Matcher t = TIME.matcher(lines[i]);
            List<Double> times = new ArrayList<>();
            while (t.find()) times.add(secs(t));
            if (times.size() < 2) continue;
            double start = times.get(0) + offset, end = times.get(1) + offset;
            StringBuilder txt = new StringBuilder();
            int count = 0;
            i++;
            while (i < n && !lines[i].trim().isEmpty()) {
                if (count++ > 0) txt.append('\n');
                txt.append(TAG.matcher(lines[i]).replaceAll(""));
                i++;
            }
            if (count > 0) cues.add(new Cue(Math.max(0, start), Math.max(0, end), txt.toString()));
        }
        return cues;
    }

    /** WebVTT from cues, shifted by `shift` seconds. Same de-duplication as server.py _srt(). */
    static String toVtt(List<Cue> cues, double shift) {
        List<Cue> sorted = new ArrayList<>(cues);
        Collections.sort(sorted, new Comparator<Cue>() {
            @Override public int compare(Cue x, Cue y) {
                int c = Double.compare(x.start, y.start);
                return c != 0 ? c : Double.compare(x.end, y.end);
            }
        });
        Set<String> seen = new HashSet<>();
        List<Cue> uniq = new ArrayList<>();
        for (Cue c : sorted) {
            double a = Math.max(0, c.start + shift), b = Math.max(0, c.end + shift);
            String k = String.format(Locale.US, "%.2f|%.2f|%s", a, b, c.text);
            if (seen.add(k)) uniq.add(new Cue(a, b, c.text));
        }
        StringBuilder out = new StringBuilder("WEBVTT\n\n");
        for (int i = 0; i < uniq.size(); i++) {
            Cue c = uniq.get(i);
            if (i > 0) out.append('\n');
            out.append(ts(c.start)).append(" --> ").append(ts(c.end)).append('\n').append(c.text).append('\n');
        }
        return out.toString();
    }

    private static String ts(double t) {
        long ms = Math.round(t * 1000);
        long h = ms / 3600000; ms -= h * 3600000;
        long m = ms / 60000; ms -= m * 60000;
        long s = ms / 1000; ms -= s * 1000;
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", h, m, s, ms);
    }
}
