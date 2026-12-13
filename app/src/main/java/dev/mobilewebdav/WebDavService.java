package dev.mobilewebdav;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import dev.mobilewebdav.core.WebDavServer;
import dev.mobilewebdav.core.MultiShareStore;
import dev.mobilewebdav.core.ShareServer;
import dev.mobilewebdav.core.NfsServer;
import dev.mobilewebdav.core.SmbServer;
import dev.mobilewebdav.core.ResourceStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class WebDavService extends Service {
    static final String ACTION_START = "dev.mobilewebdav.START", ACTION_STOP = "dev.mobilewebdav.STOP";
    private static final int NOTIFICATION_ID = 1;
    private static final String CHANNEL = "webdav";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService setup = Executors.newSingleThreadExecutor();
    private volatile boolean destroyed;
    private volatile ShareServer pendingServer;
    private ShareServer server;
    private ShareConfig config;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.MulticastLock multicastLock;
    private NsdManager nsd;
    private NsdManager.RegistrationListener registration;
    private final Runnable renewWakeLock = new Runnable() {
        @Override public void run() {
            if (destroyed || server == null || wakeLock == null) return;
            // Keep a finite OS timeout as a fallback, and renew only while sharing.
            wakeLock.acquire(10 * 60 * 1000L);
            main.postDelayed(this, 5 * 60 * 1000L);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        NotificationChannel channel = new NotificationChannel(CHANNEL, getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (server != null || ServerState.starting) return START_NOT_STICKY;
        config = ShareConfig.load(this);
        int validation = config.validationError();
        if (validation != 0) { ServerState.error = validation; stopSelf(); return START_NOT_STICKY; }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification(getString(R.string.notification_starting)),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else startForeground(NOTIFICATION_ID, notification(getString(R.string.notification_starting)));
        } catch (RuntimeException e) {
            ServerState.error = R.string.error_foreground_denied;
            stopSelf();
            return START_NOT_STICKY;
        }
        ServerState.reset();
        ServerState.restoreAccess(this);
        ServerState.starting = true;
        setup.execute(() -> {
            ShareServer created = null;
            try {
                List<MultiShareStore.Mount> mounts = new ArrayList<>();
                for (SharedFolder folder : config.folders) {
                    SafResourceStore store = new SafResourceStore(getContentResolver(), folder.tree);
                    store.root(); // Verify every retained grant before exposing a port.
                    boolean writable = config.protocol == ShareConfig.Protocol.WEBDAV && folder.writable;
                    if (writable && !SafResourceStore.hasWritePermission(getContentResolver(), folder.tree))
                        throw new SecurityException("Directory write grant unavailable");
                    mounts.add(new MultiShareStore.Mount(folder.id, folder.mountName, store, writable));
                }
                MultiShareStore store = new MultiShareStore(mounts);
                if (destroyed) return;
                created = createServer(config, store, new ShareServer.Listener() {
                    @Override public void completed(String client, String method, String path, int status,
                                                    long bytes, boolean interrupted) {
                        ServerState.record(client, method, path, status, interrupted);
                    }
                    @Override public void failed(String message) {
                        main.post(() -> {
                            if (destroyed) return;
                            ServerState.error = R.string.error_listener_stopped; stopSelf();
                        });
                    }
                    @Override public void connected(String client, String agent) { ServerState.connected(client, agent); }
                    @Override public void transferred(String client, String agent, long sent, long received) {
                        ServerState.transferred(client, agent, sent, received);
                    }
                    @Override public void disconnected(String client, String agent) { ServerState.disconnected(client, agent); }
                });
                for (String ip : ServerState.savedDisabled(this)) created.setClientEnabled(ip, false);
                pendingServer = created;
                if (destroyed) { created.close(); return; }
                created.start(null, config.port);
                ShareServer ready = created;
                main.post(() -> {
                    if (destroyed) { ready.close(); return; }
                    server = ready;
                    pendingServer = null;
                    ServerState.server = ready;
                    ServerState.starting = false;
                    ServerState.running = true;
                    try {
                        acquireLocks();
                        registerDiscovery(config.port);
                        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(summary()));
                    } catch (RuntimeException e) {
                        ServerState.error = R.string.error_resources_unavailable;
                        stopSelf();
                    }
                });
            } catch (Exception e) {
                if (created != null) created.close();
                pendingServer = null;
                int error = e instanceof java.net.BindException ? R.string.error_port_in_use
                        : R.string.error_grant_unavailable;
                main.post(() -> {
                    if (destroyed) return;
                    ServerState.starting = false;
                    ServerState.error = error;
                    stopSelf();
                });
            }
        });
        return START_NOT_STICKY;
    }

    static ShareServer createServer(ShareConfig config, ResourceStore store, ShareServer.Listener listener) throws java.io.IOException {
        switch (config.protocol) {
            case NFS3: return new NfsServer(store, config.mountPort, listener);
            case SMB21: return new SmbServer(store, config.username, config.password, listener);
            default: return new WebDavServer(store, config.username, config.password, listener);
        }
    }

    /** A running service is not restarted when the language changes, so its notification is re-posted. */
    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (server != null) getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(summary()));
    }

    private String summary() {
        int writable = config.protocol == ShareConfig.Protocol.WEBDAV
                ? (int) config.folders.stream().filter(folder -> folder.writable).count() : 0;
        return config.protocol.label + " · "
                + getResources().getQuantityString(R.plurals.shared_folders, config.folders.size(), config.folders.size())
                + " · " + getString(R.string.notification_port, config.port)
                + " · " + getResources().getQuantityString(R.plurals.writable_folders, writable, writable);
    }

    private Notification notification(String content) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, WebDavService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.notification_title)).setContentText(content)
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, getString(R.string.stop_share), stop).build()).build();
    }

    private void acquireLocks() {
        PowerManager power = getSystemService(PowerManager.class);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mobilewebdav:sharing");
        wakeLock.setReferenceCounted(false);
        renewWakeLock.run();
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wifi != null) {
            multicastLock = wifi.createMulticastLock("mobilewebdav:discovery");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
        }
    }

    private void registerDiscovery(int port) {
        nsd = getSystemService(NsdManager.class);
        registration = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo info) {}
            @Override public void onRegistrationFailed(NsdServiceInfo info, int errorCode) {}
            @Override public void onServiceUnregistered(NsdServiceInfo info) {}
            @Override public void onUnregistrationFailed(NsdServiceInfo info, int errorCode) {}
        };
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName("Pocket " + config.protocol.label);
        info.setServiceType(config.protocol.discoveryType);
        info.setPort(port);
        info.setAttribute("path", "/");
        if (config.protocol == ShareConfig.Protocol.NFS3) {
            info.setAttribute("mountport", Integer.toString(config.mountPort));
            info.setAttribute("version", "3");
        }
        try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration); }
        catch (RuntimeException e) { registration = null; }
    }

    @Override public void onDestroy() {
        destroyed = true;
        main.removeCallbacks(renewWakeLock);
        if (server != null) server.close();
        ShareServer pending = pendingServer;
        if (pending != null) pending.close();
        pendingServer = null;
        setup.shutdownNow();
        if (nsd != null && registration != null) {
            try { nsd.unregisterService(registration); } catch (RuntimeException ignored) {}
        }
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        ServerState.server = null;
        ServerState.running = false;
        ServerState.starting = false;
        ServerState.stopped();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
