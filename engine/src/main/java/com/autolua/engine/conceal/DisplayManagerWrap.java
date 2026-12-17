package com.autolua.engine.conceal;

import android.annotation.SuppressLint;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.view.Display;
import android.view.Surface;

import java.lang.reflect.Method;

/**
 * Compatibility wrapper for creating a mirroring VirtualDisplay on Android 14+/15+
 * where SurfaceControl.createDisplay is removed or restricted (mirrors scrcpy's approach).
 */
public final class DisplayManagerWrap {
    private static final int VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR;
    private static final int VIRTUAL_DISPLAY_FLAG_PUBLIC = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
    private static final int VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;

    private DisplayManagerWrap() {
    }

    /**
     * Attempts to create a mirroring VirtualDisplay via hidden DisplayManager / DisplayManagerGlobal APIs
     * available to root (UID 0) and adb shell (UID 2000) app_process contexts.
     * Returns a VirtualDisplay instance (or null if unsupported on this OS version).
     */
    @SuppressLint({"PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi"})
    public static VirtualDisplay createVirtualDisplay(
            String name,
            int width,
            int height,
            int displayIdToMirror,
            Surface surface
    ) {
        try {
            // Android 14+ / 15: DisplayManager.createVirtualDisplay(String, int, int, int, Surface)
            Method m = DisplayManager.class.getDeclaredMethod(
                    "createVirtualDisplay",
                    String.class,
                    int.class,
                    int.class,
                    int.class,
                    Surface.class
            );
            m.setAccessible(true);
            Object res = m.invoke(null, name, width, height, displayIdToMirror, surface);
            if (res instanceof VirtualDisplay) {
                return (VirtualDisplay) res;
            }
        } catch (Throwable ignored) {
            // Try DisplayManager instance via ActivityThread below
        }

        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object at = atClass.getMethod("currentActivityThread").invoke(null);
            if (at == null) {
                at = atClass.getMethod("systemMain").invoke(null);
            }
            Object sysCtx = at != null ? atClass.getMethod("getSystemContext").invoke(at) : null;
            if (sysCtx instanceof android.content.Context) {
                DisplayManager dm = (DisplayManager) ((android.content.Context) sysCtx)
                        .getSystemService(android.content.Context.DISPLAY_SERVICE);
                if (dm != null) {
                    int flags = VIRTUAL_DISPLAY_FLAG_PUBLIC | VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR;
                    return dm.createVirtualDisplay(name, width, height, 1, surface, flags);
                }
            }
        } catch (Throwable ignored) {
            // Fall through
        }

        if (Build.VERSION.SDK_INT >= 34) {
            try {
                Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
                Object dmg = dmgClass.getMethod("getInstance").invoke(null);
                Class<?> cfgBuilderClass = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
                Object builder = cfgBuilderClass
                        .getConstructor(String.class, int.class, int.class, int.class)
                        .newInstance(name, width, height, 1);
                try {
                    cfgBuilderClass.getMethod("setFlags", int.class)
                            .invoke(builder, VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR);
                } catch (Throwable ignored) {
                }
                if (displayIdToMirror >= 0 && displayIdToMirror != Display.INVALID_DISPLAY) {
                    try {
                        cfgBuilderClass.getMethod("setDisplayIdToMirror", int.class)
                                .invoke(builder, displayIdToMirror);
                    } catch (Throwable ignored) {
                    }
                }
                cfgBuilderClass.getMethod("setSurface", Surface.class).invoke(builder, surface);
                Object config = cfgBuilderClass.getMethod("build").invoke(builder);
                Class<?> cfgClass = Class.forName("android.hardware.display.VirtualDisplayConfig");
                for (Method m : dmgClass.getDeclaredMethods()) {
                    if ("createVirtualDisplay".equals(m.getName())) {
                        Class<?>[] pts = m.getParameterTypes();
                        if (pts.length >= 4 && pts[2].equals(cfgClass)) {
                            m.setAccessible(true);
                            Object[] args = new Object[pts.length];
                            args[2] = config;
                            Object vd = m.invoke(dmg, args);
                            if (vd instanceof VirtualDisplay) {
                                return (VirtualDisplay) vd;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Fall through
            }
        }
        return null;
    }

    public static void releaseVirtualDisplay(VirtualDisplay vd) {
        if (vd != null) {
            try {
                vd.release();
            } catch (Throwable ignored) {
            }
        }
    }
}
