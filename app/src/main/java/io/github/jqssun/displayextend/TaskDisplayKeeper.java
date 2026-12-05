package io.github.jqssun.displayextend;

import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.TaskStackListener;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.view.Display;
import io.github.jqssun.displayextend.shizuku.ServiceUtils;
import io.github.jqssun.displayextend.shizuku.ShizukuUtils;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Keeps the most recently cast app on its target display when it launches a new activity.
 *
 * <p>Android 17 can reject an activity launch inside a task that was moved to a display with
 * canHostTasks=false. The task is then moved back to the default display. Re-apply the move when
 * that happens.
 */
public final class TaskDisplayKeeper {
  private static final long MOVE_BACK_DELAY_MS = 50;
  private static final Handler HANDLER = new Handler(Looper.getMainLooper());
  private static final Set<Integer> pendingTaskIds = new HashSet<>();
  private static boolean registered;

  private static final TaskStackListener LISTENER =
      new TaskStackListener() {
        @Override
        public void onTaskDisplayChanged(int taskId, int newDisplayId) throws RemoteException {
          if (newDisplayId == Display.DEFAULT_DISPLAY) {
            _scheduleMoveBack(taskId);
          }
        }

        @Override
        public void onTaskMovedToFront(ActivityManager.RunningTaskInfo taskInfo)
            throws RemoteException {
          if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || taskInfo == null) {
            return;
          }
          if (TaskInfoCompat.getDisplayId(taskInfo) != Display.DEFAULT_DISPLAY) {
            return;
          }
          String packageName = State.lastSingleAppPackage;
          if (packageName == null) {
            return;
          }
          if (taskInfo.topActivity != null
              && !packageName.equals(taskInfo.topActivity.getPackageName())) {
            return;
          }
          _scheduleMoveBack(taskInfo.taskId);
        }
      };

  private static void _scheduleMoveBack(int taskId) {
    int targetDisplayId = State.lastSingleAppDisplay;
    String packageName = State.lastSingleAppPackage;
    if (targetDisplayId <= 0 || packageName == null) {
      return;
    }
    State.log(
        "task display keeper scheduled task "
            + taskId
            + " ("
            + packageName
            + ") -> display "
            + targetDisplayId);
    synchronized (pendingTaskIds) {
      if (!pendingTaskIds.add(taskId)) {
        return;
      }
    }
    HANDLER.postDelayed(
        () -> {
          synchronized (pendingTaskIds) {
            pendingTaskIds.remove(taskId);
          }
          _moveTaskBack(taskId, packageName, targetDisplayId);
        },
        MOVE_BACK_DELAY_MS);
  }

  private TaskDisplayKeeper() {}

  public static void start() {
    if (registered || !ShizukuUtils.hasPermission()) {
      return;
    }
    try {
      ServiceUtils.getActivityTaskManager().registerTaskStackListener(LISTENER);
      registered = true;
      State.log("task display keeper registered");
    } catch (Throwable e) {
      State.log("failed to register task display keeper: " + e.getMessage());
    }
  }

  public static void stop() {
    if (!registered) {
      return;
    }
    try {
      ServiceUtils.getActivityTaskManager().unregisterTaskStackListener(LISTENER);
      registered = false;
      synchronized (pendingTaskIds) {
        pendingTaskIds.clear();
      }
      State.log("task display keeper unregistered");
    } catch (Throwable e) {
      State.log("failed to unregister task display keeper: " + e.getMessage());
    }
  }

  private static void _moveTaskBack(int taskId, String packageName, int targetDisplayId) {
    if (targetDisplayId <= 0) {
      return;
    }
    try {
      List<ActivityTaskManager.RootTaskInfo> taskInfos =
          ServiceUtils.getActivityTaskManager().getAllRootTaskInfosOnDisplay(Display.DEFAULT_DISPLAY);
      for (ActivityTaskManager.RootTaskInfo taskInfo : taskInfos) {
        if (TaskInfoCompat.getTaskId(taskInfo) != taskId) {
          continue;
        }
        if (!packageName.equals(TaskInfoCompat.getPackageName(taskInfo))) {
          return;
        }
        ServiceUtils.getActivityTaskManager().moveRootTaskToDisplay(taskId, targetDisplayId);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
          ServiceUtils.getActivityTaskManager().focusTopTask(targetDisplayId);
        }
        State.log(
            "task display keeper moved task "
                + taskId
                + " ("
                + packageName
                + ") back to display "
                + targetDisplayId);
        return;
      }
    } catch (Throwable e) {
      State.log("task display keeper failed to move task " + taskId + ": " + e.getMessage());
    }
  }
}
