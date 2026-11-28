package es.alexvillar.clashalerter;

import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Sincronización en segundo plano (cada ~15 min, con internet, aunque no abras la app):
 * lee la copia de GitHub y, si en el otro dispositivo hay cambios más nuevos, actualiza el widget
 * y programa los avisos de las mejoras que se empezaron allí. Al abrir la app se junta todo como siempre.
 */
public class BgSync extends Worker {
    static final String PREFS = "CapacitorStorage";
    static final String FILE = "clash-alerter.json";

    public BgSync(@NonNull Context c, @NonNull WorkerParameters p) { super(c, p); }

    public static void schedule(Context ctx) {
        try {
            Constraints c = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
            PeriodicWorkRequest req = new PeriodicWorkRequest.Builder(BgSync.class, 15, TimeUnit.MINUTES).setConstraints(c).build();
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("clash-bg-sync", ExistingPeriodicWorkPolicy.KEEP, req);
        } catch (Exception ignored) {}
    }

    @NonNull @Override
    public Result doWork() {
        try { run(getApplicationContext()); } catch (Exception ignored) {}
        return Result.success();
    }

    static void run(Context ctx) throws Exception {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String cfgS = sp.getString("gh-sync", null); if (cfgS == null) return;
        JSONObject cfg = new JSONObject(cfgS);
        String token = cfg.optString("token", ""), gist = cfg.optString("gist", "");
        if (token.isEmpty() || gist.isEmpty()) return;

        JSONObject g = new JSONObject(get("https://api.github.com/gists/" + gist, token));
        // si no ha cambiado nada desde la última vez, no hay nada que hacer
        String upd = g.optString("updated_at", "");
        if (upd.equals(sp.getString("bg-last", ""))) return;
        JSONObject f = g.optJSONObject("files") == null ? null : g.optJSONObject("files").optJSONObject(FILE);
        if (f == null) return;
        String content = f.optString("content", "");
        if (f.optBoolean("truncated") && f.has("raw_url")) content = get(f.optString("raw_url"), null);
        JSONObject remote = new JSONObject(content).optJSONObject("docs"); if (remote == null) return;
        JSONObject local = new JSONObject(sp.getString("coc-avisos", "{}"));
        JSONObject meta = new JSONObject(sp.getString("bg-meta", "{}"));
        JSONObject del = remote.optJSONObject("__del");

        // de cada cuenta, la versión más reciente
        List<String> keys = new ArrayList<>();
        for (Iterator<String> it = local.keys(); it.hasNext();) { String k = it.next(); if (k.startsWith("acc_")) keys.add(k); }
        for (Iterator<String> it = remote.keys(); it.hasNext();) { String k = it.next(); if (k.startsWith("acc_") && !keys.contains(k)) keys.add(k); }
        boolean newer = false;
        List<JSONObject> accs = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (String k : keys) {
            JSONObject l = local.optJSONObject(k), r = remote.optJSONObject(k);
            long lm = l == null ? -1 : l.optLong("_mt", 0), rm = r == null ? -1 : r.optLong("_mt", 0);
            if (del != null && del.has(k) && del.optLong(k) > Math.max(lm, rm)) continue;
            JSONObject use = rm > lm ? r : l; if (use == null) continue;
            use.put("_id", k);
            accs.add(use);
            if (rm > lm) { newer = true; scheduleNew(ctx, use, l, meta, now); }
        }
        sp.edit().putString("bg-last", upd).apply();
        if (!newer) return;
        // widget con los datos nuevos (mismo formato que el que escribe la app)
        accs.sort((a, b) -> Integer.compare(a.optInt("order", 0), b.optInt("order", 0)));
        JSONArray colors = meta.optJSONArray("colors");
        JSONObject names = meta.optJSONObject("names"), hn = meta.optJSONObject("hn");
        JSONArray noNotif = meta.optJSONArray("noNotif");
        JSONArray out = new JSONArray();
        for (int i = 0; i < accs.size(); i++) {
            JSONObject a = accs.get(i);
            JSONObject o = new JSONObject();
            o.put("id", a.optString("_id")); o.put("name", a.optString("name"));
            o.put("color", colors != null && colors.length() > 0 ? colors.optString(i % colors.length()) : "#d9452f");
            o.put("cap", a.optJSONObject("cap") == null ? new JSONObject() : a.optJSONObject("cap"));
            JSONObject ends = new JSONObject(); JSONArray ups = new JSONArray();
            JSONArray us = a.optJSONArray("ups");
            for (int k = 0; us != null && k < us.length(); k++) {
                JSONObject u = us.optJSONObject(k); if (u == null || u.optLong("end") <= now) continue;
                if (!u.optBoolean("gob")) { String w = u.optString("w", "b"); if (!ends.has(w)) ends.put(w, new JSONArray()); ends.getJSONArray(w).put(u.optLong("end")); }
                JSONObject x = new JSONObject();
                x.put("n", name(names, u) + " " + u.optInt("from") + " → " + u.optInt("to")); x.put("e", u.optLong("end"));
                ups.put(x);
            }
            JSONArray ready = new JSONArray();
            JSONObject hs = a.optJSONObject("helpers");
            for (Iterator<String> it = hs == null ? null : hs.keys(); it != null && it.hasNext();) {
                String hid = it.next(); JSONObject h = hs.optJSONObject(hid);
                if (h == null || hn == null || !hn.has(hid) || contains(noNotif, hid) || h.optInt("lvl", 0) <= 0) continue;
                JSONObject x = new JSONObject(); x.put("t", hn.optString(hid) + " listo"); x.put("e", h.optLong("end", 0)); ready.put(x);
            }
            o.put("ends", ends); o.put("ups", ups); o.put("ready", ready);
            out.put(o);
        }
        JSONObject payload = new JSONObject(); payload.put("t", now); payload.put("accs", out);
        sp.edit().putString("widget", payload.toString()).apply();
        WidgetData.updateAll(ctx);
    }

