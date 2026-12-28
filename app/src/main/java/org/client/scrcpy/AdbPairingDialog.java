package org.client.scrcpy;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;

import org.client.scrcpy.utils.AdbPairingSession;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.BiConsumer;

/** Displays the QR code for the other device's Wireless debugging scanner. */
public class AdbPairingDialog extends Dialog implements AdbPairingSession.Listener {
    private final Activity activity;
    private final BiConsumer<String, Boolean> onTargetReady;
    private ImageView qrImage;
    private TextView statusText;
    private ProgressBar progress;
    private View manual;
    private EditText port;
    private AdbPairingSession pairingSession;

    public AdbPairingDialog(Activity activity, BiConsumer<String, Boolean> onTargetReady) {
        super(activity);
        this.activity = activity;
        this.onTargetReady = onTargetReady;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setContentView(R.layout.dialog_adb_pairing);

        qrImage = findViewById(R.id.adb_pairing_qr);
        statusText = findViewById(R.id.adb_pairing_status);
        progress = findViewById(R.id.adb_pairing_progress);
        manual = findViewById(R.id.adb_pairing_manual);
        port = findViewById(R.id.adb_pairing_port);
        findViewById(R.id.adb_pairing_connect).setOnClickListener(v -> connectPort());
        port.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            connectPort();
            return true;
        });
        ImageView close = findViewById(R.id.adb_pairing_close);
        if (close != null) {
            close.setOnClickListener(v -> dismiss());
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        Window window = getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int width = (int) (getContext().getResources().getDisplayMetrics().widthPixels * 0.94);
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        pairingSession = new AdbPairingSession(activity, this);
        pairingSession.start();
    }

    @Override
    protected void onStop() {
        if (pairingSession != null) {
            pairingSession.stop();
            pairingSession = null;
        }
        qrImage.setImageDrawable(null);
        super.onStop();
    }

    @Override
    public boolean onQrReady(String qrContent) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return false;
        }
        try {
            qrImage.setImageBitmap(createQrBitmap(qrContent, 280));
            qrImage.setVisibility(View.VISIBLE);
            manual.setVisibility(View.GONE);
            port.setText("");
            progress.setVisibility(View.GONE);
            statusText.setText(R.string.qr_pairing_waiting);
            return true;
        } catch (WriterException e) {
            onFailed(R.string.qr_pairing_qr_failed);
            return false;
        }
    }

    @Override
    public void onPairingSucceeded() {
        qrImage.setImageDrawable(null);
        qrImage.setVisibility(View.GONE);
        statusText.setText(R.string.qr_pairing_success);
        progress.setVisibility(View.VISIBLE);
    }

    @Override
    public void onConnectionNeeded(String host) {
        progress.setVisibility(View.GONE);
        statusText.setText(getContext().getString(R.string.qr_pairing_not_connected, host));
        manual.setVisibility(View.VISIBLE);
    }

    private void connectPort() {
        if (pairingSession == null) return;
        if (!pairingSession.connectPort(port.getText().toString().trim())) {
            port.setError(getContext().getString(R.string.qr_pairing_invalid_port));
            return;
        }
        InputMethodManager keyboard = getContext().getSystemService(InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(port.getWindowToken(), 0);
        manual.setVisibility(View.GONE);
        statusText.setText(R.string.qr_pairing_connecting);
        progress.setVisibility(View.VISIBLE);
    }

    @Override
    public void onDeviceFound(String serial) {
        progress.setVisibility(View.VISIBLE);
        statusText.setText(R.string.qr_pairing_enabling_tcpip);
    }

    @Override
    public void onTargetReady(String target, boolean tcpip) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        onTargetReady.accept(target, tcpip);
        dismiss();
    }

    @Override
    public void onFailed(int messageId) {
        qrImage.setImageDrawable(null);
        qrImage.setVisibility(View.GONE);
        progress.setVisibility(View.GONE);
        statusText.setText(messageId);
    }

    private Bitmap createQrBitmap(String content, int size) throws WriterException {
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.MARGIN, 4);
        BitMatrix matrix = new MultiFormatWriter().encode(
                content, BarcodeFormat.QR_CODE, size, size, hints);
        int[] pixels = new int[size * size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                pixels[y * size + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
            }
        }
        Bitmap bitmap = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888);
        bitmap.setDensity(DisplayMetrics.DENSITY_DEFAULT);
        return bitmap;
    }
}
