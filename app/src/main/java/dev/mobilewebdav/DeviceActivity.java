package dev.mobilewebdav;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Device details use a snapshot; access enforcement stays in the transport. */
public final class DeviceActivity extends Activity {
    static final String EXTRA_IP = "device_ip";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String ip;
    private TextView status, information;
    private Ui.TrafficTable statistics;
    private Button access;
    private final Runnable tick = new Runnable() {
        @Override public void run() { render(); handler.postDelayed(this, 1000); }
    };
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        ip = getIntent().getStringExtra(EXTRA_IP);
        if (ip == null) { finish(); return; }
        Ui ui = new Ui(this);
        LinearLayout root = ui.column();
        MainActivity.applyInsets(root);
        root.addView(ui.subHeader(getString(R.string.device_title), this::finish));
        ScrollView scroll = new ScrollView(this);
        LinearLayout page = ui.column();
        page.setPadding(ui.dp(20), ui.dp(16), ui.dp(20), ui.dp(20));
        LinearLayout card = ui.card(page);
        ui.title(card, ip);
        status = ui.text("", 17, ui.ink); status.setId(R.id.device_status); card.addView(status);
        information = ui.text("", 14, ui.muted); information.setId(R.id.device_information);
        information.setTextIsSelectable(true); card.addView(information);
        LinearLayout flows = ui.card(page);
        ui.title(flows, getString(R.string.device_traffic_title));
        statistics = ui.new TrafficTable(R.id.device_traffic, false); flows.addView(statistics);
        access = ui.button("", true); access.setId(R.id.device_access);
        access.setOnClickListener(v -> {
            ServerState.Device device = ServerState.device(ip);
            if (device == null) return;
            ServerState.setDeviceEnabled(this, ip, device.disabled);
            render();
        });
        page.addView(access);
        scroll.addView(page); root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root); root.requestApplyInsets(); render();
    }
    private void render() {
        ServerState.Device device = ServerState.device(ip);
        if (device == null) {
            status.setText(R.string.device_ended);
            access.setEnabled(false); return;
        }
        long now = SystemClock.elapsedRealtime();
        status.setText(device.disabled ? R.string.device_disabled : !ServerState.running ? R.string.sharing_stopped
                : device.connected(now) ? R.string.device_connected : R.string.device_disconnected);
        String last = device.last == 0 ? getString(R.string.no_access_yet)
                : getString(R.string.seconds_ago, Math.max(0, (now - device.last) / 1000));
        information.setText(getString(R.string.device_information, device.ip,
                device.agents.isEmpty() ? getString(R.string.no_client_info) : String.join("\n", device.agents),
                device.requests, device.active, last));
        statistics.update(device.sent, device.received);
        access.setEnabled(true); access.setText(device.disabled ? R.string.enable_device : R.string.disable_device);
    }
    @Override protected void onResume() { super.onResume(); handler.post(tick); }
    @Override protected void onPause() { handler.removeCallbacks(tick); super.onPause(); }
}
