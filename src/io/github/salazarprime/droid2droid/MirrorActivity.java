package io.github.salazarprime.droid2droid;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;

/**
 * Shows one paired phone's screen across the whole display and passes touches back to it.
 * A small floating button holds the few controls that touch cannot reach.
 */
public final class MirrorActivity extends Activity implements SurfaceHolder.Callback {
    static final String EXTRA_DEVICE_ID = "device";

    private static final String TAG = "Droid2Droid";

    private static final String SERVER_ASSET = "scrcpy-server.jar";
    private static final int CONNECT_TIMEOUT_MS = 4_000;
    private static final int REDISCOVERY_TIMEOUT_MS = 5_000;
    private static final int MAX_VIDEO_SIDE = 2560;

    private DeviceStore store;
    private DeviceStore.Device device;
    private FrameLayout stage;
    private SurfaceView surface;
    private LinearLayout statusPanel;
    private TextView statusText;
    private TextView retryButton;
    private Ui ui;
    private FloatingButton controls;
    private Worker worker;
    private boolean surfaceReady;
    private boolean remoteScreenOff;
    /** Set while input can be delivered; read on the UI thread, written by the worker. */
    private volatile ScrcpySession session;
    private volatile int videoWidth;
    private volatile int videoHeight;

    static Intent intent(Context context, DeviceStore.Device device) {
        return new Intent(context, MirrorActivity.class).putExtra(EXTRA_DEVICE_ID, device.id());
    }

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        // This screen is dark whatever the phone's setting, so the picture is never framed in white.
        Configuration night = new Configuration();
        night.uiMode = Configuration.UI_MODE_NIGHT_YES;
        applyOverrideConfiguration(night);
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new DeviceStore(this);
        device = store.find(getIntent().getStringExtra(EXTRA_DEVICE_ID));
        if (device == null) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ui = new Ui(this);
        setContentView(buildLayout());
        hideSystemBars();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    // ---- layout ----

    private View buildLayout() {
        stage = new FrameLayout(this);
        stage.setBackgroundColor(0xFF000000);
        surface = new SurfaceView(this);
        surface.setContentDescription(getString(R.string.picture));
        surface.getHolder().addCallback(this);
        stage.addView(surface, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        stage.addView(buildStatusPanel(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        // Last, so it stays on top: it is also the way out when the status panel is showing.
        controls = new FloatingButton(this, R.drawable.ic_more, getString(R.string.controls));
        controls.setOnClickListener(this::showControls);
        stage.addView(controls, new FrameLayout.LayoutParams(controls.size(), controls.size()));
        stage.setOnTouchListener((view, event) -> onStageTouch(event));
        stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) {
                fitVideo();
                controls.place();
            }
        });
        return stage;
    }

    private View buildStatusPanel() {
        statusPanel = new LinearLayout(this);
        statusPanel.setOrientation(LinearLayout.VERTICAL);
        statusPanel.setGravity(Gravity.CENTER);
        statusPanel.setBackgroundColor(ui.canvas);
        statusPanel.setClickable(true);
        int margin = Ui.dp(this, 32);
        statusPanel.setPadding(margin, margin, margin, margin);
        statusText = ui.text("", 16, ui.ink);
        statusText.setGravity(Gravity.CENTER);
        statusText.setLineSpacing(Ui.dp(this, 4), 1f);
        statusPanel.addView(statusText);
        retryButton = ui.button(getString(R.string.retry), true);
        retryButton.setOnClickListener(view -> restartSession());
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        retryParams.topMargin = Ui.dp(this, 24);
        statusPanel.addView(retryButton, retryParams);
        return statusPanel;
    }

