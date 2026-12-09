package dev.mobilewebdav;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public final class LogsActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView logs;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            logs.setText(ServerState.logs(LogsActivity.this));
            handler.postDelayed(this, 1000);
        }
    };
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Ui ui = new Ui(this);
        LinearLayout root = ui.column();
        MainActivity.applyInsets(root);
        root.addView(ui.subHeader(getString(R.string.detailed_logs), this::finish));
        ScrollView scroll = new ScrollView(this);
        logs = ui.text(ServerState.logs(this), 13, ui.ink);
        logs.setPadding(ui.dp(20), ui.dp(16), ui.dp(20), ui.dp(20));
        logs.setId(R.id.detailed_logs); logs.setTextIsSelectable(true);
        scroll.addView(logs);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root); root.requestApplyInsets();
    }
    @Override protected void onResume() { super.onResume(); handler.post(tick); }
    @Override protected void onPause() { handler.removeCallbacks(tick); super.onPause(); }
}
