package es.alexvillar.clashalerter;

import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import com.capacitorjs.plugins.localnotifications.TimedNotificationPublisher;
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
        sp.edit().putString("bg-at", String.valueOf(System.currentTimeMillis())).apply();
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
        boolean newer = false, wroteLocal = false;
        List<JSONObject> accs = new ArrayList<>();
        long now = System.currentTimeMillis();
        long syncAt = parseLong(sp.getString("sync-at", "0"));
        JSONObject st = remote.optJSONObject("settings"); if (st == null) st = local.optJSONObject("settings");
        double idleH = st != null && st.has("idleH") ? st.optDouble("idleH", 2) : 2;
        boolean idleOn = st == null || st.optBoolean("idleOn", true);
        for (String k : keys) {
            JSONObject l = local.optJSONObject(k), r = remote.optJSONObject(k);
            long lm = l == null ? -1 : l.optLong("_mt", 0), rm = r == null ? -1 : r.optLong("_mt", 0);
            if (del != null && del.has(k) && del.optLong(k) > Math.max(lm, rm)) continue;
            JSONObject use = rm > lm ? r : l; if (use == null) continue;
            use.put("_id", k);
            accs.add(use);
            if (rm > lm) {
                newer = true;
                rescheduleAccount(ctx, use, l, meta, now, idleOn, idleH);
                // si en este móvil no había nada sin subir, se guarda ya la versión nueva: al abrir la app sale bien desde el principio
                if (l == null || lm <= syncAt) { JSONObject copy = new JSONObject(use.toString()); copy.remove("_id"); local.put(k, copy); wroteLocal = true; }
            }
        }
        SharedPreferences.Editor ed = sp.edit().putString("bg-last", upd);
        if (wroteLocal) ed.putString("coc-avisos", local.toString());
        ed.apply();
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

    /** La cuenta cambió en el otro dispositivo: se quitan los avisos viejos (fin y "sin trabajo") y se programan los nuevos */
    static void rescheduleAccount(Context ctx, JSONObject acc, JSONObject local, JSONObject meta, long now, boolean idleOn, double idleH) {
        JSONObject names = meta.optJSONObject("names"), vil = meta.optJSONObject("vil"), free = meta.optJSONObject("free"), shortN = meta.optJSONObject("short");
        JSONArray old = local == null ? null : local.optJSONArray("ups");
        for (int k = 0; old != null && k < old.length(); k++) {
            JSONObject u = old.optJSONObject(k); if (u == null) continue;
            cancel(ctx, nid(u.optString("u") + ":end")); cancel(ctx, nid(u.optString("u") + ":idle"));
        }
        JSONArray us = acc.optJSONArray("ups"); if (us == null) return;
        JSONObject cap = acc.optJSONObject("cap");
        String accName = acc.optString("name"), accId = acc.optString("_id");
        for (int k = 0; k < us.length(); k++) {
            JSONObject u = us.optJSONObject(k); if (u == null) continue;
            long end = u.optLong("end"); if (end <= now + 5000) continue;
            String w = u.optString("w", "b"), uid = u.optString("u"), n = name(names, u);
            String v = vil != null ? vil.optString(String.valueOf(u.optInt("id")), "h") : "h";
            String emo = w.equals("l") || w.equals("bl") ? "🧪" : w.equals("p") ? "🐾" : "⚒️";
            schedule(ctx, nid(uid + ":end"), end, emo + " " + accName + ": " + n + " terminada",
                u.optInt("from") + " → " + u.optInt("to") + " · " + (free != null ? free.optString(w, "Trabajador libre") : "Trabajador libre"), accId, v, uid);
            if (!idleOn || u.optBoolean("gob")) continue;
            long at = end + (long) (idleH * 3600000L);
            int c = cap == null ? 0 : cap.optInt(w, 0), busyThen = 0;
            for (int q = 0; q < us.length(); q++) { JSONObject x = us.optJSONObject(q); if (x != null && w.equals(x.optString("w")) && !x.optBoolean("gob") && x.optLong("end") > at) busyThen++; }
            if (c > 0 && busyThen < c) {
                String wn = shortN != null ? shortN.optString(w, "trabajador") : "trabajador";
                String hs = (idleH == Math.floor(idleH)) ? String.valueOf((long) idleH) : String.valueOf(idleH);
                schedule(ctx, nid(uid + ":idle"), at, "💤 " + accName + ": " + wn.toLowerCase() + " sin trabajo",
                    "Lleva " + hs + " h libre desde que terminó " + n + ". Pon otra mejora.", accId, v, uid);
            }
        }
    }

    static void schedule(Context ctx, int id, long at, String title, String body, String accId, String v, String uid) {
        Intent i = new Intent(ctx, BgNotify.class);
        i.putExtra("id", id); i.putExtra("title", title); i.putExtra("body", body); i.putExtra("set", System.currentTimeMillis());
        i.putExtra("acc", accId); i.putExtra("u", uid); i.putExtra("at", at); i.putExtra("kind", title.startsWith("💤") ? "idle" : "end");
        i.putExtra("url", WidgetData.SCHEME + "://cuenta/" + Uri.encode(accId) + "?vil=" + v);
        int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, id, i, fl);
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE); if (am == null) return;
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        else if (Build.VERSION.SDK_INT >= 23) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        else am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
    }

    /** Quita un aviso programado: tanto el de la app (avisos locales) como uno nuestro con el mismo número */
    static void cancel(Context ctx, int id) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE); if (am == null) return;
        try {
            Intent li = new Intent(ctx, TimedNotificationPublisher.class);
            int f = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            PendingIntent p = PendingIntent.getBroadcast(ctx, id, li, f);
            am.cancel(p); p.cancel();
        } catch (Exception ignored) {}
        try {
            Intent bi = new Intent(ctx, BgNotify.class);
            PendingIntent p = PendingIntent.getBroadcast(ctx, id, bi, PendingIntent.FLAG_NO_CREATE | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            if (p != null) { am.cancel(p); p.cancel(); }
        } catch (Exception ignored) {}
    }

    static long parseLong(String v) { try { return Long.parseLong(v); } catch (Exception e) { return 0; } }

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
            // si después abriste la app, ella ya reprogramó sus avisos con los datos buenos: este sobra
            long notifAt = parseLong(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("notif-at", "0"));
            if (notifAt > in.getLongExtra("set", 0)) return;
            // si la mejora ya no acaba a esta hora (una poción la adelantó, se canceló o ya se terminó), el aviso sobra
            try {
                JSONObject local = new JSONObject(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("coc-avisos", "{}"));
                JSONObject a = local.optJSONObject(in.getStringExtra("acc"));
                String uid = in.getStringExtra("u");
                // solo si los datos del móvil son posteriores a cuando se programó este aviso
                if (a != null && uid != null && a.optLong("_mt", 0) >= in.getLongExtra("set", 0)) {
                    JSONArray us = a.optJSONArray("ups"); boolean found = false; long end = 0;
                    for (int k = 0; us != null && k < us.length(); k++) { JSONObject x = us.optJSONObject(k); if (x != null && uid.equals(x.optString("u"))) { found = true; end = x.optLong("end"); } }
                    boolean isEnd = in.getStringExtra("kind") == null || "end".equals(in.getStringExtra("kind"));
                    if (!found && isEnd) return;
                    if (found && isEnd && Math.abs(end - in.getLongExtra("at", end)) > 60000) return;
                }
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
