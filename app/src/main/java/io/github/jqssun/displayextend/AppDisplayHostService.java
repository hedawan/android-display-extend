package io.github.jqssun.displayextend;

import android.app.ActivityTaskManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.app.TaskStackListener;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.WindowManager;
import android.widget.FrameLayout;
import io.github.jqssun.displayextend.job.CreateVirtualDisplay;
import io.github.jqssun.displayextend.job.VirtualDisplayArgs;
import io.github.jqssun.displayextend.shizuku.ServiceUtils;
import io.github.jqssun.displayextend.shizuku.ShizukuUtils;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
  private static final String EXTRA_SYSTEM_ROTATION = "system_rotation";
  private static final int NOTIFICATION_ID = 2;
  private static final String CHANNEL_ID = "AppDisplayHostServiceChannel";
  private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
  private static final long ORIENTATION_REQUEST_SETTLE_MS = 1500;

  private int hostDisplayId = -1;
  private String packageName;
  private boolean systemRotation;
  private WindowManager windowManager;
  private SurfaceView surfaceView;
  private FrameLayout overlayView;
  private TextureView textureView;
  private Surface displaySurface;
  private VirtualDisplay virtualDisplay;
  private int virtualDisplayId = -1;
  private int rotatingDisplayWidth;
  private int rotatingDisplayHeight;
  private int rotatingDisplayDpi;
  private DisplayManager displayManager;
  private DisplayManager.DisplayListener displayListener;
  private TaskStackListener taskStackListener;
  private boolean taskStackListenerRegistered;
  private int lastSurfaceWidth = -1;
  private int lastSurfaceHeight = -1;
  private int virtualDisplayDpi;
  private int baseDisplayWidth;
  private int baseDisplayHeight;
  private Boolean lastCastLandscape;
  private boolean orientationPollRunning;
  private String lastTopActivityName;
  private final Map<String, Boolean> orientationByActivity = new HashMap<>();
  private final Map<String, Integer> requestedOrientationByActivity = new HashMap<>();
  private PendingOrientation pendingOrientation;

  private static class PendingOrientation {
    final int taskId;
    final int requestedOrientation;
    final String topActivityName;
    final long requestedAt;

    PendingOrientation(
        int taskId, int requestedOrientation, String topActivityName, long requestedAt) {
      this.taskId = taskId;
      this.requestedOrientation = requestedOrientation;
      this.topActivityName = topActivityName;
      this.requestedAt = requestedAt;
    }
  }

  private final Runnable orientationPollRunnable =
      new Runnable() {
        @Override
        public void run() {
          if (virtualDisplay == null) {
            return;
          }
          _syncOrientationFromTopActivity();
          MAIN_HANDLER.postDelayed(this, 1000);
        }
      };

  public static boolean start(Context context, int hostDisplayId, String packageName) {
    return start(context, hostDisplayId, packageName, false);
  }

  public static boolean start(
      Context context, int hostDisplayId, String packageName, boolean systemRotation) {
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
    intent.putExtra(EXTRA_SYSTEM_ROTATION, systemRotation);
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      context.startForegroundService(intent);
    } else {
      context.startService(intent);
    }
    return true;
  }

  public static void stop(Context context) {
    context.stopService(new Intent(context, AppDisplayHostService.class));
  }

  @Override
  public void onCreate() {
    super.onCreate();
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
    boolean newSystemRotation = intent.getBooleanExtra(EXTRA_SYSTEM_ROTATION, false);
    if (newHostDisplayId <= 0 || newPackageName == null) {
      stopSelf();
      return START_NOT_STICKY;
    }

    if (newHostDisplayId == hostDisplayId
        && newPackageName.equals(packageName)
        && newSystemRotation == systemRotation
        && virtualDisplayId > 0) {
      ServiceUtils.focusDisplay(virtualDisplayId);
      ServiceUtils.launchPackageOnDisplay(this, newPackageName, virtualDisplayId);
      if (systemRotation) {
        MAIN_HANDLER.post(this::_applyTextureTransform);
      } else {
        MAIN_HANDLER.post(this::_syncOrientationFromTopActivity);
      }
      return START_NOT_STICKY;
    }

    _release();
    hostDisplayId = newHostDisplayId;
    packageName = newPackageName;
    systemRotation = newSystemRotation;
    _createHostSurface();
    return START_NOT_STICKY;
  }

  private void _createHostSurface() {
    displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
    Display display = displayManager == null ? null : displayManager.getDisplay(hostDisplayId);
    if (display == null) {
      State.log("cast host display " + hostDisplayId + " is not available");
      stopSelf();
      return;
    }
    // Mark the host before changing anything so applyMatchPhoneDisplayConfig() does not fight
    // the cast display configuration from a display-change callback.
    State.appCastHostDisplayId = hostDisplayId;
    if (systemRotation) {
      _createRotatingHostSurface(display);
    } else {
      _createForcedSizeHostSurface(display);
    }
  }

  private void _createForcedSizeHostSurface(Display display) {
    Context displayContext = createDisplayContext(display);
    windowManager = (WindowManager) displayContext.getSystemService(WINDOW_SERVICE);
    surfaceView = new SurfaceView(displayContext);
    surfaceView
        .getHolder()
        .addCallback(
            new SurfaceHolder.Callback() {
              @Override
              public void surfaceCreated(SurfaceHolder holder) {
                _createForcedSizeVirtualDisplay(display, holder);
              }

              @Override
              public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                _createForcedSizeVirtualDisplay(display, holder);
              }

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

  private void _createRotatingHostSurface(Display display) {
    ServiceUtils.resetDisplaySize(hostDisplayId);
    _resolveRotatingDisplaySize();

    Context displayContext = createDisplayContext(display);
    windowManager = (WindowManager) displayContext.getSystemService(WINDOW_SERVICE);
    overlayView = new FrameLayout(displayContext);
    overlayView.setBackgroundColor(Color.BLACK);
    textureView = new TextureView(displayContext);
    textureView.setOpaque(true);
    textureView.setSurfaceTextureListener(
        new TextureView.SurfaceTextureListener() {
          @Override
          public void onSurfaceTextureAvailable(
              SurfaceTexture surfaceTexture, int width, int height) {
            _onSurfaceTextureAvailable(surfaceTexture);
          }

          @Override
          public void onSurfaceTextureSizeChanged(
              SurfaceTexture surfaceTexture, int width, int height) {
            _applyTextureTransform();
          }

          @Override
          public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
            return true;
          }

          @Override
          public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {}
        });
    FrameLayout.LayoutParams textureParams =
        new FrameLayout.LayoutParams(rotatingDisplayWidth, rotatingDisplayHeight);
    textureParams.gravity = Gravity.CENTER;
    overlayView.addView(textureView, textureParams);

    WindowManager.LayoutParams params =
        new WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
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
      windowManager.addView(overlayView, params);
      overlayView.post(this::_applyTextureTransform);
    } catch (Throwable e) {
      State.log("failed to add cast display overlay: " + e.getMessage());
      stopSelf();
    }
  }

  private void _resolveRotatingDisplaySize() {
    Display phoneDisplay =
        displayManager == null ? null : displayManager.getDisplay(Display.DEFAULT_DISPLAY);
    if (phoneDisplay == null) {
      rotatingDisplayWidth = 1080;
      rotatingDisplayHeight = 1920;
      rotatingDisplayDpi = 480;
      return;
    }
    Point phoneSize = new Point();
    phoneDisplay.getRealSize(phoneSize);
    DisplayMetrics phoneMetrics = new DisplayMetrics();
    phoneDisplay.getRealMetrics(phoneMetrics);
    rotatingDisplayWidth = Math.min(phoneSize.x, phoneSize.y);
    rotatingDisplayHeight = Math.max(phoneSize.x, phoneSize.y);
    rotatingDisplayDpi = phoneMetrics.densityDpi;
  }

  private void _onSurfaceTextureAvailable(SurfaceTexture surfaceTexture) {
    if (virtualDisplay == null) {
      _createRotatingVirtualDisplay(surfaceTexture);
    } else {
      Surface oldSurface = displaySurface;
      displaySurface = new Surface(surfaceTexture);
      virtualDisplay.setSurface(displaySurface);
      if (oldSurface != null) {
        oldSurface.release();
      }
      _applyTextureTransform();
    }
  }

  private void _createRotatingVirtualDisplay(SurfaceTexture surfaceTexture) {
    Display phoneDisplay =
        displayManager == null ? null : displayManager.getDisplay(Display.DEFAULT_DISPLAY);
    if (phoneDisplay == null || rotatingDisplayWidth <= 0 || rotatingDisplayHeight <= 0) {
      State.log("default display is not available");
      stopSelf();
      return;
    }

    surfaceTexture.setDefaultBufferSize(rotatingDisplayWidth, rotatingDisplayHeight);
    displaySurface = new Surface(surfaceTexture);
    VirtualDisplayArgs args =
        new VirtualDisplayArgs(
            "DisplayExtend Cast",
            rotatingDisplayWidth,
            rotatingDisplayHeight,
            (int) phoneDisplay.getRefreshRate(),
            rotatingDisplayDpi,
            true);
    try {
      virtualDisplay = CreateVirtualDisplay.createVirtualDisplay(args, displaySurface);
      virtualDisplayId = virtualDisplay.getDisplay().getDisplayId();
      State.appCastVirtualDisplay = virtualDisplay;
      State.appCastHostDisplayId = hostDisplayId;
      State.appCastVirtualDisplayId = virtualDisplayId;
      State.log(
          "cast virtual display "
              + virtualDisplayId
              + " ("
              + rotatingDisplayWidth
              + "x"
              + rotatingDisplayHeight
              + " @"
              + rotatingDisplayDpi
              + "dpi, rotatesWithContent) on physical display "
              + hostDisplayId);
      _registerDisplayListener();
      MAIN_HANDLER.post(this::_applyTextureTransform);
      ServiceUtils.launchPackageOnDisplay(this, packageName, virtualDisplayId);
      if (Pref.getFloatingButton(_hostDisplayName())) {
        if (FloatingButtonService.startFloating(this, virtualDisplayId, true)) {
          FloatingButtonService.startFloating(this, virtualDisplayId, false);
        } else {
          Pref.setFloatingButton(_hostDisplayName(), false);
        }
      }
    } catch (Throwable e) {
      State.log("failed to create cast virtual display: " + e.getMessage());
      stopSelf();
    }
  }

  private void _applyTextureTransform() {
    if (!systemRotation
        || textureView == null
        || overlayView == null
        || virtualDisplay == null
        || displayManager == null
        || rotatingDisplayWidth <= 0
        || rotatingDisplayHeight <= 0) {
      return;
    }
    Display display = displayManager.getDisplay(virtualDisplayId);
    if (display == null) {
      return;
    }
    int containerWidth = overlayView.getWidth();
    int containerHeight = overlayView.getHeight();
    if (containerWidth <= 0 || containerHeight <= 0) {
      return;
    }

    int rotation = display.getRotation();
    boolean quarterTurn = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
    int orientedWidth = quarterTurn ? rotatingDisplayHeight : rotatingDisplayWidth;
    int orientedHeight = quarterTurn ? rotatingDisplayWidth : rotatingDisplayHeight;
    float scale =
        Math.min((float) containerWidth / orientedWidth, (float) containerHeight / orientedHeight);

    textureView.setPivotX(rotatingDisplayWidth / 2f);
    textureView.setPivotY(rotatingDisplayHeight / 2f);
    textureView.setScaleX(scale);
    textureView.setScaleY(scale);
    textureView.setRotation(-rotation * 90f);

    State.log(
        "cast display rotation "
            + (rotation * 90)
            + "°, buffer "
            + rotatingDisplayWidth
            + "x"
            + rotatingDisplayHeight
            + ", container "
            + containerWidth
            + "x"
            + containerHeight
            + ", scale "
            + scale);
  }

  private String _hostDisplayName() {
    Display host = displayManager == null ? null : displayManager.getDisplay(hostDisplayId);
    return host == null ? "cast" : host.getName();
  }

  private void _createForcedSizeVirtualDisplay(Display display, SurfaceHolder holder) {
    if (systemRotation) {
      return;
    }
    if (virtualDisplay != null) {
      virtualDisplay.setSurface(holder.getSurface());
      _updateSurfaceSize();
      return;
    }
    int displayWidth = display.getWidth();
    int displayHeight = display.getHeight();
    int width = Math.min(displayWidth, displayHeight);
    int height = Math.max(displayWidth, displayHeight);
    android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
    display.getMetrics(metrics);
    int dpi = metrics.densityDpi;
    virtualDisplayDpi = dpi;
    baseDisplayWidth = width;
    baseDisplayHeight = height;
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
      _registerDisplayListener();
      _registerTaskStackListener();
      ServiceUtils.clearDisplayRotation(hostDisplayId);
      _applyCastOrientation(false);
      ServiceUtils.launchPackageOnDisplay(this, packageName, virtualDisplayId);
      MAIN_HANDLER.postDelayed(this::_syncOrientationFromTopActivity, 800);
      MAIN_HANDLER.postDelayed(this::_syncOrientationFromTopActivity, 2000);
      _startOrientationPolling();
      if (Pref.getFloatingButton(_hostDisplayName())) {
        if (FloatingButtonService.startFloating(this, virtualDisplayId, true)) {
          FloatingButtonService.startFloating(this, virtualDisplayId, false);
        } else {
          Pref.setFloatingButton(_hostDisplayName(), false);
        }
      }
    } catch (Throwable e) {
      State.log("failed to create cast virtual display: " + e.getMessage());
      stopSelf();
    }
  }

  private void _registerDisplayListener() {
    if (displayManager == null || displayListener != null) {
      return;
    }
    displayListener =
        new DisplayManager.DisplayListener() {
          @Override
          public void onDisplayAdded(int displayId) {}

          @Override
          public void onDisplayRemoved(int displayId) {
            if (displayId == virtualDisplayId) {
              stopSelf();
            }
          }

          @Override
          public void onDisplayChanged(int displayId) {
            if (displayId == virtualDisplayId) {
              if (systemRotation) {
                _applyTextureTransform();
              } else {
                _updateSurfaceSize();
              }
            }
          }
        };
    displayManager.registerDisplayListener(displayListener, MAIN_HANDLER);
  }

  private void _registerTaskStackListener() {
    if (systemRotation || taskStackListenerRegistered || taskStackListener != null) {
      return;
    }
    taskStackListener =
        new TaskStackListener() {
          @Override
          public void onActivityRequestedOrientationChanged(
              int taskId, int requestedOrientation) throws RemoteException {
            MAIN_HANDLER.post(
                () -> {
                  if (virtualDisplayId <= 0 || !_isCastTask(taskId)) {
                    return;
                  }
                  State.log(
                      "cast requested orientation "
                          + requestedOrientation
                          + " for task "
                          + taskId);
                  pendingOrientation =
                      new PendingOrientation(
                          taskId,
                          requestedOrientation,
                          _findCastTopActivityName(taskId),
                          SystemClock.uptimeMillis());
                  Boolean landscape = _isLandscapeOrientation(requestedOrientation);
                  if (landscape != null) {
                    _applyCastOrientation(landscape);
                  }
                });
          }

          @Override
          public void onTaskMovedToFront(android.app.ActivityManager.RunningTaskInfo taskInfo)
              throws RemoteException {
            if (taskInfo == null || taskInfo.topActivity == null) {
              return;
            }
            if (packageName != null
                && packageName.equals(taskInfo.topActivity.getPackageName())) {
              MAIN_HANDLER.post(() -> _syncOrientationFromTopActivity());
            }
          }
        };
    try {
      ServiceUtils.getActivityTaskManager().registerTaskStackListener(taskStackListener);
      taskStackListenerRegistered = true;
    } catch (Throwable e) {
      taskStackListener = null;
      State.log("failed to register cast orientation listener: " + e.getMessage());
    }
  }

  private void _unregisterTaskStackListener() {
    if (taskStackListener == null) {
      return;
    }
    try {
      if (taskStackListenerRegistered) {
        ServiceUtils.getActivityTaskManager().unregisterTaskStackListener(taskStackListener);
      }
    } catch (Throwable e) {
      State.log("failed to unregister cast orientation listener: " + e.getMessage());
    }
    taskStackListener = null;
    taskStackListenerRegistered = false;
  }

  private boolean _isCastTask(int taskId) {
    return _taskMatchesPackage(taskId, virtualDisplayId)
        || _taskMatchesPackage(taskId, Display.DEFAULT_DISPLAY);
  }

  private boolean _taskMatchesPackage(int taskId, int displayId) {
    if (packageName == null) {
      return false;
    }
    try {
      List<ActivityTaskManager.RootTaskInfo> taskInfos =
          ServiceUtils.getActivityTaskManager().getAllRootTaskInfosOnDisplay(displayId);
      for (ActivityTaskManager.RootTaskInfo taskInfo : taskInfos) {
        if (TaskInfoCompat.getTaskId(taskInfo) == taskId
            && packageName.equals(TaskInfoCompat.getPackageName(taskInfo))) {
          return true;
        }
      }
    } catch (Throwable e) {
      State.log("failed to inspect cast display tasks: " + e.getMessage());
    }
    return false;
  }

  private String _findCastTopActivityName(int taskId) {
    String topActivityName = _findTopActivityNameOnDisplay(taskId, virtualDisplayId);
    if (topActivityName == null) {
      topActivityName = _findTopActivityNameOnDisplay(taskId, Display.DEFAULT_DISPLAY);
    }
    return topActivityName;
  }

  private String _findTopActivityNameOnDisplay(int taskId, int displayId) {
    if (displayId <= 0) {
      return null;
    }
    try {
      List<ActivityTaskManager.RootTaskInfo> taskInfos =
          ServiceUtils.getActivityTaskManager().getAllRootTaskInfosOnDisplay(displayId);
      for (ActivityTaskManager.RootTaskInfo taskInfo : taskInfos) {
        if (TaskInfoCompat.getTaskId(taskInfo) != taskId) {
          continue;
        }
        ComponentName topActivity = TaskInfoCompat.getTopActivity(taskInfo);
        return topActivity == null ? null : topActivity.flattenToShortString();
      }
    } catch (Throwable e) {
      State.log("failed to read cast top activity: " + e.getMessage());
    }
    return null;
  }

  private Boolean _isLandscapeOrientation(int requestedOrientation) {
    switch (requestedOrientation) {
      case ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE:
      case ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE:
      case ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:
      case ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE:
        return Boolean.TRUE;
      case ActivityInfo.SCREEN_ORIENTATION_PORTRAIT:
      case ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT:
      case ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT:
      case ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT:
        return Boolean.FALSE;
      default:
        return null;
    }
  }

  private void _startOrientationPolling() {
    if (orientationPollRunning) {
      return;
    }
    orientationPollRunning = true;
    MAIN_HANDLER.postDelayed(orientationPollRunnable, 1000);
  }

  private void _stopOrientationPolling() {
    orientationPollRunning = false;
    MAIN_HANDLER.removeCallbacks(orientationPollRunnable);
  }

  private void _syncOrientationFromTopActivity() {
    if (systemRotation || virtualDisplayId <= 0 || packageName == null) {
      return;
    }
    try {
      List<ActivityTaskManager.RootTaskInfo> taskInfos =
          ServiceUtils.getActivityTaskManager().getAllRootTaskInfosOnDisplay(virtualDisplayId);
      for (ActivityTaskManager.RootTaskInfo taskInfo : taskInfos) {
        if (!packageName.equals(TaskInfoCompat.getPackageName(taskInfo))) {
          continue;
        }
        int taskId = TaskInfoCompat.getTaskId(taskInfo);
        ComponentName topActivity = TaskInfoCompat.getTopActivity(taskInfo);
        String topActivityName =
            topActivity == null ? null : topActivity.flattenToShortString();
        if (topActivityName != null && !topActivityName.equals(lastTopActivityName)) {
          lastTopActivityName = topActivityName;
          State.log(
              "cast top activity: "
                  + topActivityName
                  + " config="
                  + TaskInfoCompat.getConfigurationOrientation(taskInfo));
        }

        Boolean landscape = null;
        long now = SystemClock.uptimeMillis();
        PendingOrientation pending = pendingOrientation;
        if (pending != null && pending.taskId != taskId) {
          if (now - pending.requestedAt >= ORIENTATION_REQUEST_SETTLE_MS) {
            pendingOrientation = null;
          }
          pending = null;
        }
        if (pending != null && topActivityName != null) {
          boolean topChanged =
              pending.topActivityName == null
                  || !pending.topActivityName.equals(topActivityName);
          if (topChanged
              || now - pending.requestedAt >= ORIENTATION_REQUEST_SETTLE_MS) {
            if (_isLandscapeOrientation(pending.requestedOrientation) != null) {
              requestedOrientationByActivity.put(
                  topActivityName, pending.requestedOrientation);
            } else {
              requestedOrientationByActivity.remove(topActivityName);
            }
            pendingOrientation = null;
          } else {
            // The request probably targets an activity that is still coming to the front.
            // Keep the orientation it just applied instead of the previous activity's cache.
            landscape = lastCastLandscape;
          }
        }
        if (landscape == null && topActivityName != null) {
          Integer requestedOrientation =
              requestedOrientationByActivity.get(topActivityName);
          if (requestedOrientation != null) {
            landscape = _isLandscapeOrientation(requestedOrientation);
          }
        }
        if (landscape == null && topActivity != null) {
          try {
            ActivityInfo activityInfo = getPackageManager().getActivityInfo(topActivity, 0);
            landscape = _isLandscapeOrientation(activityInfo.screenOrientation);
          } catch (Throwable e) {
            State.log("failed to read top activity orientation: " + e.getMessage());
          }
        }
        if (landscape == null && topActivityName != null) {
          landscape = orientationByActivity.get(topActivityName);
        }
        if (landscape == null) {
          int configurationOrientation =
              TaskInfoCompat.getConfigurationOrientation(taskInfo);
          if (configurationOrientation == Configuration.ORIENTATION_LANDSCAPE) {
            landscape = Boolean.TRUE;
          } else if (configurationOrientation == Configuration.ORIENTATION_PORTRAIT) {
            landscape = Boolean.FALSE;
          }
        }
        if (landscape == null) {
          // BEHIND/unspecified follows the activity below it; keep the orientation that was
          // active when the activity first appeared instead of the display's current config.
          landscape = lastCastLandscape;
        }
        if (landscape != null) {
          if (topActivityName != null) {
            orientationByActivity.put(topActivityName, landscape);
          }
          _applyCastOrientation(landscape);
        }
        return;
      }
    } catch (Throwable e) {
      State.log("failed to read cast activity orientation: " + e.getMessage());
    }
  }

  private void _applyCastOrientation(boolean landscape) {
    if (systemRotation
        || virtualDisplay == null
        || (lastCastLandscape != null && lastCastLandscape == landscape)) {
      return;
    }
    lastCastLandscape = landscape;
    int targetWidth =
        landscape
            ? Math.max(baseDisplayWidth, baseDisplayHeight)
            : Math.min(baseDisplayWidth, baseDisplayHeight);
    int targetHeight =
        landscape
            ? Math.min(baseDisplayWidth, baseDisplayHeight)
            : Math.max(baseDisplayWidth, baseDisplayHeight);

    try {
      virtualDisplay.resize(targetWidth, targetHeight, virtualDisplayDpi);
    } catch (Throwable e) {
      State.log("failed to resize cast display: " + e.getMessage());
    }
    lastSurfaceWidth = targetWidth;
    lastSurfaceHeight = targetHeight;
    if (surfaceView != null) {
      surfaceView.getHolder().setFixedSize(targetWidth, targetHeight);
    }
    ServiceUtils.setDisplaySize(
        hostDisplayId, targetWidth, targetHeight, virtualDisplayDpi);
    State.log(
        "cast orientation "
            + (landscape ? "landscape" : "portrait")
            + " "
            + targetWidth
            + "x"
            + targetHeight
            + ", resizing virtual display and physical display");
  }

  private void _updateSurfaceSize() {
    if (systemRotation || virtualDisplay == null || displayManager == null) {
      return;
    }
    Display display = displayManager.getDisplay(virtualDisplayId);
    if (display == null) {
      return;
    }
    int width = display.getWidth();
    int height = display.getHeight();
    if (width == lastSurfaceWidth && height == lastSurfaceHeight) {
      return;
    }
    lastSurfaceWidth = width;
    lastSurfaceHeight = height;
    if (surfaceView != null) {
      surfaceView.getHolder().setFixedSize(width, height);
    }
    State.log("cast display surface resized to " + width + "x" + height);
  }

  private void _release() {
    int oldVirtualDisplayId = virtualDisplayId;
    int oldHostDisplayId = hostDisplayId;
    boolean wasSystemRotation = systemRotation;
    _stopOrientationPolling();
    _unregisterTaskStackListener();
    if (displayManager != null && displayListener != null) {
      try {
        displayManager.unregisterDisplayListener(displayListener);
      } catch (Throwable e) {
        State.log("failed to unregister cast display listener: " + e.getMessage());
      }
      displayListener = null;
    }
    if (virtualDisplay != null) {
      try {
        virtualDisplay.release();
      } catch (Throwable e) {
        State.log("failed to release cast virtual display: " + e.getMessage());
      }
      virtualDisplay = null;
    }
    if (displaySurface != null) {
      try {
        displaySurface.release();
      } catch (Throwable e) {
        State.log("failed to release cast display surface: " + e.getMessage());
      }
      displaySurface = null;
    }
    virtualDisplayId = -1;
    lastSurfaceWidth = -1;
    lastSurfaceHeight = -1;
    lastCastLandscape = null;
    lastTopActivityName = null;
    orientationByActivity.clear();
    requestedOrientationByActivity.clear();
    pendingOrientation = null;
    baseDisplayWidth = 0;
    baseDisplayHeight = 0;
    virtualDisplayDpi = 0;
    rotatingDisplayWidth = 0;
    rotatingDisplayHeight = 0;
    rotatingDisplayDpi = 0;
    if (oldVirtualDisplayId > 0 && State.appCastVirtualDisplayId == oldVirtualDisplayId) {
      State.appCastVirtualDisplay = null;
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
    if (overlayView != null && windowManager != null) {
      try {
        windowManager.removeView(overlayView);
      } catch (Throwable e) {
        State.log("failed to remove cast display overlay: " + e.getMessage());
      }
    }
    surfaceView = null;
    overlayView = null;
    textureView = null;
    windowManager = null;
    if (oldHostDisplayId > 0) {
      if (wasSystemRotation) {
        ServiceUtils.resetDisplaySize(oldHostDisplayId);
      } else {
        ServiceUtils.clearDisplayRotation(oldHostDisplayId);
      }
    }
    if (State.appCastHostDisplayId == oldHostDisplayId) {
      State.appCastHostDisplayId = -1;
    }
    hostDisplayId = -1;
    packageName = null;
    systemRotation = false;
  }

  @Override
  public void onDestroy() {
    super.onDestroy();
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
