package com.autolua.engine.conceal;

import android.hardware.input.InputManager;
import android.view.InputDevice;
import android.view.InputEvent;

import java.lang.reflect.Method;

public final class InputManagerWrap {
    private static Object inputManager;
    private static Method injectInputEvent;
    private static Method getInputDeviceIds;
    private static Method getInputDevice;
    private InputManagerWrap(){}

    static{
        // Android 14+ (API 34+) keeps InputManager.getInstance() stubbed (throws NPE when invoked);
        // prefer InputManagerGlobal on API 34+ and fall back between the two on any failure.
        String[] candidates = (android.os.Build.VERSION.SDK_INT >= 34)
                ? new String[]{"android.hardware.input.InputManagerGlobal", "android.hardware.input.InputManager"}
                : new String[]{"android.hardware.input.InputManager", "android.hardware.input.InputManagerGlobal"};
        for (String className : candidates) {
            try {
                Class<?> managerClass = Class.forName(className);
                Method getInstance = managerClass.getDeclaredMethod("getInstance");
                getInstance.setAccessible(true);
                Object instance = getInstance.invoke(null);
                if (instance == null) {
                    continue;
                }
                Method inject = managerClass.getDeclaredMethod(
                        "injectInputEvent", InputEvent.class, int.class);
                inject.setAccessible(true);
                inputManager = instance;
                injectInputEvent = inject;
                try {
                    getInputDeviceIds = managerClass.getDeclaredMethod("getInputDeviceIds");
                    getInputDeviceIds.setAccessible(true);
                    getInputDevice = managerClass.getDeclaredMethod("getInputDevice", int.class);
                    getInputDevice.setAccessible(true);
                } catch (NoSuchMethodException ignored) {
                    // Fallback to public InputDevice API below
                }
                System.out.println("InputManagerWrap: initialized via " + className);
                break;
            } catch (Throwable ignored) {
                // Try next candidate
            }
        }
        if (inputManager == null) {
            System.out.println("InputManagerWrap: failed to obtain InputManager/InputManagerGlobal instance");
        }
    }

    public static boolean injectInputEvent(InputEvent inputEvent, int flags)
    {
        if (inputManager == null || injectInputEvent == null) {
            return false;
        }
        boolean result = false;
        try{
            result = (boolean)injectInputEvent.invoke(inputManager,inputEvent,flags);
        }catch(Exception e)
        {
            e.printStackTrace(System.out);
        }
        return result;
    }

    public static InputManager getInputManager()
    {
        return (inputManager instanceof InputManager) ? (InputManager) inputManager : null;
    }

    private static int[] queryInputDeviceIds() {
        if (inputManager != null && getInputDeviceIds != null) {
            try {
                int[] ids = (int[]) getInputDeviceIds.invoke(inputManager);
                if (ids != null) return ids;
            } catch (Exception e) {
                e.printStackTrace(System.out);
            }
        }
        int[] ids = InputDevice.getDeviceIds();
        return ids != null ? ids : new int[0];
    }

    public static InputDevice getTouchDevice()
    {
        for(int id : queryInputDeviceIds())
        {
            if(id >= 0){
                InputDevice inputDevice = getInputDevice(id);
                if(inputDevice != null && (inputDevice.getSources() & InputDevice.SOURCE_TOUCHSCREEN)
                        == InputDevice.SOURCE_TOUCHSCREEN )
                    return inputDevice;
            }
        }
        return null;
    }

    public static InputDevice getKeyboardDevice()
    {
        for(int id : queryInputDeviceIds())
        {
            if(id >= 0){
                InputDevice inputDevice = getInputDevice(id);
                if(inputDevice != null && (inputDevice.getSources() & InputDevice.SOURCE_KEYBOARD)
                        == InputDevice.SOURCE_KEYBOARD)
                    return inputDevice;
            }
        }
        return null;
    }


    public static void printDeviceName()
    {
        for(int id : queryInputDeviceIds())
        {
            InputDevice inputDevice = getInputDevice(id);
            if (inputDevice != null) {
                System.out.println(inputDevice.getDescriptor());
            }
        }
    }

    public static InputDevice getInputDevice(int id){
        if (inputManager != null && getInputDevice != null) {
            try {
                return (InputDevice) getInputDevice.invoke(inputManager, id);
            } catch (Exception e) {
                e.printStackTrace(System.out);
            }
        }
        return InputDevice.getDevice(id);
    }
}
