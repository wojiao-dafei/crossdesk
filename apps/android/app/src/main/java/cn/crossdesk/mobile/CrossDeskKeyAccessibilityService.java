package cn.crossdesk.mobile;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Global physical keyboard interceptor for tablets (such as Xiaomi HyperOS / MIUI Pad)
 * where system-level shortcuts like Alt+Tab and Meta/Win are consumed before reaching
 * the Activity's dispatchKeyEvent.
 *
 * Strictly scoped: returns false immediately unless CrossDesk is in the foreground with
 * an active remote desktop session.
 */
public final class CrossDeskKeyAccessibilityService extends AccessibilityService {
    private static volatile boolean serviceConnected;
    private static volatile boolean interceptedAltTab;
    private static volatile boolean synthesizedAltForTab;
    private static volatile boolean synthesizedMetaForCombo;
    private static final Set<Integer> interceptedMetaKeys = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> interceptedMetaCombos = ConcurrentHashMap.newKeySet();

    static void resetInterceptedState() {
        interceptedAltTab = false;
        synthesizedAltForTab = false;
        synthesizedMetaForCombo = false;
        interceptedMetaKeys.clear();
        interceptedMetaCombos.clear();
    }

    static boolean isServiceEnabled(Context context) {
        if (context == null) return serviceConnected;
        ComponentName expected = new ComponentName(context, CrossDeskKeyAccessibilityService.class);
        AccessibilityManager manager = context.getSystemService(AccessibilityManager.class);
        if (manager != null) {
            List<AccessibilityServiceInfo> enabled =
                    manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            if (enabled != null) {
                for (AccessibilityServiceInfo info : enabled) {
                    if (info == null || info.getResolveInfo() == null || info.getResolveInfo().serviceInfo == null) {
                        continue;
                    }
                    String pkg = info.getResolveInfo().serviceInfo.packageName;
                    String cls = info.getResolveInfo().serviceInfo.name;
                    if (expected.getPackageName().equals(pkg) && expected.getClassName().equals(cls)) {
                        return true;
                    }
                }
            }
        }
        String setting = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(setting)) return false;
        TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
        splitter.setString(setting);
        while (splitter.hasNext()) {
            ComponentName enabledComponent = ComponentName.unflattenFromString(splitter.next());
            if (expected.equals(enabledComponent)) return true;
        }
        return false;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        serviceConnected = true;
        resetInterceptedState();
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null && (info.flags & AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) == 0) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // State scoping is driven authoritatively by RemoteSessionManager via MainActivity lifecycle.
    }

    @Override
    public void onInterrupt() {
        resetInterceptedState();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        serviceConnected = false;
        resetInterceptedState();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        serviceConnected = false;
        resetInterceptedState();
        super.onDestroy();
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (event == null) return false;
        // Safety scope guard: never interfere with normal tablet usage outside an active foreground session.
        if (!RemoteSessionManager.canInterceptHardwareKeys()) {
            resetInterceptedState();
            return false;
        }

        int keyCode = event.getKeyCode();
        int action = event.getAction();

        // 1. Intercept standalone Meta / Win key (KEYCODE_META_LEFT / KEYCODE_META_RIGHT).
        if (isMetaKey(keyCode)) {
            int vk = KeyMap.windowsCode(keyCode);
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    if (!RemoteSessionManager.sendKey(vk, true)) return false;
                    interceptedMetaKeys.add(keyCode);
                }
                return true;
            }
            if (action == KeyEvent.ACTION_UP) {
                boolean wasIntercepted = interceptedMetaKeys.remove(keyCode);
                if (wasIntercepted || RemoteSessionManager.isVkPressed(vk)) {
                    if (interceptedMetaKeys.isEmpty()) {
                        synthesizedMetaForCombo = false;
                        RemoteSessionManager.sendKey(vk, false);
                    }
                    return true;
                }
                return false;
            }
            return false;
        }

        // 2. Intercept Win + <desktop key> combos (e.g., Win+D, Win+E, Win+Tab, Win+R) while Meta is held,
        //    preventing HyperOS from minimizing CrossDesk or opening system panels.
        if (event.isMetaPressed() || !interceptedMetaKeys.isEmpty() || interceptedMetaCombos.contains(keyCode)) {
            int vk = KeyMap.windowsCode(keyCode);
            if (vk != 0) {
                if (action == KeyEvent.ACTION_DOWN && (event.isMetaPressed() || !interceptedMetaKeys.isEmpty())) {
                    if (!RemoteSessionManager.isVkPressed(KeyMap.VK_LWIN)) {
                        if (!RemoteSessionManager.sendKey(KeyMap.VK_LWIN, true)) return false;
                        synthesizedMetaForCombo = true;
                    }
                    if (!RemoteSessionManager.sendKey(vk, true)) return false;
                    interceptedMetaCombos.add(keyCode);
                    return true;
                }
                if (action == KeyEvent.ACTION_UP && interceptedMetaCombos.remove(keyCode)) {
                    RemoteSessionManager.sendKey(vk, false);
                    if (synthesizedMetaForCombo && !event.isMetaPressed()
                            && interceptedMetaKeys.isEmpty() && interceptedMetaCombos.isEmpty()) {
                        synthesizedMetaForCombo = false;
                        RemoteSessionManager.sendKey(KeyMap.VK_LWIN, false);
                    }
                    return true;
                }
            }
        }

        // 3. Intercept Alt + Tab globally before HyperOS triggers the local task switcher.
        if (keyCode == KeyEvent.KEYCODE_TAB) {
            if (action == KeyEvent.ACTION_DOWN && event.isAltPressed()) {
                if (!RemoteSessionManager.isVkPressed(KeyMap.VK_MENU)) {
                    if (!RemoteSessionManager.sendKey(KeyMap.VK_MENU, true)) return false;
                    synthesizedAltForTab = true;
                }
                if (!RemoteSessionManager.sendKey(KeyMap.VK_TAB, true)) return false;
                interceptedAltTab = true;
                return true;
            }
            if (action == KeyEvent.ACTION_UP && (interceptedAltTab || event.isAltPressed())) {
                RemoteSessionManager.sendKey(KeyMap.VK_TAB, false);
                interceptedAltTab = false;
                if (synthesizedAltForTab && !event.isAltPressed()) {
                    synthesizedAltForTab = false;
                    RemoteSessionManager.sendKey(KeyMap.VK_MENU, false);
                }
                return true;
            }
        }

        // Release synthesized VK_MENU when physical Alt is lifted after an intercepted Alt+Tab.
        if (isAltKey(keyCode) && action == KeyEvent.ACTION_UP && synthesizedAltForTab) {
            synthesizedAltForTab = false;
            RemoteSessionManager.sendKey(KeyMap.VK_MENU, false);
            return false;
        }

        return false;
    }

    private static boolean isMetaKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_META_LEFT || keyCode == KeyEvent.KEYCODE_META_RIGHT;
    }

    private static boolean isAltKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT;
    }
}
