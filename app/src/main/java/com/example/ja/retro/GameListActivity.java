package com.example.ja.retro;

import android.app.AlertDialog;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

/** Box-art grid of the games for one system. */
public final class GameListActivity extends AppCompatActivity {

    private Systems.GameSystem sys;
    private List<Game> games = new ArrayList<>();
    private GamesAdapter adapter;
    private TextView empty;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sys = Systems.byId(getIntent().getStringExtra("system"));
        if (sys == null) {
            finish();
            return;
        }
        setTitle(sys.name);

        GridView grid = new GridView(this);
        grid.setColumnWidth(Ui.dp(this, 140));
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setVerticalSpacing(Ui.dp(this, 8));
        grid.setHorizontalSpacing(Ui.dp(this, 8));
        grid.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        adapter = new GamesAdapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, pos, id) -> GameActivity.start(this, games.get(pos)));
        grid.setOnItemLongClickListener((p, v, pos, id) -> {
            showInfo(games.get(pos));
            return true;
        });

        empty = Ui.text(this, "No " + sys.name + " games yet.\n\nUse ⋮ → Import games, or the Internet Archive "
                + "browser. Files can also be copied to:\n" + Paths.roms(this, sys.id), 15, 0xFFAAAAAA);
        empty.setGravity(Gravity.CENTER);
        grid.setEmptyView(empty);

        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.addView(grid);
        root.addView(empty);
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    private void reload() {
        Executors.newSingleThreadExecutor().execute(() -> {
            List<Game> g = GameDb.get(this).games(sys.id);
            runOnUiThread(() -> {
                games = g;
                adapter.notifyDataSetChanged();
            });
        });
    }

    private void showInfo(Game g) {
        String msg = "File: " + new File(g.path).getName() + "\nSize: " + Ui.size(g.size)
                + "\nCRC32: " + (g.crc == null ? "—" : g.crc)
                + "\nDAT match: " + (g.matchName == null ? "none (import a DAT to identify)" : g.matchName);
        new AlertDialog.Builder(this)
                .setTitle(g.title)
                .setMessage(msg)
                .setPositiveButton("Play", (d, w) -> GameActivity.start(this, g))
                .setNeutralButton("Delete", (d, w) -> new AlertDialog.Builder(this)
                        .setMessage("Delete " + new File(g.path).getName() + " from this phone?")
                        .setPositiveButton("Delete", (d2, w2) -> {
                            new File(g.path).delete();
                            GameDb.get(this).deletePath(g.path);
                            reload();
                        })
                        .setNegativeButton("Cancel", null)
                        .show())
                .setNegativeButton("Close", null)
                .show();
    }

    private final class GamesAdapter extends BaseAdapter {
        @Override public int getCount() { return games.size(); }
        @Override public Object getItem(int i) { return games.get(i); }
        @Override public long getItemId(int i) { return games.get(i).id; }

        @Override
        public View getView(int pos, View convert, ViewGroup parent) {
            LinearLayout cell = (LinearLayout) convert;
            if (cell == null) {
                cell = new LinearLayout(GameListActivity.this);
                cell.setOrientation(LinearLayout.VERTICAL);
                ImageView img = new ImageView(GameListActivity.this);
                img.setScaleType(ImageView.ScaleType.FIT_CENTER);
                img.setBackgroundColor(0xFF1E1E24);
                img.setAdjustViewBounds(false);
                cell.addView(img, new LinearLayout.LayoutParams(-1, Ui.dp(GameListActivity.this, 170)));
                TextView t = new TextView(GameListActivity.this);
                t.setMaxLines(2);
                t.setTextColor(0xFFFFFFFF);
                t.setTextSize(13);
                cell.addView(t);
                TextView tags = new TextView(GameListActivity.this);
                tags.setSingleLine(true);
                tags.setTextColor(0xFF888888);
                tags.setTextSize(11);
                cell.addView(tags);
            }
            Game g = games.get(pos);
            ArtLoader.get(GameListActivity.this).load((ImageView) cell.getChildAt(0), g);
            ((TextView) cell.getChildAt(1)).setText(g.title);
            ((TextView) cell.getChildAt(2)).setText(Library.tags(g.matchName));
            return cell;
        }
    }
}
