package com.huangbh.wxlog;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;

import java.lang.reflect.Method;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 微信进程内的界面 hook（全部在进程内完成，不走任何跨进程通信）。
 *
 * 微信 8.0.79 是单 Activity 架构：聊天页不是独立 Activity，而是 LauncherUI 里的
 * ChattingUIFragment，它的 arguments 里带 Chat_User（会话 username，群聊为 xxx@chatroom）。
 * 每次触摸按下时，从 SupportFragmentManager 里找到当前的 ChattingUI* Fragment 读取 talker。
 *
 * 触发方式：在聊天页「长按输入框旁边的笑脸按钮」。
 * 按住约 380ms 不移动即触发：先给装饰 View 发 ACTION_CANCEL 吞掉微信自己的点击，
 * 再弹出「是否总结聊天记录」对话框（默认总结今天，也可选择日期）。
 */
public final class ChatHook {
    private ChatHook() {}

    private static final WeakHashMap<Activity, TouchState> TOUCH = new WeakHashMap<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean installed = false;
    private static volatile Context APP;
    private static volatile WeakReference<Activity> CURRENT;

    /** 微信 Application Context（自动总结 / 自动发送时用来拿 SharedPreferences 和 startActivity） */
    static Context appContext() {
        return APP;
    }

    /** 当前处于前台（已 resume 且未结束）的 Activity，没有则返回 null */
    static Activity currentActivity() {
        WeakReference<Activity> ref = CURRENT;
        Activity a = ref == null ? null : ref.get();
        if (a == null || a.isFinishing() || a.isDestroyed()) {
            return null;
        }
        return a;
    }

    private static final class TouchState {
        float downX;
        float downY;
        long downTime;
        float slop;
        boolean armed;
        Runnable pending;
    }

