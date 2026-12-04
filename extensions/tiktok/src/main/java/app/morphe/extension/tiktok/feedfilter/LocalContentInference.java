/*
 * Copyright 2026 Hushfeed contributors
 * https://github.com/SysAdminDoc/hushfeed
 *
 * Built on icysymmetra/tiktok-patches-for-morphe (GPL-3.0).
 */
package app.morphe.extension.tiktok.feedfilter;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;

import com.ss.android.ugc.aweme.feed.model.Aweme;

import app.morphe.extension.shared.Utils;
import app.morphe.extension.tiktok.blockauthor.Reflect;
import app.morphe.extension.tiktok.settings.Settings;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.lang.ref.WeakReference;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Main-process, fail-open Messenger client. This class has no ONNX references and never loads
 * model files. Binding is explicit from the model/settings UI; feed callbacks only read a bounded
 * result cache and enqueue one-way Messenger messages.
 */
public final class LocalContentInference {
    private static final int MAX_TEXT_CHARS = 2048;
    private static final int MAX_TOPICS = 16;
    private static final int MAX_TOPIC_CHARS = 128;
    private static final int MAX_CACHE_ENTRIES = 128;
    private static final int MAX_PENDING = 8;
    private static final long ACTIVATION_TIMEOUT_MS = 90_000L;
    private static final long SHUTDOWN_ACK_TIMEOUT_MS = 5_000L;
    private static final long REQUEST_TIMEOUT_MS = 20_000L;
    private static final String SERVICE_CLASS =
            "app.morphe.extension.tiktok.feedfilter.StopSlopAiService";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();
    private static final Object LIFECYCLE_LOCK = new Object();
    private static final ArrayDeque<String> LIFECYCLE_EVENTS = new ArrayDeque<>();
    private static final AtomicLong NEXT_REQUEST_ID = new AtomicLong();
    private static final ResultCache CACHE = new ResultCache();
    private static final CurrentRequests CURRENT_REQUESTS = new CurrentRequests();
    private static final Map<String, PendingRequest> PENDING_BY_KEY = new LinkedHashMap<>();
    private static final Map<Long, PendingRequest> PENDING_BY_ID = new LinkedHashMap<>();
    private static final List<File> PENDING_DELETES = new ArrayList<>();
    private static final CopyOnWriteArrayList<WeakReference<StatusListener>> STATUS_LISTENERS =
            new CopyOnWriteArrayList<>();
    private static final ThreadPoolExecutor FILE_IO = new ThreadPoolExecutor(1, 1, 0L,
            TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(4), task -> {
        Thread thread = new Thread(task, "StopSlop-model-file-io");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    }, new ThreadPoolExecutor.AbortPolicy());

    private static volatile boolean enabled;
    private static volatile boolean preparing;
    private static volatile Status status = Status.OFF;
    private static volatile String failureReason = "";
    private static volatile String failureCode = "";
    private static volatile long verificationBytes;
    private static volatile long verificationTotalBytes;
    private static volatile long verificationPackageBytes;
    private static volatile long verificationPackageTotalBytes;
    private static volatile String selectedModelKey = "";
    private static volatile String selectedModelRevision = "";
    private static volatile String serviceProcess = "not started";
    private static volatile String serviceModelKey = "";
    private static volatile String serviceRevision = "";
    private static volatile String serviceStage = "idle";
    private static volatile String serviceAbi = "unknown";
    private static volatile String serviceOrt = "1.20.0";
    private static volatile int servicePid;
    private static volatile int serviceApi;
    private static volatile int servicePssKb;
    private static volatile int nativeTracePid;
    private static volatile String nativeTraceSummary = "NATIVE_TRACE_NOT_REQUESTED";
    private static volatile long serviceStartupDurationMs;
    private static volatile long initializationDurationMs;
    private static volatile long lastInferenceDurationMs;
    private static long nextActivationId;
    private static long activeActivationId;
    private static long shutdownGeneration;
    private static long pendingShutdownId = -1L;
    private static String currentRulesVersion = "";
    private static int currentThresholdBits;
    private static long configurationGeneration;
    private static long bindStartedAtMs;
    private static boolean binding;
    private static boolean bound;
    private static boolean shutdownPending;
    private static boolean requestAfterShutdown;
    private static boolean deleteDrainQueued;
    private static Runnable activationTimeout;
    private static Runnable shutdownAckTimeout;
    private static Messenger remote;
    private static IBinder remoteBinder;
    private static IBinder.DeathRecipient deathRecipient;

    private static final Messenger CLIENT = new Messenger(new Handler(Looper.getMainLooper(), message -> {
        handleServiceMessage(message);
        return true;
    }));

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            synchronized (LOCK) {
                if (!binding || !Settings.STOP_SLOP_AI_ENABLED.savedValue()
                        || !Settings.STOP_SLOP_TOPIC_SEMANTIC_ENABLED.savedValue()) {
                    Context context = Utils.getContext();
                    if (context != null) try { context.unbindService(this); } catch (RuntimeException ignored) { }
                    binding = false;
                    bound = false;
                    return;
                }
                if (bindStartedAtMs > 0L) {
                    serviceStartupDurationMs = Math.max(0L,
                            android.os.SystemClock.elapsedRealtime() - bindStartedAtMs);
                    bindStartedAtMs = 0L;
                }
                binding = false;
                bound = true;
                nativeTracePid = 0;
                nativeTraceSummary = "NATIVE_TRACE_NOT_REQUESTED";
                recordLifecycle("connected");
                remoteBinder = binder;
                remote = new Messenger(binder);
                deathRecipient = () -> MAIN.post(() -> { recordLifecycle("binder_death"); serviceDied("Isolated AI process stopped unexpectedly", true); });
                try {
                    binder.linkToDeath(deathRecipient, 0);
                } catch (RemoteException dead) {
                    recordLifecycle("binder_already_dead");
                    serviceDied("Isolated AI process stopped unexpectedly", true);
                    return;
                }
                sendInitializeLocked();
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            recordLifecycle("service_disconnected");
            serviceDied("Isolated AI process stopped unexpectedly", true);
        }

