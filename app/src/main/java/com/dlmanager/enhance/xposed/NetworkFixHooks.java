package com.dlmanager.enhance.xposed;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * Fix: even when the user selects "no limit" for mobile-data downloads, new tasks still
 * auto-pause (PAUSED_QUEUED_FOR_WIFI / CONTROL_PAUSED_WITHOUT_WIFI).
 *
 * Root cause (from REA static analysis of v126.07.02):
 * - MiuiDownloadManager$Request defaults are already unrestricted
 *   (mAllowedNetworkTypes=-1, mMeteredAllowed=true).
 * - No UI-side caller of setAllowedNetworkTypes / setAllowedOverMetered was found.
 * - Enforcement lives in the DownloadProvider process via the
 *   allowed_network_types / allow_metered columns and a global data-limit config
 *   (DownloadSettingsProviderProxy.setDataLimit / data_limit_config).
 * - When "no limit" is chosen, the provider path still ends up treating metered
 *   networks as restricted for newly enqueued rows.
 *
 * Strategy (static scope, both packages):
 * 1. Request.toContentValues(String): after original, force
 *    allow_metered=true and allowed_network_types=-1 (all networks).
 * 2. Request.setAllowedNetworkTypes / setAllowedOverMetered: neutralize
 *    restrictive calls so any internal path cannot re-apply Wi-Fi-only.
 * 3. Provider-side: if DownloadInfo / similar network-check methods appear
 *    (MIUI column names observed), force "network available" style returns.
 */
final class NetworkFixHooks {
    private static final String TAG = "DLManagerEnhance";
    private static final String REQ = "com.xiaomi.android.app.downloadmanager.MiuiDownloadManager$Request";
    private static final String DM = "com.xiaomi.android.app.downloadmanager.MiuiDownloadManager";
    private static final String SETTINGS_PROXY =
            "com.android.providers.downloads.remote.service.DownloadSettingsProviderProxy";

    /** NETWORK_MOBILE|NETWORK_WIFI|NETWORK_BLUETOOTH in AOSP DownloadManager. */
    private static final int ALL_NETWORKS = -1;

    private NetworkFixHooks() {
    }

    static void install(XposedInterface api, ClassLoader cl, String pkg) {
        hookRequestToContentValues(api, cl);
        hookRestrictiveSetters(api, cl);
        hookEnqueueForceUnrestricted(api, cl);
        if ("com.android.providers.downloads".equals(pkg)) {
            hookProviderNetworkChecks(api, cl);
        }
        Log.i(TAG, "NetworkFixHooks installed for " + pkg);
    }

    private static void hookRequestToContentValues(XposedInterface api, ClassLoader cl) {
        try {
            Class<?> req = Class.forName(REQ, false, cl);
            Method m = req.getDeclaredMethod("toContentValues", String.class);
            api.hook(m).intercept(chain -> {
                Object result = chain.proceed(chain.getArgs().toArray());
                if (result instanceof android.content.ContentValues cv) {
                    cv.put("allow_metered", Boolean.TRUE);
                    cv.put("allowed_network_types", ALL_NETWORKS);
                    // MIUI extra: do not force roaming block either
                    if (!cv.containsKey("allow_roaming")) {
                        cv.put("allow_roaming", Boolean.TRUE);
                    }
                    Log.i(TAG, "toContentValues forced unrestricted network");
                }
                return result;
            });
        } catch (Throwable t) {
            Log.w(TAG, "hook toContentValues failed", t);
        }
    }

