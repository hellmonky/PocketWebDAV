package dev.mobilewebdav;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.util.EnumMap;
import java.util.Map;

final class ConnectionQr {
    static String payload(String endpoint, String username, String password) {
        Uri uri = Uri.parse(endpoint);
        return uri.buildUpon().encodedAuthority(Uri.encode(username) + ":" + Uri.encode(password)
                + "@" + uri.getEncodedAuthority()).build().toString();
    }
    static Bitmap bitmap(String payload, int pixels) throws WriterException {
        // EnumMap keeps QR generation working on API 26-29: Map.of is API 30+.
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        hints.put(EncodeHintType.MARGIN, 4);
        BitMatrix matrix = new QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, pixels, pixels, hints);
        int[] colors = new int[pixels * pixels];
        for (int y = 0; y < pixels; y++) for (int x = 0; x < pixels; x++)
            colors[y * pixels + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
        return Bitmap.createBitmap(colors, pixels, pixels, Bitmap.Config.ARGB_8888);
    }
}
