package io.github.jqssun.displayextend.shizuku;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.ActivityOptionsHidden;
import android.app.ActivityTaskManager;
import android.app.IActivityManager;
import android.app.IActivityTaskManager;
import android.app.PendingIntent;
import android.app.PendingIntentHidden;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.IPackageManager;
import android.content.pm.PackageManager;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.IDisplayManager;
import android.hardware.input.IInputManager;
import android.media.IAudioService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.permission.IPermissionManager;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.DisplayInfo;
import android.view.IWindowManager;
import android.view.Surface;
import android.widget.Toast;
import dev.rikka.tools.refine.Refine;
import io.github.jqssun.displayextend.AppDisplayHostService;
import io.github.jqssun.displayextend.FloatingButtonService;
import io.github.jqssun.displayextend.Pref;
import io.github.jqssun.displayextend.R;
import io.github.jqssun.displayextend.State;
import io.github.jqssun.displayextend.TaskDisplayKeeper;
import io.github.jqssun.displayextend.TaskInfoCompat;
import io.github.jqssun.displayextend.job.BindAllExternalInputToDisplay;
import java.util.List;
import rikka.shizuku.ShizukuBinderWrapper;
import rikka.shizuku.SystemServiceHelper;

public class ServiceUtils {
  private static final int WINDOWING_MODE_FULLSCREEN = 1;
  // Android 17 blocks startActivity() on displays with canHostTasks=false. Launching on the
  // default display and then moving the root task bypasses that check, but the move has to wait
  // for the app's launch/splash activity chain to settle or the task can bounce back.
  private static final long MOVE_TASK_SETTLE_MS = 1500;
  private static final long MOVE_TASK_SETTLE_VIRTUAL_MS = 100;
  private static final long MOVE_TASK_TIMEOUT_MS = 6000;
  private static final long MOVE_TASK_POLL_MS = 100;
  private static final Handler MOVE_TASK_HANDLER = new Handler(Looper.getMainLooper());

  private static IActivityManager activityManager;
  private static IActivityTaskManager activityTaskManager;
  private static IWindowManager windowManager;
  private static IDisplayManager displayManager;
  private static IInputManager inputManager;
  private static IPermissionManager permissionManager;
  private static IPackageManager packageManager;
  private static IAudioService audioManager;
  private static java.lang.reflect.Constructor<?> displayModeConstructor;
  private static java.lang.reflect.Method displayModeSetter;
  private static java.lang.reflect.Method displayModeResetter;
  private static boolean displayModeMethodsResolved;

  private static void initWithShizuku() {
    if (!ShizukuUtils.hasPermission()) {
      return;
    }
    activityTaskManager =
        IActivityTaskManager.Stub.asInterface(
            new ShizukuBinderWrapper(SystemServiceHelper.getSystemService("activity_task")));
    activityManager =
        IActivityManager.Stub.asInterface(
            new ShizukuBinderWrapper(
                SystemServiceHelper.getSystemService(Context.ACTIVITY_SERVICE)));
    windowManager =
        IWindowManager.Stub.asInterface(
            new ShizukuBinderWrapper(SystemServiceHelper.getSystemService(Context.WINDOW_SERVICE)));
    displayManager =
        IDisplayManager.Stub.asInterface(
            new ShizukuBinderWrapper(
                SystemServiceHelper.getSystemService(Context.DISPLAY_SERVICE)));
    inputManager =
        IInputManager.Stub.asInterface(
            new ShizukuBinderWrapper(SystemServiceHelper.getSystemService(Context.INPUT_SERVICE)));
    try {
      permissionManager =
          IPermissionManager.Stub.asInterface(
              new ShizukuBinderWrapper(SystemServiceHelper.getSystemService("permissionmgr")));
    } catch (Throwable e) {
      // ignore;
    }
    packageManager =
        IPackageManager.Stub.asInterface(
            new ShizukuBinderWrapper(SystemServiceHelper.getSystemService("package")));
    audioManager =
        IAudioService.Stub.asInterface(
            new ShizukuBinderWrapper(SystemServiceHelper.getSystemService(Context.AUDIO_SERVICE)));
  }

