package dev.mobilewebdav;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.widget.EditText;
import android.view.View;
import android.widget.TextView;
import android.graphics.Bitmap;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.time.Duration;
import dev.mobilewebdav.core.ResourceStore;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;

/** Android framework tests complement TCP tests; they do not simulate a hotspot. */
@RunWith(org.robolectric.RobolectricTestRunner.class)
@Config(sdk = {26, 34})
public class AndroidAppTest {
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
        assertNull(configured.validationError());
        configured.save(context);
        ShareConfig restored = ShareConfig.load(context);
        assertEquals(tree, restored.folders.get(0).tree);
        assertEquals("Movies", restored.folders.get(0).name);
        assertEquals("viewer", restored.username);
        assertEquals("pass12345", restored.password);
        assertEquals(8088, restored.port);
    }

    @Test public void invalidFolderPortAndCredentialsAreRejectedBeforeServiceStart() {
        assertNotNull(config(null, "", "viewer", "pass12345", 8080).validationError());
        assertNotNull(config(tree, "Movies", "viewer", "pass12345", 80).validationError());
        assertNotNull(config(tree, "Movies", "viewer", "pass12345", 65536).validationError());
        assertNotNull(config(tree, "Movies", "user:bad", "pass12345", 8080).validationError());
        assertNotNull(config(tree, "Movies", "viewer", "short", 8080).validationError());
        assertNotNull(config(tree, "Movies", "viewer", "with space", 8080).validationError());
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
        assertFalse(context.getSharedPreferences("share", 0).contains("tree"));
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
        assertTrue(((TextView) status).getText().toString().contains("已连接"));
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
        assertEquals("开始共享", ((TextView) toggle).getText().toString());
        ServerState.running = true;
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals("关闭共享", ((TextView) toggle).getText().toString());
        assertSame(toggle, controller.get().findViewById(R.id.share_toggle));
        controller.pause().stop().destroy();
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
}
