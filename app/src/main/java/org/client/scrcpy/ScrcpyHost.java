package org.client.scrcpy;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.util.Base64;
import android.util.Log;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceView;
import android.widget.Toast;

import org.client.scrcpy.utils.AdbHelper;
import org.client.scrcpy.utils.ThreadUtils;
import org.client.scrcpy.utils.Util;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public class ScrcpyHost implements Scrcpy.ServiceCallbacks {

    private Context context;
    //scrcpy 相关
    private Scrcpy scrcpy;
    private static boolean serviceBound = false;
    private static boolean first_time = true;

    private static int screenWidth;
    private static int screenHeight;
    private int videoBitrate;

    private String serverAdr = null;
    private Surface surface;
    private static float remote_device_width;
    private static float remote_device_height;

    private byte[] fileBase64;
    private SendCommands sendCommands;
    private volatile LanRouting.Selection connectionRoute = LanRouting.none();

    ConnectCallBack connectCallBack;

    public void setConnectCallBack(ConnectCallBack connectCallBack) {
        this.connectCallBack = connectCallBack;
    }

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName componentName, IBinder iBinder) {
            scrcpy = ((Scrcpy.MyServiceBinder) iBinder).getService();
            scrcpy.setServiceCallbacks(ScrcpyHost.this);
            serviceBound = true;
            if (first_time) {
                LanRouting.Selection route = connectionRoute;
                scrcpy.start(surface, Scrcpy.LOCAL_IP + ":" + Scrcpy.LOCAL_FORWART_PORT,
                        screenHeight, screenWidth, 50, true,
                        Options.CODEC_H264, route.getLanHost());
                Scrcpy service = scrcpy;
                ThreadUtils.workPost(() -> {
                    int count = 100;
                    while (count != 0 && !service.check_socket_connection()) {
                        count--;
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    final boolean connected = count != 0;
                    ThreadUtils.post(() -> {
                        if (!connected) {
                            if (serviceBound) {
                                service.StopService();
                                try {
                                    context.unbindService(serviceConnection);
                                } catch (Exception ignored) {
                                }
                                serviceBound = false;
                            }
                            Toast.makeText(context, "Connection Timed out 1", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        int[] rem_res = service.get_remote_device_resolution();
                        remote_device_height = rem_res[1];
                        remote_device_width = rem_res[0];
                        first_time = false;
                        Log.d("Scrcpy", "onServiceConnected: " + remote_device_height + "x" + remote_device_width);
                        if (connectCallBack != null) {
                            connectCallBack.onConnect(Math.min(remote_device_width, remote_device_height),
                                    Math.max(remote_device_width, remote_device_height));
                        }
                    });
                });
            } else {
                scrcpy.setParms(surface, screenWidth, screenHeight);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName componentName) {
            serviceBound = false;
        }
    };


    private void exectJar() {
        try {
            InputStream input_Stream = context.getAssets().open("scrcpy-server.jar");
            byte[] buffer = new byte[input_Stream.available()];
            input_Stream.read(buffer);

            File jarFile = AdbHelper.getServerJarFile(context);
            FileOutputStream outputStream = new FileOutputStream(jarFile);
            Log.d("Scrcpy", "Path: " + jarFile);
            outputStream.write(buffer);
            outputStream.flush();
            outputStream.close();

            fileBase64 = Base64.encode(buffer, 2);
        } catch (IOException e) {
            Log.e("Asset Manager", e.getMessage());
        }
    }


    public void connect(Context context, String clientIp, int width, int height, int bitrate, Surface display) {
        this.context = context;
        screenWidth = width;
        screenHeight = height;
        videoBitrate = bitrate;
        surface = display;
        serverAdr = clientIp;

        exectJar();
        sendCommands = new SendCommands();

        if (!TextUtils.isEmpty(serverAdr)) {
            String[] serverInfo = Util.getServerHostAndPort(serverAdr);
            String serverHost = serverInfo[0];
            int serverPort = Integer.parseInt(serverInfo[1]);
            int localForwardPort = Scrcpy.LOCAL_FORWART_PORT;
            ThreadUtils.workPost(() -> {
                LanRouting.Selection route = LanRouting.select(context, serverAdr);
                Options options = new Options();
                options.setIp(Scrcpy.LOCAL_IP);
                options.setMaxSize(Math.max(screenHeight, screenWidth));
                options.setBitRate(videoBitrate);
                options.setTunnelForward(true);
                options.setEnableAudioForward(true);
                options.setLanMode(route.isDirect());
                SendCommands.CmdStatus status = sendCommands.SendAdbCommands(context, serverHost,
                        serverPort, localForwardPort, options);
                if (status == SendCommands.CmdStatus.SUCCESS) {
                    connectionRoute = route;
                    ThreadUtils.post(this::start_screen_copy_magic);
                } else {
                    connectionRoute = LanRouting.none();
                    ThreadUtils.post(() -> Toast.makeText(context,
                            "Network OR ADB connection failed", Toast.LENGTH_SHORT).show());
                }
            });
        } else {
            ThreadUtils.post(() -> Toast.makeText(context, "Server Address Empty", Toast.LENGTH_SHORT).show());
        }
    }

    private void start_screen_copy_magic() {
        Intent intent = new Intent(context, Scrcpy.class);
        context.startService(intent);
        context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE);
    }


    public boolean touch(MotionEvent motionEvent, int surfaceW, int surfaceH) {
        return scrcpy.touchevent(motionEvent, false, surfaceW, surfaceH);
    }

    public void keyEvent(int keyCode) {
        scrcpy.sendKeyevent(keyCode);
    }


    @Override
    public void loadNewRotation() {
        if (first_time) {
            int[] rem_res = scrcpy.get_remote_device_resolution();
            remote_device_height = rem_res[1];
            remote_device_width = rem_res[0];
            first_time = false;
        }
        //TODO
    }

    @Override
    public void errorDisconnect() {

    }

    public void destroy() {
        connectionRoute = LanRouting.none();
        if (serviceBound) {
            scrcpy.StopService();
            context.unbindService(serviceConnection);
            Intent intent = new Intent(context, Scrcpy.class);
            context.stopService(intent);
        }
    }

    public interface ConnectCallBack {
        void onConnect(float w, float h);
    }
}
