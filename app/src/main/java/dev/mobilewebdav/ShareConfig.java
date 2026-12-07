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
    private static final String PREFS = "share";
    final List<SharedFolder> folders;
    final String username, password;
    final int port;

    ShareConfig(List<SharedFolder> folders, String username, String password, int port) {
        this.folders = Collections.unmodifiableList(new ArrayList<>(folders));
        this.username = username; this.password = password; this.port = port;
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
                ServerState.error = "目录配置无法读取，请重新添加共享目录";
                folders.clear();
            }
        } else {
            String legacy = p.getString("tree", "");
            if (!legacy.isEmpty()) folders.add(SharedFolder.create(context, Uri.parse(legacy),
                    p.getString("folder", "共享目录"), folders));
        }
        ShareConfig config = new ShareConfig(folders, p.getString("username", "webdav"), password, p.getInt("port", 8080));
        if (!p.contains("folders")) config.save(context);
        return config;
    }
    void save(Context context) {
        JSONArray array = new JSONArray();
        try { for (SharedFolder folder : folders) array.put(folder.json()); }
        catch (JSONException e) { throw new IllegalStateException(e); }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("folders", array.toString()).remove("tree").remove("folder")
                .putString("username", username).putString("password", password).putInt("port", port).apply();
    }
    String validationError() {
        if (folders.isEmpty()) return "请先添加共享目录";
        if (port < 1024 || port > 65535) return "端口应在 1024–65535 之间";
        if (!username.matches("[A-Za-z0-9_.-]{1,64}")) return "用户名请使用字母、数字、点、下划线或短横线（最多 64 位）";
        if (!password.matches("[\\x21-\\x7E]{8,128}")) return "密码请使用 8–128 位可见英文字符，不含空格";
        return null;
    }
}
