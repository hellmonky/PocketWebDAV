package dev.mobilewebdav;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.os.CancellationSignal;
import android.provider.DocumentsProvider;
import android.util.TypedValue;
import android.widget.Switch;
import android.widget.EditText;
import android.view.View;
import android.widget.TextView;
import android.graphics.Bitmap;
import android.graphics.Color;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.time.Duration;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import dev.mobilewebdav.core.ResourceStore;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;

/** Android framework tests complement TCP tests; they do not simulate a hotspot. */
@RunWith(org.robolectric.RobolectricTestRunner.class)
@Config(sdk = {26, 34})
public class AndroidAppTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private Context context;
    private Uri tree;

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("share", Context.MODE_PRIVATE).edit().clear().commit();
        context.getSharedPreferences("device_access", Context.MODE_PRIVATE).edit().clear().commit();
        ServerState.starting = false;
        ServerState.running = false;
        ServerState.server = null;
        ServerState.reset();
        tree = DocumentsContract.buildTreeDocumentUri("test.documents", "root");
        TestDocuments provider = new TestDocuments();
        ProviderInfo info = new ProviderInfo();
        info.authority = "test.documents";
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal("test.documents", provider);
    }

    @After public void tearDown() {
        ServerState.server = null;
        ServerState.starting = false;
        ServerState.running = false;
    }

    @Test public void initialPasswordPersistsAcrossLoadsAndConfigurationRoundTrips() {
        ShareConfig first = ShareConfig.load(context);
        ShareConfig second = ShareConfig.load(context);
        assertEquals(12, first.password.length());
        assertEquals(first.password, second.password);
        assertEquals("webdav", first.username);
        assertEquals(8080, first.port);
        ShareConfig configured = config(tree, "Movies", "viewer", "pass12345", 8088);
        assertEquals(0, config(tree, "Movies", "viewer", "pass12345", 8080).validationError());
        configured.save(context);
        ShareConfig restored = ShareConfig.load(context);
        assertEquals(tree, restored.folders.get(0).tree);
        assertEquals("Movies", restored.folders.get(0).name);
        assertEquals("viewer", restored.username);
        assertEquals("pass12345", restored.password);
        assertEquals(8088, restored.port);
    }

    @Test public void invalidFolderPortAndCredentialsAreRejectedBeforeServiceStart() {
        assertNotEquals(0, config(null, "", "viewer", "pass12345", 8080).validationError());
        assertNotEquals(0, config(tree, "Movies", "viewer", "pass12345", 80).validationError());
        assertNotEquals(0, config(tree, "Movies", "viewer", "pass12345", 65536).validationError());
        assertNotEquals(0, config(tree, "Movies", "user:bad", "pass12345", 8080).validationError());
        assertNotEquals(0, config(tree, "Movies", "viewer", "short", 8080).validationError());
        assertNotEquals(0, config(tree, "Movies", "viewer", "with space", 8080).validationError());
        assertEquals(R.string.error_port_range, config(tree, "Movies", "viewer", "pass12345", 80).validationError());
    }

    @Test public void protocolSettingsMigratePersistAndValidateNfsPortsWithoutCredentials() {
        ShareConfig legacy = config(tree, "Movies", "viewer", "pass12345", 8088);
        legacy.save(context);
        assertEquals(ShareConfig.Protocol.WEBDAV, ShareConfig.load(context).protocol);
        ShareConfig nfs = new ShareConfig(legacy.folders, "", "", 2049, ShareConfig.Protocol.NFS3, 20048);
        assertEquals(0, nfs.validationError());
        nfs.save(context);
        ShareConfig restored = ShareConfig.load(context);
        assertEquals(ShareConfig.Protocol.NFS3, restored.protocol);
        assertEquals(20048, restored.mountPort);
        assertEquals(R.string.error_mount_port,
                new ShareConfig(legacy.folders, "", "", 2049, ShareConfig.Protocol.NFS3, 2049).validationError());
        assertEquals(R.string.error_mount_port,
                new ShareConfig(legacy.folders, "", "", 2049, ShareConfig.Protocol.NFS3, 111).validationError());
        assertEquals(ShareConfig.Protocol.NFS3, restored.withFolders(Collections.emptyList()).protocol);
        context.getSharedPreferences("share", 0).edit().putString("protocol", "unknown").commit();
        assertEquals(ShareConfig.Protocol.WEBDAV, ShareConfig.load(context).protocol);
    }

    @Test public void switchingProtocolsEnforcesReadOnlyUiAndPreservesDavWritePreference() {
        ShareConfig original = config(tree, "Movies", "viewer", "pass12345", 8080);
        original.withFolders(Collections.singletonList(original.folders.get(0).withWritable(true))).save(context);
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        android.widget.Spinner protocol = activity.findViewById(R.id.protocol);
        protocol.setSelection(ShareConfig.Protocol.NFS3.ordinal());
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals("2049", ((EditText) activity.findViewById(R.id.port)).getText().toString());
        assertFalse(activity.findViewById(R.id.username).isShown());
        assertTrue(activity.findViewById(R.id.mount_port).isShown());
        Switch permission = activity.findViewById(R.id.folder_writable);
        assertFalse(permission.isEnabled()); assertFalse(permission.isChecked());
        assertTrue(ShareConfig.load(context).folders.get(0).writable);
        protocol.setSelection(ShareConfig.Protocol.SMB21.ordinal());
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals("1445", ((EditText) activity.findViewById(R.id.port)).getText().toString());
        assertTrue(activity.findViewById(R.id.username).isShown());
        assertFalse(activity.findViewById(R.id.mount_port).isShown());
        protocol.setSelection(ShareConfig.Protocol.WEBDAV.ordinal());
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertTrue(((Switch) activity.findViewById(R.id.folder_writable)).isChecked());
        assertTrue(activity.findViewById(R.id.folder_writable).isEnabled());
        controller.pause().stop().destroy();
    }

    @Test public void connectionConfigAndFactoryUseSelectedProtocol() throws Exception {
        ShareConfig dav = config(tree, "Movies", "viewer", "pass12345", 8080);
        SafResourceStore store = new SafResourceStore(context.getContentResolver(), tree);
        for (ShareConfig.Protocol protocol : ShareConfig.Protocol.values()) {
            ShareConfig config = new ShareConfig(dav.folders, dav.username, dav.password, protocol.defaultPort, protocol, 20048);
            String endpoint = config.endpoint("192.168.1.2", config.folders.get(0));
            assertTrue(config.connectionText(context, endpoint).contains(protocol.label));
            if (protocol == ShareConfig.Protocol.NFS3) {
                assertEquals("nfs://192.168.1.2:2049/", endpoint);
                assertTrue(config.connectionText(context, endpoint).contains("mountport=20048"));
                assertFalse(config.connectionText(context, endpoint).contains(config.password));
            } else if (protocol == ShareConfig.Protocol.SMB21) {
                assertEquals("smb://192.168.1.2:1445/Movies/", endpoint);
            }
            try (dev.mobilewebdav.core.ShareServer server = WebDavService.createServer(config, store, null)) {
                assertEquals(protocol == ShareConfig.Protocol.NFS3 ? dev.mobilewebdav.core.NfsServer.class
                        : protocol == ShareConfig.Protocol.SMB21 ? dev.mobilewebdav.core.SmbServer.class
                        : dev.mobilewebdav.core.WebDavServer.class, server.getClass());
            }
        }
    }

    @Test public void safMapsNullMetadataAndResolvesOnlyActualChildren() throws Exception {
        SafResourceStore store = new SafResourceStore(context.getContentResolver(), tree);
        ResourceStore.Node root = store.root();
        assertTrue(root.directory);
        assertEquals("Movies", root.name);
        assertEquals(1, store.children(root).size());
        ResourceStore.Node file = store.child(root, "中文+视频.mp4");
        assertNotNull(file);
        assertEquals(-1, file.size);
        assertEquals(0, file.modified);
        assertEquals("video/mp4", file.mime);
        assertNull(store.child(root, "missing.mp4"));
    }

    @Test public void screenRestoresInputsAndPersistsEditsWhenPaused() {
        config(tree, "Movies", "viewer", "pass12345", 9090).save(context);
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        EditText user = activity.findViewById(R.id.username);
        EditText port = activity.findViewById(R.id.port);
        assertEquals("viewer", user.getText().toString());
        assertEquals("9090", port.getText().toString());
        user.setText("viewer2");
        port.setText("9091");
        controller.pause().stop().destroy();
        ShareConfig restored = ShareConfig.load(context);
        assertEquals("viewer2", restored.username);
        assertEquals(9091, restored.port);
        assertEquals(tree, restored.folders.get(0).tree);
    }

    @Test public void runningServiceDisablesConfigurationEdits() {
        config(tree, "Movies", "viewer", "pass12345", 9090).save(context);
        ServerState.running = true;
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertFalse(controller.get().findViewById(R.id.username).isEnabled());
        assertFalse(controller.get().findViewById(R.id.password).isEnabled());
        assertFalse(controller.get().findViewById(R.id.port).isEnabled());
        controller.pause().stop().destroy();
    }

    @Test public void legacyDirectoryAndCredentialsMigrateOnceWithoutLosingGrant() {
        context.getSharedPreferences("share", 0).edit().putString("tree", tree.toString())
                .putString("folder", "Movies").putString("username", "legacy").putString("password", "pass12345")
                .putInt("port", 8081).commit();
        ShareConfig migrated = ShareConfig.load(context), again = ShareConfig.load(context);
        assertEquals(1, migrated.folders.size());
        assertEquals(tree, migrated.folders.get(0).tree);
        assertEquals(migrated.folders.get(0).id, again.folders.get(0).id);
        assertEquals("legacy", again.username);
        assertEquals("pass12345", again.password);
        assertEquals(8081, again.port);
        assertFalse(again.folders.get(0).writable);
        assertFalse(context.getSharedPreferences("share", 0).contains("tree"));
    }
    @Test public void directoryPermissionsDefaultToReadOnlyAndPersistIndependently() throws Exception {
        List<SharedFolder> folders = new ArrayList<>();
        SharedFolder first = SharedFolder.create(context, tree, "First", folders);
        folders.add(first);
        folders.add(SharedFolder.create(context, DocumentsContract.buildTreeDocumentUri("test.documents", "second"),
                "Second", folders).withWritable(true));
        new ShareConfig(folders, "viewer", "pass12345", 8080).save(context);
        ShareConfig restored = ShareConfig.load(context);
        assertFalse(restored.folders.get(0).writable);
        assertTrue(restored.folders.get(1).writable);
        assertEquals(first.id, restored.folders.get(0).id);
        org.json.JSONObject legacy = folders.get(1).json();
        legacy.remove("writable");
        assertFalse(SharedFolder.fromJson(legacy).writable);
    }
    @Test public void directorySwitchPersistsPermissionAndIsDisabledDuringSharing() {
        config(tree, "Movies", "viewer", "pass12345", 8080).save(context);
        context.getContentResolver().takePersistableUriPermission(tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        assertFalse(((Switch) activity.findViewById(R.id.folder_writable)).isChecked());
        ((Switch) activity.findViewById(R.id.folder_writable)).setChecked(true);
        assertTrue(ShareConfig.load(context).folders.get(0).writable);
        assertEquals(context.getString(R.string.permission_read_write),
                ((Switch) activity.findViewById(R.id.folder_writable)).getText().toString());
        ((Switch) activity.findViewById(R.id.folder_writable)).setChecked(false);
        assertFalse(ShareConfig.load(context).folders.get(0).writable);
        ServerState.running = true;
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertFalse(activity.findViewById(R.id.folder_writable).isEnabled());
        controller.pause().stop().destroy();
    }
    @Test public void enablingAnOldReadOnlyGrantRequestsTheSameDirectoryWithoutChangingPolicy() {
        config(tree, "Movies", "viewer", "pass12345", 8080).save(context);
        context.getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        ((Switch) activity.findViewById(R.id.folder_writable)).setChecked(true);
        org.robolectric.shadows.ShadowActivity.IntentForResult request =
                org.robolectric.Shadows.shadowOf(activity).getNextStartedActivityForResult();
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, request.intent.getAction());
        assertEquals(tree, request.intent.getParcelableExtra(DocumentsContract.EXTRA_INITIAL_URI));
        assertTrue((request.intent.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0);
        assertFalse(ShareConfig.load(context).folders.get(0).writable);
        activity.onActivityResult(request.requestCode, android.app.Activity.RESULT_CANCELED, null);
        assertFalse(((Switch) activity.findViewById(R.id.folder_writable)).isChecked());
        controller.pause().stop().destroy();
    }
    @Test public void safCreatesWritesTruncatesRenamesAndDeletesProviderDocuments() throws Exception {
        File directory = temporary.newFolder("documents");
        WriteDocuments provider = new WriteDocuments(directory);
        ProviderInfo info = new ProviderInfo();
        info.authority = "write.documents"; info.exported = true; info.grantUriPermissions = true;
        info.readPermission = info.writePermission = "android.permission.MANAGE_DOCUMENTS";
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal(info.authority, provider);
        Uri writeTree = DocumentsContract.buildTreeDocumentUri(info.authority, "root");
        SafResourceStore store = new SafResourceStore(context.getContentResolver(), writeTree);
        ResourceStore.Node root = store.root();
        ResourceStore.Node folder = store.create(root, "文件夹", "httpd/unix-directory");
        assertTrue(folder.directory);
        ResourceStore.Node file = store.create(folder, "测试.txt", "text/plain");
        try (OutputStream output = store.write(file)) { output.write(new byte[]{1, 2, 3, 4}); }
        try (OutputStream output = store.write(file)) { output.write(new byte[]{8}); }
        assertArrayEquals(new byte[]{8}, Files.readAllBytes(new File(directory, "文件夹/测试.txt").toPath()));
        ResourceStore.Node renamed = store.rename(file, folder, "新名.txt");
        assertEquals("新名.txt", renamed.name);
        assertNull(store.child(folder, "测试.txt"));
        assertNotNull(store.child(folder, "新名.txt"));
        store.delete(folder);
        assertFalse(new File(directory, "文件夹").exists());
        try { store.delete(root); fail("Root deletion must be refused"); }
        catch (SecurityException expected) { assertTrue(directory.exists()); }
    }
    @Test public void multipleDirectoriesHaveStableUniqueNamesAndCompletePaths() {
        Uri firstTree = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:Documents/Movies");
        Uri secondTree = DocumentsContract.buildTreeDocumentUri("test.documents", "other:Movies");
        List<SharedFolder> folders = new ArrayList<>();
        folders.add(SharedFolder.create(context, firstTree, "Movies", folders));
        folders.add(SharedFolder.create(context, secondTree, "Movies", folders));
        assertTrue(folders.get(0).displayPath.endsWith("/Documents/Movies"));
        assertEquals(secondTree.toString(), folders.get(1).displayPath);
        assertEquals("Movies (2)", folders.get(1).mountName);
        new ShareConfig(folders, "viewer", "pass12345", 8080).save(context);
        ShareConfig restored = ShareConfig.load(context);
        assertEquals(2, restored.folders.size());
        assertEquals(folders.get(1).id, restored.folders.get(1).id);
        assertEquals("Movies (2)", restored.folders.get(1).mountName);
    }
    @Test public void qrRoundTripsEndpointAndReservedCredentialCharacters() throws Exception {
        String payload = ConnectionQr.payload("http://192.168.1.1:8080/", "viewer", "pa:ss@/?#%+");
        Uri uri = Uri.parse(payload);
        assertEquals("viewer:pa:ss@/?#%+", uri.getUserInfo());
        assertEquals("192.168.1.1", uri.getHost());
        assertEquals(8080, uri.getPort());
        assertEquals("/", uri.getPath());
        Bitmap image = ConnectionQr.bitmap(payload, 768);
        int[] pixels = new int[768 * 768];
        image.getPixels(pixels, 0, 768, 0, 0, 768, 768);
        assertEquals(payload, new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
                new RGBLuminanceSource(768, 768, pixels)))).getText());
    }
    @Test public void pagesSwitchAndStatusIsOutsideScrollableContent() {
        config(tree, "Movies", "viewer", "pass12345", 8080).save(context);
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        assertEquals(View.VISIBLE, activity.findViewById(R.id.setup_page).getVisibility());
        assertEquals(View.GONE, activity.findViewById(R.id.sharing_page).getVisibility());
        View status = activity.findViewById(R.id.pinned_status);
        for (android.view.ViewParent parent = status.getParent(); parent != null; parent = parent.getParent())
            assertFalse(parent instanceof android.widget.ScrollView);
        ServerState.running = true;
        ServerState.connected("192.168.1.2", "Test Player");
        ServerState.transferred("192.168.1.2", "Test Player", 4096, 128);
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(View.GONE, activity.findViewById(R.id.setup_page).getVisibility());
        assertEquals(View.VISIBLE, activity.findViewById(R.id.sharing_page).getVisibility());
        assertEquals(context.getString(R.string.status_connected,
                context.getResources().getQuantityString(R.plurals.devices, 1, 1)),
                ((TextView) status).getText().toString());
        android.widget.LinearLayout devices = activity.findViewById(R.id.devices);
        assertEquals("192.168.1.2", ((Ui.DeviceCard) devices.getChildAt(0)).address.getText().toString());
        assertNull(activity.findViewById(R.id.detailed_logs));
        ServerState.running = false;
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(View.VISIBLE, activity.findViewById(R.id.setup_page).getVisibility());
        controller.pause().stop().destroy();
    }
    @Test public void peerTrafficAccumulatesAndRecentConnectionExpires() {
        ServerState.connected("192.168.1.2", "Test Player");
        ServerState.connected("192.168.1.2", "Test Player");
        ServerState.transferred("192.168.1.2", "Test Player", 4096, 128);
        ServerState.disconnected("192.168.1.2", "Test Player");
        ServerState.Snapshot snapshot = ServerState.snapshot();
        assertEquals(1, snapshot.connected); assertEquals(1, snapshot.active);
        assertEquals(4096, snapshot.sent); assertEquals(128, snapshot.received);
        ServerState.disconnected("192.168.1.2", "Test Player");
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(61));
        assertEquals(0, ServerState.snapshot().connected);
        assertEquals(1, ServerState.snapshot().devices.size());
        ServerState.reset();
        assertEquals(0, ServerState.snapshot().sent); assertEquals(0, ServerState.snapshot().devices.size());
    }
    @Test public void deviceTrafficGroupsApplicationsByIpAndTotalsIncludeOtherDevices() {
        ServerState.connected("192.168.1.2", "Player");
        ServerState.transferred("192.168.1.2", "Player", 4096, 52);
        ServerState.disconnected("192.168.1.2", "Player");
        ServerState.connected("192.168.1.2", "Browser");
        ServerState.transferred("192.168.1.2", "Browser", 2048, 10);
        ServerState.disconnected("192.168.1.2", "Browser");
        ServerState.connected("192.168.1.3", "Other");
        ServerState.transferred("192.168.1.3", "Other", 1024, 0);
        ServerState.Snapshot snapshot = ServerState.snapshot();
        assertEquals(2, snapshot.devices.size());
        assertEquals(7168, snapshot.sent); assertEquals(62, snapshot.received);
        ServerState.Device device = ServerState.device("192.168.1.2");
        assertEquals(6144, device.sent); assertEquals(62, device.received);
        assertEquals(2, device.agents.size()); assertEquals(2, device.requests);
        device.agents.clear();
        assertEquals(2, ServerState.device("192.168.1.2").agents.size());
    }
    @Test public void deviceDetailsOpenSelectedIpAndAccessRulesPersistUntilEnabled() {
        config(tree, "Movies", "viewer", "pass12345", 8080).save(context);
        ServerState.running = true;
        ServerState.connected("192.168.1.2", "Player");
        ServerState.transferred("192.168.1.2", "Player", 4096, 52);
        ServerState.disconnected("192.168.1.2", "Player");
        ActivityController<MainActivity> main = Robolectric.buildActivity(MainActivity.class).setup();
        android.widget.LinearLayout devices = main.get().findViewById(R.id.devices);
        devices.getChildAt(0).performClick();
        android.content.Intent intent = org.robolectric.Shadows.shadowOf(main.get()).getNextStartedActivity();
        assertEquals("192.168.1.2", intent.getStringExtra(DeviceActivity.EXTRA_IP));
        ActivityController<DeviceActivity> details = Robolectric.buildActivity(DeviceActivity.class, intent).setup();
        assertEquals("4.0 KB", ((TextView) details.get().findViewById(R.id.traffic_sent)).getText().toString());
        details.get().findViewById(R.id.device_access).performClick();
        assertTrue(ServerState.device("192.168.1.2").disabled);
        assertEquals(0, ServerState.snapshot().connected);
        assertTrue(ServerState.savedDisabled(context).contains("192.168.1.2"));
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(61));
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        android.widget.LinearLayout blocked = main.get().findViewById(R.id.disabled_devices);
        assertEquals(1, blocked.getChildCount());
        ServerState.reset(); ServerState.restoreAccess(context);
        assertTrue(ServerState.device("192.168.1.2").disabled);
        details.get().findViewById(R.id.device_access).performClick();
        assertFalse(ServerState.savedDisabled(context).contains("192.168.1.2"));
        details.pause().stop().destroy(); main.pause().stop().destroy();
    }
    @Test public void singleShareControlIsOutsideScrollOnBothPages() {
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        View toggle = controller.get().findViewById(R.id.share_toggle);
        for (android.view.ViewParent parent = toggle.getParent(); parent != null; parent = parent.getParent())
            assertFalse(parent instanceof android.widget.ScrollView);
        assertEquals("Start sharing", ((TextView) toggle).getText().toString());
        ServerState.running = true;
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals("Stop sharing", ((TextView) toggle).getText().toString());
        assertSame(toggle, controller.get().findViewById(R.id.share_toggle));
        controller.pause().stop().destroy();
    }
    @Test public void installedVersionIsVisibleOutsideScrollOnSetupAndSharingPages() throws Exception {
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        TextView title = controller.get().findViewById(R.id.brand_title);
        android.content.pm.PackageInfo installed = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
        assertEquals(BuildConfig.VERSION_NAME, installed.versionName);
        assertEquals(BuildConfig.VERSION_CODE, installed.versionCode);
        assertEquals("Pocket WebDAV " + installed.versionName, title.getText().toString());
        assertTrue(title.isShown());
        for (android.view.ViewParent parent = title.getParent(); parent != null; parent = parent.getParent())
            assertFalse(parent instanceof android.widget.ScrollView);
        ServerState.running = true;
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertSame(title, controller.get().findViewById(R.id.brand_title));
        assertTrue(title.isShown());
        assertEquals("Pocket WebDAV " + installed.versionName, title.getText().toString());
        controller.pause().stop().destroy();
    }
    @Test @Config(qualifiers = "zh-rCN")
    public void interfaceLanguageFollowsTheSystemLocale() {
        config(tree, "Movies", "viewer", "pass12345", 8080).save(context);
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        assertEquals("口袋 WebDAV " + BuildConfig.VERSION_NAME,
                ((TextView) activity.findViewById(R.id.brand_title)).getText().toString());
        assertEquals("开始共享", ((TextView) activity.findViewById(R.id.share_toggle)).getText().toString());
        ServerState.running = true;
        ServerState.connected("192.168.1.2", "Test Player");
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals("关闭共享", ((TextView) activity.findViewById(R.id.share_toggle)).getText().toString());
        assertEquals("●  已连接 · 1 台设备", ((TextView) activity.findViewById(R.id.pinned_status)).getText().toString());
        controller.pause().stop().destroy();
    }
    @Test
    public void lightSystemModeUsesTheLightPalette() {
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        assertEquals(Color.WHITE, themed(controller.get(), R.attr.card));
        assertEquals(themed(controller.get(), R.attr.ink), ((TextView) controller.get().findViewById(R.id.brand_title)).getCurrentTextColor());
        controller.pause().stop().destroy();
    }
    @Test @Config(qualifiers = "night")
    public void darkSystemModeUsesTheDarkPalette() {
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        assertNotEquals(Color.WHITE, themed(controller.get(), R.attr.card));
        assertEquals(themed(controller.get(), R.attr.ink), ((TextView) controller.get().findViewById(R.id.brand_title)).getCurrentTextColor());
        controller.pause().stop().destroy();
    }
    @Test public void runningNotificationFollowsTheLanguageOfTheSystem() throws Exception {
        int port;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) { port = probe.getLocalPort(); }
        config(tree, "Movies", "viewer", "pass12345", port).save(context);
        ServiceController<WebDavService> controller = Robolectric.buildService(WebDavService.class,
                new Intent(context, WebDavService.class).setAction(WebDavService.ACTION_START)).create().startCommand(0, 0);
        try {
            for (int i = 0; i < 200 && !ServerState.running; i++) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                Thread.sleep(10);
            }
            assertTrue(ServerState.running);
            assertEquals("WebDAV · 1 folder · port " + port + " · 0 writable", notificationText());
            RuntimeEnvironment.setQualifiers("zh-rCN");
            // The system delivers a configuration change to a running service.
            controller.get().onConfigurationChanged(RuntimeEnvironment.getApplication().getResources().getConfiguration());
            assertEquals("WebDAV · 1 个目录 · 端口 " + port + " · 0 个可写", notificationText());
        } finally { controller.destroy(); }
    }
    @Test public void readOnlyServicesIgnoreDavWriteGrantAndRestoreIpRulesBeforeListening() throws Exception {
        ShareConfig original = config(tree, "Movies", "viewer", "pass12345", 8080);
        List<SharedFolder> folders = Collections.singletonList(original.folders.get(0).withWritable(true));
        for (ShareConfig.Protocol protocol : new ShareConfig.Protocol[]{ShareConfig.Protocol.NFS3, ShareConfig.Protocol.SMB21}) {
            int port, mountPort;
            try (java.net.ServerSocket data = new java.net.ServerSocket(0);
                 java.net.ServerSocket mount = new java.net.ServerSocket(0)) {
                port = data.getLocalPort(); mountPort = mount.getLocalPort();
            }
            new ShareConfig(folders, "viewer", "pass12345", port, protocol, mountPort).save(context);
            context.getSharedPreferences("device_access", 0).edit()
                    .putStringSet("disabled_ips", Collections.singleton("127.0.0.1")).commit();
            ServiceController<WebDavService> controller = Robolectric.buildService(WebDavService.class,
                    new Intent(context, WebDavService.class).setAction(WebDavService.ACTION_START)).create().startCommand(0, 0);
            try {
                for (int i = 0; i < 200 && !ServerState.running; i++) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                    Thread.sleep(10);
                }
                assertTrue(ServerState.running);
                assertFalse(ServerState.server.isClientEnabled("127.0.0.1"));
                assertTrue(notificationText().startsWith(protocol.label));
                assertTrue(notificationText().endsWith("0 writable"));
                assertTrue(ShareConfig.load(context).folders.get(0).writable);
            } finally { controller.destroy(); }
            assertNull(ServerState.server); assertFalse(ServerState.running); assertFalse(ServerState.starting);
            assertPortReleased(port);
            if (protocol == ShareConfig.Protocol.NFS3) assertPortReleased(mountPort);
        }
    }
    /** Rebinding proves the port was released; SO_REUSEADDR and the retry absorb host timing. */
    private static void assertPortReleased(int port) throws Exception {
        Exception failure = null;
        for (int attempt = 0; attempt < 40; attempt++) {
            try (java.net.ServerSocket rebound = new java.net.ServerSocket()) {
                rebound.setReuseAddress(true);
                rebound.bind(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), port));
                assertEquals(port, rebound.getLocalPort());
                return;
            } catch (Exception e) {
                failure = e;
                try { Thread.sleep(50); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw failure; }
            }
        }
        throw failure;
    }

    private static String notificationText() {
        android.app.NotificationManager manager = RuntimeEnvironment.getApplication()
                .getSystemService(android.app.NotificationManager.class);
        return org.robolectric.Shadows.shadowOf(manager).getNotification(1)
                .extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString();
    }
    private static int themed(android.app.Activity activity, int attribute) {
        TypedValue value = new TypedValue();
        activity.getTheme().resolveAttribute(attribute, value, true);
        return value.data;
    }
    @Test public void compactLayoutAlignsHeaderAndConnectionColumnsAndPreservesLongValues() {
        String user = "viewer.abcdefghijklmnopqrstuvwxyz.abcdefghijklmnop";
        String pass = "Secret:/@+12345";
        config(tree, "Movies", user, pass, 8080).save(context);
        ServerState.running = true;
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        TextView address = activity.findViewById(R.id.addresses);
        address.setText("http://192.168.123.234:8080/very-long-shared-directory/");
        View decor = activity.getWindow().getDecorView();
        float density = activity.getResources().getDisplayMetrics().density;
        int width = Math.round(360 * density), height = Math.round(800 * density);
        decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, width, height);
        int[] title = new int[2], toggle = new int[2];
        View titleGroup = activity.findViewById(R.id.header_text), action = activity.findViewById(R.id.share_toggle);
        titleGroup.getLocationOnScreen(title); action.getLocationOnScreen(toggle);
        assertTrue(Math.abs(title[1] + titleGroup.getHeight() / 2 - toggle[1] - action.getHeight() / 2) <= 1);
        assertTrue(action.getHeight() >= Math.round(48 * density));
        TextView brand = activity.findViewById(R.id.brand_title);
        assertEquals(1, brand.getLineCount());
        assertEquals(brand.getText().length(), brand.getLayout().getLineEnd(0));
        assertTrue(brand.getLayout().getLineWidth(0) <= brand.getWidth());
        int left = -1;
        for (int id : new int[]{R.id.addresses, R.id.network_name, R.id.connection_username, R.id.connection_password}) {
            View value = activity.findViewById(id);
            int[] position = new int[2]; value.getLocationOnScreen(position);
            if (left == -1) left = position[0]; else assertEquals(left, position[0]);
            assertTrue(value.getWidth() > 0);
        }
        TextView username = activity.findViewById(R.id.connection_username);
        assertEquals(user, username.getText().toString());
        assertEquals(user.length(), username.getLayout().getLineEnd(username.getLineCount() - 1));
        activity.findViewById(R.id.show_password).performClick();
        assertEquals(pass, ((TextView) activity.findViewById(R.id.connection_password)).getText().toString());
        ServerState.running = false;
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertFalse(((TextView) activity.findViewById(R.id.connection_password)).getText().toString().contains(pass));
        controller.pause().stop().destroy();
    }
    @Test public void trafficTableUpdatesLiveTotalsAndSelectedDeviceUsesSameColumns() {
        config(tree, "Movies", "viewer", "pass12345", 8080).save(context);
        ServerState.running = true;
        ServerState.connected("192.168.1.2", "Player");
        ServerState.transferred("192.168.1.2", "Player", 4096, 52);
        ActivityController<MainActivity> main = Robolectric.buildActivity(MainActivity.class).setup();
        assertEquals("4.1 KB", ((TextView) main.get().findViewById(R.id.traffic_total)).getText().toString());
        assertEquals("52 B", ((TextView) main.get().findViewById(R.id.traffic_received)).getText().toString());
        assertEquals("1", ((TextView) main.get().findViewById(R.id.active_count)).getText().toString());
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        ServerState.transferred("192.168.1.2", "Player", 2048, 0);
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals("6.0 KB", ((TextView) main.get().findViewById(R.id.traffic_sent)).getText().toString());
        assertEquals("2.0 KB/s", ((TextView) main.get().findViewById(R.id.traffic_send_rate)).getText().toString());
        android.content.Intent intent = new android.content.Intent(context, DeviceActivity.class)
                .putExtra(DeviceActivity.EXTRA_IP, "192.168.1.2");
        ActivityController<DeviceActivity> detail = Robolectric.buildActivity(DeviceActivity.class, intent).setup();
        Ui.TrafficTable table = detail.get().findViewById(R.id.device_traffic);
        assertEquals(4, table.getChildCount());
        assertEquals("6.0 KB", ((TextView) detail.get().findViewById(R.id.traffic_sent)).getText().toString());
        detail.pause().stop().destroy(); main.pause().stop().destroy();
    }
    private ShareConfig config(Uri uri, String name, String user, String pass, int port) {
        // Robolectric also runs this test on API 26, where List.of (API 30) is absent.
        List<SharedFolder> folders = uri == null ? Collections.emptyList()
                : Collections.singletonList(SharedFolder.create(context, uri, name, Collections.emptyList()));
        return new ShareConfig(folders, user, pass, port);
    }

    private static final class TestDocuments extends ContentProvider {
        @Override public boolean onCreate() { return true; }
        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
            MatrixCursor cursor = new MatrixCursor(projection);
            boolean children = uri.getPathSegments().contains("children");
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String column : projection) {
                switch (column) {
                    case DocumentsContract.Document.COLUMN_DOCUMENT_ID: row.add(children ? "file" : "root"); break;
                    case DocumentsContract.Document.COLUMN_DISPLAY_NAME: row.add(children ? "中文+视频.mp4" : "Movies"); break;
                    case DocumentsContract.Document.COLUMN_MIME_TYPE:
                        row.add(children ? "application/octet-stream" : DocumentsContract.Document.MIME_TYPE_DIR); break;
                    default: row.add(null); break;
                }
            }
            return cursor;
        }
        @Override public String getType(Uri uri) { return DocumentsContract.Document.MIME_TYPE_DIR; }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
    }
    private static final class WriteDocuments extends DocumentsProvider {
        private final File base;
        WriteDocuments(File base) { this.base = base; }
        @Override public boolean onCreate() { return true; }
        private File file(String id) { return id.equals("root") ? base : new File(base, id.substring(5)); }
        private String id(File file) { return "root/" + base.toPath().relativize(file.toPath()).toString(); }
        private void row(MatrixCursor cursor, File file) {
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String column : cursor.getColumnNames()) {
                switch (column) {
                    case DocumentsContract.Document.COLUMN_DOCUMENT_ID: row.add(file.equals(base) ? "root" : id(file)); break;
                    case DocumentsContract.Document.COLUMN_DISPLAY_NAME: row.add(file.getName()); break;
                    case DocumentsContract.Document.COLUMN_MIME_TYPE:
                        row.add(file.isDirectory() ? DocumentsContract.Document.MIME_TYPE_DIR : "text/plain"); break;
                    case DocumentsContract.Document.COLUMN_SIZE: row.add(file.length()); break;
                    case DocumentsContract.Document.COLUMN_LAST_MODIFIED: row.add(file.lastModified()); break;
                    case DocumentsContract.Document.COLUMN_FLAGS: row.add(file.isDirectory()
                            ? DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE | DocumentsContract.Document.FLAG_SUPPORTS_DELETE
                            : DocumentsContract.Document.FLAG_SUPPORTS_WRITE | DocumentsContract.Document.FLAG_SUPPORTS_DELETE
                            | DocumentsContract.Document.FLAG_SUPPORTS_RENAME); break;
                    default: row.add(null); break;
                }
            }
        }
        @Override public Cursor queryRoots(String[] projection) { return new MatrixCursor(new String[]{"root_id"}); }
        @Override public Cursor queryDocument(String documentId, String[] projection) {
            MatrixCursor cursor = new MatrixCursor(projection);
            File file = file(documentId);
            if (file.exists()) row(cursor, file);
            return cursor;
        }
        @Override public Cursor queryChildDocuments(String parentId, String[] projection, String sortOrder) {
            MatrixCursor cursor = new MatrixCursor(projection);
            File[] children = file(parentId).listFiles();
            if (children != null) for (File child : children) row(cursor, child);
            return cursor;
        }
        @Override public boolean isChildDocument(String parentId, String documentId) {
            return documentId.startsWith(parentId + "/");
        }
        @Override public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
                throws java.io.FileNotFoundException {
            return ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode));
        }
        @Override public String createDocument(String parentId, String mime, String name) throws java.io.FileNotFoundException {
            File result = new File(file(parentId), name);
            try {
                if (!(mime.equals(DocumentsContract.Document.MIME_TYPE_DIR) ? result.mkdir() : result.createNewFile()))
                    throw new IOException("Cannot create");
                return id(result);
            } catch (IOException e) { throw new java.io.FileNotFoundException(e.toString()); }
        }
        @Override public String renameDocument(String documentId, String name) throws java.io.FileNotFoundException {
            File source = file(documentId), target = new File(source.getParentFile(), name);
            if (!source.renameTo(target)) throw new java.io.FileNotFoundException("Cannot rename");
            return id(target);
        }
        @Override public void deleteDocument(String documentId) throws java.io.FileNotFoundException {
            File target = file(documentId);
            File[] children = target.listFiles();
            if (children != null) for (File child : children) deleteDocument(id(child));
            if (!target.delete()) throw new java.io.FileNotFoundException("Cannot delete");
        }
    }
}