    public static void install(Context context) {
        if (context != null) {
            APP = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        }
        if (installed) {
            return;
        }
        installed = true;
        try {
            XposedBridge.hookAllMethods(Activity.class, "dispatchTouchEvent", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity a = (Activity) param.thisObject;
                        if (a == null || param.args == null || param.args.length < 1) {
                            return;
                        }
                        if (!(param.args[0] instanceof MotionEvent)) {
                            return;
                        }
                        onTouch(a, (MotionEvent) param.args[0]);
                    } catch (Throwable t) {
                        log("dispatchTouchEvent hook failed: " + t);
                    }
                }
            });
            XposedBridge.hookAllMethods(Activity.class, "onDestroy", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        TouchState st = TOUCH.remove(param.thisObject);
                        cancelPending(st);
                        WeakReference<Activity> ref = CURRENT;
                        if (ref != null && ref.get() == param.thisObject) {
                            CURRENT = null;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.hookAllMethods(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.thisObject instanceof Activity) {
                            CURRENT = new WeakReference<>((Activity) param.thisObject);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.hookAllMethods(Activity.class, "onPause", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        WeakReference<Activity> ref = CURRENT;
                        if (ref != null && ref.get() == param.thisObject) {
                            CURRENT = null;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            log("install chat hooks failed: " + t);
        }
        try {
            ClassLoader cl = context != null ? context.getClassLoader() : null;
            SettingsEntry.install(cl);
        } catch (Throwable t) {
            log("install settings entry failed: " + t);
        }
    }

    /**
     * 当前前台 Activity 是否停在聊天页：是则返回会话 username，否则返回 null。
     * 通过 androidx FragmentActivity.getSupportFragmentManager().getFragments() 查找
     * ChattingUIFragment（类名包含 ChattingUI），读取其 arguments 里的 Chat_User。
     */
    static String currentChatTalker(Activity a) {
        try {
            Class<?> fac = Class.forName("androidx.fragment.app.FragmentActivity", false,
                    a.getClassLoader());
            if (!fac.isInstance(a)) {
                return null;
            }
            Object fm = fac.getMethod("getSupportFragmentManager").invoke(a);
            List<?> frags = (List<?>) fm.getClass().getMethod("getFragments").invoke(fm);
            if (frags == null) {
                return null;
            }
            for (int i = frags.size() - 1; i >= 0; i--) {
                Object f = frags.get(i);
                if (f == null) {
                    continue;
                }
                if (!f.getClass().getName().contains("ChattingUI")) {
                    continue;
                }
                Bundle b = null;
                try {
                    Method m = f.getClass().getMethod("getArguments");
                    Object o = m.invoke(f);
                    if (o instanceof Bundle) {
                        b = (Bundle) o;
                    }
                } catch (Throwable ignored) {
                }
                if (b == null) {
                    continue;
                }
                String t = b.getString(Config.EXTRA_CHAT_USER);
                if (t != null && !t.isEmpty()) {
                    return t;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void onTouch(Activity a, MotionEvent ev) {
        int action = ev.getActionMasked();
        if (CURRENT == null || CURRENT.get() != a) {
            CURRENT = new WeakReference<>(a);
        }
        TouchState st = TOUCH.get(a);
        if (action == MotionEvent.ACTION_DOWN) {
            if (st == null) {
                st = new TouchState();
                try {
                    st.slop = ViewConfiguration.get(a).getScaledTouchSlop();
                } catch (Throwable t) {
                    st.slop = 24f;
                }
                TOUCH.put(a, st);
            }
            cancelPending(st);
            if (currentChatTalker(a) == null) {
                // 不在聊天页：不做任何事
                return;
            }
            if (!isSmileyAt(a, ev.getRawX(), ev.getRawY())) {
                return;
            }
            st.downX = ev.getRawX();
            st.downY = ev.getRawY();
            st.downTime = ev.getDownTime();
            st.armed = true;
            final Activity fa = a;
            final TouchState fst = st;
            st.pending = new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!fst.armed) {
                            return;
                        }
                        fst.armed = false;
                        handleLongPress(fa, fst.downX, fst.downY, fst.downTime);
                    } catch (Throwable t) {
                        log("long press handler failed: " + t);
                    }
                }
            };
            MAIN.postDelayed(st.pending, Config.LONG_PRESS_MS);
            return;
        }
        if (st == null || !st.armed) {
            return;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            float dx = ev.getRawX() - st.downX;
            float dy = ev.getRawY() - st.downY;
            if (dx * dx + dy * dy > st.slop * st.slop) {
                cancelPending(st);
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            cancelPending(st);
        }
    }

    private static void cancelPending(TouchState st) {
        if (st == null) {
            return;
        }
        st.armed = false;
        if (st.pending != null) {
            MAIN.removeCallbacks(st.pending);
            st.pending = null;
        }
    }

    private static void handleLongPress(Activity a, float rawX, float rawY, long downTime) {
        String talker = currentChatTalker(a);
        if (talker == null || a.isFinishing()) {
            return;
        }
        View decor = a.getWindow().getDecorView();
        if (decor == null) {
            return;
        }
        if (!isSmileyAt(a, rawX, rawY)) {
            return;
        }
        int[] loc = new int[2];
        decor.getLocationOnScreen(loc);
        log("long press on smiley talker=" + talker);
        // 先吞掉微信自己的点击（ACTION_CANCEL），避免同时又打开表情面板
        suppressOwnClick(decor, downTime, rawX - loc[0], rawY - loc[1]);
        SummaryUi.showStartDialog(a, talker);
    }

    private static boolean isSmileyAt(Activity a, float rawX, float rawY) {
        try {
            View decor = a.getWindow().getDecorView();
            if (decor == null) {
                return false;
            }
            View smiley = findSmileyButton(a, decor);
            if (smiley == null) {
                return false;
            }
            int[] loc = new int[2];
            smiley.getLocationOnScreen(loc);
            return rawX >= loc[0] && rawX < loc[0] + smiley.getWidth()
                    && rawY >= loc[1] && rawY < loc[1] + smiley.getHeight();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 找输入框旁边的笑脸按钮（即点开表情面板的那个按钮）。 */
    private static View findSmileyButton(Activity a, View decor) {
        // 1) 微信中文版该按钮的 contentDescription 就是「表情」（英文版为 emoji / smiley）
        View byDesc = findByDesc(decor, decor.getHeight());
        if (byDesc != null) {
            return byDesc;
        }
        // 2) 兜底：输入框（EditText）右侧同一行最左边的 ImageView
        View edit = findEditText(decor);
        if (edit == null) {
            return null;
        }
        int[] e = new int[2];
        edit.getLocationOnScreen(e);
        float density = a.getResources().getDisplayMetrics().density;
        List<View> rights = new ArrayList<>();
        collectRightIcons(decor, e[0] + edit.getWidth(), e[1] - (int) (30 * density), rights);
        if (rights.isEmpty()) {
            return null;
        }
        Collections.sort(rights, new Comparator<View>() {
            @Override
            public int compare(View l, View r) {
                int[] a1 = new int[2];
                int[] a2 = new int[2];
                l.getLocationOnScreen(a1);
                r.getLocationOnScreen(a2);
                return Integer.compare(a1[0], a2[0]);
            }
        });
        return rights.get(0);
    }

    private static View findByDesc(View v, int screenH) {
        try {
            if (v == null || v.getVisibility() != View.VISIBLE) {
                return null;
            }
            CharSequence cd = v.getContentDescription();
            if (cd != null) {
                String s = cd.toString().trim().toLowerCase();
                if (s.contains("表情") || s.contains("emoji") || s.contains("smiley")) {
                    int[] loc = new int[2];
                    v.getLocationOnScreen(loc);
                    if (loc[1] > screenH * 0.6) {
                        return v;
                    }
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View r = findByDesc(g.getChildAt(i), screenH);
                    if (r != null) {
                        return r;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static View findEditText(View v) {
        try {
            if (v == null || v.getVisibility() != View.VISIBLE) {
                return null;
            }
            if (v instanceof EditText && v.getWidth() > 0 && v.getHeight() > 0) {
                return v;
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View r = findEditText(g.getChildAt(i));
                    if (r != null) {
                        return r;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void collectRightIcons(View v, int minX, int minY, List<View> out) {
        try {
            if (v == null || v.getVisibility() != View.VISIBLE) {
                return;
            }
            if (v instanceof ImageView && v.getWidth() > 0) {
                int[] loc = new int[2];
                v.getLocationOnScreen(loc);
                if (loc[0] >= minX && loc[1] >= minY) {
                    out.add(v);
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    collectRightIcons(g.getChildAt(i), minX, minY, out);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void suppressOwnClick(View decor, long downTime, float x, float y) {
        try {
            MotionEvent cancel = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(),
                    MotionEvent.ACTION_CANCEL, x, y, 0);
            decor.dispatchTouchEvent(cancel);
            cancel.recycle();
        } catch (Throwable t) {
            log("suppress long press failed: " + t);
        }
    }

    static void log(String msg) {
        try {
            XposedBridge.log(Config.TAG + ": " + msg);
        } catch (Throwable ignored) {
        }
    }
}
