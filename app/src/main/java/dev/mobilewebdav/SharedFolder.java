package dev.mobilewebdav;

import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import java.io.File;
import java.util.List;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;

final class SharedFolder {
    final String id, name, displayPath, mountName;
    final Uri tree;
    final boolean writable;

    SharedFolder(String id, Uri tree, String name, String displayPath, String mountName) {
        this(id, tree, name, displayPath, mountName, false);
    }
    private SharedFolder(String id, Uri tree, String name, String displayPath, String mountName, boolean writable) {
        this.id = id; this.tree = tree; this.name = name;
        this.displayPath = displayPath; this.mountName = mountName;
        this.writable = writable;
    }
    SharedFolder withWritable(boolean value) {
        return new SharedFolder(id, tree, name, displayPath, mountName, value);
    }
    static SharedFolder create(Context context, Uri tree, String name, List<SharedFolder> folders) {
        String base = name.replaceAll("[/\\\\\\p{Cntrl}]", "_");
        if (base.isEmpty() || base.equals(".") || base.equals("..")) base = "共享目录";
        String alias = base;
        for (int suffix = 2; hasAlias(folders, alias); suffix++) alias = base + " (" + suffix + ")";
        return new SharedFolder(UUID.randomUUID().toString(), tree, name, resolvePath(context, tree), alias);
    }
    private static boolean hasAlias(List<SharedFolder> folders, String alias) {
        for (SharedFolder folder : folders) if (folder.mountName.equals(alias)) return true;
        return false;
    }
    static String resolvePath(Context context, Uri tree) {
        // SAF does not expose a physical path for every provider. Show its full
        // authorized URI when a real external-storage path cannot be resolved.
        if ("com.android.externalstorage.documents".equals(tree.getAuthority())) {
            String document = DocumentsContract.getTreeDocumentId(tree);
            int colon = document.indexOf(':');
            if (colon >= 0) {
                String volume = document.substring(0, colon), relative = document.substring(colon + 1);
                File root = null;
                if ("primary".equalsIgnoreCase(volume)) root = Environment.getExternalStorageDirectory();
                else {
                    for (File directory : context.getExternalFilesDirs(null)) {
                        if (directory == null) continue;
                        String path = directory.getAbsolutePath();
                        int android = path.indexOf("/Android/");
                        if (android > 0) {
                            File candidate = new File(path.substring(0, android));
                            if (candidate.getName().equalsIgnoreCase(volume)) { root = candidate; break; }
                        }
                    }
                }
                if (root != null) return relative.isEmpty() ? root.getAbsolutePath() : new File(root, relative).getAbsolutePath();
            }
        }
        return tree.toString();
    }
    JSONObject json() throws JSONException {
        return new JSONObject().put("id", id).put("tree", tree.toString()).put("name", name)
                .put("path", displayPath).put("mount", mountName).put("writable", writable);
    }
    static SharedFolder fromJson(JSONObject json) throws JSONException {
        return new SharedFolder(json.getString("id"), Uri.parse(json.getString("tree")),
                json.getString("name"), json.getString("path"), json.getString("mount"), json.optBoolean("writable", false));
    }
}