    private static void hookRestrictiveSetters(XposedInterface api, ClassLoader cl) {
        try {
            Class<?> req = Class.forName(REQ, false, cl);
            Method setNet = req.getDeclaredMethod("setAllowedNetworkTypes", int.class);
            api.hook(setNet).intercept(chain -> {
                // Ignore restrictive network-type filters; always keep "all".
                Object self = chain.getThisObject();
                Field f = req.getDeclaredField("mAllowedNetworkTypes");
                f.setAccessible(true);
                f.setInt(self, ALL_NETWORKS);
                return self;
            });
        } catch (Throwable t) {
            Log.w(TAG, "hook setAllowedNetworkTypes failed", t);
        }
        try {
            Class<?> req = Class.forName(REQ, false, cl);
            Method setMetered = req.getDeclaredMethod("setAllowedOverMetered", boolean.class);
            api.hook(setMetered).intercept(chain -> {
                Object self = chain.getThisObject();
                Field f = req.getDeclaredField("mMeteredAllowed");
                f.setAccessible(true);
                f.setBoolean(self, true);
                return self;
            });
        } catch (Throwable t) {
            Log.w(TAG, "hook setAllowedOverMetered failed", t);
        }
    }

    private static void hookEnqueueForceUnrestricted(XposedInterface api, ClassLoader cl) {
        try {
            Class<?> dm = Class.forName(DM, false, cl);
            Method enqueue = dm.getDeclaredMethod("enqueue",
                    Class.forName(REQ, false, cl));
            api.hook(enqueue).intercept(chain -> {
                Object request = chain.getArg(0);
                if (request != null) {
                    Class<?> reqCls = request.getClass();
                    Field net = reqCls.getDeclaredField("mAllowedNetworkTypes");
                    net.setAccessible(true);
                    net.setInt(request, ALL_NETWORKS);
                    Field metered = reqCls.getDeclaredField("mMeteredAllowed");
                    metered.setAccessible(true);
                    metered.setBoolean(request, true);
                }
                return chain.proceed(chain.getArgs().toArray());
            });
        } catch (Throwable t) {
            Log.w(TAG, "hook enqueue failed", t);
        }
    }

    /**
     * Provider process: known MIUI/AOSP DownloadInfo network predicates.
     * Class names vary by MIUI build; probe common ones and neutralize
     * "should pause because not Wi-Fi / metered" style boolean methods.
     */
    private static void hookProviderNetworkChecks(XposedInterface api, ClassLoader cl) {
        String[] candidates = {
                "com.android.providers.downloads.DownloadInfo",
                "com.android.providers.downloads.DownloadThread",
                "com.android.providers.downloads.NetworkUtils",
        };
        String[] methodNames = {
                "isReady",
                "checkCanRestart",
                "canUseNetwork",
                "isNetworkAvailable",
                "isRoaming",
                "networkAllowed",
                "isWifi",
                "isMetered",
        };
        for (String cn : candidates) {
            Class<?> c;
            try {
                c = Class.forName(cn, false, cl);
            } catch (Throwable ignored) {
                continue;
            }
            for (Method m : c.getDeclaredMethods()) {
                if (m.getReturnType() != boolean.class || m.getParameterCount() != 0) {
                    continue;
                }
                String mn = m.getName();
                boolean forceTrue = false;
                boolean forceFalse = false;
                if ("isWifi".equals(mn) || "isMetered".equals(mn)) {
                    // Do not touch raw network-type getters; only pause predicates.
                    continue;
                }
                for (String pred : methodNames) {
                    if (mn.equalsIgnoreCase(pred) && !"isWifi".equals(mn) && !"isMetered".equals(mn)) {
                        forceTrue = true;
                        break;
                    }
                }
                // Common pause-style names observed in AOSP/MIUI lineage
                if (mn.contains("pause") || mn.contains("Pause")
                        || mn.contains("WithoutWifi") || mn.contains("WaitingForNetwork")
                        || mn.contains("QueuedForWifi") || mn.contains("Metered")) {
                    forceFalse = true;
                }
                if (!forceTrue && !forceFalse) {
                    continue;
                }
                final boolean asTrue = forceTrue;
                final boolean asFalse = forceFalse;
                try {
                    m.setAccessible(true);
                    api.hook(m).intercept(chain -> {
                        if (asTrue) {
                            return true;
                        }
                        if (asFalse) {
                            return false;
                        }
                        return chain.proceed();
                    });
                    Log.i(TAG, "provider check hooked: " + cn + "#" + mn
                            + " force=" + (asTrue ? "true" : "false"));
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
