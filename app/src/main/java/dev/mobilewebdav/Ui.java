package dev.mobilewebdav;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;

/** Builds every view from the palette of the activity theme, so light and dark share one layout. */
final class Ui {
    final int ink, muted, accent, onAccent, success, danger, card, tint, idle, border, divider, underline;
    final Context context;
    Ui(Context context) {
        this.context = context;
        TypedArray palette = context.getTheme().obtainStyledAttributes(new int[]{
                R.attr.ink, R.attr.muted, R.attr.accent, R.attr.onAccent, R.attr.success, R.attr.danger,
                R.attr.card, R.attr.tint, R.attr.idle, R.attr.border, R.attr.divider, R.attr.underline});
        ink = palette.getColor(0, 0); muted = palette.getColor(1, 0); accent = palette.getColor(2, 0);
        onAccent = palette.getColor(3, 0); success = palette.getColor(4, 0); danger = palette.getColor(5, 0);
        card = palette.getColor(6, 0); tint = palette.getColor(7, 0); idle = palette.getColor(8, 0);
        border = palette.getColor(9, 0); divider = palette.getColor(10, 0); underline = palette.getColor(11, 0);
        palette.recycle();
    }
    int dp(int value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }
    LinearLayout column() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }
    TextView text(String value, int sp, int color) {
        TextView view = new TextView(context);
        view.setText(value); view.setTextSize(sp); view.setTextColor(color);
        view.setIncludeFontPadding(false);
        view.setLineSpacing(dp(2), 1);
        return view;
    }
    TextView title(LinearLayout card, String label) {
        TextView view = text(label, 16, ink);
        view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        card.addView(view); gap(card, 12); return view;
    }
    LinearLayout card(LinearLayout page) {
        LinearLayout panel = column();
        panel.setPadding(dp(16), dp(16), dp(16), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(card); bg.setCornerRadius(dp(16)); panel.setBackground(bg);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(14); page.addView(panel, params);
        return panel;
    }
    Button button(String label, boolean primary) {
        Button b = new Button(context);
        b.setText(label); b.setTextSize(15); b.setAllCaps(false);
        b.setIncludeFontPadding(false);
        b.setTextColor(primary ? onAccent : accent); b.setMinHeight(dp(48)); b.setMinimumHeight(dp(48));
        b.setMinWidth(0); b.setPadding(dp(12), 0, dp(12), 0); b.setGravity(Gravity.CENTER);
        b.setBackgroundTintList(null); b.setBackground(surface(primary ? accent : tint, 12, false));
        b.setStateListAnimator(null); b.setElevation(0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8); b.setLayoutParams(params); return b;
    }
    EditText field(String value, int type, int id) {
        EditText edit = new EditText(context);
        edit.setId(id); edit.setSingleLine(true); edit.setInputType(type); edit.setText(value);
        edit.setTextSize(17); edit.setTextColor(ink); edit.setSelectAllOnFocus(true);
        edit.setMinimumHeight(dp(48)); return edit;
    }
    static void passwordVisible(EditText edit, boolean visible) {
        int position = edit.getSelectionStart();
        edit.setInputType(InputType.TYPE_CLASS_TEXT | (visible
                ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD : InputType.TYPE_TEXT_VARIATION_PASSWORD));
        edit.setSelection(Math.max(0, Math.min(position, edit.length())));
    }
    void gap(LinearLayout layout, int value) { layout.addView(new View(context), new LinearLayout.LayoutParams(1, dp(value))); }
    private GradientDrawable shape(int color, int radius) {
        GradientDrawable result = new GradientDrawable();
        result.setColor(color); result.setCornerRadius(dp(radius)); return result;
    }
    private RippleDrawable surface(int color, int radius, boolean outlined) {
        GradientDrawable background = shape(color, radius);
        if (outlined) background.setStroke(dp(1), border);
        return new RippleDrawable(ColorStateList.valueOf(0x24000000 | accent & 0x00FFFFFF), background, shape(card, radius));
    }
    LinearLayout row() {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL); row.setBaselineAligned(false);
        row.setGravity(Gravity.CENTER_VERTICAL); return row;
    }
    void actions(LinearLayout parent, Button first, Button second) {
        LinearLayout row = row();
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -2, 1);
        left.rightMargin = dp(4);
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, -2, 1);
        right.leftMargin = dp(4);
        row.addView(first, left); row.addView(second, right);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8); parent.addView(row, params);
    }
    ImageButton icon(int drawable, String description) {
        ImageButton button = new ImageButton(context);
        button.setImageResource(drawable); button.setImageTintList(ColorStateList.valueOf(accent));
        button.setContentDescription(description); button.setTooltipText(description);
        button.setPadding(dp(12), dp(12), dp(12), dp(12));
        button.setBackground(surface(0, 12, false));
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        return button;
    }
    void heading(LinearLayout parent, String label, View action) {
        LinearLayout row = row();
        TextView title = text(label, 16, ink); title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        row.addView(title, new LinearLayout.LayoutParams(0, -2, 1)); row.addView(action);
        parent.addView(row);
    }
    LinearLayout subHeader(String title, Runnable back) {
        LinearLayout row = row();
        row.setBackgroundColor(card); row.setPadding(dp(12), dp(8), dp(20), dp(8));
        ImageButton button = icon(R.drawable.ic_back, context.getString(R.string.back_to_sharing));
        button.setId(R.id.back); button.setOnClickListener(v -> back.run()); row.addView(button);
        TextView text = text(title, 20, ink); text.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        params.leftMargin = dp(8); row.addView(text, params); return row;
    }
    static void updateText(TextView view, String value) {
        if (!TextUtils.equals(view.getText(), value)) view.setText(value);
    }
    TextView valueRow(LinearLayout parent, String label, String initial, int id) {
        return valueRow(parent, label, initial, id, null);
    }
    TextView valueRow(LinearLayout parent, String label, String initial, int id, View trailing) {
        LinearLayout row = row();
        row.setMinimumHeight(dp(trailing == null ? 36 : 48));
        TextView key = text(label, 14, muted);
        key.setLabelFor(id);
        row.addView(key, new LinearLayout.LayoutParams(dp(64), -2));
        TextView value = text(initial, 15, ink);
        value.setId(id); value.setTextIsSelectable(true); value.setHorizontallyScrolling(false);
        row.addView(value, new LinearLayout.LayoutParams(0, -2, 1));
        if (trailing != null) row.addView(trailing);
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return value;
    }
    void formRow(LinearLayout parent, String label, EditText field) {
        formRow(parent, label, field, null);
    }
    void formRow(LinearLayout parent, String label, EditText field, View trailing) {
        LinearLayout row = row();
        TextView key = text(label, 14, muted); key.setLabelFor(field.getId());
        row.addView(key, new LinearLayout.LayoutParams(dp(64), -2));
        LinearLayout input = column(), controls = row();
        field.setBackground(null); field.setPadding(dp(4), 0, dp(4), 0);
        controls.addView(field, new LinearLayout.LayoutParams(0, dp(48), 1));
        if (trailing != null) controls.addView(trailing);
        input.addView(controls);
        View rule = new View(context);
        rule.setId(field.getId() == R.id.password ? R.id.password_underline
                : field.getId() == R.id.username ? R.id.username_underline
                : field.getId() == R.id.mount_port ? R.id.mount_port_underline : R.id.port_underline);
        rule.setBackgroundColor(underline);
        input.addView(rule, new LinearLayout.LayoutParams(-1, dp(1)));
        field.setOnFocusChangeListener((v, focused) -> rule.setBackgroundColor(focused ? accent : underline));
        row.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        parent.addView(row);
    }
    void divider(LinearLayout parent) {
        View line = new View(context); line.setBackgroundColor(divider);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(1));
        params.topMargin = params.bottomMargin = dp(10); parent.addView(line, params);
    }
    final class DeviceCard extends LinearLayout {
        final TextView address, status;
        DeviceCard(String ip, boolean disabled, int clients) {
            super(context);
            setOrientation(HORIZONTAL); setBaselineAligned(false); setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(16), dp(14), dp(16), dp(14)); setMinimumHeight(dp(76));
            setBackground(surface(card, 16, true)); setClipToOutline(true);
            setClickable(true); setFocusable(true);
            String caption = context.getString(disabled ? R.string.device_disabled_state : R.string.device_connected_state)
                    + " · " + context.getResources().getQuantityString(R.plurals.clients, clients, clients);
            setContentDescription(context.getString(R.string.open_device, ip, caption));
            setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(Button.class.getName());
                }
            });
            ImageView image = new ImageView(context);
            image.setImageResource(R.drawable.ic_device);
            image.setImageTintList(ColorStateList.valueOf(disabled ? muted : accent));
            image.setPadding(dp(10), dp(10), dp(10), dp(10));
            image.setBackground(shape(disabled ? idle : tint, 12));
            image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(image, new LinearLayout.LayoutParams(dp(44), dp(44)));
            LinearLayout copy = column();
            address = text(ip, 16, ink); address.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            copy.addView(address); gap(copy, 6);
            status = text(caption, 12, disabled ? muted : success); copy.addView(status);
            LinearLayout.LayoutParams middle = new LinearLayout.LayoutParams(0, -2, 1);
            middle.leftMargin = dp(12); middle.rightMargin = dp(8); addView(copy, middle);
            TextView arrow = text("›", 26, muted);
            arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(arrow);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.bottomMargin = dp(10); setLayoutParams(params);
        }
    }
    static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
        return String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
    final class TrafficTable extends LinearLayout {
        private final TextView total, sentValue, receivedValue, totalRate, sentRate, receivedRate;
        private TextView requests, active, folders;
        private long sent, received, time;
        TrafficTable(int id, boolean serviceCounts) {
            super(context);
            setId(id); setOrientation(VERTICAL);
            setBackground(shape(border, 8)); setPadding(dp(1), dp(1), dp(1), dp(1));
            tableRow(R.string.table_item, context.getString(R.string.table_amount), context.getString(R.string.table_rate), true);
            TextView[] all = tableRow(R.string.traffic_all, "0 B", "0 B/s", false);
            total = all[0]; total.setId(R.id.traffic_total); total.setTextColor(accent);
            totalRate = all[1]; totalRate.setId(R.id.traffic_total_rate);
            TextView[] outgoing = tableRow(R.string.traffic_sent, "0 B", "0 B/s", false);
            sentValue = outgoing[0]; sentValue.setId(R.id.traffic_sent);
            sentRate = outgoing[1]; sentRate.setId(R.id.traffic_send_rate);
            TextView[] incoming = tableRow(R.string.traffic_received, "0 B", "0 B/s", false);
            receivedValue = incoming[0]; receivedValue.setId(R.id.traffic_received);
            receivedRate = incoming[1]; receivedRate.setId(R.id.traffic_receive_rate);
            if (serviceCounts) {
                requests = tableRow(R.string.stat_requests, "0", "—", false)[0]; requests.setId(R.id.request_count);
                active = tableRow(R.string.stat_active, "0", "—", false)[0]; active.setId(R.id.active_count);
                folders = tableRow(R.string.stat_folders, "0", "—", false)[0]; folders.setId(R.id.folder_count);
            }
            setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setCollectionInfo(android.view.accessibility.AccessibilityNodeInfo.CollectionInfo.obtain(
                            getChildCount(), 3, false));
                }
            });
        }
        private TextView[] tableRow(int label, String amount, String rate, boolean header) {
            LinearLayout row = row(); row.setMinimumHeight(dp(36));
            row.setBackgroundColor(header ? tint : card);
            String[] values = {context.getString(label), amount, rate}; TextView[] cells = new TextView[3];
            for (int i = 0; i < cells.length; i++) {
                TextView cell = text(values[i], header ? 12 : 14, header ? muted : ink);
                cell.setPadding(dp(8), dp(8), dp(8), dp(8));
                cell.setGravity(i == 0 ? Gravity.START : Gravity.END);
                if (header) cell.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                row.addView(cell, new LinearLayout.LayoutParams(0, -2, i == 0 ? 1.0f : 1.2f));
                cells[i] = cell;
            }
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            if (getChildCount() > 0) params.topMargin = dp(1);
            addView(row, params);
            return new TextView[]{cells[1], cells[2]};
        }
        void update(long currentSent, long currentReceived) {
            long now = android.os.SystemClock.elapsedRealtime();
            double seconds = time == 0 ? 0 : Math.max(0.001, (now - time) / 1000.0);
            long sendRate = seconds == 0 || currentSent < sent ? 0 : (long) ((currentSent - sent) / seconds);
            long receiveRate = seconds == 0 || currentReceived < received ? 0 : (long) ((currentReceived - received) / seconds);
            sent = currentSent; received = currentReceived; time = now;
            updateText(total, size(sent + received));
            updateText(sentValue, size(sent)); updateText(receivedValue, size(received));
            updateText(totalRate, size(sendRate + receiveRate) + "/s");
            updateText(sentRate, size(sendRate) + "/s"); updateText(receivedRate, size(receiveRate) + "/s");
        }
        void counts(long requestCount, int activeCount, int folderCount) {
            updateText(requests, Long.toString(requestCount));
            updateText(active, Integer.toString(activeCount)); updateText(folders, Integer.toString(folderCount));
        }
    }
}
