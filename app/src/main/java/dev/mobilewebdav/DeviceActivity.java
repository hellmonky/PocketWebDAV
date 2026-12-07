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
        root.addView(ui.subHeader("设备详情", this::finish));
        ScrollView scroll = new ScrollView(this);
        LinearLayout page = ui.column();
        page.setPadding(ui.dp(20), ui.dp(16), ui.dp(20), ui.dp(20));
        LinearLayout card = ui.card(page);
        ui.title(card, ip);
        status = ui.text("", 17, Ui.INK); status.setId(R.id.device_status); card.addView(status);
        information = ui.text("", 14, Ui.MUTED); information.setId(R.id.device_information);
        information.setTextIsSelectable(true); card.addView(information);
        LinearLayout flows = ui.card(page);
        ui.title(flows, "该设备的流量");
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
            status.setText("设备记录已结束，请返回重新选择");
            access.setEnabled(false); return;
        }
        long now = SystemClock.elapsedRealtime();
        status.setText(device.disabled ? "● 已禁用" : !ServerState.running ? "共享已关闭"
                : device.connected(now) ? "● 已连接 · 已启用" : "○ 未连接 · 已启用");
        String last = device.last == 0 ? "尚无本轮访问" : Math.max(0, (now - device.last) / 1000) + " 秒前";
        information.setText(getString(R.string.device_information, device.ip,
                device.agents.isEmpty() ? "暂无信息" : String.join("\n", device.agents),
                device.requests, device.active, last));
        statistics.update(device.sent, device.received);
        access.setEnabled(true); access.setText(device.disabled ? "启用设备" : "禁用设备");
    }
    @Override protected void onResume() { super.onResume(); handler.post(tick); }
    @Override protected void onPause() { handler.removeCallbacks(tick); super.onPause(); }
}
