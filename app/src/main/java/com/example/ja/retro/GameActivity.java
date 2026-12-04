package com.example.ja.retro;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.hardware.input.InputManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.swordfish.libretrodroid.GLRetroView;
import com.swordfish.libretrodroid.GLRetroViewData;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.DateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class GameActivity extends AppCompatActivity implements VirtualGamepadView.Listener {

    public static final String EXTRA_GAME_ID = "game_id";
    private static final int SLOTS = 4;
    private static final long AUTOSAVE_MS = 60_000;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Integer, Integer> devicePorts = new HashMap<>();
    private final Map<Integer, boolean[]> triggerState = new HashMap<>();

    private FrameLayout root;
    private GLRetroView retroView;
    private VirtualGamepadView pad;
    private Game game;
    private Systems.GameSystem sys;
    private boolean fastForward;
    private boolean padForcedVisible;

    public static void start(Context c, Game g) {
        c.startActivity(new Intent(c, GameActivity.class).putExtra(EXTRA_GAME_ID, g.id));
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemBars();

        game = GameDb.get(this).game(getIntent().getLongExtra(EXTRA_GAME_ID, -1));
        sys = game == null ? null : Systems.byId(game.system);
        if (game == null || sys == null || !game.commercialVerified || !new File(game.path).exists()) {
            Toast.makeText(this, "Game file not found", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        setContentView(root);

        String missing = missingRequiredBios();
        if (missing != null) {
            new AlertDialog.Builder(this)
                    .setTitle("BIOS needed")
                    .setMessage(sys.name + " needs " + missing + " in:\n\n" + Paths.system(this)
                            + "\n\nImport it from BIOS, cores & DATs on the main screen.")
                    .setPositiveButton("Try anyway", (d, w) -> ensureCoreThenStart())
                    .setNegativeButton("Back", (d, w) -> finish())
                    .setCancelable(false)
                    .show();
        } else {
            ensureCoreThenStart();
        }
    }

    private String missingRequiredBios() {
        for (Systems.Bios bios : sys.bios)
            if (bios.required && !new File(Paths.system(this), bios.file).exists()) return bios.file;
        return null;
    }

    private void ensureCoreThenStart() {
        if (CoreManager.isInstalled(this, sys.core)) {
            startCore();
            return;
        }
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(true);
        TextView label = new TextView(this);
        label.setText("Downloading " + sys.core + " core (first launch only)…");
        label.setTextColor(0xFFFFFFFF);
        label.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
        lp.setMargins(80, 0, 80, 0);
        root.addView(bar, lp);
        FrameLayout.LayoutParams lp2 = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
        lp2.topMargin = 120;
        root.addView(label, lp2);
        io.execute(() -> {
            try {
                CoreManager.download(this, sys.core, (done, total) -> main.post(() -> {
                    if (total > 0) {
                        bar.setIndeterminate(false);
                        bar.setProgress((int) (done * 100 / total));
                    }
                }));
                main.post(() -> {
                    root.removeAllViews();
                    startCore();
                });
            } catch (IOException e) {
                main.post(() -> new AlertDialog.Builder(this)
                        .setTitle("Core download failed")
                        .setMessage(e.getMessage() + "\n\nCheck the network connection and try again. "
                                + "Cores come from buildbot.libretro.com.")
                        .setPositiveButton("OK", (d, w) -> finish())
                        .setCancelable(false)
                        .show());
            }
        });
    }

    private File sramFile() {
        return new File(Paths.saves(this), gameFileKey() + ".srm");
    }

    private File stateFile(int slot) {
        return new File(Paths.states(this, sys.id), gameFileKey() + ".state" + slot);
    }

    private String gameFileKey() {
        return game.sha1 != null && !game.sha1.isEmpty() ? game.sha1 : Paths.stripExt(new File(game.path).getName());
    }

    private void startCore() {
        GLRetroViewData data = new GLRetroViewData(this);
        data.setCoreFilePath(CoreManager.coreFile(this, sys.core).getAbsolutePath());
        data.setGameFilePath(game.path);
        data.setSystemDirectory(Paths.system(this).getAbsolutePath());
        data.setSavesDirectory(Paths.saves(this).getAbsolutePath());
        File srm = sramFile();
        if (srm.exists()) {
            try {
                data.setSaveRAMState(java.nio.file.Files.readAllBytes(srm.toPath()));
            } catch (IOException ignored) {
            }
        }

        retroView = new GLRetroView(this, data);
        getLifecycle().addObserver(retroView);
        root.addView(retroView, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        pad = new VirtualGamepadView(this, sys, this);
        root.addView(pad, new FrameLayout.LayoutParams(-1, -1));
        updatePadVisibility();
        ((InputManager) getSystemService(INPUT_SERVICE)).registerInputDeviceListener(deviceListener, main);

        GameDb.get(this).touch(game.id);
        main.postDelayed(autosave, AUTOSAVE_MS);
    }

    // ---------------- saving ----------------

    private final Runnable autosave = new Runnable() {
        @Override
        public void run() {
            if (game == null || !game.temporaryDownload) saveSram(null);
            main.postDelayed(this, AUTOSAVE_MS);
        }
    };

    private void saveSram(Runnable then) {
        if (retroView == null || (game != null && game.temporaryDownload)) {
            if (then != null) then.run();
            return;
        }
        GLRetroView v = retroView;
        io.execute(() -> {
            try {
                byte[] sram = v.serializeSRAM();
                if (sram != null && sram.length > 0) write(sramFile(), sram);
            } catch (Exception ignored) {
            }
            if (then != null) main.post(then);
        });
    }

    private static void write(File f, byte[] bytes) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
        }
        if (!tmp.renameTo(f)) throw new IOException("rename failed");
    }

    private void saveState(int slot) {
        GLRetroView v = retroView;
        io.execute(() -> {
            String msg;
            try {
                write(stateFile(slot), v.serializeState());
                msg = "Saved to slot " + slot;
            } catch (Exception e) {
                msg = "Save failed: " + e.getMessage();
            }
            String m = msg;
            main.post(() -> Toast.makeText(this, m, Toast.LENGTH_SHORT).show());
        });
    }

    private void loadState(int slot) {
        GLRetroView v = retroView;
        io.execute(() -> {
            String msg;
            try {
                byte[] bytes = java.nio.file.Files.readAllBytes(stateFile(slot).toPath());
                msg = v.unserializeState(bytes) ? "Loaded slot " + slot : "This core could not load the state";
            } catch (Exception e) {
                msg = "Load failed: " + e.getMessage();
            }
            String m = msg;
            main.post(() -> Toast.makeText(this, m, Toast.LENGTH_SHORT).show());
        });
    }

    // ---------------- menu ----------------

    @Override
    public void onMenu() {
        if (retroView == null) return;
        String[] items = {"Save state…", "Load state…", fastForward ? "Fast forward: ON" : "Fast forward: off",
                "Reset game", pad.getVisibility() == View.VISIBLE ? "Hide touch controls" : "Show touch controls", "Quit"};
        new AlertDialog.Builder(this)
                .setTitle(game.title)
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0: pickSlot(true); break;
                        case 1: pickSlot(false); break;
                        case 2:
                            fastForward = !fastForward;
                            retroView.setFrameSpeed(fastForward ? 3 : 1);
                            break;
                        case 3: retroView.reset(); break;
                        case 4:
                            padForcedVisible = pad.getVisibility() != View.VISIBLE;
                            pad.setVisibility(padForcedVisible ? View.VISIBLE : View.GONE);
                            break;
                        default: quit();
                    }
                })
                .setOnDismissListener(d -> hideSystemBars())
                .show();
    }

    private void pickSlot(boolean save) {
        String[] labels = new String[SLOTS];
        DateFormat fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
        for (int i = 0; i < SLOTS; i++) {
            File f = stateFile(i + 1);
            labels[i] = "Slot " + (i + 1) + (f.exists() ? "  —  " + fmt.format(new Date(f.lastModified())) : "  —  empty");
        }
        new AlertDialog.Builder(this)
                .setTitle(save ? "Save state" : "Load state")
                .setItems(labels, (d, which) -> {
                    if (save) saveState(which + 1);
                    else if (stateFile(which + 1).exists()) loadState(which + 1);
                })
                .setOnDismissListener(d -> hideSystemBars())
                .show();
    }

    private void quit() {
        main.removeCallbacks(autosave);
        saveSram(this::finish);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (retroView != null) onMenu();
        else super.onBackPressed();
    }

    @Override
    protected void onPause() {
        // Save before the GL thread is paused by the lifecycle observer.
        if (retroView != null && !isFinishing() && (game == null || !game.temporaryDownload)) saveSram(null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(autosave);
        ((InputManager) getSystemService(INPUT_SERVICE)).unregisterInputDeviceListener(deviceListener);
        super.onDestroy();
        if (game != null && game.temporaryDownload) {
            final File temporaryRom = new File(game.path);
            final long gameId = game.id;
            io.execute(() -> {
                temporaryRom.delete();
                GameDb.get(this).deleteGame(gameId);
            });
        }
        io.shutdown();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    private void hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        c.hide(WindowInsetsCompat.Type.systemBars());
        c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    }

    // ---------------- touch controls ----------------

    @Override
    public void onKey(int action, int keyCode) {
        if (retroView != null) retroView.sendKeyEvent(action, keyCode, 0);
    }

    @Override
    public void onMotion(int source, float x, float y) {
        if (retroView != null) retroView.sendMotionEvent(source, x, y, 0);
    }

    // ---------------- physical controllers (Bluetooth / USB) ----------------

    private final InputManager.InputDeviceListener deviceListener = new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int id) { updatePadVisibility(); }
        @Override public void onInputDeviceRemoved(int id) { devicePorts.remove(id); updatePadVisibility(); }
        @Override public void onInputDeviceChanged(int id) { updatePadVisibility(); }
    };

    private static boolean isGamepad(InputDevice d) {
        if (d == null || d.isVirtual()) return false;
        int s = d.getSources();
        return (s & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (s & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    private void updatePadVisibility() {
        if (pad == null || padForcedVisible) return;
        boolean any = false;
        for (int id : InputDevice.getDeviceIds()) if (isGamepad(InputDevice.getDevice(id))) any = true;
        pad.setVisibility(any ? View.GONE : View.VISIBLE);
    }

    private int portFor(int deviceId) {
        Integer p = devicePorts.get(deviceId);
        if (p == null) {
            p = devicePorts.size();
            devicePorts.put(deviceId, p);
        }
        return Math.min(p, 3);
    }

    private static boolean isPadKey(int k) {
        return KeyEvent.isGamepadButton(k) || k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN
                || k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (retroView != null && isGamepad(e.getDevice())) {
            int k = e.getKeyCode();
            if (k == KeyEvent.KEYCODE_BUTTON_MODE || (k == KeyEvent.KEYCODE_BACK && e.getAction() == KeyEvent.ACTION_UP)) {
                if (k == KeyEvent.KEYCODE_BUTTON_MODE && e.getAction() != KeyEvent.ACTION_UP) return true;
                onMenu();
                return true;
            }
            if (isPadKey(k) && e.getRepeatCount() == 0 && getWindow().getDecorView().hasWindowFocus()) {
                retroView.sendKeyEvent(e.getAction(), k, portFor(e.getDeviceId()));
                return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if (retroView != null && (e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                && e.getAction() == MotionEvent.ACTION_MOVE) {
            int port = portFor(e.getDeviceId());
            retroView.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD,
                    e.getAxisValue(MotionEvent.AXIS_HAT_X), e.getAxisValue(MotionEvent.AXIS_HAT_Y), port);
            retroView.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT,
                    e.getAxisValue(MotionEvent.AXIS_X), e.getAxisValue(MotionEvent.AXIS_Y), port);
            retroView.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT,
                    e.getAxisValue(MotionEvent.AXIS_Z), e.getAxisValue(MotionEvent.AXIS_RZ), port);
            // Analog triggers -> L2 / R2 buttons
            boolean[] st = triggerState.get(e.getDeviceId());
            if (st == null) triggerState.put(e.getDeviceId(), st = new boolean[2]);
            float lt = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
            float rt = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
            st[0] = trigger(st[0], lt, KeyEvent.KEYCODE_BUTTON_L2, port);
            st[1] = trigger(st[1], rt, KeyEvent.KEYCODE_BUTTON_R2, port);
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }

    private boolean trigger(boolean was, float value, int key, int port) {
        boolean now = value > 0.5f;
        if (now != was) retroView.sendKeyEvent(now ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, key, port);
        return now;
    }
}
