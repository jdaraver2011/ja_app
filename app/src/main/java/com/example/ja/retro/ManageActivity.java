package com.example.ja.retro;

import android.app.AlertDialog;
import android.net.Uri;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** BIOS status + import, core downloads, and No-Intro / Redump DAT import. */
public final class ManageActivity extends AppCompatActivity {

    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private LinearLayout box;

    private final ActivityResultLauncher<String[]> pickBios =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), this::onBiosPicked);
    private final ActivityResultLauncher<String[]> pickDats =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), this::onDatsPicked);

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView scroll = new ScrollView(this);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, 0, 0, Ui.dp(this, 32));
        scroll.addView(box);
        setContentView(scroll);
        render();
    }

    private void render() {
        box.removeAllViews();
        File sysDir = Paths.system(this);

        // ----- BIOS -----
        box.addView(Ui.header(this, "BIOS files"));
        box.addView(Ui.text(this, "Dump these from your own consoles. File names must match exactly. Folder:\n" + sysDir, 13, 0xFFAAAAAA));
        for (Systems.GameSystem s : Systems.all()) {
            for (Systems.Bios bios : s.bios) {
                boolean ok = new File(sysDir, bios.file).exists();
                String mark = ok ? "✔ " : (bios.required ? "✖ " : "○ ");
                int color = ok ? 0xFF3DDC84 : (bios.required ? 0xFFFF6B6B : 0xFFBBBBBB);
                box.addView(Ui.text(this, mark + s.name + " — " + bios.file + (bios.required ? "  (required)" : "  (optional)")
                        + "\n     " + bios.note, 14, color));
            }
        }
        box.addView(Ui.button(this, "Import BIOS files…", () -> pickBios.launch(new String[]{"*/*"})));

        // ----- Cores -----
        box.addView(Ui.header(this, "Emulator cores"));
        box.addView(Ui.text(this, "Downloaded automatically the first time you start a game for each system. "
                + "Download them all now if this phone will be used offline. ABI: " + CoreManager.abi(), 13, 0xFFAAAAAA));
        List<String> missing = new ArrayList<>();
        for (String core : Systems.allCores()) {
            boolean ok = CoreManager.isInstalled(this, core);
            if (!ok) missing.add(core);
            StringBuilder users = new StringBuilder();
            for (Systems.GameSystem s : Systems.all()) if (s.core.equals(core)) users.append(users.length() > 0 ? ", " : "").append(s.name);
            box.addView(Ui.text(this, (ok ? "✔ " : "○ ") + core + "\n     " + users, 14, ok ? 0xFF3DDC84 : 0xFFBBBBBB));
        }
        if (!missing.isEmpty()) box.addView(Ui.button(this, "Download " + missing.size() + " missing cores", () -> downloadCores(missing)));

        // ----- DATs -----
        box.addView(Ui.header(this, "Game identification (DAT files)"));
        box.addView(Ui.text(this, "Download DAT files from DAT-o-MATIC (No-Intro, cartridge systems) or redump.org "
                + "(disc systems) on any browser, then import the .dat or .zip here. Your games are matched by CRC32, "
                + "which gives them their official names and exact box art.", 13, 0xFFAAAAAA));
        List<String> dats = GameDb.get(this).datSummary();
        if (dats.isEmpty()) box.addView(Ui.text(this, "No DATs imported yet.", 14, 0xFFBBBBBB));
        for (String d : dats) box.addView(Ui.text(this, "✔ " + d, 14, 0xFF3DDC84));
        box.addView(Ui.button(this, "Import DAT files…", () -> pickDats.launch(new String[]{"*/*"})));
    }

    private void onBiosPicked(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        bg.execute(() -> {
            String msg;
            try {
                msg = "Imported " + Ui.copyInto(this, new ArrayList<>(uris), Paths.system(this), null) + " file(s)";
            } catch (Exception e) {
                msg = "Import failed: " + e.getMessage();
            }
            String m = msg;
            runOnUiThread(() -> {
                Toast.makeText(this, m, Toast.LENGTH_SHORT).show();
                render();
            });
        });
    }

    private void downloadCores(List<String> cores) {
        Ui.Busy busy = new Ui.Busy(this, "Downloading cores");
        bg.execute(() -> {
            List<String> failed = new ArrayList<>();
            for (String c : cores) {
                busy.status(c);
                try {
                    CoreManager.download(this, c, null);
                } catch (Exception e) {
                    failed.add(c);
                }
            }
            busy.dismiss();
            runOnUiThread(() -> {
                if (!failed.isEmpty())
                    new AlertDialog.Builder(this).setTitle("Some cores failed")
                            .setMessage(String.join("\n", failed) + "\n\nThey may not be built for " + CoreManager.abi()
                                    + " on the buildbot right now.").setPositiveButton("OK", null).show();
                render();
            });
        });
    }

    private void onDatsPicked(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        Ui.Busy busy = new Ui.Busy(this, "Reading DAT files");
        bg.execute(() -> {
            List<DatImporter.ParsedDat> unknown = new ArrayList<>();
            StringBuilder report = new StringBuilder();
            for (Uri u : uris) {
                String name = Ui.displayName(this, u);
                busy.status(name);
                try (InputStream in = getContentResolver().openInputStream(u)) {
                    for (DatImporter.ParsedDat d : DatImporter.parse(in, name)) {
                        Systems.GameSystem s = Systems.forDatName(d.header);
                        if (s == null) {
                            unknown.add(d);
                            continue;
                        }
                        int n = GameDb.get(this).insertDat(d.fileName, d.header, s.id, d.entries);
                        report.append(s.name).append(": ").append(n).append(" entries\n");
                    }
                } catch (Exception e) {
                    report.append(name).append(": ").append(e.getMessage()).append('\n');
                }
            }
            busy.status("Matching your games…");
            int matched = Library.rematch(this);
            busy.dismiss();
            runOnUiThread(() -> {
                report.append("\n").append(matched).append(" game(s) newly identified.");
                new AlertDialog.Builder(this).setTitle("DAT import").setMessage(report.toString())
                        .setPositiveButton("OK", (d, w) -> askSystemFor(unknown, 0)).show();
                render();
            });
        });
    }

    /** For DATs whose header we don't recognise, ask which system they belong to. */
    private void askSystemFor(List<DatImporter.ParsedDat> dats, int i) {
        if (i >= dats.size()) return;
        DatImporter.ParsedDat d = dats.get(i);
        List<Systems.GameSystem> all = Systems.all();
        String[] names = new String[all.size()];
        for (int k = 0; k < names.length; k++) names[k] = all.get(k).name;
        new AlertDialog.Builder(this)
                .setTitle("Which system is \"" + (d.header != null ? d.header : d.fileName) + "\"?")
                .setItems(names, (dlg, w) -> bg.execute(() -> {
                    GameDb.get(this).insertDat(d.fileName, d.header, all.get(w).id, d.entries);
                    Library.rematch(this);
                    runOnUiThread(() -> {
                        render();
                        askSystemFor(dats, i + 1);
                    });
                }))
                .setNegativeButton("Skip", (dlg, w) -> askSystemFor(dats, i + 1))
                .show();
    }
}
