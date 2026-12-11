/*
 * Copyright (C) 2020 The Android Open Source Project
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

package com.android.keyguard;

import static com.android.systemui.Flags.pinInputFieldStyledFocusState;
import static com.android.systemui.util.kotlin.JavaAdapterKt.collectFlow;

import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.SystemProperties;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.View.OnKeyListener;
import android.view.View.OnTouchListener;
import android.view.ViewGroup;

import com.android.internal.util.LatencyTracker;
import com.android.internal.widget.LockPatternUtils;
import com.android.keyguard.KeyguardSecurityModel.SecurityMode;
import com.android.keyguard.domain.interactor.KeyguardKeyboardInteractor;
import com.android.systemui.Flags;
import com.android.systemui.bouncer.ui.helper.BouncerHapticPlayer;
import com.android.systemui.classifier.FalsingCollector;
import com.android.systemui.flags.FeatureFlags;
import com.android.systemui.res.R;
import com.android.systemui.user.domain.interactor.SelectedUserInteractor;

import java.util.ArrayList;

public abstract class KeyguardPinBasedInputViewController<T extends KeyguardPinBasedInputView>
        extends KeyguardAbsKeyInputViewController<T> {

    // --- Key2 Keyboard PIN Tweak ---
    // The KEY2 keyboard has no number row: digits share keys with letters. Map those keys to the
    // PIN pad of the lock screen PIN and of the SIM PIN and PUK screens.
    private static final ArrayList<KeyguardPinBasedInputViewController<?>> sAttachedInstances =
            new ArrayList<>();

    /**
     * Settings.Secure, set in the BlackBerry settings: what keys enter while the PIN layout is
     * scrambled (LineageSettings.System.LOCKSCREEN_PIN_SCRAMBLE_LAYOUT).
     */
    private static final String SETTING_PIN_SCRAMBLE_MODE = "keyboard_pin_scramble_mode";
    /** The digit printed on the key. */
    private static final int PIN_SCRAMBLE_MODE_KEY_DIGITS = 0;
    /** The digit shown at the key's position on the pad. */
    private static final int PIN_SCRAMBLE_MODE_SCREEN_LAYOUT = 1;

    private static final int KEY_NONE = -1;
    private static final int KEY_DELETE = -2;
    private static final int KEY_ENTER = -3;

    private static final int LAYOUT_QWERTY = 0;
    private static final int LAYOUT_QWERTZ = 1;
    private static final int LAYOUT_AZERTY = 2;

    private final int mKeyboardLayout = detectKeyboardLayout();
    private final KeyguardUpdateMonitor mUpdateMonitor;

    /**
     * The PIN based security view (lock screen PIN, SIM PIN or SIM PUK) that should get the keys
     * typed in the given window, or null if there is none.
     */
    public static KeyguardPinBasedInputViewController<?> getActiveInstance(View shadeWindow) {
        View root = shadeWindow.getRootView();

        // Once the PIN screen is displayed, send keys to its controller.
        for (int i = sAttachedInstances.size() - 1; i >= 0; i--) {
            KeyguardPinBasedInputViewController<?> controller = sAttachedInstances.get(i);
            if (controller.mView.isAttachedToWindow()
                    && controller.mView.getRootView() == root
                    && controller.mView.isShown()) {
                return controller;
            }
        }

        // Before swipe-up the bouncer is hidden: use the security view it is going to show,
        // the displayed child of the security view flipper, the only one that is VISIBLE. When
        // the SIM is locked, that's the SIM PIN or PUK view and not a cached lock screen PIN one.
        for (int i = sAttachedInstances.size() - 1; i >= 0; i--) {
            KeyguardPinBasedInputViewController<?> controller = sAttachedInstances.get(i);
            if (controller.mView.isAttachedToWindow()
                    && controller.mView.getRootView() == root
                    && controller.mView.getVisibility() == View.VISIBLE) {
                return controller;
            }
        }

        // Otherwise continue using any attached hidden PIN view.
        for (int i = sAttachedInstances.size() - 1; i >= 0; i--) {
            KeyguardPinBasedInputViewController<?> controller = sAttachedInstances.get(i);
            if (controller.mView.isAttachedToWindow()
                    && controller.mView.getRootView() == root) {
                return controller;
            }
        }

        return null;
    }

    /** Handles mapped physical keyboard keys while the keyguard is visible. */
    public boolean handleHardwareKeyEvent(KeyEvent event) {
        if (!mUpdateMonitor.isKeyguardVisible()
                || Settings.Secure.getInt(
                        getContext().getContentResolver(), "keyboard_pin_input", 1) != 1) {
            return false;
        }

        int key = mapKey2Pin(event.getKeyCode());
        if (key == KEY_NONE) {
            return false;
        }

        View keyView = getKeyView(key);
        if (keyView == null) {
            return false;
        }

        // Consume both halves of a mapped key press, but click only once.
        if (event.getAction() == KeyEvent.ACTION_UP) {
            return true;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return false;
        }
        if (event.getRepeatCount() == 0) {
            keyView.performClick();
        }
        return true;
    }

    /** The button to click for a digit, KEY_DELETE or KEY_ENTER. */
    private View getKeyView(int key) {
        if (key == KEY_DELETE) {
            return mView.findViewById(R.id.delete_button);
        }
        if (key == KEY_ENTER) {
            return mView.findViewById(R.id.key_enter);
        }
        NumPadKey[] buttons = mView.getButtons();
        if (followScreenLayout()) {
            // The button at the key's position on the pad, whatever digit it shows
            return buttons[key];
        }
        // The button that shows the digit printed on the key, wherever the scrambled layout
        // put it. Without scrambling, that's the same button.
        return buttons[mView.getNumberIndex(key)];
    }

    /**
     * Whether keys should enter the digit at their position in the (scrambled) on-screen layout
     * instead of the digit printed on them. That's only possible once the pad is on screen, the
     * layout isn't known before: until then keys enter their printed digit.
     */
    private boolean followScreenLayout() {
        return mView.isShown() && Settings.Secure.getInt(getContext().getContentResolver(),
                SETTING_PIN_SCRAMBLE_MODE, PIN_SCRAMBLE_MODE_KEY_DIGITS)
                == PIN_SCRAMBLE_MODE_SCREEN_LAYOUT;
    }

    private static int detectKeyboardLayout() {
        String kl = SystemProperties.get("ro.hwf.keypadlanguage", "qwerty").toLowerCase();
        if (kl.contains("qwertz")) return LAYOUT_QWERTZ;
        if (kl.contains("azerty")) return LAYOUT_AZERTY;
        return LAYOUT_QWERTY; // safe default for qwerty and any unrecognized value
    }

    /** Maps a physical keyboard key code to a digit, KEY_DELETE, KEY_ENTER or KEY_NONE. */
    private int mapKey2Pin(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_E: return 2;
            case KeyEvent.KEYCODE_R: return 3;
            case KeyEvent.KEYCODE_S: return 4;
            case KeyEvent.KEYCODE_D: return 5;
            case KeyEvent.KEYCODE_F: return 6;
            case KeyEvent.KEYCODE_X: return 8;
            case KeyEvent.KEYCODE_C: return 9;
            case KeyEvent.KEYCODE_0: return 0;
            case KeyEvent.KEYCODE_DEL: return KEY_DELETE;
            case KeyEvent.KEYCODE_ENTER: return KEY_ENTER;
        }
        // W/Y/Z positions vary by keyboard layout — everything else above is constant
        switch (mKeyboardLayout) {
            case LAYOUT_QWERTZ:
                if (keyCode == KeyEvent.KEYCODE_Q) return 0;
                if (keyCode == KeyEvent.KEYCODE_W) return 1;
                if (keyCode == KeyEvent.KEYCODE_Y) return 7;
                break;
            case LAYOUT_AZERTY:
                if (keyCode == KeyEvent.KEYCODE_A) return 0;
                if (keyCode == KeyEvent.KEYCODE_W) return 7;
                if (keyCode == KeyEvent.KEYCODE_Z) return 1;
                break;
            default: // LAYOUT_QWERTY
                if (keyCode == KeyEvent.KEYCODE_Q) return 0;
                if (keyCode == KeyEvent.KEYCODE_W) return 1;
                if (keyCode == KeyEvent.KEYCODE_Z) return 7;
                break;
        }
        return KEY_NONE;
    }
    // --- End Key2 Keyboard PIN Tweak ---

    private final LiftToActivateListener mLiftToActivateListener;
    private final FalsingCollector mFalsingCollector;
    private final KeyguardKeyboardInteractor mKeyguardKeyboardInteractor;
    protected PasswordTextView mPasswordEntry;

    private final OnKeyListener mOnKeyListener = (v, keyCode, event) -> {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            return mView.onKeyDown(keyCode, event);
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            return mView.onKeyUp(keyCode, event);
        }
        return false;
    };

    private final OnTouchListener mActionButtonTouchListener = (v, event) -> {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            mView.doHapticKeyClick();
        }
        return false;
    };

    protected KeyguardPinBasedInputViewController(T view,
            KeyguardUpdateMonitor keyguardUpdateMonitor,
            SecurityMode securityMode,
            LockPatternUtils lockPatternUtils,
            KeyguardSecurityCallback keyguardSecurityCallback,
            KeyguardMessageAreaController.Factory messageAreaControllerFactory,
            LatencyTracker latencyTracker,
            LiftToActivateListener liftToActivateListener,
            EmergencyButtonController emergencyButtonController,
            FalsingCollector falsingCollector,
            FeatureFlags featureFlags,
            SelectedUserInteractor selectedUserInteractor,
            KeyguardKeyboardInteractor keyguardKeyboardInteractor,
            BouncerHapticPlayer bouncerHapticPlayer,
            UserActivityNotifier userActivityNotifier) {
        super(view, keyguardUpdateMonitor, securityMode, lockPatternUtils, keyguardSecurityCallback,
                messageAreaControllerFactory, latencyTracker, falsingCollector,
                emergencyButtonController, featureFlags, selectedUserInteractor,
                bouncerHapticPlayer, userActivityNotifier);
        mUpdateMonitor = keyguardUpdateMonitor;
        mLiftToActivateListener = liftToActivateListener;
        mFalsingCollector = falsingCollector;
        mKeyguardKeyboardInteractor = keyguardKeyboardInteractor;
        mPasswordEntry = mView.findViewById(mView.getPasswordTextViewId());
    }

    @Override
    protected void onViewAttached() {
        super.onViewAttached();
        // --- Key2 Keyboard PIN Tweak ---
        sAttachedInstances.remove(this);
        sAttachedInstances.add(this);
        // --- End Key2 Keyboard PIN Tweak ---

        boolean showAnimations = !mLockPatternUtils
                .isPinEnhancedPrivacyEnabled(mSelectedUserInteractor.getSelectedUserId());
        mPasswordEntry.setShowPassword(showAnimations);
        for (NumPadKey button : mView.getButtons()) {
            button.setOnTouchListener((v, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    mFalsingCollector.avoidGesture();
                }
                return false;
            });
            button.setAnimationEnabled(showAnimations);
            button.setBouncerHapticHelper(mBouncerHapticPlayer);
        }
        mPasswordEntry.setOnKeyListener(mOnKeyListener);
        mPasswordEntry.setUserActivityListener(this::onUserInput);

        View deleteButton = mView.findViewById(R.id.delete_button);
        if (mBouncerHapticPlayer.isEnabled()) {
            deleteButton.setOnTouchListener((View view, MotionEvent event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    mBouncerHapticPlayer.playDeleteKeyPressFeedback();
                }
                return false;
            });
        } else {
            deleteButton.setOnTouchListener(mActionButtonTouchListener);
        }
        deleteButton.setOnClickListener(v -> {
            // check for time-based lockouts
            if (mPasswordEntry.isEnabled()) {
                mPasswordEntry.deleteLastChar();
            }
        });
        deleteButton.setOnLongClickListener(v -> {
            // check for time-based lockouts
            if (mPasswordEntry.isEnabled()) {
                mView.resetPasswordText(true /* animate */, true /* announce */);
            }
            if (mBouncerHapticPlayer.isEnabled()) {
                mBouncerHapticPlayer.playDeleteKeyLongPressedFeedback();
            } else {
                mView.doHapticKeyClick();
            }
            return true;
        });

        View okButton = mView.findViewById(R.id.key_enter);
        if (okButton != null) {
            if (!mBouncerHapticPlayer.isEnabled()) {
                okButton.setOnTouchListener(mActionButtonTouchListener);
            }
            okButton.setOnClickListener(v -> {
                if (mPasswordEntry.isEnabled()) {
                    verifyPasswordAndUnlock();
                }
            });

            if (!Flags.simPinTalkbackFixForDoubleSubmit()) {
                okButton.setOnHoverListener(mLiftToActivateListener);
            }
        }
        if (pinInputFieldStyledFocusState()) {
            collectFlow(mPasswordEntry, mKeyguardKeyboardInteractor.isAnyKeyboardConnected(),
                    this::setKeyboardBasedFocusOutline);

            /**
             * new UI Specs for PIN Input field have new dimensions go/pin-focus-states.
             * However we want these changes behind a flag, and resource files cannot be flagged
             * hence the dimension change in code. When the flags are removed these dimensions
             * should be set in resources permanently and the code below removed.
             */
            ViewGroup.LayoutParams layoutParams = mPasswordEntry.getLayoutParams();
            layoutParams.width = (int) getResources().getDimension(
                    R.dimen.keyguard_pin_field_width);
            layoutParams.height = (int) getResources().getDimension(
                    R.dimen.keyguard_pin_field_height);
        }
    }

    private void setKeyboardBasedFocusOutline(boolean isAnyKeyboardConnected) {
        Drawable background = mPasswordEntry.getBackground();
        if (!(background instanceof StateListDrawable)) return;
        Drawable stateDrawable = ((StateListDrawable) background).getStateDrawable(0);
        if (!(stateDrawable instanceof GradientDrawable gradientDrawable)) return;

        int color = getResources().getColor(R.color.bouncer_password_focus_color);
        if (!isAnyKeyboardConnected) {
            gradientDrawable.setStroke(0, color);
        } else {
            int strokeWidthInDP = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 3,
                    getResources().getDisplayMetrics());
            gradientDrawable.setStroke(strokeWidthInDP, color);
        }
    }


    @Override
    protected void onViewDetached() {
        super.onViewDetached();
        // --- Key2 Keyboard PIN Tweak ---
        sAttachedInstances.remove(this);
        // --- End Key2 Keyboard PIN Tweak ---

        for (NumPadKey button : mView.getButtons()) {
            button.setOnTouchListener(null);
            button.setBouncerHapticHelper(null);
        }
    }

    @Override
    public void onResume(int reason) {
        super.onResume(reason);
        // It's possible to reach a state here where mPasswordEntry believes it is focused
        // but it is not actually focused. This state will prevent the view from gaining focus,
        // as requestFocus will no-op since the focus flag is already set. By clearing focus first,
        // it's guaranteed that the view has focus.
        mPasswordEntry.clearFocus();
        mPasswordEntry.requestFocus();
    }

    @Override
    void resetState() {
        mMessageAreaController.setMessage(getInitialMessageResId());
        mView.setPasswordEntryEnabled(true);
    }

    @Override
    protected void startErrorAnimation() {
        super.startErrorAnimation();
        mView.startErrorAnimation();
    }

    @Override
    protected int getInitialMessageResId() {
        return R.string.keyguard_enter_your_pin;
    }
}
