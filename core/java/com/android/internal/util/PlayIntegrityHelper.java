/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.internal.util;

import android.app.ActivityThread;
import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Field;

/**
 * What the Play Integrity processes see on the BlackBerry KEY2. No other process is touched.
 *
 * DroidGuard always sees the stock firmware (bbf100dsglobal, ACQ160, Android 8.1). How the key
 * attestation is handled depends on the global setting {@link #MODE_SETTING}:
 *
 * adb shell settings put global play_integrity_mode 1
 */
public final class PlayIntegrityHelper {

    private static final String TAG = "PIF_Athena";

    private static final String PROCESS_DROIDGUARD = "com.google.android.gms.unstable";
    private static final String PACKAGE_PLAY_STORE = "com.android.vending";

    private static final String MODE_SETTING = "play_integrity_mode";

    /**
     * Let DroidGuard use the key attestation of the device. Since Android 13 no verdict, not even
     * the basic one, is given without it.
     */
    private static final int MODE_ATTESTATION = 0;

    /**
     * Make the key attestation fail and the Play Store report Android 12L, the last version with
     * verdicts that don't need it. For devices whose attestation keys are gone.
     */
    private static final int MODE_LEGACY = 1;

    private static boolean sAttestationBlocked = false;

    private PlayIntegrityHelper() {
    }

    /** Called for every process before any code of its application runs. */
    public static void onNewApplication(Context context) {
        final boolean isDroidGuard =
                PROCESS_DROIDGUARD.equals(ActivityThread.currentProcessName());
        if (!isDroidGuard && !PACKAGE_PLAY_STORE.equals(context.getPackageName())) {
            return;
        }

        final boolean isLegacy = getMode(context) == MODE_LEGACY;
        if (isDroidGuard) {
            spoofStockFirmware();
            sAttestationBlocked = isLegacy;
        } else if (isLegacy) {
            setField(Build.VERSION.class, "SDK_INT", Build.VERSION_CODES.S_V2);
        }
    }

    /** Whether this process must not get certificate chains from the keystore. */
    public static boolean isAttestationBlocked() {
        return sAttestationBlocked;
    }

    private static int getMode(Context context) {
        try {
            return Settings.Global.getInt(context.getContentResolver(), MODE_SETTING,
                    MODE_ATTESTATION);
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to read " + MODE_SETTING, e);
            return MODE_ATTESTATION;
        }
    }

    private static void spoofStockFirmware() {
        setField(Build.class, "BRAND", "blackberry");
        setField(Build.class, "MANUFACTURER", "BlackBerry");
        setField(Build.class, "MODEL", "BBF100-6");
        setField(Build.class, "PRODUCT", "bbf100dsglobal");
        setField(Build.class, "DEVICE", "bbf100");
        setField(Build.class, "ID", "OPM1.171019.026");
        setField(Build.class, "DISPLAY", "OPM1.171019.026");
        setField(Build.class, "FINGERPRINT",
                "blackberry/bbf100dsglobal/bbf100:8.1.0/OPM1.171019.026/ACQ160:user/release-keys");
        setField(Build.class, "TYPE", "user");
        setField(Build.class, "TAGS", "release-keys");
        setField(Build.VERSION.class, "RELEASE", "8.1.0");
        setField(Build.VERSION.class, "RELEASE_OR_CODENAME", "8.1.0");
        setField(Build.VERSION.class, "RELEASE_OR_PREVIEW_DISPLAY", "8.1.0");
        setField(Build.VERSION.class, "INCREMENTAL", "ACQ160");
        setField(Build.VERSION.class, "SECURITY_PATCH", "2020-05-01");
        // Consistent with the 8.1 fingerprint, the device first shipped with API 27
        setField(Build.VERSION.class, "DEVICE_INITIAL_SDK_INT", 27);
    }

    private static void setField(Class<?> clazz, String name, Object value) {
        try {
            final Field field = clazz.getDeclaredField(name);
            field.setAccessible(true);
            field.set(null, value);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            Log.e(TAG, "Failed to set " + clazz.getSimpleName() + "." + name, e);
        }
    }
}
