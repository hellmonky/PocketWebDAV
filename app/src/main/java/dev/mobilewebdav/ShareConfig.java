package dev.mobilewebdav;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;

final class ShareConfig {
    enum Protocol {
        WEBDAV("WebDAV", 8080, "_webdav._tcp."),
        NFS3("NFSv3", 2049, "_nfs._tcp."),
        SMB21("SMB2.1", 1445, "_smb._tcp.");
        final String label, discoveryType;
        final int defaultPort;
        Protocol(String label, int defaultPort, String discoveryType) {
            this.label = label; this.defaultPort = defaultPort; this.discoveryType = discoveryType;
        }
        static Protocol parse(String value) {
            try { return valueOf(value); } catch (IllegalArgumentException | NullPointerException e) { return WEBDAV; }
        }
    }
    private static final String PREFS = "share";
    final List<SharedFolder> folders;
    final String username, password;
    final int port;
    final Protocol protocol;
    final int mountPort;

    ShareConfig(List<SharedFolder> folders, String username, String password, int port) {
        this(folders, username, password, port, Protocol.WEBDAV, 20048);
    }
    ShareConfig(List<SharedFolder> folders, String username, String password, int port, Protocol protocol, int mountPort) {
        this.folders = Collections.unmodifiableList(new ArrayList<>(folders));
        this.username = username; this.password = password; this.port = port;
        this.protocol = protocol; this.mountPort = mountPort;
    }
    ShareConfig withFolders(List<SharedFolder> value) {
        return new ShareConfig(value, username, password, port, protocol, mountPort);
    }
    String endpoint(String ip, SharedFolder folder) {
        switch (protocol) {
            case NFS3: return "nfs://" + ip + ":" + port + "/";
            case SMB21: return "smb://" + ip + ":" + port + "/" + Uri.encode(folder.mountName) + "/";
            default: return "http://" + ip + ":" + port + "/";
        }
    }
    String connectionText(Context context, String endpoint) {
        switch (protocol) {
            case NFS3: return context.getString(R.string.copied_nfs_configuration, endpoint, port, mountPort);
            case SMB21: return context.getString(R.string.copied_smb_configuration, endpoint, username, password);
            default: return context.getString(R.string.copied_configuration, endpoint, username, password);
        }
    }
    int note() {
        return protocol == Protocol.NFS3 ? R.string.nfs_note
                : protocol == Protocol.SMB21 ? R.string.smb_note : R.string.webdav_note;
    }
    static ShareConfig load(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String password = p.getString("password", "");
        if (password.isEmpty()) {
            String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
            SecureRandom random = new SecureRandom();
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 12; i++) b.append(alphabet.charAt(random.nextInt(alphabet.length())));
            password = b.toString();
            p.edit().putString("password", password).apply();
        }
        List<SharedFolder> folders = new ArrayList<>();
        if (p.contains("folders")) {
            try {
                JSONArray array = new JSONArray(p.getString("folders", "[]"));
                for (int i = 0; i < array.length(); i++) folders.add(SharedFolder.fromJson(array.getJSONObject(i)));
            } catch (JSONException | RuntimeException e) {
                ServerState.error = R.string.error_config_unreadable;
                folders.clear();
            }
        } else {
            String legacy = p.getString("tree", "");
            if (!legacy.isEmpty()) folders.add(SharedFolder.create(context, Uri.parse(legacy),
                    p.getString("folder", "共享目录"), folders));
        }
        Protocol protocol = Protocol.parse(p.getString("protocol", "WEBDAV"));
        ShareConfig config = new ShareConfig(folders, p.getString("username", "webdav"), password,
                p.getInt("port", protocol.defaultPort), protocol, p.getInt("mountPort", 20048));
        if (!p.contains("folders")) config.save(context);
        return config;
    }
    void save(Context context) {
        JSONArray array = new JSONArray();
        try { for (SharedFolder folder : folders) array.put(folder.json()); }
        catch (JSONException e) { throw new IllegalStateException(e); }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("folders", array.toString()).remove("tree").remove("folder")
                .putString("username", username).putString("password", password).putInt("port", port)
                .putString("protocol", protocol.name()).putInt("mountPort", mountPort).apply();
    }
    /** Returns the message to show, or 0 when sharing may start. */
    int validationError() {
        if (folders.isEmpty()) return R.string.error_no_folders;
        if (port < 1024 || port > 65535) return R.string.error_port_range;
        if (protocol == Protocol.NFS3) {
            if (mountPort < 1024 || mountPort > 65535 || mountPort == port) return R.string.error_mount_port;
            return 0;
        }
        if (!username.matches("[A-Za-z0-9_.-]{1,64}")) return R.string.error_username;
        if (!password.matches("[\\x21-\\x7E]{8,128}")) return R.string.error_password;
        return 0;
    }
}
