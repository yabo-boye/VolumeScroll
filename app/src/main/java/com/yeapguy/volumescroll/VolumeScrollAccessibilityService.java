package com.yeapguy.volumescroll;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.graphics.Color;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.Gravity;
import android.util.DisplayMetrics;
import android.view.KeyEvent;
import android.graphics.Path;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Set;

public class VolumeScrollAccessibilityService extends AccessibilityService {

    private static final long CHORD_WINDOW_MS = 50L;

    private SettingsRepository settingsRepository;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean volumeUpPressed = false;
    private boolean volumeDownPressed = false;
    private boolean volumeUpPassedToSystem = false;
    private boolean volumeDownPassedToSystem = false;
    private boolean chordConsumed = false;
    private String latestForegroundPackage;
    private int pendingKeyCode = KeyEvent.KEYCODE_UNKNOWN;
    private int pendingToken = 0;
    private Runnable pendingScrollRunnable;
    private View feedbackOverlayView;
    private WindowManager windowManager;
    private final Runnable removeFeedbackOverlayRunnable = this::removeFeedbackOverlay;

    @Override
    public void onCreate() {
        super.onCreate();
        settingsRepository = new SettingsRepository(this);
        windowManager = getSystemService(WindowManager.class);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();

        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) {
            info = new AccessibilityServiceInfo();
        }
        info.flags = info.flags
                | AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
        info.notificationTimeout = 50;
        setServiceInfo(info);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getPackageName() == null) {
            return;
        }
        latestForegroundPackage = event.getPackageName().toString();
    }

    @Override
    public void onInterrupt() {
        stopEdge();
        stopRepeat();
        cancelPendingScroll();
        removeFeedbackOverlay();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        removeFeedbackOverlay();
    }

    private static final long MOVE_MS = 280L;
    private static final long HOLD_MS = 90L;

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyEvent(event);
        }

        boolean featureEnabled = settingsRepository.isFeatureEnabled();
        boolean shortcutToggleEnabled = settingsRepository.isShortcutToggleEnabled();

        if (event.getAction() == KeyEvent.ACTION_DOWN && edgeRunning) {
            // Descendo/subindo ate a ponta: um toque em qualquer volume para.
            stopEdge();
            stopRepeat();
            lastPressKey = KeyEvent.KEYCODE_UNKNOWN;
            setPressedState(keyCode, true);
            swallowUp = keyCode;
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_UP && swallowUp == keyCode) {
            swallowUp = KeyEvent.KEYCODE_UNKNOWN;
            setPressedState(keyCode, false);
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() > 0) {
                if (swallowUp == keyCode) {
                    return true;
                }
                return featureEnabled;
            }

            setPressedState(keyCode, true);

            if (volumeUpPressed && volumeDownPressed) {
                stopRepeat();
            }
            if (shortcutToggleEnabled && volumeUpPressed && volumeDownPressed) {
                cancelPendingScroll();
                if (!chordConsumed) {
                    toggleFeatureEnabled();
                    chordConsumed = true;
                }
                return true;
            }

            if (!featureEnabled) {
                // Feature is off: do not consume single volume keys so Android can adjust volume.
                markKeyPassedToSystem(keyCode, true);
                return false;
            }

            if (!isScrollAllowedForForegroundApp()) {
                // App filter is enabled and current app is not allowed: pass volume keys through.
                markKeyPassedToSystem(keyCode, true);
                return false;
            }

            long now = android.os.SystemClock.uptimeMillis();
            boolean doublePress = keyCode == lastPressKey && now - lastPressTime < DOUBLE_MS;
            lastPressKey = keyCode;
            lastPressTime = now;
            if (doublePress) {
                // Dois toques: vai ao topo (volume+) ou ao fim (volume-), como Home/End.
                cancelPendingScroll();
                stopRepeat();
                lastPressKey = KeyEvent.KEYCODE_UNKNOWN;
                jumpToEdge(isForward(keyCode), 0);
                return true;
            }
            if (shortcutToggleEnabled) {
                schedulePendingScroll(keyCode);
            } else {
                cancelPendingScroll();
                executeScrollForKeyCode(keyCode);
            }
            startRepeat(keyCode);
            return true;
        }

        if (event.getAction() == KeyEvent.ACTION_UP) {
            stopRepeat();
            setPressedState(keyCode, false);
            if (wasKeyPassedToSystem(keyCode)) {
                markKeyPassedToSystem(keyCode, false);
                return false;
            }
            if (!volumeUpPressed && !volumeDownPressed) {
                chordConsumed = false;
            }
            return featureEnabled;
        }

        return super.onKeyEvent(event);
    }


    // ---- Segurar = pagina atras de pagina (PageDown); dois toques = Home/End ----
    private static final long DOUBLE_MS = 350L;
    private static final long REPEAT_DELAY_MS = 500L;
    private static final long REPEAT_EVERY_MS = MOVE_MS + HOLD_MS + 80L;
    private static final int EDGE_MAX_STEPS = 60;
    private int lastPressKey = KeyEvent.KEYCODE_UNKNOWN;
    private int swallowUp = KeyEvent.KEYCODE_UNKNOWN;
    private long lastPressTime = 0L;
    private Runnable repeatRunnable;

    private boolean isForward(int keyCode) {
        boolean forward = keyCode == KeyEvent.KEYCODE_VOLUME_DOWN;
        return settingsRepository.isInvertDirectionEnabled() ? !forward : forward;
    }

    private void startRepeat(final int keyCode) {
        stopRepeat();
        repeatRunnable = new Runnable() {
            @Override
            public void run() {
                if (volumeUpPressed && volumeDownPressed) {
                    return;
                }
                executeScrollForKeyCode(keyCode);
                handler.postDelayed(this, REPEAT_EVERY_MS);
            }
        };
        handler.postDelayed(repeatRunnable, REPEAT_DELAY_MS);
    }

    private void stopRepeat() {
        if (repeatRunnable != null) {
            handler.removeCallbacks(repeatRunnable);
            repeatRunnable = null;
        }
    }

    // Topo/fim: primeiro tenta pular direto (ACTION_SCROLL_TO_POSITION, onde o
    // app oferece). Se nao der, desce tela por tela; qualquer toque num botao
    // de volume para na hora. Tem limite, porque feeds infinitos nao tem fim.
    private boolean edgeRunning = false;

    private void stopEdge() {
        edgeRunning = false;
        if (edgeRunnable != null) {
            handler.removeCallbacks(edgeRunnable);
            edgeRunnable = null;
        }
    }

    private Runnable edgeRunnable;

    private void jumpToEdge(final boolean forward, final int step) {
        if (step == 0) {
            stopEdge();
            if (jumpDirect(forward)) {
                return;
            }
            edgeRunning = true;
        }
        if (!edgeRunning || step >= EDGE_MAX_STEPS || !isScrollAllowedForForegroundApp()) {
            edgeRunning = false;
            return;
        }
        if (!performScrollWithNodeActions(forward)) {
            edgeRunning = false;
            return;
        }
        edgeRunnable = () -> jumpToEdge(forward, step + 1);
        handler.postDelayed(edgeRunnable, 60L);
    }

    private boolean jumpDirect(boolean forward) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return false;
        }
        AccessibilityNodeInfo target = findBestScrollableNode(root, forward);
        if (target == null) {
            return false;
        }
        AccessibilityNodeInfo.CollectionInfo info = target.getCollectionInfo();
        if (info == null || info.getRowCount() <= 0) {
            return false;
        }
        boolean supported = false;
        List<AccessibilityNodeInfo.AccessibilityAction> actions = target.getActionList();
        if (actions != null) {
            for (AccessibilityNodeInfo.AccessibilityAction a : actions) {
                if (a != null && a.getId() == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_TO_POSITION.getId()) {
                    supported = true;
                    break;
                }
            }
        }
        if (!supported) {
            return false;
        }
        android.os.Bundle args = new android.os.Bundle();
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_ROW_INT, forward ? info.getRowCount() - 1 : 0);
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_COLUMN_INT, 0);
        return target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_TO_POSITION.getId(), args);
    }

    private void schedulePendingScroll(int keyCode) {
        cancelPendingScroll();
        pendingKeyCode = keyCode;
        int token = ++pendingToken;
        pendingScrollRunnable = () -> executePendingScroll(token);
        handler.postDelayed(pendingScrollRunnable, CHORD_WINDOW_MS);
    }

    private void executePendingScroll(int token) {
        pendingScrollRunnable = null;
        if (token != pendingToken) {
            return;
        }

        if (volumeUpPressed && volumeDownPressed) {
            return;
        }

        int keyCode = pendingKeyCode;
        pendingKeyCode = KeyEvent.KEYCODE_UNKNOWN;

        executeScrollForKeyCode(keyCode);
    }

    private void executeScrollForKeyCode(int keyCode) {
        if (!settingsRepository.isFeatureEnabled()) {
            return;
        }
        if (!isScrollAllowedForForegroundApp()) {
            return;
        }

        boolean shouldScrollForward = keyCode == KeyEvent.KEYCODE_VOLUME_DOWN;
        if (settingsRepository.isInvertDirectionEnabled()) {
            shouldScrollForward = !shouldScrollForward;
        }

        // Primeiro a rolagem de uma tela do proprio app (exata, sem arremesso);
        // o gesto de arrastar so entra onde o app nao oferece essa acao.
        if (settingsRepository.isExactPageEnabled()) {
            if (performScrollWithNodeActions(shouldScrollForward)) {
                return;
            }
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && hasVerticalScrollable(root)) {
                // Tem lista vertical, so que chegou na ponta: nao faz nada
                // (nao troca de aba sem querer).
                return;
            }
            if (root != null) {
                // Sem lista vertical na tela (leitor de livro, galeria):
                // vira a pagina para o lado. Volume- = proxima, volume+ = anterior.
                turnPageSideways(root, shouldScrollForward);
                return;
            }
        }
        performSmoothScrollWithGesture(shouldScrollForward, settingsRepository.getScrollAmount());
    }

    private boolean isScrollAllowedForForegroundApp() {
        if (!settingsRepository.isAppFilterEnabled()) {
            return true;
        }

        Set<String> listed = settingsRepository.getAllowedAppPackages();
        String foregroundPackage = getForegroundPackageName();
        boolean inList = foregroundPackage != null && listed.contains(foregroundPackage);
        if (settingsRepository.isFilterExcludeMode()) {
            // Lista de exclusao: tudo pagina, menos os apps marcados.
            return foregroundPackage != null && !inList;
        }
        return inList;
    }

    private String getForegroundPackageName() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null && root.getPackageName() != null) {
            return root.getPackageName().toString();
        }
        return latestForegroundPackage;
    }

    private void cancelPendingScroll() {
        pendingToken++;
        pendingKeyCode = KeyEvent.KEYCODE_UNKNOWN;
        if (pendingScrollRunnable != null) {
            handler.removeCallbacks(pendingScrollRunnable);
            pendingScrollRunnable = null;
        }
    }

    private void setPressedState(int keyCode, boolean pressed) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            volumeUpPressed = pressed;
        } else if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            volumeDownPressed = pressed;
        }
    }

    private void markKeyPassedToSystem(int keyCode, boolean passedToSystem) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            volumeUpPassedToSystem = passedToSystem;
        } else if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            volumeDownPassedToSystem = passedToSystem;
        }
    }

    private boolean wasKeyPassedToSystem(int keyCode) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            return volumeUpPassedToSystem;
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return volumeDownPassedToSystem;
        }
        return false;
    }

    private void toggleFeatureEnabled() {
        boolean newEnabled = !settingsRepository.isFeatureEnabled();
        settingsRepository.setFeatureEnabled(newEnabled);
        handler.post(() -> {
            int feedbackRes = newEnabled
                    ? R.string.overlay_shortcut_enabled
                    : R.string.overlay_shortcut_disabled;
            showFeedbackMessage(feedbackRes);
            vibrateToggleFeedback();
        });
    }

    private void showFeedbackMessage(int messageResId) {
        String message = getString(messageResId);
        showFeedbackOverlay(message);
    }

    private void showFeedbackOverlay(String message) {
        if (windowManager == null) {
            return;
        }

        removeFeedbackOverlay();

        TextView textView = new TextView(this);
        textView.setText(message);
        textView.setTextColor(Color.WHITE);
        textView.setTextSize(15f);
        textView.setPadding(34, 22, 34, 22);
        textView.setBackgroundColor(0xD9202020);

        FrameLayout container = new FrameLayout(this);
        container.setClickable(false);
        container.setFocusable(false);
        container.addView(textView);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                android.graphics.PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = 110;

        try {
            windowManager.addView(container, params);
            feedbackOverlayView = container;
            handler.postDelayed(removeFeedbackOverlayRunnable, 1200L);
        } catch (RuntimeException ignored) {
            feedbackOverlayView = null;
        }
    }

    private void removeFeedbackOverlay() {
        handler.removeCallbacks(removeFeedbackOverlayRunnable);
        if (feedbackOverlayView == null || windowManager == null) {
            return;
        }
        try {
            windowManager.removeView(feedbackOverlayView);
        } catch (RuntimeException ignored) {
            // View can already be detached on rapid toggle spam.
        }
        feedbackOverlayView = null;
    }

    private void vibrateToggleFeedback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager vibratorManager = getSystemService(VibratorManager.class);
            if (vibratorManager == null) {
                return;
            }
            Vibrator vibrator = vibratorManager.getDefaultVibrator();
            if (vibrator == null || !vibrator.hasVibrator()) {
                return;
            }
            vibrator.vibrate(VibrationEffect.createOneShot(40L, VibrationEffect.DEFAULT_AMPLITUDE));
            return;
        }

        Vibrator vibrator = getSystemService(Vibrator.class);
        if (vibrator == null || !vibrator.hasVibrator()) {
            return;
        }
        vibrator.vibrate(VibrationEffect.createOneShot(40L, VibrationEffect.DEFAULT_AMPLITUDE));
    }

    private boolean performSmoothScrollWithGesture(boolean forward, float scrollAmount) {
        DisplayMetrics metrics = getResources().getDisplayMetrics();

        int width = metrics.widthPixels;
        int height = metrics.heightPixels;
        if (width <= 0 || height <= 0) {
            return false;
        }

        float safeAmount = Math.max(6.125f, Math.min(scrollAmount, 10.5f));

        // Pagina inteira: de 35% a 80% da altura, conforme o ajuste do app.
        float distanceRatio = 0.35f + ((safeAmount - 6.125f) / (10.5f - 6.125f)) * 0.45f;
        float distancePx = height * distanceRatio;
        float x = width * 0.5f;
        float centerY = height * 0.5f;
        float halfDistance = distancePx * 0.5f;
        float startY = forward ? centerY + halfDistance : centerY - halfDistance;
        float endY = forward ? centerY - halfDistance : centerY + halfDistance;

        // Arrasto devagar e o dedo fica parado antes de sair: os rastreadores
        // de velocidade do Android zeram depois de 40 ms parado, entao a
        // lista anda exatamente a distancia do arrasto, sem arremesso.
        Path path = new Path();
        path.moveTo(x, startY);
        path.lineTo(x, endY);
        final GestureDescription.StrokeDescription move =
                new GestureDescription.StrokeDescription(path, 0, MOVE_MS, true);
        Path still = new Path();
        still.moveTo(x, endY);
        final GestureDescription.StrokeDescription hold = move.continueStroke(still, 0, HOLD_MS, false);

        GestureDescription first = new GestureDescription.Builder().addStroke(move).build();
        return dispatchGesture(first, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                dispatchGesture(new GestureDescription.Builder().addStroke(hold).build(), null, null);
            }
        }, null);
    }

    private boolean performScrollWithNodeActions(boolean forward) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return false;
        }

        AccessibilityNodeInfo target = findBestScrollableNode(root, forward);
        if (target == null) {
            return false;
        }

        int action = forward
                ? AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.getId()
                : AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.getId();

        return target.performAction(action);
    }

    // Escolhe a lista VERTICAL maior da tela. Abas e carrosseis (ViewPager,
    // listas horizontais) ficam de fora: antes o primeiro rolavel achado era
    // a fileira de abas do Spotify, e o volume trocava de aba em vez de rolar.
    private AccessibilityNodeInfo findBestScrollableNode(AccessibilityNodeInfo root, boolean forward) {
        AccessibilityNodeInfo best = null;
        long bestArea = -1;
        Deque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        android.graphics.Rect r = new android.graphics.Rect();
        int visited = 0;
        while (!queue.isEmpty() && visited < 2500) {
            AccessibilityNodeInfo node = queue.removeFirst();
            visited++;
            if (node == null) {
                continue;
            }
            if (node.isVisibleToUser() && canScroll(node, forward) && !isHorizontal(node)) {
                node.getBoundsInScreen(r);
                long area = (long) Math.max(0, r.width()) * Math.max(0, r.height());
                if (area > bestArea) {
                    bestArea = area;
                    best = node;
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    queue.addLast(child);
                }
            }
        }
        return best;
    }

    private boolean hasVerticalScrollable(AccessibilityNodeInfo root) {
        Deque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;
        while (!queue.isEmpty() && visited < 2500) {
            AccessibilityNodeInfo node = queue.removeFirst();
            visited++;
            if (node == null) continue;
            if (node.isVisibleToUser() && node.isScrollable() && !isHorizontal(node)) {
                return true;
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.addLast(child);
            }
        }
        return false;
    }

    private void turnPageSideways(AccessibilityNodeInfo root, boolean forward) {
        // 1) carrossel/pager com acao propria
        Deque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;
        while (!queue.isEmpty() && visited < 2500) {
            AccessibilityNodeInfo node = queue.removeFirst();
            visited++;
            if (node == null) continue;
            if (node.isVisibleToUser() && canScroll(node, forward) && isHorizontal(node)) {
                int action = forward
                        ? AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.getId()
                        : AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.getId();
                if (node.performAction(action)) return;
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.addLast(child);
            }
        }
        // 2) deslize lateral no meio da tela (como o dedo virando a pagina)
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        float y = metrics.heightPixels * 0.5f;
        float a = metrics.widthPixels * 0.8f, b = metrics.widthPixels * 0.2f;
        Path path = new Path();
        path.moveTo(forward ? a : b, y);
        path.lineTo(forward ? b : a, y);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, 160L, false);
        dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
    }

    private boolean isHorizontal(AccessibilityNodeInfo node) {
        CharSequence cls = node.getClassName();
        if (cls != null) {
            String c = cls.toString();
            if (c.contains("ViewPager") || c.contains("HorizontalScrollView") || c.contains("TabLayout")) {
                return true;
            }
        }
        AccessibilityNodeInfo.CollectionInfo info = node.getCollectionInfo();
        if (info != null && info.getRowCount() <= 1 && info.getColumnCount() > 1) {
            return true;
        }
        boolean vertical = false, horizontal = false;
        List<AccessibilityNodeInfo.AccessibilityAction> actions = node.getActionList();
        if (actions != null) {
            for (AccessibilityNodeInfo.AccessibilityAction a : actions) {
                if (a == null) continue;
                int id = a.getId();
                if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.getId()
                        || id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.getId()
                        || id == AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_DOWN.getId()
                        || id == AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_UP.getId()) {
                    vertical = true;
                }
                if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.getId()
                        || id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.getId()
                        || id == AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_LEFT.getId()
                        || id == AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_RIGHT.getId()) {
                    horizontal = true;
                }
            }
        }
        if (horizontal && !vertical) {
            return true;
        }
        // Mais largo que alto e baixo (fileira de abas/carrossel).
        android.graphics.Rect r = new android.graphics.Rect();
        node.getBoundsInScreen(r);
        int screenH = getResources().getDisplayMetrics().heightPixels;
        return !vertical && r.height() < screenH * 0.25f && r.width() > r.height() * 2;
    }

    private AccessibilityNodeInfo findScrollableInAncestors(AccessibilityNodeInfo node, boolean forward) {
        AccessibilityNodeInfo current = node;
        while (current != null) {
            if (canScroll(current, forward)) {
                return current;
            }
            current = current.getParent();
        }
        return null;
    }

    private AccessibilityNodeInfo breadthFirstScrollableSearch(AccessibilityNodeInfo root, boolean forward) {
        Deque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);

        while (!queue.isEmpty()) {
            AccessibilityNodeInfo node = queue.removeFirst();
            if (node == null) {
                continue;
            }

            if (canScroll(node, forward)) {
                return node;
            }

            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    queue.addLast(child);
                }
            }
        }
        return null;
    }

    private boolean canScroll(AccessibilityNodeInfo node, boolean forward) {
        if (!node.isScrollable()) {
            return false;
        }
        int requiredActionId = forward
                ? AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.getId()
                : AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.getId();

        List<AccessibilityNodeInfo.AccessibilityAction> actions = node.getActionList();
        if (actions == null) {
            return false;
        }

        for (AccessibilityNodeInfo.AccessibilityAction action : actions) {
            if (action != null && action.getId() == requiredActionId) {
                return true;
            }
        }
        return false;
    }
}