  public static boolean isServiceWork(Context mContext, String serviceName) {
    boolean isWork = false;
    ActivityManager myAM = (ActivityManager) mContext.getSystemService(Context.ACTIVITY_SERVICE);
    List<ActivityManager.RunningServiceInfo> myList = myAM.getRunningServices(40);
    if (myList.isEmpty()) {
      return false;
    }
    for (int i = 0; i < myList.size(); i++) {
      String mName = myList.get(i).service.getClassName();
      if (mName.equals(serviceName)) {
        isWork = true;
        break;
      }
    }
    return isWork;
  }

  public static int startActivity(Intent intent, ActivityOptions options) {
    if (activityManager == null) {
      initWithShizuku();
    }

    try {
      if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
        return activityManager.startActivityAsUserWithFeature(
            null,
            "com.android.shell",
            null,
            intent,
            intent.getType(),
            null,
            null,
            0,
            0,
            null,
            options.toBundle(),
            0);
      } else {
        return activityManager.startActivity(
            null,
            "com.android.shell",
            intent,
            intent.getType(),
            null,
            null,
            0,
            0,
            null,
            options.toBundle());
      }
    } catch (Exception e) {
      State.log("failed to start activity: " + e.getMessage());
      return -1;
    }
  }

  public static boolean applyMatchPhoneDisplayConfig(Context context, int targetDisplayId) {
    if (targetDisplayId == Display.DEFAULT_DISPLAY || !ShizukuUtils.hasPermission()) {
      return false;
    }
    if (State.appCastHostDisplayId == targetDisplayId) {
      State.log("skipping phone config for active cast host " + targetDisplayId);
      return true;
    }
    DisplayManager displayManager =
        (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
    if (displayManager == null) {
      return false;
    }
    Display targetDisplay = displayManager.getDisplay(targetDisplayId);
    Display sourceDisplay = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
    if (targetDisplay == null
        || sourceDisplay == null
        || !Pref.getMatchPhoneConfig(context, targetDisplay.getName())) {
      return false;
    }

    Point sourceSize = new Point();
    sourceDisplay.getRealSize(sourceSize);
    if (sourceDisplay.getRotation() == Surface.ROTATION_90
        || sourceDisplay.getRotation() == Surface.ROTATION_270) {
      int width = sourceSize.x;
      sourceSize.x = sourceSize.y;
      sourceSize.y = width;
    }
    DisplayMetrics sourceMetrics = new DisplayMetrics();
    sourceDisplay.getRealMetrics(sourceMetrics);
    if (sourceSize.x <= 0 || sourceSize.y <= 0 || sourceMetrics.densityDpi <= 0) {
      return false;
    }

    Point targetSize = new Point();
    targetDisplay.getRealSize(targetSize);
    if (targetDisplay.getRotation() == Surface.ROTATION_90
        || targetDisplay.getRotation() == Surface.ROTATION_270) {
      int width = targetSize.x;
      targetSize.x = targetSize.y;
      targetSize.y = width;
    }
    DisplayMetrics targetMetrics = new DisplayMetrics();
    targetDisplay.getRealMetrics(targetMetrics);
    if (targetSize.x == sourceSize.x
        && targetSize.y == sourceSize.y
        && targetMetrics.densityDpi == sourceMetrics.densityDpi) {
      return true;
    }

    try {
      IWindowManager wm = getWindowManager();
      if (wm == null) {
        return false;
      }
      wm.setForcedDisplaySize(targetDisplayId, sourceSize.x, sourceSize.y);
      wm.setForcedDisplayDensityForUser(targetDisplayId, sourceMetrics.densityDpi, 0);
      State.log(
          "matched display "
              + targetDisplayId
              + " to phone "
              + sourceSize.x
              + "x"
              + sourceSize.y
              + " @"
              + sourceMetrics.densityDpi
              + "dpi");
      return true;
    } catch (Throwable e) {
      State.log("failed to match display " + targetDisplayId + " to phone: " + e.getMessage());
      return false;
    }
  }

  public static void launchPackage(Context context, String packageName, int targetDisplayId) {
    DisplayManager displayManager =
        (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
    Display display = displayManager.getDisplay(targetDisplayId);
    if (display == null) {
      return;
    }
    if (targetDisplayId != Display.DEFAULT_DISPLAY
        && targetDisplayId == State.appCastVirtualDisplayId) {
      launchPackageOnDisplay(context, packageName, targetDisplayId);
      return;
    }
    boolean hostOnVirtualDisplay = _shouldHostOnVirtualDisplay(targetDisplayId);
    boolean systemRotation =
        hostOnVirtualDisplay && Pref.getSystemRotation(context, display.getName());
    if (!systemRotation) {
      applyMatchPhoneDisplayConfig(context, targetDisplayId);
    }
    if (_tryHostOnVirtualDisplay(context, packageName, targetDisplayId, systemRotation)) {
      return;
    }
    if (targetDisplayId != Display.DEFAULT_DISPLAY) {
      State.lastSingleAppPackage = packageName;
      TaskDisplayKeeper.stop();
    }
    _launchPackage(context, packageName, targetDisplayId);
    if (android.os.Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
      _launchPackage(context, packageName, targetDisplayId);
    }
    if (io.github.jqssun.displayextend.Pref.getFloatingButton(display.getName())) {
      if (FloatingButtonService.startFloating(context, targetDisplayId, true)) {
        FloatingButtonService.startFloating(context, targetDisplayId, false);
      } else {
        io.github.jqssun.displayextend.Pref.setFloatingButton(display.getName(), false);
      }
    }
  }

  /** Launch on an already-created display without trying to wrap it in another virtual display. */
  public static void launchPackageOnDisplay(
      Context context, String packageName, int targetDisplayId) {
    if (targetDisplayId != Display.DEFAULT_DISPLAY) {
      State.lastSingleAppPackage = packageName;
      TaskDisplayKeeper.stop();
    }
    if (targetDisplayId != Display.DEFAULT_DISPLAY && ShizukuUtils.hasPermission()) {
      PackageManager packageManager = context.getPackageManager();
      Intent launchIntent = null;
      try {
        launchIntent = packageManager.getLaunchIntentForPackage(packageName);
      } catch (Throwable e) {
        State.log("cannot resolve launch intent for " + packageName + ": " + e.getMessage());
      }
      if (launchIntent != null && launchIntent.getComponent() != null) {
        _launchPackageByMovingTask(
            context, launchIntent.getComponent(), targetDisplayId, MOVE_TASK_SETTLE_VIRTUAL_MS);
        return;
      }
    }
    _launchPackage(context, packageName, targetDisplayId);
  }

  /** Move the app's task back to the default display. */
  public static boolean pullPackageToDefaultDisplay(Context context, String packageName) {
    if (packageName == null) {
      return false;
    }
    int sourceDisplayId = State.appCastVirtualDisplayId;
    int taskId = -1;
    if (sourceDisplayId > 0) {
      taskId = _findRootTaskId(packageName, sourceDisplayId);
    }
    if (taskId < 0 && State.lastSingleAppDisplay > 0) {
      sourceDisplayId = State.lastSingleAppDisplay;
      taskId = _findRootTaskId(packageName, sourceDisplayId);
    }
    if (taskId < 0 || sourceDisplayId <= 0) {
      return false;
    }

    TaskDisplayKeeper.stop();
    try {
      getActivityTaskManager().moveRootTaskToDisplay(taskId, Display.DEFAULT_DISPLAY);
      State.log(
          "pulled task "
              + taskId
              + " ("
              + packageName
              + ") to default display from "
              + sourceDisplayId);
      if (sourceDisplayId == State.appCastVirtualDisplayId) {
        AppDisplayHostService.stop(context);
      }
      State.lastSingleAppDisplay = 0;
      State.lastSingleAppPackage = null;
      State.refreshUI();
      return true;
    } catch (Throwable e) {
      State.log(
          "failed to pull task "
              + taskId
              + " ("
              + packageName
              + ") to default display: "
              + e.getMessage());
      return false;
    }
  }

  private static boolean _tryHostOnVirtualDisplay(
      Context context, String packageName, int targetDisplayId, boolean systemRotation) {
    if (!_shouldHostOnVirtualDisplay(targetDisplayId)) {
      return false;
    }
    State.lastSingleAppPackage = packageName;
    TaskDisplayKeeper.stop();
    if (AppDisplayHostService.start(context, targetDisplayId, packageName, systemRotation)) {
      State.log(
          "starting cast virtual display for "
              + packageName
              + " on physical display "
              + targetDisplayId
              + (systemRotation ? " (system rotation)" : " (forced size)"));
      return true;
    }
    return false;
  }

  private static boolean _shouldHostOnVirtualDisplay(int displayId) {
    if (Build.VERSION.SDK_INT < 37
        || displayId == Display.DEFAULT_DISPLAY
        || !ShizukuUtils.hasPermission()) {
      return false;
    }
    try {
      DisplayInfo displayInfo = getDisplayManager().getDisplayInfo(displayId);
      // Display.TYPE_EXTERNAL, the constant is hidden from the public SDK
      return displayInfo != null && displayInfo.type == 2 && !displayInfo.canHostTasks;
    } catch (Throwable e) {
      State.log("failed to inspect display " + displayId + ": " + e.getMessage());
      return false;
    }
  }

  public static void focusDisplay(int displayId) {
    if (displayId == Display.DEFAULT_DISPLAY
        || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      return;
    }
    try {
      getActivityTaskManager().focusTopTask(displayId);
      State.log("focused display " + displayId);
    } catch (Throwable e) {
      State.log("failed to focus display " + displayId + ": " + e.getMessage());
    }
  }

  public static void setDisplaySize(
      int displayId, int width, int height, int densityDpi) {
    IWindowManager windowManager = getWindowManager();
    if (windowManager == null) {
      return;
    }
    try {
      windowManager.setForcedDisplaySize(displayId, width, height);
    } catch (Throwable e) {
      State.log("failed to set forced display size: " + e.getMessage());
    }
    try {
      windowManager.setForcedDisplayDensityForUser(displayId, densityDpi, 0);
    } catch (Throwable e) {
      State.log("failed to set forced display density: " + e.getMessage());
    }
    State.log(
        "forced display "
            + displayId
            + " size "
            + width
            + "x"
            + height
            + " @"
            + densityDpi
            + "dpi");
  }

  public static void setDisplayRotation(int displayId, int rotation) {
    IWindowManager windowManager = getWindowManager();
    if (windowManager == null) {
      return;
    }
    try {
      windowManager.setIgnoreOrientationRequest(displayId, true);
    } catch (Throwable e) {
      State.log("failed to setIgnoreOrientationRequest: " + e.getMessage());
    }
    try {
      windowManager.setFixedToUserRotation(displayId, 2);
    } catch (Throwable e) {
      State.log("failed to setFixedToUserRotation: " + e.getMessage());
    }
    try {
      windowManager.freezeDisplayRotation(displayId, rotation, "DisplayExtendCast");
    } catch (Error e) {
      try {
        windowManager.freezeDisplayRotation(displayId, rotation);
      } catch (Throwable e2) {
        State.log("failed to freeze display rotation: " + e2.getMessage());
      }
    } catch (Throwable e) {
      State.log("failed to freeze display rotation: " + e.getMessage());
    }
  }

  public static void clearDisplayRotation(int displayId) {
    IWindowManager windowManager = getWindowManager();
    if (windowManager == null) {
      return;
    }
    try {
      windowManager.setIgnoreOrientationRequest(displayId, false);
    } catch (Throwable e) {
      State.log("failed to reset ignore orientation: " + e.getMessage());
    }
    try {
      windowManager.setFixedToUserRotation(displayId, 0);
    } catch (Throwable e) {
      State.log("failed to reset fixed rotation: " + e.getMessage());
    }
    try {
      windowManager.thawDisplayRotation(displayId, "DisplayExtendCast");
    } catch (Error e) {
      try {
        windowManager.thawDisplayRotation(displayId);
      } catch (Throwable e2) {
        State.log("failed to thaw display rotation: " + e2.getMessage());
      }
    } catch (Throwable e) {
      State.log("failed to thaw display rotation: " + e.getMessage());
    }
  }

  /** Restore a physical display to its hardware resolution for the system-rotation cast mode. */
  public static void resetDisplaySize(int displayId) {
    IWindowManager windowManager = getWindowManager();
    if (windowManager == null) {
      return;
    }
    int baseWidth = 0;
    int baseHeight = 0;
    try {
      Point baseSize = new Point();
      windowManager.getInitialDisplaySize(displayId, baseSize);
      baseWidth = baseSize.x;
      baseHeight = baseSize.y;
      if (baseWidth > 0 && baseHeight > 0) {
        windowManager.setForcedDisplaySize(displayId, baseWidth, baseHeight);
      } else {
        windowManager.clearForcedDisplaySize(displayId);
      }
    } catch (Throwable e) {
      State.log("failed to reset forced display size: " + e.getMessage());
    }
    try {
      windowManager.clearForcedDisplayDensityForUser(displayId, 0);
    } catch (Throwable e) {
      State.log("failed to clear forced display density: " + e.getMessage());
    }
    State.log(
        "reset display " + displayId + " to base mode " + baseWidth + "x" + baseHeight);
  }

  private static void _launchPackage(Context context, String packageName, int targetDisplayId) {
    if (ShizukuUtils.hasPermission()) {
      launchAppWithShizuku(packageName, context, targetDisplayId);
      return;
    }
    try {
      if (android.os.Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        launchAppNormally(packageName, context, targetDisplayId);
      } else {
        if (State.getManagedVirtualDisplayId() == targetDisplayId) {
          launchAppWithShizuku(packageName, context, targetDisplayId);
        } else {
          launchAppNormally(packageName, context, targetDisplayId);
        }
      }
    } catch (Exception e) {
      if (ShizukuUtils.hasPermission()) {
        launchAppWithShizuku(packageName, context, targetDisplayId);
      } else {
        Toast.makeText(context, context.getString(R.string.shizuku_required), Toast.LENGTH_SHORT)
            .show();
        State.log("failed to launch app, Shizuku authorization required: " + e);
      }
    }
  }

  private static void launchAppNormally(String packageName, Context context, int targetDisplayId) {
    PackageManager packageManager = context.getPackageManager();
    Intent launchIntent = packageManager.getLaunchIntentForPackage(packageName);
    if (launchIntent != null) {
      launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      ActivityOptions options = ActivityOptions.makeBasic();
      options.setLaunchDisplayId(targetDisplayId);
      context.startActivity(launchIntent, options.toBundle());
      _onLaunchSucceeded(targetDisplayId);
    }
  }

  private static void launchAppWithShizuku(
      String packageName, Context context, int targetDisplayId) {
    PackageManager packageManager = context.getPackageManager();
    Intent launchIntent;
    try {
      launchIntent = packageManager.getLaunchIntentForPackage(packageName);
    } catch (Throwable e) {
      State.log("Shizuku launch app failed, cannot resolve " + packageName + ": " + e.getMessage());
      Toast.makeText(context, context.getString(R.string.shizuku_launch_failed), Toast.LENGTH_SHORT)
          .show();
      return;
    }
    if (launchIntent == null || launchIntent.getComponent() == null) {
      State.log("Shizuku launch app failed, no launch activity: " + packageName);
      Toast.makeText(context, context.getString(R.string.shizuku_launch_failed), Toast.LENGTH_SHORT)
          .show();
      return;
    }

    ComponentName componentName = launchIntent.getComponent();
    int result = _startPackageOnDisplay(componentName, targetDisplayId);
    if (result >= 0) {
      State.log("Shizuku launch app success: " + packageName);
      _onLaunchSucceeded(targetDisplayId);
      return;
    }

    State.log(
        "Shizuku launch app on display "
            + targetDisplayId
            + " failed, result: "
            + result
            + ", falling back to task move");
    if (targetDisplayId != Display.DEFAULT_DISPLAY && ShizukuUtils.hasPermission()) {
      _launchPackageByMovingTask(context, componentName, targetDisplayId);
      return;
    }
    Toast.makeText(context, context.getString(R.string.shizuku_launch_failed), Toast.LENGTH_SHORT)
        .show();
  }

  private static int _startPackageOnDisplay(ComponentName componentName, int targetDisplayId) {
    try {
      Intent intent = new Intent(Intent.ACTION_MAIN);
      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      intent.addCategory(Intent.CATEGORY_LAUNCHER);
      intent.setComponent(componentName);
      intent.setPackage(componentName.getPackageName());
      ActivityOptions options = ActivityOptions.makeBasic();
      options.setLaunchDisplayId(targetDisplayId);
      ActivityOptionsHidden optionsHidden = Refine.unsafeCast(options);
      optionsHidden.setLaunchWindowingMode(WINDOWING_MODE_FULLSCREEN);
      return ServiceUtils.startActivity(intent, options);
    } catch (Throwable e) {
      State.log("failed to build launch activity: " + e.getMessage());
      return -1;
    }
  }

  private static void _launchPackageByMovingTask(
      Context context, ComponentName componentName, int targetDisplayId) {
    _launchPackageByMovingTask(context, componentName, targetDisplayId, MOVE_TASK_SETTLE_MS);
  }

  private static void _launchPackageByMovingTask(
      Context context, ComponentName componentName, int targetDisplayId, long settleMs) {
    Context appContext = context.getApplicationContext();
    if (appContext == null) {
      appContext = context;
    }
    String packageName = componentName.getPackageName();
    int result = _startPackageOnDisplay(componentName, Display.DEFAULT_DISPLAY);
    if (result < 0) {
      Toast.makeText(
              appContext, appContext.getString(R.string.shizuku_launch_failed), Toast.LENGTH_SHORT)
          .show();
      State.log(
          "Shizuku launch app failed, could not start "
              + packageName
              + " on default display, result: "
              + result);
      return;
    }

    State.log("started " + packageName + " on default display, waiting to move task");
    long deadline = SystemClock.uptimeMillis() + MOVE_TASK_TIMEOUT_MS;
    Context finalContext = appContext;
    MOVE_TASK_HANDLER.postDelayed(
        () -> _movePackageTaskWhenReady(finalContext, packageName, targetDisplayId, deadline),
        settleMs);
  }

  private static void _movePackageTaskWhenReady(
      Context context, String packageName, int targetDisplayId, long deadline) {
    int taskId = _findRootTaskId(packageName, Display.DEFAULT_DISPLAY);
    if (taskId >= 0) {
      try {
        ServiceUtils.getActivityTaskManager().moveRootTaskToDisplay(taskId, targetDisplayId);
        State.log(
            "moved root task " + taskId + " (" + packageName + ") to display " + targetDisplayId);
        _onLaunchSucceeded(targetDisplayId);
      } catch (Throwable e) {
        Toast.makeText(
                context, context.getString(R.string.shizuku_launch_failed), Toast.LENGTH_SHORT)
            .show();
        State.log(
            "Shizuku launch app failed, could not move task "
                + taskId
                + " to display "
                + targetDisplayId
                + ": "
                + e.getMessage());
      }
      return;
    }

    if (SystemClock.uptimeMillis() >= deadline) {
      Toast.makeText(context, context.getString(R.string.shizuku_launch_failed), Toast.LENGTH_SHORT)
          .show();
      State.log("Shizuku launch app failed, timed out waiting for " + packageName + " task");
      return;
    }
    MOVE_TASK_HANDLER.postDelayed(
        () -> _movePackageTaskWhenReady(context, packageName, targetDisplayId, deadline),
        MOVE_TASK_POLL_MS);
  }

  private static int _findRootTaskId(String packageName, int displayId) {
    try {
      List<ActivityTaskManager.RootTaskInfo> taskInfos =
          ServiceUtils.getActivityTaskManager().getAllRootTaskInfosOnDisplay(displayId);
      int bestTaskId = -1;
      long bestLastActiveTime = Long.MIN_VALUE;
      boolean bestFocused = false;
      for (ActivityTaskManager.RootTaskInfo taskInfo : taskInfos) {
        if (!TaskInfoCompat.isRunning(taskInfo)
            || !packageName.equals(TaskInfoCompat.getPackageName(taskInfo))) {
          continue;
        }
        int taskId = TaskInfoCompat.getTaskId(taskInfo);
        if (taskId <= 0) {
          continue;
        }
        boolean focused = TaskInfoCompat.isFocused(taskInfo);
        long lastActiveTime = TaskInfoCompat.getLastActiveTime(taskInfo);
        if (bestTaskId < 0
            || (focused && !bestFocused)
            || (focused == bestFocused && lastActiveTime > bestLastActiveTime)) {
          bestTaskId = taskId;
          bestLastActiveTime = lastActiveTime;
          bestFocused = focused;
        }
      }
      return bestTaskId;
    } catch (Throwable e) {
      State.log(
          "failed to find task for "
              + packageName
              + " on display "
              + displayId
              + ": "
              + e.getMessage());
      return -1;
    }
  }

  private static void _onLaunchSucceeded(int targetDisplayId) {
    if (targetDisplayId != Display.DEFAULT_DISPLAY
        && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      try {
        ServiceUtils.getActivityTaskManager().focusTopTask(targetDisplayId);
        State.log("focused display " + targetDisplayId);
      } catch (Throwable e) {
        State.log("failed to focus display " + targetDisplayId + ": " + e.getMessage());
      }
    }
    if (Pref.getAutoBindInput()) {
      State.startNewJob(new BindAllExternalInputToDisplay(targetDisplayId));
    }
    if (targetDisplayId != Display.DEFAULT_DISPLAY) {
      State.lastSingleAppDisplay = targetDisplayId;
      TaskDisplayKeeper.start();
      State.refreshUI();
    }
  }

  public static int callPendingIntent(
      PendingIntent pendingIntent, ActivityOptions options, int displayId) {
    if (activityManager == null) {
      throw new IllegalStateException("ServiceUtils not initialized, call initWithShizuku() first");
    }

    try {
      PendingIntentHidden pendingIntentHidden = Refine.unsafeCast(pendingIntent);
      ActivityOptionsHidden optionsHidden = Refine.unsafeCast(options);
      optionsHidden.setCallerDisplayId(displayId);

      return activityManager.sendIntentSender(
          pendingIntentHidden.getTarget(),
          pendingIntentHidden.getWhitelistToken(),
          0,
          null,
          null,
          null,
          null,
          optionsHidden.toBundle());
    } catch (Exception e) {
      State.log("failed to send pending intent: " + e.getMessage());
      return -1;
    }
  }

  public static IWindowManager getWindowManager() {
    if (windowManager == null) {
      initWithShizuku();
    }
    return windowManager;
  }

  public static IDisplayManager getDisplayManager() {
    if (displayManager == null) {
      initWithShizuku();
    }
    return displayManager;
  }

  public static boolean canSetUserPreferredDisplayMode() {
    if (!ShizukuUtils.hasPermission()) return false;
    try {
      _resolveDisplayModeMethods();
    } catch (Throwable e) {
      return false;
    }
    return displayModeSetter != null;
  }

  // bind whatever the running build declares
  private static void _resolveDisplayModeMethods() {
    if (displayModeMethodsResolved) return;
    IDisplayManager dm = getDisplayManager();
    if (dm == null) return;
    for (java.lang.reflect.Method m : dm.getClass().getMethods()) {
      if (m.getName().equals("setUserPreferredDisplayMode")) {
        displayModeSetter = m;
      } else if (m.getName().equals("resetUserPreferredDisplayMode")) {
        displayModeResetter = m;
      }
    }
    displayModeMethodsResolved = true;
  }

  private static void _applyDisplayMode(int displayId, Display.Mode mode, boolean storeMode)
      throws Exception {
    _resolveDisplayModeMethods();
    if (displayModeSetter == null) {
      throw new NoSuchMethodException("setUserPreferredDisplayMode");
    }
    int argc = displayModeSetter.getParameterTypes().length;
    if (argc == 3) {
      displayModeSetter.invoke(getDisplayManager(), displayId, mode, storeMode);
    } else if (argc == 2) {
      // pre-36.1 always persists
      displayModeSetter.invoke(getDisplayManager(), displayId, mode);
    } else {
      throw new NoSuchMethodException("unsupported signature: " + displayModeSetter);
    }
  }

  public static void setUserPreferredDisplayMode(
      int displayId, Display.Mode mode, boolean storeMode) {
    try {
      // match the framework API contract: pass only width/height/refresh and let the
      // display stack resolve the concrete hardware mode.
      Display.Mode preferredMode =
          (Display.Mode)
              getDisplayModeConstructor()
                  .newInstance(
                      mode.getPhysicalWidth(), mode.getPhysicalHeight(), mode.getRefreshRate());
      _applyDisplayMode(displayId, preferredMode, storeMode);
    } catch (java.lang.reflect.InvocationTargetException e) {
      throw new RuntimeException("failed to set display mode", e.getCause());
    } catch (Throwable e) {
      throw new RuntimeException("failed to set display mode", e);
    }
  }

  public static void resetUserPreferredDisplayMode(int displayId) {
    try {
      _resolveDisplayModeMethods();
      if (displayModeResetter != null) {
        displayModeResetter.invoke(getDisplayManager(), displayId);
      } else {
        _applyDisplayMode(displayId, null, false);
      }
    } catch (java.lang.reflect.InvocationTargetException e) {
      throw new RuntimeException("failed to reset preferred display mode", e.getCause());
    } catch (Throwable e) {
      throw new RuntimeException("failed to reset preferred display mode", e);
    }
  }

  public static int getRefreshRateSwitchingType() {
    try {
      return getDisplayManager().getRefreshRateSwitchingType();
    } catch (Throwable e) {
      throw new RuntimeException("failed to get refresh rate switching type", e);
    }
  }

  public static void setRefreshRateSwitchingType(int switchingType) {
    try {
      getDisplayManager().setRefreshRateSwitchingType(switchingType);
    } catch (Throwable e) {
      throw new RuntimeException("failed to set refresh rate switching type", e);
    }
  }

  private static java.lang.reflect.Constructor<?> getDisplayModeConstructor()
      throws NoSuchMethodException {
    if (displayModeConstructor == null) {
      displayModeConstructor = Display.Mode.class.getConstructor(int.class, int.class, float.class);
    }
    return displayModeConstructor;
  }

  public static IInputManager getInputManager() {
    if (inputManager == null) {
      initWithShizuku();
    }
    return inputManager;
  }

  public static IActivityTaskManager getActivityTaskManager() {
    if (activityTaskManager == null) {
      initWithShizuku();
    }
    return activityTaskManager;
  }

  public static IPermissionManager getPermissionManager() {
    if (permissionManager == null) {
      initWithShizuku();
    }
    return permissionManager;
  }

  public static IPackageManager getPackageManager() {
    if (packageManager == null) {
      initWithShizuku();
    }
    return packageManager;
  }

  public static IAudioService getAudioManager() {
    if (audioManager == null) {
      initWithShizuku();
    }
    return audioManager;
  }

  public static void launchActivity(Context context, Class<?> activityClass, int targetDisplayId) {
    DisplayManager displayManager =
        (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
    Display display = displayManager.getDisplay(targetDisplayId);
    if (display == null) {
      return;
    }
    applyMatchPhoneDisplayConfig(context, targetDisplayId);
    _launchActivity(context, activityClass, targetDisplayId);
    if (android.os.Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
      _launchActivity(context, activityClass, targetDisplayId);
    }
    if (targetDisplayId != Display.DEFAULT_DISPLAY) {
      State.lastSingleAppDisplay = targetDisplayId;
      State.refreshUI();
    }
  }

  private static void _launchActivity(
      Context context, Class<?> activityClass, int targetDisplayId) {
    if (ShizukuUtils.hasPermission()) {
      launchActivityWithShizuku(context, activityClass, targetDisplayId);
      return;
    }
    try {
      if (android.os.Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        launchActivityNormally(context, activityClass, targetDisplayId);
      } else {
        if (State.getManagedVirtualDisplayId() == targetDisplayId) {
          launchActivityWithShizuku(context, activityClass, targetDisplayId);
        } else {
          launchActivityNormally(context, activityClass, targetDisplayId);
        }
      }
    } catch (Exception e) {
      launchActivityWithShizuku(context, activityClass, targetDisplayId);
    }
  }

  private static void launchActivityNormally(
      Context context, Class<?> activityClass, int targetDisplayId) {
    Intent launchIntent = new Intent(context, activityClass);
    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    ActivityOptions options = ActivityOptions.makeBasic();
    options.setLaunchDisplayId(targetDisplayId);
    context.startActivity(launchIntent, options.toBundle());
  }

  private static void launchActivityWithShizuku(
      Context context, Class<?> activityClass, int targetDisplayId) {
    try {
      Intent intent = new Intent(context, activityClass);
      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      ActivityOptions options = ActivityOptions.makeBasic();
      options.setLaunchDisplayId(targetDisplayId);
      ActivityOptionsHidden optionsHidden = Refine.unsafeCast(options);
      optionsHidden.setLaunchWindowingMode(WINDOWING_MODE_FULLSCREEN);
      int result = ServiceUtils.startActivity(intent, options);
      if (result < 0) {
        Toast.makeText(
                context, context.getString(R.string.shizuku_launch_failed), Toast.LENGTH_SHORT)
            .show();
        State.log("Shizuku launch activity failed, result: " + result);
      } else {
        State.log("Shizuku launch activity success: " + activityClass.getName());
      }
    } catch (Exception e) {
      Toast.makeText(context, context.getString(R.string.shizuku_launch_failed), Toast.LENGTH_SHORT)
          .show();
      State.log("Shizuku launch activity failed: " + e.getMessage());
    }
  }
}
