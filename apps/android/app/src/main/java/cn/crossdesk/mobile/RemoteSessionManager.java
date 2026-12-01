package cn.crossdesk.mobile;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coordinates active remote session and foreground state between MainActivity and
 * CrossDeskKeyAccessibilityService so global hardware key interception only runs
 * while CrossDesk is actively controlling a remote host in the foreground.
 */
final class RemoteSessionManager {
    static volatile boolean isSessionActive;
    static volatile boolean isForeground;

    private static volatile NativeSession activeSession;
    private static final Set<Integer> remotePressedVks = ConcurrentHashMap.newKeySet();

    private RemoteSessionManager() {}

    static void updateState(NativeSession session, boolean sessionActive, boolean foreground) {
        boolean usable = sessionActive && session != null && !session.isClosed();
        activeSession = usable ? session : null;
        isSessionActive = usable;
        isForeground = usable && foreground;
        if (!isSessionActive || !isForeground) {
            CrossDeskKeyAccessibilityService.resetInterceptedState();
        }
    }

    static boolean canInterceptHardwareKeys() {
        NativeSession current = activeSession;
        return isSessionActive && isForeground && current != null && !current.isClosed();
    }

    static void recordKeyState(int vkCode, boolean down) {
        if (vkCode == 0) return;
        if (down) remotePressedVks.add(vkCode);
        else remotePressedVks.remove(vkCode);
    }

    static boolean isVkPressed(int vkCode) {
        return remotePressedVks.contains(vkCode);
    }

    static boolean sendKey(int vkCode, boolean down) {
        if (vkCode == 0) return false;
        NativeSession current = activeSession;
        if (!isSessionActive || !isForeground || current == null || current.isClosed()) return false;
        recordKeyState(vkCode, down);
        current.key(vkCode, down);
        return true;
    }

    /**
     * Releases all tracked keys (both window-level and accessibility-intercepted) and
     * explicitly sends UP for Alt, Ctrl, Shift and Win to prevent sticky remote modifiers.
     */
    static void releaseAllKeysAndModifiers(NativeSession session, Set<Integer> extraCodes) {
        Set<Integer> toRelease = new HashSet<>(remotePressedVks);
        if (extraCodes != null) toRelease.addAll(extraCodes);
        remotePressedVks.clear();
        CrossDeskKeyAccessibilityService.resetInterceptedState();
        if (session == null || session.isClosed()) return;
        for (int vk : toRelease) {
            if (vk != 0 && !KeyMap.isModifierVk(vk)) {
                session.key(vk, false);
            }
        }
        for (int modifierVk : KeyMap.MODIFIER_VKS) {
            session.key(modifierVk, false);
        }
    }
}
