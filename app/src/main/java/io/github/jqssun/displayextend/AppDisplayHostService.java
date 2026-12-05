package io.github.jqssun.displayextend;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import io.github.jqssun.displayextend.job.CreateVirtualDisplay;
import io.github.jqssun.displayextend.job.VirtualDisplayArgs;
import io.github.jqssun.displayextend.shizuku.ServiceUtils;
import io.github.jqssun.displayextend.shizuku.ShizukuUtils;

/**
 * Hosts a cast app on a Shizuku-created virtual display.
 *
 * <p>HyperOS keeps HDMI outputs in presentation/mirroring mode, so their DisplayInfo reports
 * canHostTasks=false. Android then rejects every new activity launch inside a task that was moved
 * there and re-homes the task to the default display. A trusted virtual display can host tasks
 * normally. This service creates one and presents its surface as a full-screen overlay on the
 * physical external display.
 */
public class AppDisplayHostService extends Service {
  private static final String EXTRA_HOST_DISPLAY_ID = "host_display_id";
  private static final String EXTRA_PACKAGE_NAME = "package_name";
  private static final int NOTIFICATION_ID = 2;
  private static final String CHANNEL_ID = "AppDisplayHostServiceChannel";

  private static AppDisplayHostService instance;

  private int hostDisplayId = -1;
  private String packageName;
  private WindowManager windowManager;
  private SurfaceView surfaceView;
  private VirtualDisplay virtualDisplay;
  private int virtualDisplayId = -1;

