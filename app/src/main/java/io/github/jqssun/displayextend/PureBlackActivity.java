package io.github.jqssun.displayextend;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.hardware.display.DisplayManager;
import android.hardware.input.IInputManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.RemoteException;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.MotionEventHidden;
import android.view.Surface;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import androidx.appcompat.app.AppCompatActivity;
import dev.rikka.tools.refine.Refine;
import io.github.jqssun.displayextend.shizuku.ServiceUtils;
import io.github.jqssun.displayextend.shizuku.ShizukuUtils;
import io.github.jqssun.displayextend.shizuku.SurfaceControl;
import java.util.HashSet;
import java.util.Set;

public class PureBlackActivity extends AppCompatActivity {
  private final Set<Integer> externalDeviceIds = new HashSet<>();
  private final boolean hasShizukuPermission = ShizukuUtils.hasPermission();
  private IInputManager inputManager;
  private boolean useRealScreenOff;
  private final Handler mainHandler = new Handler();
  private int screenOffAttempts;

  public static class ExitReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
      if ("io.github.jqssun.displayextend.EXIT_PURE_BLACK".equals(intent.getAction())) {
        if (State.isInPureBlackActivity != null) {
          State.isInPureBlackActivity.finish();
        }
      }
    }
  }

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    State.isInPureBlackActivity = this;
    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);

    getWindow()
        .setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);

    Window window = getWindow();
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      window.setDecorFitsSystemWindows(false);
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      WindowManager.LayoutParams layoutParams = window.getAttributes();
      layoutParams.layoutInDisplayCutoutMode =
          WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
      window.setAttributes(layoutParams);
    }

    window.setStatusBarColor(Color.TRANSPARENT);
    window.setNavigationBarColor(Color.TRANSPARENT);

    View view = new View(this);
    view.setFocusable(true);
    view.setFocusableInTouchMode(true);
    view.setBackgroundColor(Color.BLACK);
    setContentView(view);
    _hideSystemBars();

    useRealScreenOff = Pref.getUseRealScreenOff();

    view.setOnGenericMotionListener(
        (v, event) -> {
          TouchpadActivity.setFocus(inputManager, Display.DEFAULT_DISPLAY);
          view.requestFocus();
          view.requestFocusFromTouch();
          view.requestPointerCapture();
          return false;
        });

    DisplayManager displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);

    view.setOnTouchListener(
        (v, event) -> {
          if (_isExternalDevice(event)) {
            Display targetDisplay = displayManager.getDisplay(State.lastSingleAppDisplay);
            if (targetDisplay == null) return true;

            float x = event.getX();
            float y = event.getY();

            float relativeX = x / v.getWidth();
            float relativeY = y / v.getHeight();

            int rotation = targetDisplay.getRotation();
            float targetWidth = targetDisplay.getWidth();
            float targetHeight = targetDisplay.getHeight();

            float mappedX, mappedY;
            switch (rotation) {
              case Surface.ROTATION_270:
                mappedX = (1 - relativeY) * targetWidth;
                mappedY = relativeX * targetHeight;
                break;
              case Surface.ROTATION_180:
                mappedX = (1 - relativeX) * targetWidth;
                mappedY = (1 - relativeY) * targetHeight;
                break;
              case Surface.ROTATION_90:
                mappedX = relativeY * targetWidth;
                mappedY = (1 - relativeX) * targetHeight;
                break;
              default: // surface rotation 0
                mappedX = relativeX * targetWidth;
                mappedY = relativeY * targetHeight;
                break;
            }
            event.setLocation(mappedX, mappedY);

            MotionEventHidden motionEventHidden = Refine.unsafeCast(event);
            motionEventHidden.setDisplayId(State.lastSingleAppDisplay);
            ServiceUtils.getInputManager().injectInputEvent(event, 0);
            return true;
          }
          finish();
          return true;
        });
    if (ShizukuUtils.hasPermission()) {
      inputManager = ServiceUtils.getInputManager();
      TouchpadActivity.setFocus(inputManager, State.lastSingleAppDisplay);
      TouchpadAccessibilityService.startServiceByShizuku(this);
      _powerOffScreen();
      new Handler()
          .postDelayed(
              () -> {
                TouchpadActivity.setFocus(inputManager, State.lastSingleAppDisplay);
              },
              500);
    } else if (TouchpadAccessibilityService.getInstance() != null) {
      TouchpadActivity.setFocus(null, State.lastSingleAppDisplay);
      new Handler()
          .postDelayed(
              () -> {
                TouchpadActivity.setFocus(null, State.lastSingleAppDisplay);
              },
              500);
    } else if (TouchpadAccessibilityService.isAccessibilityServiceEnabled(this)) {
      Intent serviceIntent = new Intent(this, TouchpadAccessibilityService.class);
      this.startService(serviceIntent);
      new Handler()
          .postDelayed(
              () -> {
                TouchpadActivity.setFocus(null, State.lastSingleAppDisplay);
              },
              500);
    }
  }

  private void _hideSystemBars() {
    Window window = getWindow();
    if (window == null) {
      return;
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      WindowInsetsController controller = window.getInsetsController();
      if (controller != null) {
        controller.hide(WindowInsets.Type.systemBars());
        controller.setSystemBarsBehavior(
            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
      }
    } else {
      window
          .getDecorView()
          .setSystemUiVisibility(
              View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                  | View.SYSTEM_UI_FLAG_FULLSCREEN
                  | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                  | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                  | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                  | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }
  }

  @Override
  public void onWindowFocusChanged(boolean hasFocus) {
    super.onWindowFocusChanged(hasFocus);
    if (hasFocus) {
      _hideSystemBars();
    }
  }

  private void _powerOffScreen() {
    if (!useRealScreenOff || isFinishing() || isDestroyed()) {
      return;
    }
    if (State.userService == null) {
      if (screenOffAttempts++ < 20) {
        mainHandler.postDelayed(this::_powerOffScreen, 200);
      } else {
        State.log("powerOffScreen failed: user service not connected");
      }
      return;
    }
    try {
      State.userService.startListenVolumeKey();
      State.userService.setScreenPower(SurfaceControl.POWER_MODE_OFF);
      State.log("real screen off requested");
    } catch (RemoteException e) {
      State.log("powerOffScreen failed: " + e.getMessage());
    }
  }

  @Override
  public void onDestroy() {
    super.onDestroy();
    mainHandler.removeCallbacksAndMessages(null);
    State.isInPureBlackActivity = null;
    if (useRealScreenOff && State.userService != null) {
      try {
        State.userService.stopListenVolumeKey();
        State.userService.setScreenPower(SurfaceControl.POWER_MODE_NORMAL);
      } catch (RemoteException e) {
        State.log("powerUpScreen failed: " + e.getMessage());
      }
    }
  }

  private boolean _isExternalDevice(MotionEvent event) {
    if (!hasShizukuPermission) {
      return false;
    }
    int deviceId = event.getDeviceId();
    if (externalDeviceIds.contains(deviceId)) {
      return true;
    }
    InputDevice device = InputDevice.getDevice(deviceId);
    if (device != null) {
      if (PlatformCompat.isExternalInputDevice(device)) {
        externalDeviceIds.add(deviceId);
        return true;
      }
    }
    return false;
  }

  @Override
  public boolean onKeyDown(int keyCode, KeyEvent event) {
    if (useRealScreenOff) {
      if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
        super.onKeyDown(keyCode, event);
        finish();
        return true;
      }
    }
    return super.onKeyDown(keyCode, event);
  }
}
