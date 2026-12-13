package dev.mobilewebdav;

import android.content.Context;
import android.os.SystemClock;
import dev.mobilewebdav.core.ShareServer;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Process-local telemetry; persistent device access rules contain only IPs. */
final class ServerState {
    static volatile boolean starting, running;
    /** Message resource shown in the header; 0 while there is nothing to report. */
    static volatile int error;
    static volatile ShareServer server;
    private static final ArrayDeque<Event> events = new ArrayDeque<>();
    private static final Map<String, Device> devices = new LinkedHashMap<>();
    private static final Set<String> disabled = new HashSet<>();
    private static long totalSent, totalReceived;
    static final long RECENT_MS = 60_000;
    private static final int MAX_DEVICES = 64;

    static final class Device {
        final String ip;
        final Set<String> agents = new LinkedHashSet<>();
        int active;
        long sent, received, last, requests;
        boolean disabled;
        Device(String ip) { this.ip = ip; }
        Device(Device source) {
            this(source.ip); agents.addAll(source.agents);
            active = source.active; sent = source.sent; received = source.received;
            last = source.last; requests = source.requests; disabled = source.disabled;
        }
        boolean connected(long now) { return !disabled && (active > 0 || last > 0 && now - last < RECENT_MS); }
    }
    static final class Snapshot {
        final List<Device> devices;
        final long sent, received, now;
        final int connected, active;
        Snapshot(List<Device> devices, long sent, long received) {
            this.devices = devices; this.sent = sent; this.received = received;
            now = SystemClock.elapsedRealtime();
            int count = 0, requests = 0;
            for (Device device : devices) { if (device.connected(now)) count++; requests += device.active; }
            connected = count; active = requests;
        }
    }
    static Set<String> savedDisabled(Context context) {
        return new HashSet<>(context.getSharedPreferences("device_access", 0)
                .getStringSet("disabled_ips", Collections.emptySet()));
    }
    static synchronized void restoreAccess(Context context) {
        disabled.clear(); disabled.addAll(savedDisabled(context));
        for (Device device : devices.values()) device.disabled = disabled.contains(device.ip);
        for (String ip : disabled) getOrCreate(ip).disabled = true;
    }
    static void setDeviceEnabled(Context context, String ip, boolean enabled) {
        // Never hold the telemetry monitor while calling the transport: transport
        // admission calls telemetry under its own lock.
        ShareServer current = server;
        if (current != null) current.setClientEnabled(ip, enabled);
        Set<String> saved;
        synchronized (ServerState.class) {
            if (enabled) disabled.remove(ip); else disabled.add(ip);
            getOrCreate(ip).disabled = !enabled;
            saved = new HashSet<>(disabled);
        }
        context.getSharedPreferences("device_access", 0).edit().putStringSet("disabled_ips", saved).apply();
    }
    static synchronized void reset() {
        events.clear(); devices.clear(); disabled.clear(); totalSent = totalReceived = 0;
        error = 0;
    }
    static synchronized Device device(String ip) {
        Device device = devices.get(ip);
        return device == null ? null : new Device(device);
    }
    private static Device getOrCreate(String ip) {
        Device device = devices.get(ip);
        if (device == null) {
            if (devices.size() >= MAX_DEVICES) {
                String oldest = null;
                for (Map.Entry<String, Device> entry : devices.entrySet()) {
                    Device candidate = entry.getValue();
                    if (candidate.active == 0 && !candidate.disabled
                            && (oldest == null || candidate.last < devices.get(oldest).last)) oldest = entry.getKey();
                }
                if (oldest != null) devices.remove(oldest);
            }
            device = new Device(ip); device.disabled = disabled.contains(ip); devices.put(ip, device);
        }
        return device;
    }
    static synchronized void connected(String ip, String agent) {
        Device device = getOrCreate(ip);
        if (device.agents.size() < 8) device.agents.add(agent);
        device.active++; device.requests++; device.last = SystemClock.elapsedRealtime();
    }
    static synchronized void transferred(String ip, String agent, long sent, long received) {
        Device device = getOrCreate(ip);
        device.sent += sent; device.received += received; device.last = SystemClock.elapsedRealtime();
        totalSent += sent; totalReceived += received;
    }
    static synchronized void disconnected(String ip, String agent) {
        Device device = getOrCreate(ip);
        device.active = Math.max(0, device.active - 1);
        device.last = SystemClock.elapsedRealtime();
    }
    static synchronized Snapshot snapshot() {
        List<Device> result = new ArrayList<>();
        for (Device device : devices.values()) result.add(new Device(device));
        result.sort((a, b) -> Long.compare(b.last, a.last));
        return new Snapshot(result, totalSent, totalReceived);
    }
    static synchronized void stopped() { for (Device device : devices.values()) device.active = 0; }
    static synchronized void record(String client, String method, String path, int status, boolean interrupted) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
        String safePath = path.replaceAll("[\\p{Cntrl}]", "");
        if (safePath.length() > 160) safePath = safePath.substring(0, 160) + "…";
        String result = status < 0 ? String.format(Locale.ROOT, "0x%08X", status) : Integer.toString(status);
        events.addFirst(new Event(time + "  " + result + "  " + method + " " + safePath + "\n" + client, interrupted));
        while (events.size() > 200) events.removeLast();
    }
    private static final class Event {
        final String entry;
        final boolean interrupted;
        Event(String entry, boolean interrupted) { this.entry = entry; this.interrupted = interrupted; }
    }
    /** Resolves the stored entries in the viewer's language. */
    static synchronized String logs(Context context) {
        if (events.isEmpty()) return context.getString(R.string.no_logs);
        StringBuilder text = new StringBuilder();
        for (Event event : events) {
            if (text.length() > 0) text.append("\n\n");
            text.append(event.entry);
            if (event.interrupted) text.append(context.getString(R.string.log_interrupted));
        }
        return text.toString();
    }
}