        @Override public void onBindingDied(ComponentName name) {
            recordLifecycle("binding_died");
            serviceDied("AI unavailable: isolated process is not supported by this patch target");
        }

        @Override public void onNullBinding(ComponentName name) {
            recordLifecycle("null_binding");
            serviceDied("AI unavailable: isolated process is not supported by this patch target");
        }
    };

    private LocalContentInference() { }

    /** Metadata extraction and hashing only; no media is opened or sent outside the app. */
    public static Features extract(Aweme item) {
        if (item == null) return null;
        try {
            String id = item.getAid();
            String text = Reflect.string(item, "getDesc", "desc");
            if (id == null || id.isEmpty() || text == null || text.trim().isEmpty()) return null;
            if (text.length() > MAX_TEXT_CHARS) text = text.substring(0, MAX_TEXT_CHARS);
            String fingerprint = digest(text);
            return fingerprint == null ? null : new Features(id, text, fingerprint);
        } catch (RuntimeException | LinkageError unavailableMetadata) {
            return null;
        }
    }

    /** Called only by the explicit settings action; never binds from feed evaluation. */
    public static void prepareSelectedModel() {
        if (!Settings.STOP_SLOP_AI_ENABLED.savedValue()) {
            setEnabled(false);
            return;
        }
        Context context = Utils.getContext();
        StopSlopModelManager.Model selected = StopSlopModelManager.selectedModel(context);
        String activeKey = safeActiveKey(context);
        synchronized (LOCK) {
            enabled = false;
            preparing = true;
            selectedModelKey = selected == null ? activeKey : selected.key();
            selectedModelRevision = selected == null ? "" : selected.revision;
            CACHE.clear();
            CURRENT_REQUESTS.clear();
            clearPendingLocked();
            if (selected == null) {
                preparing = false;
                Status unselected = activeKey.isEmpty()
                        ? statusWithoutSelection(context) : Status.FAILED_VERIFY;
                failureReason = failureForUnselected(unselected);
                failureCode = unselected.name();
                setStatus(unselected);
                return;
            }
            failureReason = "";
            failureCode = "";
            setStatus(Status.STARTING_SERVICE);
            bindLocked(context);
        }
    }

    /** Called only after the user turns the semantic switch on with an isolated provider ready. */
    public static void activateForFiltering() {
        if (!Settings.STOP_SLOP_AI_ENABLED.savedValue()
                || !Settings.STOP_SLOP_TOPIC_SEMANTIC_ENABLED.savedValue()) {
            setEnabled(false);
            return;
        }
        Context context = Utils.getContext();
        StopSlopModelManager.Model selected = StopSlopModelManager.selectedModel(context);
        String activeKey = safeActiveKey(context);
        synchronized (LOCK) {
            selectedModelKey = selected == null ? activeKey : selected.key();
            selectedModelRevision = selected == null ? "" : selected.revision;
            if (selected == null) {
                enabled = false;
                preparing = false;
                Status unselected = activeKey.isEmpty()
                        ? statusWithoutSelection(context) : Status.FAILED_VERIFY;
                failureReason = failureForUnselected(unselected);
                failureCode = unselected.name();
                setStatus(unselected);
                return;
            }
            preparing = false;
            enabled = true;
            boolean retryFailedService = isFailureState(status);
            CACHE.clear();
            CURRENT_REQUESTS.clear();
            clearPendingLocked();
            failureReason = "";
            failureCode = "";
            setStatus(Status.STARTING_SERVICE);
            if (remote != null) {
                if (retryFailedService) sendInitializeLocked();
                else sendEnabledLocked(true);
            }
            else bindLocked(context);
        }
    }

    /** Disabling closes the remote provider and unbinds; it does not touch the saved preference. */
    public static void setEnabled(boolean value) {
        if (value) {
            activateForFiltering();
            return;
        }
        synchronized (LOCK) {
            enabled = false;
            preparing = false;
            CACHE.clear();
            CURRENT_REQUESTS.clear();
            clearPendingLocked();
            failureReason = "";
            failureCode = "";
            setStatus(Status.OFF);
            shutdownRemoteLocked();
        }
    }

    /** Changes only runtime eligibility; saved semantic preference remains independent. */
    public static void onMasterSwitchChanged(boolean masterEnabled) {
        if (!masterEnabled) {
            setEnabled(false);
        } else if (Settings.STOP_SLOP_TOPIC_SEMANTIC_ENABLED.savedValue()) {
            activateForFiltering();
        } else {
            synchronized (LOCK) {
                enabled = false;
                preparing = false;
                setStatus(Status.OFF);
            }
        }
    }

    /** Model selection is not activation; close any old remote session without starting another. */
    public static void onModelChanged() {
        Context context = Utils.getContext();
        String activeKey = safeActiveKey(context);
        StopSlopModelManager.Model selected = StopSlopModelManager.selectedModel(context);
        synchronized (LOCK) {
            enabled = false;
            preparing = false;
            selectedModelKey = selected == null ? activeKey : selected.key();
            selectedModelRevision = selected == null ? "" : selected.revision;
            CACHE.clear();
            CURRENT_REQUESTS.clear();
            clearPendingLocked();
            failureReason = "";
            failureCode = "";
            Status next = activeKey.isEmpty() ? statusWithoutSelection(context)
                    : selected == null ? Status.FAILED_VERIFY : Status.OFF;
            failureReason = failureForUnselected(next);
            failureCode = activeKey.isEmpty() ? "MODEL_NOT_SELECTED" : selected == null ? "MODEL_SELECTION_INVALID" : "";
            setStatus(next);
            shutdownRemoteLocked();
        }
    }

    public static void retryInitialization() {
        if (!Settings.STOP_SLOP_AI_ENABLED.savedValue()) {
            setEnabled(false);
            return;
        }
        if (Settings.STOP_SLOP_TOPIC_SEMANTIC_ENABLED.savedValue()) {
            activateForFiltering();
            return;
        }
        synchronized (LOCK) {
            failureReason = "";
            failureCode = "";
            if (enabled) {
                preparing = false;
                setStatus(Status.STARTING_SERVICE);
                if (remote != null) sendInitializeLocked();
                else bindLocked(Utils.getContext());
                return;
            }
        }
        prepareSelectedModel();
    }

    public static boolean isReady() { return status == Status.READY; }
    public static boolean isEnabled() { return enabled; }
    public static Status getStatus() { return status; }
    public static String getFailureReason() {
        if (status == Status.PROCESS_EXITED) {
            String diagnostic = processExitDiagnostic();
            String marker = "; exit_reason=";
            int start = diagnostic.indexOf(marker);
            if (start >= 0) {
                start += marker.length();
                int end = diagnostic.indexOf(';', start);
                String reason = end < 0 ? diagnostic.substring(start) : diagnostic.substring(start, end);
                if (!reason.isEmpty() && !"NO_EXACT_SERVICE_PID".equals(reason)
                        && !"NO_MATCHING_EXIT_RECORD".equals(reason)
                        && !"UNKNOWN".equals(reason)) return reason;
            }
        }
        return failureReason;
    }

    public static String diagnosticsSummary() {
        String state = status.name();
        String model = serviceModelKey.isEmpty() ? selectedModelKey : serviceModelKey;
        String revision = serviceRevision.isEmpty() ? "unknown" : serviceRevision;
        return "StopSlop isolated AI: status=" + state
                + "; process=" + safeDiagnostic(serviceProcess)
                + "; pid=" + servicePid
                + "; model=" + safeDiagnostic(model)
                + "; revision=" + safeDiagnostic(revision)
                + "; stage=" + safeDiagnostic(serviceStage)
                + "; abi=" + safeDiagnostic(serviceAbi)
                + "; api=" + serviceApi
                + "; ort=" + safeDiagnostic(serviceOrt)
                + "; last_bind_ms=" + serviceStartupDurationMs
                + "; init_ms=" + initializationDurationMs
                + "; inference_ms=" + lastInferenceDurationMs
                + "; pss_kb=" + servicePssKb
                + "; verify_file_bytes=" + verificationBytes
                + "; verify_file_total_bytes=" + verificationTotalBytes
                + "; verify_package_bytes=" + verificationPackageBytes
                + "; verify_package_total_bytes=" + verificationPackageTotalBytes
                + "; failure=" + safeFailureCode(failureCode)
                + processExitDiagnostic()
                + "; lifecycle=" + lifecycleSummary();
    }

    private static void recordLifecycle(String event) {
        String safe = event == null ? "unknown" : event.replaceAll("[^a-z0-9_-]", "_");
        synchronized (LIFECYCLE_LOCK) {
            if (LIFECYCLE_EVENTS.size() >= 16) LIFECYCLE_EVENTS.removeFirst();
            LIFECYCLE_EVENTS.addLast(android.os.SystemClock.elapsedRealtime() + ":" + safe);
        }
    }

    private static String lifecycleSummary() {
        synchronized (LIFECYCLE_LOCK) {
            if (LIFECYCLE_EVENTS.isEmpty()) return "none";
            StringBuilder result = new StringBuilder();
            for (String event : LIFECYCLE_EVENTS) {
                if (result.length() > 0) result.append(',');
                result.append(event);
            }
            return result.toString();
        }
    }

    private static String processExitDiagnostic() {
        if (Build.VERSION.SDK_INT < 30) return "; exit_api=unavailable_api23_29; exit_reason=UNKNOWN; native_trace=NATIVE_TRACE_UNAVAILABLE";
        Context context = Utils.getContext();
        if (context == null || servicePid <= 0) return "; exit_api=available; exit_reason=NO_EXACT_SERVICE_PID";
        try {
            ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) return "; exit_api=available; exit_reason=UNAVAILABLE";
            int expectedUid = context.getApplicationInfo().uid;
            List<ApplicationExitInfo> exits = manager.getHistoricalProcessExitReasons(
                    context.getPackageName(), servicePid, 16);
            String expectedProcess = context.getPackageName() + ":stopslop_ai";
            for (ApplicationExitInfo exit : exits) {
                if (exit.getPid() != servicePid || !expectedProcess.equals(exit.getProcessName())
                        || exit.getPackageUid() != expectedUid || exit.getRealUid() != expectedUid) continue;
                String reason = exitReason(exit.getReason());
                String traceSummary = "not_applicable";
                if (exit.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                    if (Build.VERSION.SDK_INT < 31) {
                        traceSummary = "NATIVE_TRACE_UNAVAILABLE";
                    } else if (nativeTracePid == servicePid) {
                        traceSummary = nativeTraceSummary;
                    } else {
                        InputStream trace = exit.getTraceInputStream();
                        traceSummary = StopSlopNativeTombstone.parse(trace, servicePid, expectedUid);
                        nativeTraceSummary = traceSummary;
                        nativeTracePid = servicePid;
                    }
                }
                return "; exit_api=available; exit_reason=" + reason
                        + "; exit_status_signal=" + exit.getStatus()
                        + "; exit_time_ms=" + exit.getTimestamp()
                        + "; exit_importance=" + exit.getImportance()
                        + "; exit_pss_kb=" + exit.getPss()
                        + "; exit_rss_kb=" + exit.getRss()
                        + "; native_trace=" + traceSummary;
            }
            return "; exit_api=available; exit_reason=NO_MATCHING_EXIT_RECORD; native_trace=NATIVE_TRACE_UNAVAILABLE";
        } catch (Exception unavailable) {
            return "; exit_api=available; exit_reason=QUERY_FAILED; native_trace=QUERY_FAILED";
        }
    }

    private static String exitReason(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_CRASH: return "REASON_CRASH";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "REASON_CRASH_NATIVE";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "REASON_LOW_MEMORY";
            case ApplicationExitInfo.REASON_ANR: return "REASON_ANR";
            case ApplicationExitInfo.REASON_EXIT_SELF: return "REASON_EXIT_SELF";
            case ApplicationExitInfo.REASON_SIGNALED: return "REASON_SIGNALED";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "REASON_INITIALIZATION_FAILURE";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "REASON_DEPENDENCY_DIED";
            case ApplicationExitInfo.REASON_OTHER: return "REASON_OTHER";
            default: return "UNKNOWN";
        }
    }

    public static void addStatusListener(StatusListener listener) {
        if (listener != null) STATUS_LISTENERS.add(new WeakReference<>(listener));
    }

    /** Invalidates local semantic results. This never sends topic rules unless a request is made. */
    public static void updateTopicConfiguration(String rulesVersion, float threshold) {
        String version = rulesVersion == null ? "" : rulesVersion;
        int thresholdBits = Float.floatToIntBits(threshold);
        synchronized (LOCK) {
            if (version.equals(currentRulesVersion) && thresholdBits == currentThresholdBits) return;
            currentRulesVersion = version;
            currentThresholdBits = thresholdBits;
            configurationGeneration++;
            CACHE.clear();
            CURRENT_REQUESTS.clear();
            clearPendingLocked();
        }
    }

    /** Returns a cached decision or queues one bounded asynchronous IPC request; all misses KEEP. */
    public static FilterDecision request(Features features, List<String> topics,
            String rulesVersion, float threshold, CompletionListener completion) {
        if (features == null || topics == null || topics.isEmpty() || completion == null || !enabled
                || !aiFeatureAllowed()
                || status != Status.READY || remote == null) return FilterDecision.unknown();
        List<String> bounded = boundedTopics(topics);
        if (bounded.isEmpty() || Float.isNaN(threshold) || Float.isInfinite(threshold)
                || threshold < 0.50f || threshold > 0.98f) return FilterDecision.unknown();

        String key = features.videoId + ':' + features.inputFingerprint + ':'
                + (rulesVersion == null ? "" : rulesVersion) + ':'
                + Float.floatToIntBits(threshold) + ':' + selectedModelKey + '@' + selectedModelRevision;
        synchronized (LOCK) {
            if (!enabled || !aiFeatureAllowed()
                    || status != Status.READY || remote == null) return FilterDecision.unknown();
            CURRENT_REQUESTS.remember(features.videoId, key);
            ClassificationResult cached = CACHE.get(key);
            if (cached != null && CURRENT_REQUESTS.isCurrent(features.videoId, key)) {
                return FilterDecision.from(cached, threshold);
            }
            if (PENDING_BY_KEY.containsKey(key) || PENDING_BY_ID.size() >= MAX_PENDING) {
                return FilterDecision.unknown();
            }

            long requestId = NEXT_REQUEST_ID.incrementAndGet();
            PendingRequest pending = new PendingRequest(requestId, key, features,
                    rulesVersion == null ? "" : rulesVersion, threshold, bounded,
                    configurationGeneration, completion);
            PENDING_BY_KEY.put(key, pending);
            PENDING_BY_ID.put(requestId, pending);
            pending.timeout = () -> requestTimedOut(requestId);
            MAIN.postDelayed(pending.timeout, REQUEST_TIMEOUT_MS);
            try {
                Message request = Message.obtain(null, StopSlopAiProtocol.MSG_CLASSIFY);
                Bundle data = new Bundle();
                data.putLong(StopSlopAiProtocol.KEY_REQUEST_ID, requestId);
                data.putFloat(StopSlopAiProtocol.KEY_THRESHOLD, threshold);
                data.putString(StopSlopAiProtocol.KEY_TEXT, features.text);
                data.putString(StopSlopAiProtocol.KEY_RULES_VERSION, pending.rulesVersion);
                data.putStringArrayList(StopSlopAiProtocol.KEY_TOPICS, new ArrayList<>(bounded));
                request.setData(data);
                request.replyTo = CLIENT;
                remote.send(request); // Messenger is one-way; no inference occurs on this caller.
            } catch (RemoteException dead) {
                clearPendingLocked();
                MAIN.post(() -> serviceDied("Isolated AI process stopped unexpectedly", true));
            }
        }
        return FilterDecision.unknown();
    }

    /** Closes the remote session before the file worker removes a model directory. */
    public static boolean deleteModelDirectoryWhenIdle(File directory) {
        if (directory == null) return false;
        synchronized (LOCK) {
            if (PENDING_DELETES.size() >= 4) return false;
            PENDING_DELETES.add(directory);
            enabled = false;
            preparing = false;
            CACHE.clear();
            CURRENT_REQUESTS.clear();
            clearPendingLocked();
            shutdownRemoteLocked();
            if (remote == null && !bound && !binding) queueDeleteDrainLocked();
            return true;
        }
    }

    private static void bindLocked(Context context) {
        if (context == null) {
            failLocked("Isolated AI service context is unavailable");
            return;
        }
        try {
            ComponentName serviceName = new ComponentName(context.getPackageName(), SERVICE_CLASS);
            ServiceInfo declared = context.getPackageManager().getServiceInfo(serviceName, 0);
            if (declared.exported || !declared.enabled
                    || !(context.getPackageName() + ":stopslop_ai").equals(declared.processName)) {
                failLocked("AI unavailable: isolated process is not supported by this patch target");
                return;
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException unavailable) {
            failLocked("AI unavailable: isolated process is not supported by this patch target");
            return;
        }
        if (remote != null) {
            if (shutdownPending) requestAfterShutdown = true;
            else sendInitializeLocked();
            return;
        }
        if (binding || bound || isFailureState(status)) return;
        startActivationDeadlineLocked();
        recordLifecycle("bind_started");
        Intent intent = new Intent().setClassName(context.getPackageName(), SERVICE_CLASS);
        binding = true;
        bindStartedAtMs = android.os.SystemClock.elapsedRealtime();
        try {
            if (!context.bindService(intent, CONNECTION, Context.BIND_AUTO_CREATE)) {
                binding = false;
                bindStartedAtMs = 0L;
                failLocked("AI unavailable: isolated process is not supported by this patch target");
                return;
            }
            setStatus(Status.STARTING_SERVICE);
        } catch (RuntimeException unavailable) {
            binding = false;
            bindStartedAtMs = 0L;
            failLocked("AI unavailable: isolated process is not supported by this patch target");
        }
    }

    private static void sendInitializeLocked() {
        if (remote == null) return;
        if (shutdownPending) {
            requestAfterShutdown = true;
            return;
        }
        if (!enabled && !preparing) {
            shutdownRemoteLocked();
            return;
        }
        if (!Settings.STOP_SLOP_AI_ENABLED.savedValue()) {
            enabled = false;
            preparing = false;
            setStatus(Status.OFF);
            shutdownRemoteLocked();
            return;
        }
        if (activationTimeout == null) startActivationDeadlineLocked();
        Message initialize = Message.obtain(null, StopSlopAiProtocol.MSG_INITIALIZE,
                enabled ? 1 : 0, 0);
        Bundle selection = new Bundle();
        selection.putString(StopSlopAiProtocol.KEY_SELECTED_MODEL, selectedModelKey);
        selection.putString(StopSlopAiProtocol.KEY_SELECTED_REVISION, selectedModelRevision);
        selection.putLong(StopSlopAiProtocol.KEY_ACTIVATION_ID, activeActivationId);
        initialize.setData(selection);
        initialize.replyTo = CLIENT;
        setStatus(Status.VERIFYING_PACKAGE);
        sendLocked(initialize);
    }

    private static void startActivationDeadlineLocked() {
        if (activationTimeout != null) MAIN.removeCallbacks(activationTimeout);
        long activationId = ++nextActivationId;
        activeActivationId = activationId;
        activationTimeout = () -> {
            synchronized (LOCK) {
                if (activationId == activeActivationId && isActivationInProgress(status)) {
                    failLocked("AI activation exceeded 90 seconds", Status.FAILED_TIMEOUT, true);
                }
            }
        };
        MAIN.postDelayed(activationTimeout, ACTIVATION_TIMEOUT_MS);
    }

    private static boolean isActivationInProgress(Status value) {
        return value == Status.STARTING_SERVICE || value == Status.VERIFYING_PACKAGE
                || value == Status.VERIFICATION_COMPLETE
                || value == Status.CREATING_ONNX_SESSIONS || value == Status.RUNNING_PROBE;
    }

    private static boolean isFailureState(Status value) {
        return value == Status.FAILED_VERIFY || value == Status.FAILED_INITIALIZATION
                || value == Status.FAILED_TIMEOUT || value == Status.SERVICE_UNAVAILABLE
                || value == Status.PROCESS_EXITED;
    }

    private static boolean aiFeatureAllowed() {
        try {
            return Settings.STOP_SLOP_AI_ENABLED.get()
                    && Settings.STOP_SLOP_TOPIC_SEMANTIC_ENABLED.get();
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    private static void sendEnabledLocked(boolean value) {
        if (shutdownPending && value) {
            requestAfterShutdown = true;
            return;
        }
        if (remote == null) {
            if (value) bindLocked(Utils.getContext());
            return;
        }
        Message message = Message.obtain(null, StopSlopAiProtocol.MSG_SET_ENABLED, value ? 1 : 0, 0);
        message.replyTo = CLIENT;
        sendLocked(message);
    }

    private static void shutdownRemoteLocked() {
        if (remote != null) {
            if (shutdownPending) return;
            recordLifecycle("shutdown_requested");
            shutdownPending = true;
            pendingShutdownId = activeActivationId;
            Message shutdown = Message.obtain(null, StopSlopAiProtocol.MSG_SHUTDOWN);
            Bundle data = new Bundle();
            data.putLong(StopSlopAiProtocol.KEY_ACTIVATION_ID, pendingShutdownId);
            shutdown.setData(data);
            shutdown.replyTo = CLIENT;
            sendLocked(shutdown);
            armShutdownAckTimeoutLocked();
        } else if (binding || bound) {
            unbindLocked();
        } else {
            queueDeleteDrainLocked();
        }
    }

    private static void sendLocked(Message message) {
        try { remote.send(message); }
        catch (RemoteException dead) {
            MAIN.post(() -> serviceDied("Isolated AI process stopped unexpectedly", true));
        }
    }

    private static void handleServiceMessage(Message message) {
        if (message.what == StopSlopAiProtocol.MSG_STATUS) {
            Bundle data = message.getData();
            String newStatus = data.getString(StopSlopAiProtocol.KEY_STATUS, "SERVICE_UNAVAILABLE");
            if (data.getLong(StopSlopAiProtocol.KEY_ACTIVATION_ID, -1L) != activeActivationId) return;
            if (shutdownPending && Status.OFF.name().equals(newStatus)
                    && (requestAfterShutdown || status == Status.FAILED_TIMEOUT)) return;
            if (status == Status.FAILED_TIMEOUT && Status.OFF.name().equals(newStatus)) return;
            String reportedModel = boundedDiagnostic(data.getString(StopSlopAiProtocol.KEY_MODEL, ""), 128);
            String reportedRevision = boundedDiagnostic(
                    data.getString(StopSlopAiProtocol.KEY_REVISION, ""), 96);
            if (!reportedModel.isEmpty() && !selectedModelKey.isEmpty()
                    && (!reportedModel.equals(selectedModelKey)
                    || !reportedRevision.equalsIgnoreCase(selectedModelRevision))) return;
            serviceProcess = boundedDiagnostic(data.getString(StopSlopAiProtocol.KEY_PROCESS, "unknown"), 96);
            int reportedPid = Math.max(0, data.getInt(StopSlopAiProtocol.KEY_PID, 0));
            if (reportedPid != servicePid) {
                nativeTracePid = 0;
                nativeTraceSummary = "NATIVE_TRACE_NOT_REQUESTED";
            }
            servicePid = reportedPid;
            serviceModelKey = reportedModel;
            serviceRevision = reportedRevision;
            serviceStage = boundedDiagnostic(data.getString(StopSlopAiProtocol.KEY_PHASE, "unknown"), 96);
            serviceAbi = boundedDiagnostic(data.getString(StopSlopAiProtocol.KEY_ABI, "unknown"), 48);
            serviceApi = Math.max(0, data.getInt(StopSlopAiProtocol.KEY_API, 0));
            serviceOrt = boundedDiagnostic(data.getString(StopSlopAiProtocol.KEY_ORT, "unknown"), 32);
            initializationDurationMs = Math.max(0L, data.getLong(StopSlopAiProtocol.KEY_INIT_MS, 0L));
            lastInferenceDurationMs = Math.max(0L, data.getLong(StopSlopAiProtocol.KEY_LAST_INFERENCE_MS, 0L));
            servicePssKb = Math.max(0, data.getInt(StopSlopAiProtocol.KEY_PSS_KB, 0));
            verificationBytes = Math.max(0L, data.getLong(StopSlopAiProtocol.KEY_VERIFY_FILE_BYTES, 0L));
            verificationTotalBytes = Math.max(0L,
                    data.getLong(StopSlopAiProtocol.KEY_VERIFY_FILE_TOTAL_BYTES, 0L));
            verificationPackageBytes = Math.max(0L,
                    data.getLong(StopSlopAiProtocol.KEY_VERIFY_PACKAGE_BYTES, 0L));
            verificationPackageTotalBytes = Math.max(0L,
                    data.getLong(StopSlopAiProtocol.KEY_VERIFY_PACKAGE_TOTAL_BYTES, 0L));
            failureReason = boundedDiagnostic(data.getString(StopSlopAiProtocol.KEY_FAILURE, ""), 96);
            failureCode = safeFailureCode(data.getString(StopSlopAiProtocol.KEY_FAILURE_CODE, ""));
            Status parsed = parseStatus(newStatus);
            recordLifecycle("status_" + parsed.name().toLowerCase(Locale.ROOT));
            if (isFailureState(parsed) || parsed == Status.NO_MODEL_SELECTED || parsed == Status.OFF) {
                enabled = false;
                preparing = false;
                clearPending();
            }
            setStatus(parsed);
            return;
        }
        if (message.what == StopSlopAiProtocol.MSG_RESULT) {
            Bundle data = message.getData();
            long requestId = data.getLong(StopSlopAiProtocol.KEY_REQUEST_ID, -1L);
            PendingRequest pending;
            synchronized (LOCK) {
                pending = PENDING_BY_ID.remove(requestId);
                if (pending == null) return;
                PENDING_BY_KEY.remove(pending.key);
                if (pending.timeout != null) MAIN.removeCallbacks(pending.timeout);
                float similarity = data.getFloat(StopSlopAiProtocol.KEY_SIMILARITY, Float.NaN);
                String model = data.getString(StopSlopAiProtocol.KEY_MODEL, "");
                String revision = data.getString(StopSlopAiProtocol.KEY_REVISION, "");
                String identity = model + "@" + revision;
                if (pending.generation == configurationGeneration && enabled
                        && model.equals(selectedModelKey)
                        && revision.equalsIgnoreCase(selectedModelRevision)
                        && validSimilarity(similarity)
                        && CURRENT_REQUESTS.isCurrent(pending.features.videoId, pending.key)) {
                    ClassificationResult result = new ClassificationResult(similarity, identity);
                    CACHE.put(pending.key, result);
                    long inferenceMs = Math.max(0L,
                            data.getLong(StopSlopAiProtocol.KEY_INFERENCE_MS, 0L));
                    if (inferenceMs > 0L) lastInferenceDurationMs = inferenceMs;
                    try {
                        pending.completion.onComplete(new CompletedDecision(pending.features.videoId,
                                pending.features.inputFingerprint,
                                FilterDecision.from(result, pending.threshold)));
                    } catch (RuntimeException ignored) { }
                }
            }
            return;
        }
        if (message.what == StopSlopAiProtocol.MSG_SHUTDOWN_ACK) {
            synchronized (LOCK) {
                if (message.getData().getLong(StopSlopAiProtocol.KEY_ACTIVATION_ID, -1L)
                        != pendingShutdownId) return;
                recordLifecycle("shutdown_acknowledged");
                shutdownPending = false;
                pendingShutdownId = -1L;
                if (shutdownAckTimeout != null) MAIN.removeCallbacks(shutdownAckTimeout);
                shutdownAckTimeout = null;
                shutdownGeneration++;
                if (status == Status.FAILED_TIMEOUT) {
                    requestAfterShutdown = false;
                    unbindLocked();
                    queueDeleteDrainLocked();
                    return;
                }
                if (requestAfterShutdown && (enabled || preparing)) {
                    requestAfterShutdown = false;
                    sendInitializeLocked();
                } else {
                    requestAfterShutdown = false;
                    setStatus(!Settings.STOP_SLOP_AI_ENABLED.savedValue() || !selectedModelKey.isEmpty()
                            ? Status.OFF : statusWithoutSelection(Utils.getContext()));
                    unbindLocked();
                    queueDeleteDrainLocked();
                }
            }
        }
    }

    private static void requestTimedOut(long requestId) {
        synchronized (LOCK) {
            PendingRequest pending = PENDING_BY_ID.get(requestId);
            if (pending == null) return;
            failLocked("Isolated AI inference timed out; semantic filtering is unavailable");
        }
    }

    private static void serviceDied(String reason) {
        serviceDied(reason, false);
    }

    private static void serviceDied(String reason, boolean processExited) {
        synchronized (LOCK) {
            if (status == Status.FAILED_TIMEOUT || isFailureState(status)) {
                unbindLocked();
                return;
            }
            if (status == Status.OFF || !Settings.STOP_SLOP_AI_ENABLED.savedValue()) {
                recordLifecycle("service_exit_after_off");
                unbindLocked();
                return;
            }
            recordLifecycle(processExited ? "binder_or_process_exit" : "service_failure");
            if (processExited) failLocked(reason, Status.PROCESS_EXITED, false);
            else failLocked(reason);
        }
    }

    private static void failLocked(String reason) {
        failLocked(reason, Status.SERVICE_UNAVAILABLE, false);
    }

    private static void failLocked(String reason, Status failedStatus, boolean requestShutdown) {
        long shutdownActivationId = activeActivationId;
        enabled = false;
        preparing = false;
        failureReason = boundedDiagnostic(reason, 96);
        failureCode = failedStatus.name();
        serviceStage = boundedDiagnostic(reason, 96);
        CACHE.clear();
        CURRENT_REQUESTS.clear();
        clearPendingLocked();
        if (failedStatus == Status.FAILED_TIMEOUT) activeActivationId = ++nextActivationId;
        shutdownPending = requestShutdown && remote != null;
        pendingShutdownId = shutdownPending ? shutdownActivationId : -1L;
        requestAfterShutdown = false;
        setStatus(failedStatus);
        if (shutdownPending) {
            Message shutdown = Message.obtain(null, StopSlopAiProtocol.MSG_SHUTDOWN);
            Bundle data = new Bundle();
            data.putLong(StopSlopAiProtocol.KEY_ACTIVATION_ID, pendingShutdownId);
            shutdown.setData(data);
            shutdown.replyTo = CLIENT;
            try { remote.send(shutdown); } catch (RemoteException ignored) { }
            armShutdownAckTimeoutLocked();
        } else {
            unbindLocked();
        }
        queueDeleteDrainLocked();
    }

    private static void armShutdownAckTimeoutLocked() {
        if (shutdownAckTimeout != null) MAIN.removeCallbacks(shutdownAckTimeout);
        long generation = ++shutdownGeneration;
        shutdownAckTimeout = () -> {
            synchronized (LOCK) {
                if (generation != shutdownGeneration || !shutdownPending) return;
                shutdownPending = false;
                pendingShutdownId = -1L;
                requestAfterShutdown = false;
                shutdownAckTimeout = null;
                if (status != Status.OFF && status != Status.FAILED_TIMEOUT) {
                    enabled = false;
                    preparing = false;
                    failureReason = "Isolated AI service did not acknowledge shutdown";
                    failureCode = Status.SERVICE_UNAVAILABLE.name();
                    setStatus(Status.SERVICE_UNAVAILABLE);
                }
                recoverVerifiedStuckServiceProcessLocked();
                unbindLocked();
                queueDeleteDrainLocked();
            }
        };
        MAIN.postDelayed(shutdownAckTimeout, SHUTDOWN_ACK_TIMEOUT_MS);
    }

    private static void recoverVerifiedStuckServiceProcessLocked() {
        Context context = Utils.getContext();
        int expectedPid = servicePid;
        if (context == null || expectedPid <= 0) {
            recordLifecycle("stuck_service_not_killed_no_pid");
            return;
        }
        String expectedName = context.getPackageName() + ":stopslop_ai";
        int expectedUid = context.getApplicationInfo().uid;
        try {
            ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) throw new IllegalStateException("ActivityManager unavailable");
            List<ActivityManager.RunningAppProcessInfo> running = manager.getRunningAppProcesses();
            if (running != null) for (ActivityManager.RunningAppProcessInfo process : running) {
                if (process.pid == expectedPid && process.uid == expectedUid
                        && expectedName.equals(process.processName)) {
                    recordLifecycle("verified_stuck_service_kill");
                    android.os.Process.killProcess(expectedPid);
                    return;
                }
            }
            recordLifecycle("stuck_service_not_killed_identity_mismatch");
        } catch (RuntimeException unavailable) {
            recordLifecycle("stuck_service_not_killed_verification_failed");
        }
    }

    private static String safeFailureCode(String value) {
        return value != null && value.matches("[A-Z0-9_]{1,48}") ? value : "NONE";
    }

    private static void unbindLocked() {
        if (bound || binding) recordLifecycle("client_unbound");
        Messenger previous = remote;
        remote = null;
        if (remoteBinder != null && deathRecipient != null) {
            try { remoteBinder.unlinkToDeath(deathRecipient, 0); } catch (RuntimeException ignored) { }
        }
        remoteBinder = null;
        deathRecipient = null;
        shutdownPending = false;
        requestAfterShutdown = false;
        pendingShutdownId = -1L;
        if (shutdownAckTimeout != null) MAIN.removeCallbacks(shutdownAckTimeout);
        shutdownAckTimeout = null;
        shutdownGeneration++;
        if (bound || binding) {
            Context context = Utils.getContext();
            try { if (context != null) context.unbindService(CONNECTION); } catch (RuntimeException ignored) { }
        }
        bound = false;
        binding = false;
        bindStartedAtMs = 0L;
        activeActivationId = ++nextActivationId;
        if (previous != null) queueDeleteDrainLocked();
    }

    private static void clearPending() {
        synchronized (LOCK) { clearPendingLocked(); }
    }

    private static void clearPendingLocked() {
        for (PendingRequest pending : PENDING_BY_ID.values()) {
            if (pending.timeout != null) MAIN.removeCallbacks(pending.timeout);
        }
        PENDING_BY_ID.clear();
        PENDING_BY_KEY.clear();
    }

    private static void queueDeleteDrainLocked() {
        if (deleteDrainQueued || PENDING_DELETES.isEmpty() || remote != null || bound || binding) return;
        deleteDrainQueued = true;
        try {
            FILE_IO.execute(() -> {
                while (true) {
                    File directory;
                    synchronized (LOCK) {
                        if (PENDING_DELETES.isEmpty()) {
                            deleteDrainQueued = false;
                            return;
                        }
                        directory = PENDING_DELETES.remove(0);
                    }
                    deleteTree(directory);
                }
            });
        } catch (RuntimeException full) {
            deleteDrainQueued = false;
        }
    }

    private static boolean deleteTree(File file) {
        if (file == null || !file.exists()) return true;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) if (!deleteTree(child)) return false;
        return file.delete();
    }

    private static void setStatus(Status value) {
        if (!isActivationInProgress(value) && activationTimeout != null) {
            MAIN.removeCallbacks(activationTimeout);
            activationTimeout = null;
        }
        if (status == value) return;
        status = value;
        for (WeakReference<StatusListener> reference : STATUS_LISTENERS) {
            StatusListener listener = reference.get();
            if (listener == null) STATUS_LISTENERS.remove(reference);
            else {
                try { listener.onStatusChanged(value); } catch (RuntimeException ignored) { }
            }
        }
    }

    private static Status parseStatus(String value) {
        try { return Status.valueOf(value); } catch (RuntimeException invalid) { return Status.SERVICE_UNAVAILABLE; }
    }

    private static String safeActiveKey(Context context) {
        try { return StopSlopModelManager.activeKey(context); } catch (RuntimeException unavailable) { return ""; }
    }

    private static Status statusWithoutSelection(Context context) {
        if (context == null) return Status.NO_MODEL_SELECTED;
        try {
            if (!StopSlopModelManager.installed(context).isEmpty()) return Status.NO_MODEL_SELECTED;
            return StopSlopModelManager.hasModelFiles(context) ? Status.FAILED_VERIFY : Status.NO_MODEL_SELECTED;
        } catch (RuntimeException unavailable) {
            return Status.SERVICE_UNAVAILABLE;
        }
    }

    private static String failureForUnselected(Status status) {
        if (status == Status.NO_MODEL_SELECTED) return "No model is selected";
        if (status == Status.FAILED_VERIFY) return "Model files exist but selection is invalid or incomplete";
        return "The isolated AI service is unavailable";
    }

    private static String boundedDiagnostic(String value, int limit) {
        if (value == null || value.isEmpty()) return "";
        StringBuilder safe = new StringBuilder(Math.min(limit, value.length()));
        for (int i = 0; i < value.length() && safe.length() < limit; i++) {
            char ch = value.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '-' || ch == '.' || ch == ':' || ch == '/' || ch == ' ') {
                safe.append(ch);
            } else safe.append('_');
        }
        return safe.toString();
    }

    private static String safeDiagnostic(String value) { return boundedDiagnostic(value, 128); }

    private static boolean validSimilarity(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value) && value >= -1f && value <= 1f;
    }

    private static List<String> boundedTopics(List<String> topics) {
        List<String> bounded = new ArrayList<>(Math.min(MAX_TOPICS, topics.size()));
        for (String topic : topics) {
            if (topic == null) continue;
            String value = topic.trim();
            if (value.isEmpty() || value.length() > MAX_TOPIC_CHARS || bounded.contains(value)) continue;
            bounded.add(value);
            if (bounded.size() == MAX_TOPICS) break;
        }
        return Collections.unmodifiableList(bounded);
    }

    private static String digest(String text) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return result.toString();
        } catch (Exception unavailableDigest) {
            return null;
        }
    }

    private static final class PendingRequest {
        final long requestId;
        final String key;
        final Features features;
        final String rulesVersion;
        final float threshold;
        final List<String> topics;
        final long generation;
        final CompletionListener completion;
        Runnable timeout;
        PendingRequest(long requestId, String key, Features features, String rulesVersion,
                float threshold, List<String> topics, long generation, CompletionListener completion) {
            this.requestId = requestId;
            this.key = key;
            this.features = features;
            this.rulesVersion = rulesVersion;
            this.threshold = threshold;
            this.topics = topics;
            this.generation = generation;
            this.completion = completion;
        }
    }

    public interface CompletionListener { void onComplete(CompletedDecision result); }
    public interface StatusListener { void onStatusChanged(Status status); }

    public static final class Features {
        public final String videoId;
        /** Bounded, transient caption text; never persisted or logged. */
        public final String text;
        public final String inputFingerprint;
        private Features(String id, String text, String fingerprint) {
            this.videoId = id; this.text = text; this.inputFingerprint = fingerprint;
        }
    }

    public static final class ClassificationResult {
        public final float similarity;
        public final String modelVersion;
        ClassificationResult(float similarity, String modelVersion) {
            this.similarity = similarity; this.modelVersion = modelVersion;
        }
        boolean isUsable(String expectedVersion) {
            return modelVersion != null && modelVersion.equals(expectedVersion) && validSimilarity(similarity);
        }
    }

    public enum Status {
        OFF, NO_MODEL_SELECTED, STARTING_SERVICE, VERIFYING_PACKAGE, VERIFICATION_COMPLETE, CREATING_ONNX_SESSIONS,
        RUNNING_PROBE, READY, FAILED_VERIFY, FAILED_INITIALIZATION, FAILED_TIMEOUT, SERVICE_UNAVAILABLE, PROCESS_EXITED
    }
    public enum Outcome { KEEP, BLOCK, UNKNOWN }

    public static final class FilterDecision {
        public final Outcome outcome;
        public final float similarity;
        public final String modelVersion;
        private FilterDecision(Outcome outcome, float similarity, String version) {
            this.outcome = outcome; this.similarity = similarity; this.modelVersion = version;
        }
        public static FilterDecision unknown() { return new FilterDecision(Outcome.UNKNOWN, 0f, null); }
        static FilterDecision from(ClassificationResult result, float threshold) {
            if (result == null || !result.isUsable(result.modelVersion)) return unknown();
            return new FilterDecision(result.similarity >= threshold ? Outcome.BLOCK : Outcome.KEEP,
                    result.similarity, result.modelVersion);
        }
    }

    public static final class CompletedDecision {
        public final String videoId, inputFingerprint;
        public final FilterDecision decision;
        private CompletedDecision(String id, String fingerprint, FilterDecision decision) {
            this.videoId = id; this.inputFingerprint = fingerprint; this.decision = decision;
        }
    }

    private static final class ResultCache {
        private final LinkedHashMap<String, ClassificationResult> entries =
                new LinkedHashMap<String, ClassificationResult>(16, 0.75f, true) {
                    @Override protected boolean removeEldestEntry(Map.Entry<String, ClassificationResult> eldest) {
                        return size() > MAX_CACHE_ENTRIES;
                    }
                };
        synchronized ClassificationResult get(String key) { return entries.get(key); }
        synchronized void put(String key, ClassificationResult value) { entries.put(key, value); }
        synchronized void clear() { entries.clear(); }
    }

    private static final class CurrentRequests {
        private final LinkedHashMap<String, String> entries =
                new LinkedHashMap<String, String>(16, 0.75f, true) {
                    @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                        return size() > MAX_CACHE_ENTRIES;
                    }
                };
        synchronized void remember(String id, String requestKey) { entries.put(id, requestKey); }
        synchronized boolean isCurrent(String id, String requestKey) { return requestKey.equals(entries.get(id)); }
        synchronized void clear() { entries.clear(); }
    }
}
