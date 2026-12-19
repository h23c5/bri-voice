package com.dsh.v4tune.io;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import java.io.File;

/**
 * One-file hand-off for projects and voicebanks.
 *
 * <p>"Quick share" means exactly that: the app writes ONE file into {@code BriVoice_root/share/}
 * and opens the system share sheet on it. There is no upload, no account and no server - the other
 * side imports the same file (project XML, {@code .v4voice} / {@code .v4stick} pack) with the
 * normal open handler.</p>
 *
 * <p>The file is handed over as a {@code content://} URI through {@link ShareFiles}, because since
 * Android 7 a {@code file://} URI in an {@link Intent} throws FileUriExposedException.</p>
 */
public final class ShareKit {

    public static final String DIR = "share";

    private ShareKit() { }

    /** The single folder every hand-off file goes to (created on demand). */
    public static File dir(Context ctx) {
        File d = Storage.sub(ctx, DIR);
        return d;
    }

    /**
     * Copies {@code src} into the share folder under a unique name and returns the copy, or null
     * when the source cannot be read or the folder is not writable.
     *
     * <p>Copying (instead of sharing the original) keeps the user's own project/voicebank file out
     * of the receiving app's write path, and it lets the share name be sanitised independently.
     */
    public static File stage(Context ctx, File src, String baseName) {
        if (ctx == null || src == null || !src.isFile()) return null;
        File d = dir(ctx);
        if (!Storage.probeWritable(d)) return null;
        String base = baseName == null ? src.getName() : baseName;
        String ext = "";
        int dot = base.lastIndexOf('.');
        if (dot > 0) { ext = base.substring(dot); base = base.substring(0, dot); }
        if (base.trim().isEmpty()) base = "share";
        File out = Storage.unique(d, base, ext);
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(src);
            try {
                java.io.FileOutputStream fo = new java.io.FileOutputStream(out);
                try {
                    byte[] buf = new byte[16384];
                    int r;
                    while ((r = in.read(buf)) > 0) fo.write(buf, 0, r);
                } finally { fo.close(); }
            } finally { in.close(); }
        } catch (Throwable t) {
            return null;
        }
        return out.isFile() && out.length() > 0 ? out : null;
    }

    /** Builds the share intent for one staged file (the caller starts it). */
    public static Intent intent(Context ctx, File file, String mime) {
        Uri uri = ShareFiles.uriFor(ctx, file);
        Intent it = new Intent(Intent.ACTION_SEND);
        it.setType(mime == null ? "*/*" : mime);
        it.putExtra(Intent.EXTRA_STREAM, uri);
        it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        // The chooser (and the target it forwards to) only receives the URI grant when the URI is
        // also carried in the clip data: without this the sharesheet logs
        // "Permission Denial: opening provider ... not exported" and shows no preview at all.
        android.content.ClipData clip = android.content.ClipData.newRawUri(null, uri);
        it.setClipData(clip);
        return it;
    }

    /** MIME type guessed from the extension, for the share sheet's icon and target list. */
    public static String mimeOf(String name) {
        if (name == null) return "application/octet-stream";
        String n = name.toLowerCase(java.util.Locale.ROOT);
        if (n.endsWith(".v4stick") || n.endsWith(".v4voice") || n.endsWith(".v4neural")
                || n.endsWith(".bri")) return "application/zip";
        if (n.endsWith(".vsqx") || n.endsWith(".vsq") || n.endsWith(".ustx")
                || n.endsWith(".ust")) return "text/xml";
        if (n.endsWith(".wav")) return "audio/wav";
        return "application/octet-stream";
    }
}
