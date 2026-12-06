package com.lighty.pill.dt2l;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Rect;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.WindowManager;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "PillDT2L";
    private static final String SYSTEMUI_PACKAGE = "com.android.systemui";
    private static final String EDGE_HANDLER_CLASS =
            "com.android.systemui.navigationbar.gestural.EdgeBackGestureHandler";

    private static final int STATE_IDLE = 0;
    private static final int STATE_WAIT_SECOND_DOWN = 1;
    private static final int STATE_FIRST_DOWN = 2;
    private static final int STATE_SECOND_DOWN = 3;

    // PowerManager.GO_TO_SLEEP_REASON_POWER_BUTTON = 4
    private static final int GO_TO_SLEEP_REASON_POWER_BUTTON = 4;
    // 单次点击最大按压时长：避开圈定即搜长按阈值
    private static final long MAX_TAP_DURATION_MS = 280L;
    // 如需横屏看视频/打游戏防误触，可改为 true
    private static final boolean DISABLE_IN_LANDSCAPE = false;

    private static final AtomicBoolean HOOKED = new AtomicBoolean(false);

    // 状态机（严格单入口回调，无多线程竞争，全程零 GC）
    private int mState = STATE_IDLE;
    private long mDownTime = 0L;
    private long mFirstUpTime = 0L;
    private float mDownX = 0f;
    private float mDownY = 0f;

    private volatile Context mAppContext;
    private boolean mConfigInitialized = false;
    private float mTouchSlopSq = 1200f;
    private float mDoubleTapSlopSq = 10000f;
    private long mDoubleTapTimeout = 300L;
    private float mBottomZoneHeightPx = 90f;

    private int mCachedOrientation = Configuration.ORIENTATION_UNDEFINED;
    private int mCachedScreenWidthDp = 0;
    private int mCachedScreenHeightDp = 0;
    private float mPillLeft = 0f;
    private float mPillRight = 0f;
    private float mPillTop = 0f;
    private float mPillBottom = 0f;

    private PowerManager mPowerManager;
    private Vibrator mVibrator;
    private Method mGoToSleep3Method;
    private Method mGoToSleep1Method;
    private boolean mGoToSleepLookupDone = false;

    @Override
    public void handleLoadPackage(final LoadPackageParam lpparam) {
        if (!SYSTEMUI_PACKAGE.equals(lpparam.packageName)) {
            return;
        }
        if (!HOOKED.compareAndSet(false, true)) {
            return;
        }

        try {
            Class<?> edgeHandlerClass = XposedHelpers.findClassIfExists(
                    EDGE_HANDLER_CLASS, lpparam.classLoader);
            if (edgeHandlerClass == null) {
                XposedBridge.log(TAG + ": EdgeBackGestureHandler not found");
                return;
            }

            XC_MethodHook edgeHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (mAppContext == null && param.thisObject != null) {
                        extractContextFromHandler(param.thisObject);
                    }
                    if (param.args != null && param.args.length > 0 && param.args[0] instanceof MotionEvent) {
                        observeMotionEvent((MotionEvent) param.args[0]);
                    }
                }
            };

            // 单入口精准拦截：优先 onMotionEvent，找不到再降级到 onInputEvent，彻底杜绝重复触发
            Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(
                    edgeHandlerClass, "onMotionEvent", edgeHook);
            if (hooks.isEmpty()) {
                hooks = XposedBridge.hookAllMethods(edgeHandlerClass, "onInputEvent", edgeHook);
            }
            if (hooks.isEmpty()) {
                XposedBridge.log(TAG + ": no motion hook target found");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook failed: " + t);
        }
    }

    private void extractContextFromHandler(Object handler) {
        try {
            Object ctxObj = XposedHelpers.getObjectField(handler, "mContext");
            if (ctxObj instanceof Context) {
                Context ctx = ((Context) ctxObj).getApplicationContext();
                mAppContext = (ctx != null) ? ctx : (Context) ctxObj;
                initConfigIfNeeded(mAppContext);
            }
        } catch (Throwable ignored) {
        }
    }

    private Context getContext() {
        Context ctx = mAppContext;
        if (ctx == null) {
            try {
                ctx = AndroidAppHelper.currentApplication();
            } catch (Throwable ignored) {
            }
            if (ctx != null) {
                mAppContext = (ctx.getApplicationContext() != null) ? ctx.getApplicationContext() : ctx;
                initConfigIfNeeded(mAppContext);
            }
        }
        return mAppContext;
    }

    private void initConfigIfNeeded(Context context) {
        if (mConfigInitialized || context == null) {
            return;
        }
        ViewConfiguration vc = ViewConfiguration.get(context);
        float touchSlop = vc.getScaledTouchSlop() * 1.5f;
        float doubleTapSlop = vc.getScaledDoubleTapSlop() * 1.2f;
        mTouchSlopSq = touchSlop * touchSlop;
        mDoubleTapSlopSq = doubleTapSlop * doubleTapSlop;
        mDoubleTapTimeout = ViewConfiguration.getDoubleTapTimeout();

        Resources res = context.getResources();
        if (res != null) {
            DisplayMetrics dm = res.getDisplayMetrics();
            float minH = dpToPx(26f, dm);
            float maxH = dpToPx(34f, dm);
            float defaultH = dpToPx(30f, dm);

            int resId = res.getIdentifier("navigation_bar_gesture_height", "dimen", "android");
            if (resId != 0) {
                float gestureH = res.getDimension(resId) + dpToPx(4f, dm);
                mBottomZoneHeightPx = Math.max(minH, Math.min(maxH, gestureH));
            } else {
                mBottomZoneHeightPx = defaultH;
            }
        }
        mConfigInitialized = true;
    }

    private void observeMotionEvent(MotionEvent ev) {
        int action = ev.getActionMasked();

        // 120Hz 滑动零开销短路
        if (action != MotionEvent.ACTION_DOWN && mState <= STATE_WAIT_SECOND_DOWN) {
            return;
        }

        long eventTime = ev.getEventTime();
        float rawX = ev.getRawX();
        float rawY = ev.getRawY();

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                if (!isTouchOnPill(getContext(), rawX, rawY)) {
                    resetState();
                    return;
                }

                if (mState == STATE_WAIT_SECOND_DOWN) {
                    long interval = eventTime - mFirstUpTime;
                    if (interval >= 15L
                            && interval <= mDoubleTapTimeout
                            && distanceSq(rawX, rawY, mDownX, mDownY) <= mDoubleTapSlopSq) {
                        mState = STATE_SECOND_DOWN;
                        mDownTime = eventTime;
                        mDownX = rawX;
                        mDownY = rawY;
                        return;
                    }
                }

                mState = STATE_FIRST_DOWN;
                mDownTime = eventTime;
                mDownX = rawX;
                mDownY = rawY;
                break;
            }

            case MotionEvent.ACTION_MOVE: {
                if ((eventTime - mDownTime) > MAX_TAP_DURATION_MS
                        || distanceSq(rawX, rawY, mDownX, mDownY) > mTouchSlopSq) {
                    resetState();
                }
                break;
            }

            case MotionEvent.ACTION_UP: {
                boolean validTap = (eventTime - mDownTime) <= MAX_TAP_DURATION_MS
                        && distanceSq(rawX, rawY, mDownX, mDownY) <= mTouchSlopSq;
                if (!validTap) {
                    resetState();
                } else if (mState == STATE_FIRST_DOWN) {
                    mState = STATE_WAIT_SECOND_DOWN;
                    mFirstUpTime = eventTime;
                } else if (mState == STATE_SECOND_DOWN) {
                    resetState();
                    triggerScreenLock(getContext());
                }
                break;
            }

            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_OUTSIDE:
            case MotionEvent.ACTION_POINTER_DOWN: {
                resetState();
                break;
            }

            default:
                break;
        }
    }

    private boolean isTouchOnPill(Context ctx, float rawX, float rawY) {
        if (ctx == null) {
            return false;
        }
        Resources res = ctx.getResources();
        if (res == null) {
            return false;
        }

        Configuration config = res.getConfiguration();
        if (DISABLE_IN_LANDSCAPE && config.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            return false;
        }

        if (mPillBottom <= 0f
                || config.orientation != mCachedOrientation
                || config.screenWidthDp != mCachedScreenWidthDp
                || config.screenHeightDp != mCachedScreenHeightDp) {
            updatePillBounds(ctx, res, config);
        }

        // Y 轴优先短路
        return rawY >= mPillTop && rawY <= mPillBottom
                && rawX >= mPillLeft && rawX <= mPillRight;
    }

    private void updatePillBounds(Context ctx, Resources res, Configuration config) {
        initConfigIfNeeded(ctx);

        float screenW = 0f;
        float screenH = 0f;
        try {
            WindowManager wm = ctx.getSystemService(WindowManager.class);
            if (wm != null) {
                Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                screenW = bounds.width();
                screenH = bounds.height();
            }
        } catch (Throwable ignored) {
        }

        if (screenW <= 0f || screenH <= 0f) {
            DisplayMetrics dm = res.getDisplayMetrics();
            screenW = dm.widthPixels;
            screenH = dm.heightPixels;
        }

        boolean isPortrait = config.orientation == Configuration.ORIENTATION_PORTRAIT || screenH >= screenW;
        float leftRatio = isPortrait ? 0.38f : 0.40f;
        float rightRatio = isPortrait ? 0.62f : 0.60f;

        mPillLeft = screenW * leftRatio;
        mPillRight = screenW * rightRatio;
        mPillTop = screenH - mBottomZoneHeightPx;
        mPillBottom = screenH;

        mCachedOrientation = config.orientation;
        mCachedScreenWidthDp = config.screenWidthDp;
        mCachedScreenHeightDp = config.screenHeightDp;
    }

    @SuppressWarnings("deprecation")
    private void triggerScreenLock(Context ctx) {
        if (ctx == null) {
            return;
        }

        try {
            if (mPowerManager == null) {
                mPowerManager = ctx.getSystemService(PowerManager.class);
            }
            if (mPowerManager == null || !mPowerManager.isInteractive()) {
                return;
            }

            // 轻震反馈（遵循系统触感设置）
            try {
                if (mVibrator == null) {
                    mVibrator = ctx.getSystemService(Vibrator.class);
                }
                if (mVibrator != null && mVibrator.hasVibrator()) {
                    VibrationEffect effect = VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mVibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH));
                    } else {
                        mVibrator.vibrate(effect);
                    }
                }
            } catch (Throwable ignored) {
            }

            if (!mGoToSleepLookupDone) {
                mGoToSleep3Method = XposedHelpers.findMethodExactIfExists(
                        PowerManager.class, "goToSleep", long.class, int.class, int.class);
                if (mGoToSleep3Method == null) {
                    mGoToSleep1Method = XposedHelpers.findMethodExactIfExists(
                            PowerManager.class, "goToSleep", long.class);
                }
                mGoToSleepLookupDone = true;
            }

            long now = SystemClock.uptimeMillis();
            if (mGoToSleep3Method != null) {
                mGoToSleep3Method.invoke(mPowerManager, now, GO_TO_SLEEP_REASON_POWER_BUTTON, 0);
            } else if (mGoToSleep1Method != null) {
                mGoToSleep1Method.invoke(mPowerManager, now);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": triggerScreenLock failed: " + t);
        }
    }

    private void resetState() {
        mState = STATE_IDLE;
        mDownTime = 0L;
        mFirstUpTime = 0L;
    }

    private static float dpToPx(float dp, DisplayMetrics dm) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, dm);
    }

    private static float distanceSq(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2;
        float dy = y1 - y2;
        return dx * dx + dy * dy;
    }
}