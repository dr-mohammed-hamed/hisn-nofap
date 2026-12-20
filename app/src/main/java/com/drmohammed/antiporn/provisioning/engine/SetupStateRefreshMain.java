package com.drmohammed.antiporn.provisioning.engine;

import android.os.Build;
import android.os.IBinder;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Pure zero-dependency entrypoint executed via {@code app_process} from the app APK
 * to refresh DevicePolicyManager's cached {@code user_setup_complete} flag across API 30-37.
 */
public final class SetupStateRefreshMain {

    private static final String OK_MARKER = "HISN_SETUP_REFRESH_OK";
    private static final String FAIL_PREFIX = "HISN_SETUP_REFRESH_FAIL:";
    private static final int API_LEVEL_S = 31;

    private SetupStateRefreshMain() {
    }

    public static void main(String[] args) {
        try {
            int userId = parseUserId(args);
            Object dpm = resolveDevicePolicyManager();
            invokeForceUpdate(dpm, userId, Build.VERSION.SDK_INT);
            System.out.println(OK_MARKER);
            System.out.flush();
            System.exit(0);
        } catch (Throwable t) {
            Throwable cause = unwrapInvocationTarget(t);
            String typeName = cause.getClass().getSimpleName();
            if (typeName == null || typeName.length() == 0) {
                typeName = cause.getClass().getName();
            }
            String message = sanitizeMessage(cause.getMessage());
            System.out.println(FAIL_PREFIX + typeName + ":" + message);
            System.out.flush();
            System.exit(1);
        }
    }

    private static int parseUserId(String[] args) {
        int userId = 0;
        if (args != null && args.length > 0 && args[0] != null) {
            String trimmed = args[0].trim();
            if (trimmed.length() > 0) {
                userId = Integer.parseInt(trimmed);
            }
        }
        if (userId < 0) {
            throw new IllegalArgumentException("Invalid userId: " + userId);
        }
        return userId;
    }

    private static Object resolveDevicePolicyManager() throws Exception {
        Class<?> serviceManagerClass = Class.forName("android.os.ServiceManager");
        Method getServiceMethod = serviceManagerClass.getMethod("getService", String.class);
        Object rawBinder = getServiceMethod.invoke(null, "device_policy");
        if (!(rawBinder instanceof IBinder)) {
            throw new IllegalStateException("device_policy service unavailable");
        }
        Class<?> stubClass = Class.forName("android.app.admin.IDevicePolicyManager$Stub");
        Method asInterfaceMethod = stubClass.getMethod("asInterface", IBinder.class);
        Object dpm = asInterfaceMethod.invoke(null, rawBinder);
        if (dpm == null) {
            throw new IllegalStateException("IDevicePolicyManager stub returned null");
        }
        return dpm;
    }

    private static void invokeForceUpdate(Object dpm, int userId, int sdkInt) throws Exception {
        if (sdkInt >= API_LEVEL_S) {
            try {
                invokeWithUserId(dpm, userId);
            } catch (NoSuchMethodException ignored) {
                invokeNoArg(dpm);
            }
        } else {
            try {
                invokeNoArg(dpm);
            } catch (NoSuchMethodException ignored) {
                invokeWithUserId(dpm, userId);
            }
        }
    }

    private static void invokeWithUserId(Object dpm, int userId) throws Exception {
        Method method = dpm.getClass().getMethod("forceUpdateUserSetupComplete", int.class);
        method.invoke(dpm, Integer.valueOf(userId));
    }

    private static void invokeNoArg(Object dpm) throws Exception {
        Method method = dpm.getClass().getMethod("forceUpdateUserSetupComplete");
        method.invoke(dpm);
    }

    private static Throwable unwrapInvocationTarget(Throwable t) {
        Throwable current = t;
        while (current instanceof InvocationTargetException) {
            Throwable target = ((InvocationTargetException) current).getTargetException();
            if (target == null) {
                break;
            }
            current = target;
        }
        return current;
    }

    private static String sanitizeMessage(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace('\n', ' ').replace('\r', ' ').trim();
    }
}
