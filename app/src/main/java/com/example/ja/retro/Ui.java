package com.example.ja.retro;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;

/** Small helpers for building screens in code and copying files picked with the system file picker. */
public final class Ui {
    private Ui() {}

    public static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    public static TextView text(Context c, String s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(dp(c, 16), dp(c, 6), dp(c, 16), dp(c, 6));
        return t;
    }

    public static TextView header(Context c, String s) {
        TextView t = text(c, s, 18, 0xFF3DDC84);
        t.setPadding(dp(c, 16), dp(c, 20), dp(c, 16), dp(c, 6));
        return t;
    }

    public static Button button(Context c, String s, Runnable onClick) {
        Button b = new Button(c);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(v -> onClick.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(c, 16), dp(c, 4), dp(c, 16), dp(c, 4));
        b.setLayoutParams(lp);
        return b;
    }

    public static String size(long bytes) {
        if (bytes <= 0) return "";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
        return String.format(Locale.US, "%.2f GB", bytes / 1073741824.0);
    }

    public static String displayName(Context c, Uri uri) {
        try (Cursor cur = c.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) return cur.getString(0);
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last == null ? "file" : new File(last).getName();
    }

    /** Copies picked files into a folder, keeping their names. Runs on the calling thread. */
    public static int copyInto(Context c, List<Uri> uris, File dir, Library.Listener status) throws IOException {
        int n = 0;
        for (Uri u : uris) {
            String name = new File(displayName(c, u)).getName();
            if (status != null) status.onStatus("Copying " + name);
            File out = new File(dir, name);
            try (InputStream in = c.getContentResolver().openInputStream(u);
                 OutputStream o = new FileOutputStream(out)) {
                if (in == null) continue;
                byte[] buf = new byte[1 << 16];
                int r;
                while ((r = in.read(buf)) > 0) o.write(buf, 0, r);
            }
            n++;
        }
        return n;
    }

    /** A simple non-cancelable "working…" dialog with a status line. */
    public static final class Busy {
        private final AlertDialog dialog;
        private final TextView line;

        public Busy(Activity a, String title) {
            LinearLayout box = new LinearLayout(a);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            box.setPadding(dp(a, 24), dp(a, 16), dp(a, 24), dp(a, 8));
            box.addView(new ProgressBar(a));
            line = new TextView(a);
            line.setSingleLine(true);
            box.addView(line);
            dialog = new AlertDialog.Builder(a).setTitle(title).setView(box).setCancelable(false).show();
        }

        public void status(String s) {
            line.post(() -> line.setText(s));
        }

        public void dismiss() {
            line.post(() -> {
                if (dialog.isShowing()) dialog.dismiss();
            });
        }
    }
}