    private void showControls(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, R.string.remote_power);
        menu.getMenu().add(0, 2, 0, R.string.remote_volume_up);
        menu.getMenu().add(0, 3, 0, R.string.remote_volume_down);
        menu.getMenu().add(0, 4, 0, R.string.remote_rotate);
        menu.getMenu().add(0, 5, 0, remoteScreenOff ? R.string.remote_screen_on : R.string.remote_screen_off);
        menu.getMenu().add(0, 6, 0, R.string.stop_mirroring);
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    pressKey(ControlMessages.KEYCODE_POWER);
                    break;
                case 2:
                    pressKey(ControlMessages.KEYCODE_VOLUME_UP);
                    break;
                case 3:
                    pressKey(ControlMessages.KEYCODE_VOLUME_DOWN);
                    break;
                case 4:
                    send(ControlMessages.rotate());
                    break;
                case 5:
                    if (session != null) {
                        remoteScreenOff = !remoteScreenOff;
                        send(ControlMessages.displayPower(!remoteScreenOff));
                    }
                    break;
                default:
                    finish();
                    break;
            }
            return true;
        });
        menu.show();
    }

    /**
     * Gives the picture the whole display: no status or navigation bar, and laid out
     * edge to edge so the room they leave is used. The theme extends this to the strip
     * beside a camera cutout.
     */
    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller == null) return;
            controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    /** Sizes the picture to the largest rectangle of the video's shape that fits the stage. */
    private void fitVideo() {
        int width = videoWidth;
        int height = videoHeight;
        int available = stage.getWidth();
        int availableHeight = stage.getHeight();
        if (width <= 0 || height <= 0 || available <= 0 || availableHeight <= 0) return;
        float scale = Math.min(available / (float) width, availableHeight / (float) height);
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) surface.getLayoutParams();
        int fittedWidth = Math.max(1, Math.round(width * scale));
        int fittedHeight = Math.max(1, Math.round(height * scale));
        if (params.width != fittedWidth || params.height != fittedHeight) {
            params.width = fittedWidth;
            params.height = fittedHeight;
            surface.setLayoutParams(params);
        }
    }

    // ---- input ----

    private void send(byte[] message) {
        ScrcpySession current = session;
        if (current != null) current.send(message);
    }

    private void pressKey(int keyCode) {
        send(ControlMessages.key(ControlMessages.ACTION_DOWN, keyCode, 0, 0));
        send(ControlMessages.key(ControlMessages.ACTION_UP, keyCode, 0, 0));
    }

    /**
     * Forwards fingers to the other phone. Touches in the black margins are pinned to the
     * nearest edge of the picture, so that phone's own edge gestures are easy to start.
     */
    private boolean onStageTouch(MotionEvent event) {
        if (session == null) return true;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                sendTouch(ControlMessages.ACTION_DOWN, event, event.getActionIndex());
                break;
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getPointerCount(); i++) sendTouch(ControlMessages.ACTION_MOVE, event, i);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                sendTouch(ControlMessages.ACTION_UP, event, event.getActionIndex());
                break;
            case MotionEvent.ACTION_CANCEL:
                for (int i = 0; i < event.getPointerCount(); i++) sendTouch(ControlMessages.ACTION_UP, event, i);
                break;
            default:
                break;
        }
        return true;
    }

    private void sendTouch(int action, MotionEvent event, int index) {
        int width = videoWidth;
        int height = videoHeight;
        int shownWidth = surface.getWidth();
        int shownHeight = surface.getHeight();
        if (width <= 0 || height <= 0 || shownWidth <= 0 || shownHeight <= 0) return;
        float x = (event.getX(index) - surface.getLeft()) * width / shownWidth;
        float y = (event.getY(index) - surface.getTop()) * height / shownHeight;
        int clampedX = Math.max(0, Math.min(width - 1, Math.round(x)));
        int clampedY = Math.max(0, Math.min(height - 1, Math.round(y)));
        send(ControlMessages.touch(action, event.getPointerId(index), clampedX, clampedY, width, height));
    }

    /**
     * Keys from a keyboard attached to this phone go to the other phone. This phone keeps
     * Back, its own volume keys and the system's keys.
     */
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        boolean local = keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
                || event.isSystem();
        if (local || session == null) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN || event.getAction() == KeyEvent.ACTION_UP) {
            send(ControlMessages.key(event.getAction() == KeyEvent.ACTION_DOWN ? ControlMessages.ACTION_DOWN
                    : ControlMessages.ACTION_UP, keyCode, event.getRepeatCount(), event.getMetaState()));
        }
        return true;
    }

    // ---- session lifecycle: tied to the surface, which exists only while visible ----

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        startSession();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        stopSession();
    }

    @Override protected void onDestroy() {
        stopSession();
        super.onDestroy();
    }

    private void startSession() {
        if (worker != null || !surfaceReady || device == null) return;
        showStatus(getString(R.string.connecting_to, device.name), false);
        worker = new Worker(surface.getHolder().getSurface());
        worker.start();
    }

    /** Ends the session and waits briefly, so the decoder is off the surface before it is destroyed. */
    private void stopSession() {
        Worker stopping = worker;
        worker = null;
        session = null;
        if (stopping == null) return;
        stopping.cancel();
        try {
            stopping.join(1_500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void restartSession() {
        stopSession();
        DeviceStore.Device latest = store.find(device.id());
        if (latest != null) device = latest;
        startSession();
    }

    private void showStatus(String message, boolean failed) {
        statusText.setText(message);
        statusText.setTextColor(failed ? ui.danger : ui.ink);
        retryButton.setVisibility(failed ? View.VISIBLE : View.GONE);
        statusPanel.setVisibility(View.VISIBLE);
    }

    private final class Worker extends Thread {
        private final Surface target;
        private volatile boolean cancelled;
        private volatile AdbConnection adb;

        Worker(Surface target) {
            super("mirror-session");
            this.target = target;
        }

        void cancel() {
            cancelled = true;
            AdbConnection open = adb;
            // Closing the socket is what unblocks a thread waiting for the next frame.
            if (open != null) open.close();
            interrupt();
        }

        @Override public void run() {
            ScrcpySession started = null;
            VideoDecoder decoder = new VideoDecoder(target);
            try {
                AdbKey key = DeviceStore.identity(MirrorActivity.this);
                adb = connect(key);
                if (cancelled) return;
                String model = adb.bannerProperty("ro.product.model");
                if (model != null && !model.isEmpty() && !model.equals(device.name)) {
                    device.name = model;
                    store.save(device);
                }
                status(getString(R.string.starting_mirror, device.name));

                byte[] server;
                try (InputStream asset = getAssets().open(SERVER_ASSET)) {
                    server = AdbSync.readAll(asset);
                }
                ScrcpySession.Options options = new ScrcpySession.Options();
                options.maxSize = localLongestSide();
                options.audio = device.audio;
                started = ScrcpySession.start(adb, server, options);
                if (cancelled) return;
                if (started.videoCodec != ScrcpySession.CODEC_H264) {
                    throw new IOException(getString(R.string.error_unexpected_video));
                }
                if (started.hasAudio()) {
                    AudioPlayer.start(started, () -> runOnUiThread(() -> Toast.makeText(MirrorActivity.this,
                            R.string.audio_unavailable, Toast.LENGTH_LONG).show()));
                }

                ScrcpySession.Packet packet = new ScrcpySession.Packet();
                boolean shown = false;
                while (!cancelled) {
                    started.readVideoPacket(packet);
                    if (packet.config) {
                        H264Sps sps = H264Sps.find(packet.data, packet.length);
                        int width = sps != null ? sps.width : started.width;
                        int height = sps != null ? sps.height : started.height;
                        decoder.configure(packet.data, packet.length, width, height);
                        videoWidth = width;
                        videoHeight = height;
                        ScrcpySession ready = started;
                        boolean first = !shown;
                        shown = true;
                        runOnUiThread(() -> {
                            if (worker != this) return;
                            fitVideo();
                            if (first) {
                                session = ready;
                                statusPanel.setVisibility(View.GONE);
                            }
                        });
                    } else {
                        decoder.decode(packet);
                    }
                }
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                if (!cancelled) {
                    Log.w(TAG, "Mirror session ended", e);
                    fail(describe(e));
                }
            } finally {
                // cancel() interrupts this thread; the cleanup below must still wait properly.
                Thread.interrupted();
                decoder.release();
                if (started != null) started.close();
                AdbConnection open = adb;
                if (open != null) open.close();
            }
        }

        /**
         * Wireless debugging moves to a new port each time it is switched on, so when the
         * saved address does not answer, look the phone up by its identity and try there.
         */
        private AdbConnection connect(AdbKey key) throws IOException {
            AdbConnection.ApprovalListener approval = () -> status(getString(R.string.approve_prompt, device.name));
            try {
                return AdbConnection.connect(device.host, device.port, key, DeviceStore.identityName(),
                        CONNECT_TIMEOUT_MS, approval);
            } catch (AdbConnection.NotAuthorizedException e) {
                throw e;
            } catch (IOException unreachable) {
                if (device.guid == null || cancelled) throw unreachable;
                status(getString(R.string.looking_for, device.name));
                Discovery.Reached reached;
                try {
                    reached = Discovery.reach(MirrorActivity.this, device.guid, device.host, device.port, key,
                            DeviceStore.identityName(), CONNECT_TIMEOUT_MS, REDISCOVERY_TIMEOUT_MS, approval);
                } catch (InterruptedException stopped) {
                    throw unreachable;
                }
                if (reached == null) throw unreachable;
                device.host = reached.at.host;
                device.port = reached.at.port;
                store.save(device);
                return reached.adb;
            }
        }

        private void status(String message) {
            runOnUiThread(() -> {
                if (worker == this) showStatus(message, false);
            });
        }

        private void fail(String message) {
            runOnUiThread(() -> {
                if (worker != this) return;
                session = null;
                showStatus(message, true);
            });
        }

        private String describe(Exception e) {
            if (e instanceof AdbConnection.NotAuthorizedException) {
                return getString(device.guid != null ? R.string.error_not_paired : R.string.error_not_approved,
                        device.name);
            }
            if (e instanceof ConnectException || e instanceof SocketTimeoutException
                    || e instanceof NoRouteToHostException || e instanceof UnknownHostException) {
                return getString(R.string.error_unreachable, device.name);
            }
            if (session != null) return getString(R.string.error_lost, device.name);
            String message = e.getMessage();
            return getString(R.string.error_generic, device.name)
                    + (message != null && !message.isEmpty() ? "\n\n" + message : "");
        }
    }

    /** The longest side of this phone's screen: there is no point receiving more pixels than it can show. */
    @SuppressWarnings("deprecation")
    private int localLongestSide() {
        int longest;
        if (Build.VERSION.SDK_INT >= 30) {
            Rect bounds = getWindowManager().getMaximumWindowMetrics().getBounds();
            longest = Math.max(bounds.width(), bounds.height());
        } else {
            android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
            getWindowManager().getDefaultDisplay().getRealMetrics(metrics);
            longest = Math.max(metrics.widthPixels, metrics.heightPixels);
        }
        return Math.min(MAX_VIDEO_SIDE, (longest + 7) / 8 * 8);
    }
}