    /** Avisos de las mejoras que solo existen (o cambiaron) en el otro dispositivo; las demás ya las programó la app */
    static void scheduleNew(Context ctx, JSONObject acc, JSONObject local, JSONObject meta, long now) {
        JSONArray us = acc.optJSONArray("ups"); if (us == null) return;
        JSONObject names = meta.optJSONObject("names"), vil = meta.optJSONObject("vil"), free = meta.optJSONObject("free");
        for (int k = 0; k < us.length(); k++) {
            JSONObject u = us.optJSONObject(k); if (u == null) continue;
            long end = u.optLong("end"); if (end <= now + 5000) continue;
            if (sameInLocal(local, u.optString("u"), end)) continue;
            String w = u.optString("w", "b");
            String title = (w.equals("l") || w.equals("bl") ? "🧪" : w.equals("p") ? "🐾" : "⚒️") + " " + acc.optString("name") + ": " + name(names, u) + " terminada";
            String body = u.optInt("from") + " → " + u.optInt("to") + " · " + (free != null ? free.optString(w, "Trabajador libre") : "Trabajador libre");
            String v = vil != null ? vil.optString(String.valueOf(u.optInt("id")), "h") : "h";
            int id = nid(u.optString("u") + ":end");
            Intent i = new Intent(ctx, BgNotify.class);
            i.putExtra("id", id); i.putExtra("title", title); i.putExtra("body", body);
            i.putExtra("acc", acc.optString("_id")); i.putExtra("u", u.optString("u")); i.putExtra("end", end);
            i.putExtra("url", WidgetData.SCHEME + "://cuenta/" + Uri.encode(acc.optString("_id")) + "?vil=" + v);
            int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, id, i, fl);
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) continue;
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, end, pi);
            else if (Build.VERSION.SDK_INT >= 23) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, end, pi);
            else am.setExact(AlarmManager.RTC_WAKEUP, end, pi);
        }
    }

    static boolean sameInLocal(JSONObject local, String u, long end) {
        if (local == null) return false;
        JSONArray us = local.optJSONArray("ups");
        for (int k = 0; us != null && k < us.length(); k++) { JSONObject x = us.optJSONObject(k); if (x != null && u.equals(x.optString("u")) && x.optLong("end") == end) return true; }
        return false;
    }

    static String name(JSONObject names, JSONObject u) {
        String id = String.valueOf(u.optInt("id"));
        if (names != null && names.has(id)) return names.optString(id);
        return u.optString("n", "Mejora");
    }

    static boolean contains(JSONArray a, String v) { for (int i = 0; a != null && i < a.length(); i++) if (v.equals(a.optString(i))) return true; return false; }

    /** El mismo número que usa la app para cada aviso, así no salen repetidos */
    static int nid(String s) {
        int h = 7;
        for (int i = 0; i < s.length(); ) { int cp = s.codePointAt(i); h = h * 31 + (cp > 0xFFFF ? Character.highSurrogate(cp) : cp); i += Character.charCount(cp); }
        return (int) (Math.abs((long) h) % 2000000000L) + 1;
    }

    static String get(String url, String token) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(20000); c.setUseCaches(false);
        if (token != null) { c.setRequestProperty("Authorization", "Bearer " + token); c.setRequestProperty("Accept", "application/vnd.github+json"); }
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream(); ByteArrayOutputStream b = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16384]; int n; while ((n = in.read(buf)) > 0) b.write(buf, 0, n); return b.toString("UTF-8");
            }
        } finally { c.disconnect(); }
    }

    /** Muestra el aviso programado en segundo plano; al tocarlo abre la cuenta y la aldea */
    public static class BgNotify extends BroadcastReceiver {
        @Override
        public void onReceive(Context ctx, Intent in) {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE); if (nm == null) return;
            // si mientras tanto abriste la app, ella ya tiene esta mejora y su propio aviso: no se repite
            try {
                JSONObject local = new JSONObject(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("coc-avisos", "{}"));
                JSONObject a = local.optJSONObject(in.getStringExtra("acc"));
                if (a != null && sameInLocal(a, in.getStringExtra("u"), in.getLongExtra("end", 0))) return;
            } catch (Exception ignored) {}
            Intent open = new Intent(Intent.ACTION_VIEW, Uri.parse(in.getStringExtra("url")), ctx, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int id = in.getIntExtra("id", 1);
            PendingIntent pi = PendingIntent.getActivity(ctx, id, open, PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, "mejoras")
                .setSmallIcon(R.mipmap.ic_launcher).setContentTitle(in.getStringExtra("title")).setContentText(in.getStringExtra("body"))
                .setAutoCancel(true).setContentIntent(pi).setPriority(NotificationCompat.PRIORITY_HIGH);
            try { nm.notify(id, b.build()); } catch (SecurityException ignored) {}
            WidgetData.updateAll(ctx);
        }
    }
}
