package dev.mobilewebdav;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.AdapterView;
import dev.mobilewebdav.core.ShareServer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int PICK_TREE = 10, NOTIFICATIONS = 11;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private ShareConfig config;
    private Ui ui;
    private LinearLayout setupPage, sharingPage, folderList, devices, disabledDevices, addressList;
    private ScrollView scroll;
    private TextView state, error, accountName, accountPassword, connectedTitle, disabledTitle;
    private Ui.TrafficTable statistics;
    private EditText username, password, port, mountPort;
    private Spinner protocol;
    private ShareConfig.Protocol selectedProtocol;
    private TextView protocolNote, connectionNote;
    private LinearLayout credentials;
    private Button toggle, select;
    private ImageButton revealPassword;
    private boolean showSharingPassword;
    private boolean selecting, sharingVisible, pendingStart;
    private String pendingWriteId;
    private String deviceRows = "";
    private String networkRows = "";
    private final Runnable tick = new Runnable() {
        @Override public void run() { render(); handler.postDelayed(this, 1000); }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        config = ShareConfig.load(this);
        if (saved != null) pendingWriteId = saved.getString("pendingWriteId");
        ServerState.restoreAccess(this);
        ui = new Ui(this);
        buildUi();
    }
    static void applyInsets(View view) {
        view.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
    }
    private void buildUi() {
        LinearLayout root = ui.column();
        applyInsets(root);
        LinearLayout header = ui.column();
        header.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(12));
        header.setBackgroundColor(ui.card);
        LinearLayout titleRow = ui.row();
        titleRow.setMinimumHeight(ui.dp(52));
        LinearLayout titleText = ui.column(); titleText.setId(R.id.header_text);
        String appName = getString(R.string.app_name);
        SpannableString title = new SpannableString(appName + " " + BuildConfig.VERSION_NAME);
        title.setSpan(new StyleSpan(Typeface.BOLD), 0, appName.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        title.setSpan(new RelativeSizeSpan(12f / 22), appName.length() + 1, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        title.setSpan(new ForegroundColorSpan(ui.muted), appName.length() + 1, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView brand = ui.text("", 22, ui.ink);
        brand.setId(R.id.brand_title);
        brand.setText(title);
        brand.setMaxLines(1);
        brand.setAutoSizeTextTypeUniformWithConfiguration(16, 22, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        titleText.addView(brand);
        ui.gap(titleText, 5);
        state = ui.text(getString(R.string.status_idle), 13, ui.muted); state.setId(R.id.pinned_status);
        titleText.addView(state);
        titleRow.addView(titleText, new LinearLayout.LayoutParams(0, -2, 1));
        toggle = ui.button(getString(R.string.start_share), true);
        toggle.setId(R.id.share_toggle); toggle.setMinWidth(ui.dp(104)); toggle.setTextSize(14);
        // Keeps the original minimum width and grows when a translation needs more room.
        LinearLayout.LayoutParams action = new LinearLayout.LayoutParams(-2, ui.dp(48));
        action.leftMargin = ui.dp(12);
        titleRow.addView(toggle, action);
        toggle.setOnClickListener(v -> {
            if (ServerState.running || ServerState.starting) {
                stopService(new Intent(this, WebDavService.class)); handler.postDelayed(this::render, 100);
            } else beginShare();
        });
        header.addView(titleRow);
        error = ui.text("", 13, ui.danger); header.addView(error);
        root.addView(header);
        scroll = new ScrollView(this);
        scroll.setId(R.id.page_scroll); scroll.setFillViewport(true);
        LinearLayout pages = ui.column();
        pages.setPadding(ui.dp(20), ui.dp(16), ui.dp(20), ui.dp(20));
        scroll.addView(pages); root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setupPage = ui.column(); setupPage.setId(R.id.setup_page); pages.addView(setupPage);
        sharingPage = ui.column(); sharingPage.setId(R.id.sharing_page); pages.addView(sharingPage);
        buildSetup();
        buildSharing();
        setContentView(root); root.requestApplyInsets();
        render();
    }
    private void buildSetup() {
        LinearLayout transport = ui.card(setupPage);
        ui.title(transport, getString(R.string.protocol_title));
        protocol = new Spinner(this, Spinner.MODE_DIALOG); protocol.setId(R.id.protocol);
        protocol.setPrompt(getString(R.string.protocol_title));
        String[] protocols = new String[ShareConfig.Protocol.values().length];
        for (int i = 0; i < protocols.length; i++) protocols[i] = ShareConfig.Protocol.values()[i].label;
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, protocols);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        protocol.setAdapter(adapter); protocol.setMinimumHeight(ui.dp(48));
        selectedProtocol = config.protocol;
        protocol.setSelection(selectedProtocol.ordinal());
        transport.addView(protocol, new LinearLayout.LayoutParams(-1, -2));
        protocolNote = ui.text(getString(config.note()), 14, ui.muted); protocolNote.setId(R.id.protocol_note);
        transport.addView(protocolNote);

        LinearLayout folders = ui.card(setupPage);
        ui.title(folders, getString(R.string.folders_title));
        folderList = ui.column(); folderList.setId(R.id.folder_list); folders.addView(folderList);
        select = ui.button(getString(R.string.select_folder), false); select.setId(R.id.add_folder);
        select.setOnClickListener(v -> pickFolder()); folders.addView(select);
        renderFolders();

        LinearLayout login = ui.card(setupPage);
        ui.title(login, getString(R.string.connection_title));
        credentials = ui.column(); login.addView(credentials);
        username = ui.field(config.username, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, R.id.username);
        ui.formRow(credentials, getString(R.string.label_username), username);
        password = ui.field(config.password, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, R.id.password);
        ImageButton showPassword = ui.icon(R.drawable.ic_eye, getString(R.string.show_password));
        showPassword.setId(R.id.show_setup_password);
        showPassword.setOnClickListener(v -> {
            boolean visible = !showPassword.isActivated();
            showPassword.setActivated(visible); Ui.passwordVisible(password, visible);
            showPassword.setImageResource(visible ? R.drawable.ic_eye_off : R.drawable.ic_eye);
            showPassword.setContentDescription(getString(visible ? R.string.hide_password : R.string.show_password));
        });
        ui.formRow(credentials, getString(R.string.label_password), password, showPassword);
        port = ui.field(Integer.toString(config.port), InputType.TYPE_CLASS_NUMBER, R.id.port);
        ui.formRow(login, getString(R.string.label_port), port);
        mountPort = ui.field(Integer.toString(config.mountPort), InputType.TYPE_CLASS_NUMBER, R.id.mount_port);
        ui.formRow(login, getString(R.string.label_mount_port), mountPort);
        updateProtocolControls();
        protocol.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                ShareConfig.Protocol next = ShareConfig.Protocol.values()[position];
                if (selectedProtocol == next) return;
                if (port.getText().toString().equals(Integer.toString(selectedProtocol.defaultPort)))
                    port.setText(String.format(java.util.Locale.ROOT, "%d", next.defaultPort));
                selectedProtocol = next;
                config = formConfig(); config.save(MainActivity.this);
                updateProtocolControls(); renderFolders();
                if (connectionNote != null) { networkRows = ""; updateAccount(); updateAddresses(); }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }
    private void updateProtocolControls() {
        credentials.setVisibility(selectedProtocol == ShareConfig.Protocol.NFS3 ? View.GONE : View.VISIBLE);
        ((View) mountPort.getParent().getParent().getParent())
                .setVisibility(selectedProtocol == ShareConfig.Protocol.NFS3 ? View.VISIBLE : View.GONE);
        protocolNote.setText(selectedProtocol == ShareConfig.Protocol.NFS3 ? R.string.nfs_note
                : selectedProtocol == ShareConfig.Protocol.SMB21 ? R.string.smb_note : R.string.webdav_note);
    }
    private void renderFolders() {
        folderList.removeAllViews();
        if (config.folders.isEmpty()) folderList.addView(ui.text(getString(R.string.empty_folder), 16, ui.muted));
        for (SharedFolder folder : config.folders) {
            if (folderList.getChildCount() > 0) ui.divider(folderList);
            LinearLayout entry = ui.column();
            ImageButton remove = ui.icon(R.drawable.ic_remove, getString(R.string.remove_folder, folder.mountName));
            remove.setOnClickListener(v -> removeFolder(folder));
            ui.heading(entry, folder.mountName, remove);
            TextView path = ui.text(folder.displayPath, 14, ui.ink);
            path.setTextIsSelectable(true); entry.addView(path);
            Switch permission = new Switch(this);
            permission.setId(R.id.folder_writable);
            permission.setTag(folder.id);
            boolean dav = selectedProtocol == ShareConfig.Protocol.WEBDAV;
            permission.setText(!dav ? R.string.protocol_read_only
                    : folder.writable ? R.string.permission_read_write : R.string.permission_read_only);
            permission.setTextColor(ui.ink); permission.setTextSize(14);
            permission.setMinimumHeight(ui.dp(48));
            permission.setChecked(dav && folder.writable);
            permission.setEnabled(dav);
            permission.setOnCheckedChangeListener((button, enabled) -> changePermission(folder, enabled));
            entry.addView(permission);
            folderList.addView(entry);
        }
    }
    private void buildSharing() {
        LinearLayout connection = ui.card(sharingPage);
        ImageButton refresh = ui.icon(R.drawable.ic_refresh, getString(R.string.refresh_addresses));
        refresh.setId(R.id.refresh_addresses);
        refresh.setOnClickListener(v -> { updateAddresses(); toast(getString(R.string.addresses_refreshed)); });
        ui.heading(connection, getString(R.string.connection_title), refresh);
        connectionNote = ui.text(getString(config.note()), 14, ui.muted);
        connection.addView(connectionNote);
        addressList = ui.column(); connection.addView(addressList);
        accountName = ui.valueRow(connection, getString(R.string.label_username), config.username, R.id.connection_username);
        revealPassword = ui.icon(R.drawable.ic_eye, getString(R.string.show_password)); revealPassword.setId(R.id.show_password);
        revealPassword.setOnClickListener(v -> { showSharingPassword = !showSharingPassword; updateAccount(); });
        accountPassword = ui.valueRow(connection, getString(R.string.label_password), "••••••••", R.id.connection_password, revealPassword);
        Button qr = ui.button(getString(R.string.connection_qr), true); qr.setId(R.id.show_qr);
        qr.setOnClickListener(v -> showQr()); connection.addView(qr);
        Button copyAddress = ui.button(getString(R.string.copy_address), false);
        copyAddress.setOnClickListener(v -> chooseAddress(address -> copy(getString(R.string.clipboard_address), address)));
        Button copyConfig = ui.button(getString(R.string.copy_configuration), false);
        copyConfig.setOnClickListener(v -> chooseAddress(address -> copy(getString(R.string.clipboard_configuration),
                config.connectionText(this, address))));
        ui.actions(connection, copyAddress, copyConfig);
        updateAddresses();

        LinearLayout network = ui.card(sharingPage);
        ui.title(network, getString(R.string.network_title)).setId(R.id.settings_title);
        Button hotspot = ui.button(getString(R.string.hotspot_settings), false);
        hotspot.setOnClickListener(v -> openSettings(new Intent("android.settings.TETHER_SETTINGS"),
                new Intent(Settings.ACTION_WIRELESS_SETTINGS)));
        Button battery = ui.button(getString(R.string.battery_settings), false);
        battery.setOnClickListener(v -> openSettings(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))));
        ui.actions(network, hotspot, battery);

        LinearLayout monitor = ui.card(sharingPage);
        ui.title(monitor, getString(R.string.status_title));
        statistics = ui.new TrafficTable(R.id.statistics, true); monitor.addView(statistics);
        connectedTitle = ui.text(getString(R.string.connected_devices), 16, ui.ink);
        connectedTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD); sharingPage.addView(connectedTitle);
        ui.gap(sharingPage, 10);
        devices = ui.column(); devices.setId(R.id.devices); sharingPage.addView(devices);
        disabledTitle = ui.text(getString(R.string.disabled_devices), 16, ui.ink);
        disabledTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD); sharingPage.addView(disabledTitle);
        disabledDevices = ui.column(); disabledDevices.setId(R.id.disabled_devices); sharingPage.addView(disabledDevices);
        Button logs = ui.button(getString(R.string.detailed_logs), true); logs.setId(R.id.open_logs);
        logs.setOnClickListener(v -> startActivity(new Intent(this, LogsActivity.class))); sharingPage.addView(logs);
    }
    private void pickFolder() {
        pickFolder(null);
    }
    private void pickFolder(SharedFolder writeFolder) {
        if (ServerState.running || ServerState.starting || selecting) return;
        config = formConfig(); config.save(this);
        pendingWriteId = writeFolder == null ? null : writeFolder.id;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        if (writeFolder != null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, writeFolder.tree);
        else if (!config.folders.isEmpty()) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                config.folders.get(config.folders.size() - 1).tree);
        try { startActivityForResult(intent, PICK_TREE); }
        catch (RuntimeException e) { pendingWriteId = null; toast(getString(R.string.picker_unavailable)); }
    }
    private void changePermission(SharedFolder folder, boolean writable) {
        if (selectedProtocol != ShareConfig.Protocol.WEBDAV) return;
        if (ServerState.running || ServerState.starting || pendingStart || selecting) { renderFolders(); return; }
        if (writable && !SafResourceStore.hasWritePermission(getContentResolver(), folder.tree)) {
            renderFolders();
            toast(getString(R.string.regrant_write));
            pickFolder(folder);
            return;
        }
        savePermission(folder.id, writable);
    }
    private void savePermission(String id, boolean writable) {
        ShareConfig form = formConfig();
        List<SharedFolder> folders = new ArrayList<>();
        for (SharedFolder folder : config.folders)
            folders.add(folder.id.equals(id) ? folder.withWritable(writable) : folder);
        config = form.withFolders(folders);
        config.save(this); ServerState.error = 0; renderFolders(); render();
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_TREE) return;
        String writeId = pendingWriteId; pendingWriteId = null;
        if (result != RESULT_OK || data == null || data.getData() == null) { renderFolders(); return; }
        if (ServerState.running || ServerState.starting || pendingStart || selecting) return;
        Uri tree = data.getData();
        if (writeId != null) {
            SharedFolder selected = null;
            for (SharedFolder folder : config.folders) if (folder.id.equals(writeId)) selected = folder;
            if (selected == null || !selected.tree.equals(tree)) { toast(getString(R.string.pick_original_folder)); return; }
        } else for (SharedFolder folder : config.folders)
            if (folder.tree.equals(tree)) { toast(getString(R.string.folder_exists)); return; }
        try {
            if ((data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) throw new SecurityException("No read grant");
            int grants = (data.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0
                    ? Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    : Intent.FLAG_GRANT_READ_URI_PERMISSION;
            getContentResolver().takePersistableUriPermission(tree, grants);
            if (writeId != null && !SafResourceStore.hasWritePermission(getContentResolver(), tree))
                throw new SecurityException("No write grant");
        } catch (SecurityException e) { toast(getString(R.string.keep_grant_failed)); return; }
        selecting = true; render();
        io.execute(() -> {
            try {
                String name = new SafResourceStore(getContentResolver(), tree).root().name;
                handler.post(() -> {
                    if (isDestroyed()) return;
                    selecting = false;
                    if (writeId != null) { savePermission(writeId, true); return; }
                    List<SharedFolder> folders = new ArrayList<>(config.folders);
                    folders.add(SharedFolder.create(this, tree, name, folders));
                    ShareConfig form = formConfig();
                    config = form.withFolders(folders);
                    config.save(this); ServerState.error = 0; renderFolders(); render();
                });
            } catch (Exception e) {
                handler.post(() -> {
                    if (isDestroyed()) return;
                    selecting = false; ServerState.error = R.string.error_unreadable_folder; render();
                });
            }
        });
    }
    private void removeFolder(SharedFolder folder) {
        if (ServerState.running || ServerState.starting || selecting) return;
        ShareConfig form = formConfig();
        List<SharedFolder> folders = new ArrayList<>(config.folders); folders.remove(folder);
        config = form.withFolders(folders); config.save(this);
        try { getContentResolver().releasePersistableUriPermission(folder.tree,
                SafResourceStore.hasWritePermission(getContentResolver(), folder.tree)
                        ? Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        : Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (SecurityException ignored) {}
        renderFolders();
    }
    private ShareConfig formConfig() {
        int value, mount;
        try { value = Integer.parseInt(port.getText().toString()); } catch (NumberFormatException e) { value = 0; }
        try { mount = Integer.parseInt(mountPort.getText().toString()); } catch (NumberFormatException e) { mount = 0; }
        return new ShareConfig(config.folders, username.getText().toString(), password.getText().toString(),
                value, selectedProtocol, mount);
    }
    private void beginShare() {
        config = formConfig();
        int validation = config.validationError();
        if (validation != 0) { ServerState.error = validation; render(); return; }
        config.save(this);
        ServerState.error = 0; pendingStart = true; render();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATIONS);
        } else startSharingService();
    }
    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == NOTIFICATIONS) {
            if (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED) toast(getString(R.string.notification_help));
            startSharingService();
        }
    }
    private void startSharingService() {
        try {
            startForegroundService(new Intent(this, WebDavService.class).setAction(WebDavService.ACTION_START));
            handler.postDelayed(this::render, 100);
        } catch (RuntimeException e) {
            pendingStart = false; ServerState.error = R.string.error_background_denied; render();
        }
    }
    private void render() {
        boolean active = ServerState.running || ServerState.starting;
        if (active || ServerState.error != 0) pendingStart = false;
        ServerState.Snapshot snapshot = ServerState.snapshot();
        if (sharingVisible != active) {
            sharingVisible = active;
            showSharingPassword = false;
            updateAccount();
            scroll.post(() -> scroll.scrollTo(0, 0));
        }
        setupPage.setVisibility(active ? View.GONE : View.VISIBLE);
        sharingPage.setVisibility(active ? View.VISIBLE : View.GONE);
        state.setText(selecting ? getString(R.string.status_checking)
                : ServerState.starting ? getString(R.string.status_starting)
                : ServerState.running ? (snapshot.connected > 0 ? getString(R.string.status_connected,
                        getResources().getQuantityString(R.plurals.devices, snapshot.connected, snapshot.connected))
                        : getString(R.string.status_waiting)) : getString(R.string.status_idle));
        state.setTextColor(ServerState.running ? ui.success : ui.ink);
        error.setText(ServerState.error == 0 ? "" : getString(ServerState.error));
        error.setVisibility(ServerState.error == 0 ? View.GONE : View.VISIBLE);
        select.setEnabled(!active && !pendingStart && !selecting);
        setFolderControlsEnabled(folderList, !active && !pendingStart && !selecting);
        toggle.setEnabled(!selecting && !pendingStart);
        toggle.setText(ServerState.starting ? getString(R.string.toggle_cancel) : pendingStart ? getString(R.string.toggle_starting)
                : active ? getString(R.string.stop_share) : getString(R.string.start_share));
        username.setEnabled(!active && !pendingStart); password.setEnabled(!active && !pendingStart); port.setEnabled(!active && !pendingStart);
        protocol.setEnabled(!active && !pendingStart && !selecting); mountPort.setEnabled(!active && !pendingStart);
        if (active) {
            updateAccount(); updateAddresses();
            ShareServer server = ServerState.server;
            statistics.update(snapshot.sent, snapshot.received);
            statistics.counts(server == null ? 0 : server.requestCount(), snapshot.active, config.folders.size());
            renderDevices(snapshot);
        }
    }
    private void setFolderControlsEnabled(android.view.ViewGroup group, boolean enabled) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof Switch) child.setEnabled(enabled && selectedProtocol == ShareConfig.Protocol.WEBDAV);
            else if (child instanceof ImageButton) child.setEnabled(enabled);
            if (child instanceof android.view.ViewGroup) setFolderControlsEnabled((android.view.ViewGroup) child, enabled);
        }
    }
    private void renderDevices(ServerState.Snapshot snapshot) {
        List<ServerState.Device> ordered = new ArrayList<>(snapshot.devices);
        ordered.sort((a, b) -> a.ip.compareTo(b.ip));
        StringBuilder signature = new StringBuilder();
        for (ServerState.Device device : ordered) {
            if (device.connected(snapshot.now) || device.disabled)
                signature.append(device.ip).append(':').append(device.disabled).append(':').append(device.agents.size()).append(';');
        }
        connectedTitle.setText(getString(R.string.connected_devices_count, snapshot.connected));
        String value = signature.toString();
        if (deviceRows.equals(value) && devices.getChildCount() > 0) return;
        deviceRows = value; devices.removeAllViews(); disabledDevices.removeAllViews();
        for (ServerState.Device device : ordered) {
            if (!device.connected(snapshot.now) && !device.disabled) continue;
            Ui.DeviceCard row = ui.new DeviceCard(device.ip, device.disabled, device.agents.size());
            row.setOnClickListener(v -> startActivity(new Intent(this, DeviceActivity.class).putExtra(DeviceActivity.EXTRA_IP, device.ip)));
            (device.disabled ? disabledDevices : devices).addView(row);
        }
        if (devices.getChildCount() == 0) devices.addView(ui.text(getString(R.string.no_connected_devices), 14, ui.muted));
        disabledTitle.setVisibility(disabledDevices.getChildCount() == 0 ? View.GONE : View.VISIBLE);
        disabledDevices.setVisibility(disabledDevices.getChildCount() == 0 ? View.GONE : View.VISIBLE);
    }
    private void updateAccount() {
        boolean nfs = config.protocol == ShareConfig.Protocol.NFS3;
        ((View) accountName.getParent()).setVisibility(nfs ? View.GONE : View.VISIBLE);
        ((View) accountPassword.getParent()).setVisibility(nfs ? View.GONE : View.VISIBLE);
        connectionNote.setText(config.note());
        Ui.updateText(accountName, config.username);
        Ui.updateText(accountPassword, showSharingPassword ? config.password : "••••••••");
        revealPassword.setImageResource(showSharingPassword ? R.drawable.ic_eye_off : R.drawable.ic_eye);
        revealPassword.setContentDescription(getString(showSharingPassword ? R.string.hide_password : R.string.show_password));
    }
    private void updateAddresses() {
        List<NetworkAddresses.Address> list = NetworkAddresses.local();
        StringBuilder signature = new StringBuilder(config.protocol.name()).append(config.port).append(config.mountPort);
        for (SharedFolder folder : config.folders) signature.append('|').append(folder.mountName);
        for (NetworkAddresses.Address address : list) signature.append('|').append(address.ip).append('/').append(address.network);
        if (networkRows.equals(signature.toString())) return;
        networkRows = signature.toString(); addressList.removeAllViews();
        if (list.isEmpty()) {
            ui.valueRow(addressList, getString(R.string.label_address), getString(R.string.no_address), R.id.addresses);
            ui.valueRow(addressList, getString(R.string.label_interface), "—", R.id.network_name);
        } else for (int i = 0; i < list.size(); i++) {
            NetworkAddresses.Address address = list.get(i);
            ui.valueRow(addressList, i == 0 ? getString(R.string.label_address) : getString(R.string.label_address_n, i + 1),
                    config.protocol == ShareConfig.Protocol.SMB21 ? "smb://" + address.ip + ":" + config.port + "/"
                            : config.endpoint(address.ip, null), i == 0 ? R.id.addresses : View.generateViewId()).setTextColor(ui.accent);
            ui.valueRow(addressList, i == 0 ? getString(R.string.label_interface) : getString(R.string.label_interface_n, i + 1),
                    address.network, i == 0 ? R.id.network_name : View.generateViewId());
            if (config.protocol == ShareConfig.Protocol.NFS3)
                ui.valueRow(addressList, getString(R.string.label_mount_port), Integer.toString(config.mountPort), View.generateViewId());
            if (config.protocol == ShareConfig.Protocol.SMB21)
                for (SharedFolder folder : config.folders)
                    ui.valueRow(addressList, folder.mountName, config.endpoint(address.ip, folder), View.generateViewId()).setTextColor(ui.accent);
        }
    }
    private interface AddressAction { void selected(String address); }
    private void chooseAddress(AddressAction action) {
        List<NetworkAddresses.Address> list = NetworkAddresses.local();
        if (list.isEmpty()) { toast(getString(R.string.need_network)); return; }
        List<String> endpoints = new ArrayList<>(), choices = new ArrayList<>();
        for (NetworkAddresses.Address address : list) {
            if (config.protocol == ShareConfig.Protocol.SMB21) {
                for (SharedFolder folder : config.folders) {
                    String endpoint = config.endpoint(address.ip, folder);
                    endpoints.add(endpoint); choices.add(endpoint + " · " + address.network);
                }
            } else {
                String endpoint = config.endpoint(address.ip, null);
                endpoints.add(endpoint); choices.add(endpoint + " · " + address.network);
            }
        }
        if (endpoints.isEmpty()) { toast(getString(R.string.error_no_folders)); return; }
        if (endpoints.size() == 1) { action.selected(endpoints.get(0)); return; }
        new AlertDialog.Builder(this).setTitle(R.string.choose_address)
                .setItems(choices.toArray(new String[0]), (dialog, index) -> action.selected(endpoints.get(index))).show();
    }
    private void showQr() {
        chooseAddress(endpoint -> {
            LinearLayout content = ui.column();
            content.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8));
            ImageView image = new ImageView(this); image.setId(R.id.qr_image);
            image.setContentDescription(getString(R.string.qr_description));
            image.setAdjustViewBounds(true);
            String payload = config.protocol == ShareConfig.Protocol.NFS3 ? config.connectionText(this, endpoint)
                    : ConnectionQr.payload(endpoint, config.username, config.password);
            try { image.setImageBitmap(ConnectionQr.bitmap(payload, 768)); }
            catch (com.google.zxing.WriterException e) { toast(getString(R.string.qr_failed)); return; }
            content.addView(image, new LinearLayout.LayoutParams(-1, ui.dp(240)));
            TextView connectionInfo = ui.text(payload, 14, ui.ink); connectionInfo.setId(R.id.qr_payload);
            connectionInfo.setTextIsSelectable(true); content.addView(connectionInfo);
            ScrollView qrScroll = new ScrollView(this); qrScroll.addView(content);
            new AlertDialog.Builder(this).setTitle(R.string.connection_qr).setView(qrScroll)
                    .setPositiveButton(R.string.close, null).show();
        });
    }
    private void openSettings(Intent preferred, Intent fallback) {
        try { startActivity(preferred); }
        catch (RuntimeException e) {
            try { startActivity(fallback); } catch (RuntimeException ignored) { toast(getString(R.string.open_settings_manually)); }
        }
    }
    private void copy(String label, String content) {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(label, content));
        toast(getString(R.string.copied));
    }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }
    @Override protected void onResume() { super.onResume(); handler.post(tick); }
    @Override protected void onPause() {
        handler.removeCallbacks(tick);
        if (!ServerState.running && !ServerState.starting) { config = formConfig(); config.save(this); }
        super.onPause();
    }
    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null); io.shutdownNow(); super.onDestroy();
    }
    @Override protected void onSaveInstanceState(Bundle saved) {
        saved.putString("pendingWriteId", pendingWriteId);
        super.onSaveInstanceState(saved);
    }
}
