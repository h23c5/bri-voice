package com.dsh.v4tune.optin;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import com.dsh.v4tune.model.Song;
import java.io.File;

/** Android storage/prefs glue for the BriTune-compatible opt-in programme. */
public final class OptInAndroid {
    public static final String PREFS = "brivoice";
    public static final String PREF_VERSION = "optin.version";
    public static final String PREF_DECISION = "optin.decision";
    public static final String PREF_ENDPOINT = "optin.endpoint";
    public static final String PREF_TOKEN = "optin.token";
    private OptInAndroid() { }

    public static String versionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable t) { return ""; }
    }

    /** decision stored for exactly this version; "" when this version was never asked. */
    public static String decision(Context ctx, String version) {
        if (version == null || version.length() == 0) return "";
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!version.equals(p.getString(PREF_VERSION, ""))) return "";
        String d = p.getString(PREF_DECISION, "");
        return OptIn.ACCEPTED.equals(d) || OptIn.DECLINED.equals(d) ? d : "";
    }
    public static boolean needsPrompt(Context ctx, String version) { return decision(ctx, version).length() == 0; }
    public static boolean isAccepted(Context ctx, String version) { return OptIn.ACCEPTED.equals(decision(ctx, version)); }
    public static void record(Context ctx, String version, boolean accepted) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(PREF_DECISION, accepted ? OptIn.ACCEPTED : OptIn.DECLINED)
                .putString(PREF_VERSION, version).apply();
    }
    public static void withdraw(Context ctx, String version) { record(ctx, version, false); }

    public static String endpoint(Context ctx) {
        String v = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_ENDPOINT, "");
        return v != null && v.trim().length() > 0 ? v.trim() : OptIn.DEFAULT_ENDPOINT;
    }
    public static String token(Context ctx) {
        String t = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_TOKEN, "");
        return t == null ? "" : t.trim();
    }
    public static File outbox(Context ctx) { return new File(ctx.getFilesDir(), "optin-outbox"); }
    public static int pendingCount(Context ctx) { return OptIn.pendingCount(outbox(ctx)); }

    /** Only call after the user accepted this version and an explicit export succeeded. */
    public static void onExportAsync(final Context ctx, final Song snapshot, final String version, final OptIn.Listener listener) {
        if (snapshot == null || !isAccepted(ctx, version)) {
            if (listener != null) listener.onState("skipped", "未参加体验优化计划，本次未共享");
            return;
        }
        final Context app = ctx.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            public void run() {
                OptIn.share(snapshot, version, outbox(app), endpoint(app), token(app), listener);
            }
        }, "brivoice-optin-upload");
        t.setDaemon(true);
        t.start();
    }

    /** Retry queued samples only when the current version is accepted. */
    public static void flushAsync(final Context ctx, final String version, final OptIn.Listener listener) {
        if (!isAccepted(ctx, version)) return;
        final Context app = ctx.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            public void run() {
                OptIn.flushOutbox(outbox(app), version, endpoint(app), token(app), listener);
            }
        }, "brivoice-optin-retry");
        t.setDaemon(true);
        t.start();
    }
}
