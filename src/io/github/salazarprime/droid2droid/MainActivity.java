package io.github.salazarprime.droid2droid;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Lists the phones that can be mirrored and walks through pairing a new one. */
public final class MainActivity extends Activity {
    private static final int LEGACY_ADB_PORT = 5555;
    private static final int NETWORK_TIMEOUT_MS = 8_000;
    private static final int CONNECT_TIMEOUT_MS = 4_000;
    private static final int CONNECT_SERVICE_WAIT_MS = 5_000;
    private static final int UNSAVED_SEARCH_MS = 3_000;

    private final ExecutorService background = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private DeviceStore store;
    private Discovery discovery;
    private LinearLayout list;
    private Ui ui;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new DeviceStore(this);
        discovery = new Discovery(this, this::render);
        ui = new Ui(this);
        setContentView(buildLayout());
        // Creating the key can take a second on first launch; do it before it is needed.
        background.execute(() -> {
            try {
                DeviceStore.identity(this);
            } catch (IOException | GeneralSecurityException reportedWhenUsed) {
                // Pairing or connecting reports the problem with context.
            }
        });
    }

    @Override protected void onStart() {
        super.onStart();
        discovery.start();
        render();
    }

    @Override protected void onStop() {
        discovery.stop();
        super.onStop();
    }

    @Override protected void onDestroy() {
        background.shutdownNow();
        super.onDestroy();
    }

    // ---- layout ----

    private View buildLayout() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setFitsSystemWindows(true);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int side = Ui.dp(this, 20);
        page.setPadding(side, Ui.dp(this, 28), side, Ui.dp(this, 28));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.mipmap.ic_launcher);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams markParams = new LinearLayout.LayoutParams(Ui.dp(this, 52), Ui.dp(this, 52));
        markParams.setMarginEnd(Ui.dp(this, 14));
        header.addView(mark, markParams);
        TextView title = ui.text(getString(R.string.app_name), 30, ui.ink);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.addView(title);
        page.addView(header);
        TextView subtitle = ui.text(getString(R.string.tagline), 15, ui.inkSecondary);
        subtitle.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 12));
        page.addView(subtitle);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        page.addView(list);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, Ui.dp(this, 20), 0, 0);
        TextView pair = ui.button(getString(R.string.pair_manually), false);
        pair.setOnClickListener(view -> showManualPairing());
        TextView address = ui.button(getString(R.string.add_by_address), false);
        address.setOnClickListener(view -> showAddByAddress());
        LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        first.setMarginEnd(Ui.dp(this, 10));
        actions.addView(pair, first);
        actions.addView(address, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(actions);

        scroll.addView(page);
        return scroll;
    }

    /** Rebuilds the list from the saved phones and whatever is currently advertised on the Wi-Fi. */
    private void render() {
        list.removeAllViews();
        List<DeviceStore.Device> saved = store.all();
        Set<String> savedGuids = new LinkedHashSet<>();
        if (!saved.isEmpty()) addHeading(R.string.heading_saved);
        for (DeviceStore.Device device : saved) {
            List<Discovery.Service> places = device.guid != null
                    ? discovery.candidates(Discovery.CONNECT, device.guid) : new ArrayList<>();
            if (device.guid != null) savedGuids.add(device.guid);
            boolean seen = !places.isEmpty();
            boolean known = false;
            for (Discovery.Service place : places) known |= place.isAt(device.host, device.port);
            if (seen && !known) {
                // It moved: a new address from the router, or a new port since Wireless debugging restarted.
                device.host = places.get(0).host;
                device.port = places.get(0).port;
                store.save(device);
            }
            String detail;
            if (seen) {
                detail = getString(R.string.device_nearby, device.host);
            } else if (device.guid != null) {
                detail = getString(R.string.device_not_seen);
            } else {
                detail = device.host + ":" + device.port;
            }
            if (device.audio) detail += getString(R.string.device_sound_suffix);
            View row = addRow(device.name, detail, seen || device.guid == null, seen);
            row.setOnClickListener(view -> startActivity(MirrorActivity.intent(this, device)));
            row.setOnLongClickListener(view -> {
                showDeviceOptions(device);
                return true;
            });
        }

        // Phones that are advertising but not saved: pairing ones first, they are waiting for a code.
        Set<String> listed = new LinkedHashSet<>();
        List<Discovery.Service> fresh = new ArrayList<>();
        for (Discovery.Service service : discovery.services(Discovery.PAIRING)) {
            if (listed.add(service.name)) fresh.add(service);
        }
        for (Discovery.Service service : discovery.services(Discovery.CONNECT)) {
            if (!savedGuids.contains(service.name) && listed.add(service.name)) fresh.add(service);
        }
        if (!fresh.isEmpty()) addHeading(R.string.heading_nearby);
        for (Discovery.Service service : fresh) {
            if (service.type.equals(Discovery.PAIRING)) {
                View row = addRow(getString(R.string.nearby_pairing_title, service.host),
                        getString(R.string.nearby_pairing_detail), true, true);
                row.setOnClickListener(view -> showCodeDialog(service));
            } else {
                View row = addRow(getString(R.string.nearby_connect_title, service.host),
                        getString(R.string.nearby_connect_detail), false, false);
                row.setOnClickListener(view -> tryUnsaved(service));
            }
        }

        addHeading(saved.isEmpty() ? R.string.heading_setup : R.string.heading_add_another);
        TextView steps = ui.text(getString(R.string.setup_steps), 15, ui.inkSecondary);
        steps.setLineSpacing(Ui.dp(this, 5), 1f);
        steps.setBackground(ui.card(ui.field, 20));
        int padding = Ui.dp(this, 18);
        steps.setPadding(padding, padding, padding, padding);
        list.addView(steps);
        if (!saved.isEmpty()) {
            TextView hint = ui.text(getString(R.string.long_press_hint), 13, ui.inkSecondary);
            hint.setPadding(Ui.dp(this, 4), Ui.dp(this, 12), 0, 0);
            list.addView(hint);
        }
    }

    private void addHeading(int text) {
        TextView heading = ui.text(getString(text), 13, ui.mint);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setAllCaps(true);
        heading.setLetterSpacing(0.08f);
        heading.setPadding(Ui.dp(this, 4), Ui.dp(this, 22), 0, Ui.dp(this, 10));
        list.addView(heading);
    }

    /** {@code ready} rows can be opened; {@code live} ones are on the Wi-Fi right now and get the gold mark. */
    private View addRow(String title, String detail, boolean ready, boolean live) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setBackground(ui.card(ready ? ui.surface : ui.field, 20));
        int padding = Ui.dp(this, 18);
        row.setPadding(padding, Ui.dp(this, 16), padding, Ui.dp(this, 16));
        row.setClickable(true);
        row.setFocusable(true);
        TextView name = ui.text(title, 18, ui.ink);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        row.addView(name);
        TextView second = ui.text(detail, 14, ready ? ui.mint : ui.inkSecondary);
        if (live) {
            second.setCompoundDrawablesRelativeWithIntrinsicBounds(ui.dot(ui.gold, 8), null, null, null);
            second.setCompoundDrawablePadding(Ui.dp(this, 8));
        }
        second.setPadding(0, Ui.dp(this, 3), 0, 0);
        row.addView(second);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = Ui.dp(this, 10);
        list.addView(row, params);
        return row;
    }

    // ---- saved phones ----

    private void showDeviceOptions(DeviceStore.Device device) {
        String sound = getString(device.audio ? R.string.option_sound_off : R.string.option_sound_on);
        new AlertDialog.Builder(this)
                .setTitle(device.name)
                .setItems(new CharSequence[]{sound, getString(R.string.option_forget)}, (dialog, which) -> {
                    if (which == 0) {
                        device.audio = !device.audio;
                        store.save(device);
                    } else {
                        store.remove(device.id());
                    }
                    render();
                })
                .show();
    }

    private void saveAndOpen(String guid, String name, String host, int port) {
        DeviceStore.Device device = new DeviceStore.Device();
        device.guid = guid;
        device.name = name;
        device.host = host;
        device.port = port;
        DeviceStore.Device existing = store.find(device.id());
        if (existing != null) device.audio = existing.audio;
        store.save(device);
        render();
        startActivity(MirrorActivity.intent(this, device));
    }

    // ---- pairing ----

    /** The usual path: the other phone's pairing dialog was found on the Wi-Fi, only the code is needed. */
    private void showCodeDialog(Discovery.Service pairing) {
        EditText code = field(R.string.hint_code, InputType.TYPE_CLASS_NUMBER, 6);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.pair_title)
                .setMessage(R.string.pair_message)
                .setView(form(code))
                .setPositiveButton(R.string.pair_action, (d, which) ->
                        pair(pairing.host, pairing.port, code.getText().toString().trim(), 0))
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        showWithKeyboard(dialog, code);
    }

    /** For networks that block discovery: every value is typed in from the other phone's screen. */
    private void showManualPairing() {
        EditText host = field(R.string.hint_ip, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 64);
        EditText pairingPort = field(R.string.hint_pairing_port, InputType.TYPE_CLASS_NUMBER, 5);
        EditText code = field(R.string.hint_code, InputType.TYPE_CLASS_NUMBER, 6);
        EditText connectPort = field(R.string.hint_connect_port, InputType.TYPE_CLASS_NUMBER, 5);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.pair_manually)
                .setMessage(R.string.pair_manual_message)
                .setView(form(host, pairingPort, code, connectPort))
                .setPositiveButton(R.string.pair_action, (d, which) -> {
                    int port = number(pairingPort);
                    int connect = number(connectPort);
                    String address = host.getText().toString().trim();
                    if (address.isEmpty() || port <= 0 || connect <= 0) {
                        showMessage(R.string.pair_manually, getString(R.string.error_fill_in));
                        return;
                    }
                    pair(address, port, code.getText().toString().trim(), connect);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        showWithKeyboard(dialog, host);
    }

    /**
     * Pairs, then finds where to connect: the port given by hand, or the connect service
     * the same phone advertises.
     */
    private void pair(String host, int pairingPort, String code, int manualConnectPort) {
        if (code.length() != 6) {
            showMessage(R.string.pair_title, getString(R.string.error_code_length));
            return;
        }
        AlertDialog progress = showProgress(getString(R.string.pairing_progress));
        background.execute(() -> {
            String guid;
            try {
                guid = AdbPairing.pair(host, pairingPort, code, DeviceStore.identity(this),
                        DeviceStore.identityName(), NETWORK_TIMEOUT_MS);
            } catch (AdbPairing.WrongCodeException e) {
                finish(progress, R.string.pair_title, getString(R.string.error_wrong_code));
                return;
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                finish(progress, R.string.pair_title, getString(R.string.error_pairing_unreachable));
                return;
            }
            if (manualConnectPort > 0) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    progress.dismiss();
                    saveAndOpen(guid, getString(R.string.default_device_name), host, manualConnectPort);
                });
                return;
            }
            if (!openAdvertised(progress, guid, CONNECT_SERVICE_WAIT_MS)) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    progress.dismiss();
                    askConnectPort(guid, host);
                });
            }
        });
    }

    /**
     * Connects to a phone wherever it is advertised and, if that works, saves it and
     * opens its mirror. Background thread; false means nothing was opened.
     */
    private boolean openAdvertised(AlertDialog progress, String guid, long searchMs) {
        try {
            Discovery.Reached reached = Discovery.reach(this, guid, null, 0, DeviceStore.identity(this),
                    DeviceStore.identityName(), CONNECT_TIMEOUT_MS, searchMs, null);
            if (reached == null) return false;
            String model = reached.adb.bannerProperty("ro.product.model");
            reached.adb.close();
            main.post(() -> {
                if (isDestroyed()) return;
                progress.dismiss();
                saveAndOpen(guid, model != null && !model.isEmpty() ? model : getString(R.string.default_device_name),
                        reached.at.host, reached.at.port);
            });
            return true;
        } catch (InterruptedException closing) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    /** Paired, but the phone's connect service was not seen: the port is on its Wireless debugging screen. */
    private void askConnectPort(String guid, String host) {
        EditText port = field(R.string.hint_connect_port, InputType.TYPE_CLASS_NUMBER, 5);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.paired_title)
                .setMessage(getString(R.string.paired_need_port, host))
                .setView(form(port))
                .setPositiveButton(R.string.connect_action, (d, which) -> {
                    if (number(port) > 0) {
                        saveAndOpen(guid, getString(R.string.default_device_name), host, number(port));
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        showWithKeyboard(dialog, port);
    }

    // ---- connecting without pairing ----

    /** A phone seen on the Wi-Fi that is not in the list: it may already trust this app's key. */
    private void tryUnsaved(Discovery.Service service) {
        AlertDialog progress = showProgress(getString(R.string.checking_progress));
        background.execute(() -> {
            if (!openAdvertised(progress, service.name, UNSAVED_SEARCH_MS)) {
                finish(progress, R.string.heading_setup, getString(R.string.error_needs_pairing));
            }
        });
    }

    /** A fixed address: the older "adb tcpip" mode, or a Wireless debugging port typed in by hand. */
    private void showAddByAddress() {
        EditText host = field(R.string.hint_ip, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 64);
        EditText port = field(R.string.hint_port, InputType.TYPE_CLASS_NUMBER, 5);
        port.setText(String.valueOf(LEGACY_ADB_PORT));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.add_by_address)
                .setMessage(R.string.add_by_address_message)
                .setView(form(host, port))
                .setPositiveButton(R.string.connect_action, (d, which) -> {
                    String address = host.getText().toString().trim();
                    if (address.isEmpty() || number(port) <= 0) {
                        showMessage(R.string.add_by_address, getString(R.string.error_fill_in));
                        return;
                    }
                    connectByAddress(address, number(port));
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        showWithKeyboard(dialog, host);
    }

    private void connectByAddress(String host, int port) {
        AlertDialog progress = showProgress(getString(R.string.checking_progress));
        background.execute(() -> {
            AdbConnection.ApprovalListener approval = () -> main.post(() -> {
                if (!isDestroyed()) progress.setMessage(getString(R.string.approve_prompt_generic));
            });
            try (AdbConnection adb = AdbConnection.connect(host, port, DeviceStore.identity(this),
                    DeviceStore.identityName(), NETWORK_TIMEOUT_MS, approval)) {
                String model = adb.bannerProperty("ro.product.model");
                main.post(() -> {
                    if (isDestroyed()) return;
                    progress.dismiss();
                    saveAndOpen(null, model != null ? model : host, host, port);
                });
            } catch (AdbConnection.NotAuthorizedException e) {
                finish(progress, R.string.add_by_address, getString(R.string.error_address_not_authorized));
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                finish(progress, R.string.add_by_address, getString(R.string.error_address_unreachable, host, port));
            }
        });
    }

    // ---- dialog helpers ----

    private EditText field(int hint, int inputType, int maxLength) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setInputType(inputType);
        field.setSingleLine(true);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(maxLength)});
        return field;
    }

    private View form(EditText... fields) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int side = Ui.dp(this, 20);
        form.setPadding(side, Ui.dp(this, 4), side, 0);
        for (EditText field : fields) form.addView(field);
        return form;
    }

    private static int number(EditText field) {
        try {
            int value = Integer.parseInt(field.getText().toString().trim());
            return value > 0 && value <= 65535 ? value : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void showWithKeyboard(AlertDialog dialog, EditText first) {
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        dialog.show();
        first.requestFocus();
    }

    private AlertDialog showProgress(String message) {
        AlertDialog dialog = new AlertDialog.Builder(this).setMessage(message).setCancelable(false).create();
        dialog.show();
        TextView text = dialog.findViewById(android.R.id.message);
        if (text != null) text.setGravity(Gravity.CENTER);
        return dialog;
    }

    private void showMessage(int title, String message) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setPositiveButton(android.R.string.ok, null).show();
    }

    /** Ends a background step that failed: closes its progress dialog and explains. */
    private void finish(AlertDialog progress, int title, String message) {
        main.post(() -> {
            if (isDestroyed()) return;
            progress.dismiss();
            showMessage(title, message);
        });
    }
}