  public static boolean start(Context context, int hostDisplayId, String packageName) {
    if (hostDisplayId <= 0 || packageName == null) {
      return false;
    }
    if (Build.VERSION.SDK_INT < 37
        || !ShizukuUtils.hasPermission()
        || !Settings.canDrawOverlays(context)) {
      return false;
    }
    Intent intent = new Intent(context, AppDisplayHostService.class);
    intent.putExtra(EXTRA_HOST_DISPLAY_ID, hostDisplayId);
    intent.putExtra(EXTRA_PACKAGE_NAME, packageName);
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      context.startForegroundService(intent);
    } else {
      context.startService(intent);
    }
    return true;
  }

  public static int getActiveVirtualDisplayId(int hostDisplayId) {
    if (instance == null || instance.hostDisplayId != hostDisplayId) {
      return -1;
    }
    return instance.virtualDisplayId;
  }

  public static void stop(Context context) {
    context.stopService(new Intent(context, AppDisplayHostService.class));
  }

  @Override
  public void onCreate() {
    super.onCreate();
    instance = this;
    _createNotificationChannel();
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      startForeground(
          NOTIFICATION_ID,
          _createNotification(),
          ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
    } else {
      startForeground(NOTIFICATION_ID, _createNotification());
    }
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent == null) {
      return START_NOT_STICKY;
    }
    int newHostDisplayId = intent.getIntExtra(EXTRA_HOST_DISPLAY_ID, -1);
    String newPackageName = intent.getStringExtra(EXTRA_PACKAGE_NAME);
    if (newHostDisplayId <= 0 || newPackageName == null) {
      stopSelf();
      return START_NOT_STICKY;
    }

    if (newHostDisplayId == hostDisplayId
        && newPackageName.equals(packageName)
        && virtualDisplayId > 0) {
      ServiceUtils.focusDisplay(virtualDisplayId);
      ServiceUtils.launchPackageOnDisplay(this, newPackageName, virtualDisplayId);
      return START_NOT_STICKY;
    }

    _release();
    hostDisplayId = newHostDisplayId;
    packageName = newPackageName;
    _createHostSurface();
    return START_NOT_STICKY;
  }

  private void _createHostSurface() {
    DisplayManager displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
    Display display = displayManager == null ? null : displayManager.getDisplay(hostDisplayId);
    if (display == null) {
      State.log("cast host display " + hostDisplayId + " is not available");
      stopSelf();
      return;
    }

    Context displayContext = createDisplayContext(display);
    windowManager = (WindowManager) displayContext.getSystemService(WINDOW_SERVICE);
    surfaceView = new SurfaceView(displayContext);
    surfaceView
        .getHolder()
        .addCallback(
            new SurfaceHolder.Callback() {
              @Override
              public void surfaceCreated(SurfaceHolder holder) {
                _createVirtualDisplay(display, holder);
              }

              @Override
              public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

              @Override
              public void surfaceDestroyed(SurfaceHolder holder) {}
            });

    WindowManager.LayoutParams params =
        new WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_FULLSCREEN,
            PixelFormat.OPAQUE);
    params.gravity = Gravity.TOP | Gravity.START;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      params.layoutInDisplayCutoutMode =
          WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
    }

    try {
      windowManager.addView(surfaceView, params);
    } catch (Throwable e) {
      State.log("failed to add cast display overlay: " + e.getMessage());
      stopSelf();
    }
  }

  private void _createVirtualDisplay(Display display, SurfaceHolder holder) {
    if (virtualDisplay != null) {
      return;
    }
    int width = display.getWidth();
    int height = display.getHeight();
    android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
    display.getMetrics(metrics);
    int dpi = metrics.densityDpi;
    holder.setFixedSize(width, height);
    VirtualDisplayArgs args =
        new VirtualDisplayArgs(
            "DisplayExtend Cast",
            width,
            height,
            (int) display.getRefreshRate(),
            dpi,
            false);
    try {
      virtualDisplay = CreateVirtualDisplay.createVirtualDisplay(args, holder.getSurface());
      virtualDisplayId = virtualDisplay.getDisplay().getDisplayId();
      State.appCastVirtualDisplay = virtualDisplay;
      State.appCastHostDisplayId = hostDisplayId;
      State.appCastVirtualDisplayId = virtualDisplayId;
      State.log(
          "cast virtual display "
              + virtualDisplayId
              + " ("
              + width
              + "x"
              + height
              + " @"
              + dpi
              + "dpi) on physical display "
              + hostDisplayId);
      ServiceUtils.launchPackageOnDisplay(this, packageName, virtualDisplayId);
      if (Pref.getFloatingButton(display.getName())) {
        if (FloatingButtonService.startFloating(this, virtualDisplayId, true)) {
          FloatingButtonService.startFloating(this, virtualDisplayId, false);
        } else {
          Pref.setFloatingButton(display.getName(), false);
        }
      }
    } catch (Throwable e) {
      State.log("failed to create cast virtual display: " + e.getMessage());
      stopSelf();
    }
  }

  private void _release() {
    int oldVirtualDisplayId = virtualDisplayId;
    if (virtualDisplay != null) {
      try {
        virtualDisplay.release();
      } catch (Throwable e) {
        State.log("failed to release cast virtual display: " + e.getMessage());
      }
      virtualDisplay = null;
    }
    virtualDisplayId = -1;
    if (State.appCastVirtualDisplayId == oldVirtualDisplayId) {
      State.appCastVirtualDisplay = null;
      State.appCastHostDisplayId = -1;
      State.appCastVirtualDisplayId = -1;
    }
    if (State.lastSingleAppDisplay == oldVirtualDisplayId) {
      State.lastSingleAppDisplay = 0;
    }
    if (surfaceView != null && windowManager != null) {
      try {
        windowManager.removeView(surfaceView);
      } catch (Throwable e) {
        State.log("failed to remove cast display overlay: " + e.getMessage());
      }
    }
    surfaceView = null;
    windowManager = null;
    hostDisplayId = -1;
    packageName = null;
  }

  @Override
  public void onDestroy() {
    super.onDestroy();
    instance = null;
    _release();
    State.log("cast display host stopped");
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  private void _createNotificationChannel() {
    NotificationChannel serviceChannel =
        new NotificationChannel(
            CHANNEL_ID, "External display cast", NotificationManager.IMPORTANCE_LOW);
    NotificationManager manager = getSystemService(NotificationManager.class);
    if (manager != null) {
      manager.createNotificationChannel(serviceChannel);
    }
  }

  private Notification _createNotification() {
    Notification.Builder builder =
        new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("External display cast")
            .setContentText("Keeping the cast app on the external display")
            .setSmallIcon(android.R.drawable.ic_notification_overlay)
            .setPriority(Notification.PRIORITY_LOW);
    return builder.build();
  }
}
