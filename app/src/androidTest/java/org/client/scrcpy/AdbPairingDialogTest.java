package org.client.scrcpy;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.widget.ImageView;

import androidx.test.platform.app.InstrumentationRegistry;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import org.client.scrcpy.utils.AdbHelper;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicReference;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AdbPairingDialogTest {
    @Test
    public void terminalDisplaysFreshDecodableQrAndBundledAdbRuns() throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(
                new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            onView(withId(R.id.button_adb_terminal)).perform(scrollTo(), click());
            String first = openAndReadQr();
            onView(withId(R.id.adb_pairing_close)).perform(click());
            String second = openAndReadQr();
            assertFalse(first.equals(second));
            onView(withId(R.id.adb_pairing_close)).perform(click());
            onView(withId(R.id.chip_devices)).perform(click());
            assertTrue(AdbHelper.adbCmd(context, "devices").contains("List of devices attached"));
            onView(withId(R.id.dialog_close_btn)).perform(click());
        } finally {
            instrumentation.runOnMainSync(activity::finish);
        }
    }

    private static String openAndReadQr() throws Exception {
        onView(withId(R.id.btn_show_qr)).perform(click());
        onView(withId(R.id.adb_pairing_status)).check(matches(withText(R.string.qr_pairing_waiting)));
        AtomicReference<Bitmap> image = new AtomicReference<>();
        onView(withId(R.id.adb_pairing_qr)).check(matches(isDisplayed())).check((view, error) -> {
            if (error != null) throw error;
            image.set(((BitmapDrawable) ((ImageView) view).getDrawable()).getBitmap());
        });
        Bitmap bitmap = image.get();
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
        BinaryBitmap qr = new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(width, height, pixels)));
        String content = new QRCodeReader().decode(qr).getText();
        // Do not include the actual QR payload in assertion messages or test reports.
        assertTrue(content.matches("WIFI:T:ADB;S:scrcpy-[0-9a-f]{8};P:[0-9]{6};;"));
        return content;
    }
}
