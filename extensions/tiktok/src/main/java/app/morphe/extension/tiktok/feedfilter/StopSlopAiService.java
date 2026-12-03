/*
 * Copyright 2026 Hushfeed contributors
 * https://github.com/SysAdminDoc/hushfeed
 *
 * Built on icysymmetra/tiktok-patches-for-morphe (GPL-3.0).
 */
package app.morphe.extension.tiktok.feedfilter;

import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.RemoteException;

import ai.onnxruntime.OrtException;
import app.morphe.extension.tiktok.settings.Settings;

import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * ONNX lives only in the manifest-declared :stopslop_ai process. All inbound IPC is queued on
 * one low-priority handler thread; the host process only sends bounded text and receives results.
 */
public final class StopSlopAiService extends Service {
    private static final int MSG_INITIALIZE = StopSlopAiProtocol.MSG_INITIALIZE;
    private static final int MSG_SET_ENABLED = StopSlopAiProtocol.MSG_SET_ENABLED;
    private static final int MSG_CLASSIFY = StopSlopAiProtocol.MSG_CLASSIFY;
    private static final int MSG_SHUTDOWN = StopSlopAiProtocol.MSG_SHUTDOWN;
    private static final int MSG_STATUS = StopSlopAiProtocol.MSG_STATUS;
    private static final int MSG_RESULT = StopSlopAiProtocol.MSG_RESULT;
    private static final int MSG_SHUTDOWN_ACK = StopSlopAiProtocol.MSG_SHUTDOWN_ACK;

    private static final String KEY_REQUEST_ID = StopSlopAiProtocol.KEY_REQUEST_ID;
    private static final String KEY_RULES_VERSION = StopSlopAiProtocol.KEY_RULES_VERSION;
    private static final String KEY_THRESHOLD = StopSlopAiProtocol.KEY_THRESHOLD;
    private static final String KEY_TEXT = StopSlopAiProtocol.KEY_TEXT;
    private static final String KEY_TOPICS = StopSlopAiProtocol.KEY_TOPICS;
    private static final String KEY_STATUS = StopSlopAiProtocol.KEY_STATUS;
    private static final String KEY_FAILURE = StopSlopAiProtocol.KEY_FAILURE;
    private static final String KEY_FAILURE_CODE = StopSlopAiProtocol.KEY_FAILURE_CODE;
    private static final String KEY_PHASE = StopSlopAiProtocol.KEY_PHASE;
    private static final String KEY_MODEL = StopSlopAiProtocol.KEY_MODEL;
    private static final String KEY_REVISION = StopSlopAiProtocol.KEY_REVISION;
    private static final String KEY_SELECTED_MODEL = StopSlopAiProtocol.KEY_SELECTED_MODEL;
    private static final String KEY_SELECTED_REVISION = StopSlopAiProtocol.KEY_SELECTED_REVISION;
    private static final String KEY_SIMILARITY = StopSlopAiProtocol.KEY_SIMILARITY;
    private static final String KEY_INFERENCE_MS = StopSlopAiProtocol.KEY_INFERENCE_MS;
    private static final String KEY_PROCESS = StopSlopAiProtocol.KEY_PROCESS;
    private static final String KEY_PID = StopSlopAiProtocol.KEY_PID;
    private static final String KEY_ABI = StopSlopAiProtocol.KEY_ABI;
    private static final String KEY_API = StopSlopAiProtocol.KEY_API;
    private static final String KEY_ORT = StopSlopAiProtocol.KEY_ORT;
    private static final String KEY_INIT_MS = StopSlopAiProtocol.KEY_INIT_MS;
    private static final String KEY_LAST_INFERENCE_MS = StopSlopAiProtocol.KEY_LAST_INFERENCE_MS;
    private static final String KEY_PSS_KB = StopSlopAiProtocol.KEY_PSS_KB;
    private static final String KEY_VERIFY_BYTES = StopSlopAiProtocol.KEY_VERIFY_BYTES;
    private static final String KEY_VERIFY_TOTAL_BYTES = StopSlopAiProtocol.KEY_VERIFY_TOTAL_BYTES;

    private static final int MAX_TEXT_CHARS = 2048;
    private static final int MAX_TOPICS = 16;
    private static final int MAX_TOPIC_CHARS = 128;
    private static final int MAX_ACCEPTED_REQUESTS = 8;
    private static final String ORT_VERSION = "1.20.0";
    private static final long VERIFY_TIMEOUT_MS = 45_000L;
    private static final String STATE_OFF = "OFF";
    private static final String STATE_NO_MODEL = "NO_MODEL_SELECTED";
    private static final String STATE_VERIFYING = "VERIFYING_PACKAGE";
    private static final String STATE_VERIFICATION_COMPLETE = "VERIFICATION_COMPLETE";
    private static final String STATE_CREATING_SESSIONS = "CREATING_ONNX_SESSIONS";
    private static final String STATE_RUNNING_PROBE = "RUNNING_PROBE";
    private static final String STATE_READY = "READY";
    private static final String STATE_FAILED_VERIFY = "FAILED_VERIFY";
    private static final String STATE_FAILED_INITIALIZATION = "FAILED_INITIALIZATION";
    private static final String STATE_FAILED_TIMEOUT = "FAILED_TIMEOUT";
    private static final String STATE_SERVICE_UNAVAILABLE = "SERVICE_UNAVAILABLE";

    private HandlerThread worker;
    private Handler workerHandler;
    private Messenger messenger;
    private ThreadPoolExecutor verificationExecutor;
    private Future<?> verificationFuture;
    private StopSlopModelManager.Verification verification;
    private Runnable verificationTimeout;
    private long initializationGeneration;
    private long initializationStartedMs;
    private String verifyingModelKey = "";
    private String verifyingRevision = "";
    private volatile long verificationBytes;
    private volatile long verificationTotalBytes;
    private volatile long verificationPackageBytes;
    private volatile long verificationPackageTotalBytes;
    private Messenger initializationReply;
    private Messenger lastClient;
    private long activationId;
    private volatile OnnxE5SemanticProvider provider;
    private volatile String modelKey = "";
    private volatile String modelRevision = "";
    private volatile String status = STATE_OFF;
    private volatile String failure = "";
    private volatile String failureCode = "";
    private volatile String stage = "idle";
    private volatile boolean semanticEnabled;
    private volatile long initDurationMs;
    private volatile long lastInferenceDurationMs;
    private int queuedRequests;

    @Override public void onCreate() {
        super.onCreate();
        worker = new HandlerThread("StopSlop-isolated-inference", Process.THREAD_PRIORITY_BACKGROUND);
        worker.start();
        workerHandler = new Handler(worker.getLooper());
        messenger = new Messenger(new Handler(worker.getLooper(), this::handleMessage));
        verificationExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), task -> {
                    Thread thread = new Thread(task, "StopSlop-model-verification");
                    thread.setPriority(Thread.MIN_PRIORITY);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Override public IBinder onBind(Intent intent) { return messenger.getBinder(); }

    private boolean handleMessage(Message message) {
        switch (message.what) {
            case MSG_INITIALIZE:
                Bundle selection = message.getData();
                initialize(message.arg1 != 0,
                        selection.getString(KEY_SELECTED_MODEL, ""),
                        selection.getString(KEY_SELECTED_REVISION, ""),
                        selection.getLong(StopSlopAiProtocol.KEY_ACTIVATION_ID, -1L), message.replyTo);
                return true;
            case MSG_SET_ENABLED:
                semanticEnabled = message.arg1 != 0 && Settings.STOP_SLOP_AI_ENABLED.savedValue()
                        && Settings.STOP_SLOP_TOPIC_SEMANTIC_ENABLED.savedValue()
                        && provider != null && provider.isReady();
                failure = semanticEnabled ? "" : failure;
                failureCode = semanticEnabled ? "" : failureCode;
                status = semanticEnabled ? STATE_READY : provider == null ? STATE_OFF : STATE_READY;
                stage = semanticEnabled ? "active" : "prepared";
                sendStatus(message.replyTo);
                return true;
            case MSG_CLASSIFY:
                classify(message);
                return true;
            case MSG_SHUTDOWN:
                shutdown(message.replyTo, message.getData().getLong(
                        StopSlopAiProtocol.KEY_ACTIVATION_ID, -1L));
                return true;
            default:
                return false;
        }
    }

    private void initialize(boolean enableAfterReady, String requestedKey,
            String requestedRevision, long requestedActivationId, Messenger replyTo) {
        cancelVerification();
        final long generation = ++initializationGeneration;
        activationId = requestedActivationId;
        initializationStartedMs = android.os.SystemClock.elapsedRealtime();
        semanticEnabled = false;
        failure = "";
        failureCode = "";
        status = STATE_VERIFYING;
        stage = "verifying selected package";
        verifyingModelKey = requestedKey == null ? "" : requestedKey;
        verifyingRevision = requestedRevision == null ? "" : requestedRevision;
        verificationBytes = 0L;
        verificationTotalBytes = 0L;
        verificationPackageBytes = 0L;
        verificationPackageTotalBytes = 0L;
        initializationReply = replyTo;
        lastClient = replyTo;
        initDurationMs = 0L;
        sendStatus(replyTo);
        String expectedProcess = getPackageName() + ":stopslop_ai";
        if (!expectedProcess.equals(processName())) {
            finishVerificationFailure(generation, "AI_PROCESS_BOUNDARY_INVALID",
                    "Isolated AI process is not available", "process boundary verification", STATE_SERVICE_UNAVAILABLE);
            return;
        }
        if (!Settings.STOP_SLOP_AI_ENABLED.savedValue()
                || !Settings.STOP_SLOP_TOPIC_SEMANTIC_ENABLED.savedValue()) {
            finishVerificationFailure(generation, "AI_FEATURE_DISABLED",
                    "AI processing or Semantic Topic Filter is off", "AI processing is off", STATE_OFF);
            return;
        }
        if (requestedKey == null || requestedKey.isEmpty()) {
            finishVerificationFailure(generation, "MODEL_NOT_SELECTED", "No model is selected",
                    "model selection", STATE_NO_MODEL);
            return;
        }
        verification = new StopSlopModelManager.Verification(VERIFY_TIMEOUT_MS);
        final StopSlopModelManager.Verification token = verification;
        verificationTimeout = () -> {
            if (generation != initializationGeneration || !STATE_VERIFYING.equals(status)) return;
            token.cancel();
            if (verificationFuture != null) verificationFuture.cancel(true);
            finishVerificationFailure(generation, "MODEL_VERIFY_TIMEOUT",
                    "Model verification exceeded its time limit", "model verification timed out", STATE_FAILED_TIMEOUT);
        };
        workerHandler.postDelayed(verificationTimeout, VERIFY_TIMEOUT_MS);
        try {
            verificationFuture = verificationExecutor.submit(() -> {
                StopSlopModelManager.Model model = null;
                Exception problem = null;
                try {
                    model = StopSlopModelManager.verifiedModel(this, requestedKey, requestedRevision,
                            token, (progress, fileBytes, fileTotal, packageBytes, packageTotal) -> workerHandler.post(() -> {
                                if (generation != initializationGeneration || token != verification) return;
                                stage = progress;
                                verificationBytes = fileBytes;
                                verificationTotalBytes = fileTotal;
                                verificationPackageBytes = packageBytes;
                                verificationPackageTotalBytes = packageTotal;
                                sendStatus(initializationReply);
                            }));
                } catch (Exception failure) { problem = failure; }
                final StopSlopModelManager.Model verified = model;
                final Exception error = problem;
                workerHandler.post(() -> onVerificationComplete(generation, enableAfterReady, verified, error));
            });
        } catch (RuntimeException rejected) {
            finishVerificationFailure(generation, "MODEL_VERIFY_BUSY",
                    "Model verifier is unavailable", "model verification", STATE_FAILED_VERIFY);
        }
    }

    private void onVerificationComplete(long generation, boolean enableAfterReady,
            StopSlopModelManager.Model model, Exception error) {
        if (generation != initializationGeneration || !STATE_VERIFYING.equals(status)) return;
        clearVerificationDeadline();
        verification = null;
        verificationFuture = null;
        if (error != null || model == null) {
            String code = error instanceof StopSlopModelManager.ModelVerificationException
                    ? ((StopSlopModelManager.ModelVerificationException) error).code : "MODEL_VERIFY_FAILED";
            String message = error == null ? "Selected model could not be verified"
                    : error.getMessage();
            finishVerificationFailure(generation, code, message == null ? "Selected model could not be verified" : message,
                    "model verification failed", STATE_FAILED_VERIFY);
            return;
        }
        status = STATE_VERIFICATION_COMPLETE;
        stage = "package verification complete";
        sendStatus(initializationReply);
        verifyingModelKey = "";
        verifyingRevision = "";
        if (provider != null && provider.isReady() && model.key().equals(modelKey)
                && model.revision.equals(modelRevision)) {
            semanticEnabled = enableAfterReady;
            status = STATE_READY;
            stage = enableAfterReady ? "active" : "prepared";
            finishInitialization();
            return;
        }
        closeProvider();
        status = STATE_CREATING_SESSIONS;
        stage = "creating ONNX sessions";
        sendStatus(initializationReply);
        OnnxE5SemanticProvider candidate = null;
        try {
            candidate = new OnnxE5SemanticProvider(model);
            candidate.initialize(() -> {
                status = STATE_RUNNING_PROBE;
                stage = "running tokenizer and model probe";
                sendStatus(initializationReply);
            });
            if (!candidate.isReady()) throw new IOException("Embedding probe did not complete");
            provider = candidate;
            candidate = null;
            modelKey = model.key();
            modelRevision = model.revision;
            semanticEnabled = enableAfterReady;
            status = STATE_READY;
            stage = enableAfterReady ? "active" : "prepared";
            failure = "";
            failureCode = "";
        } catch (OutOfMemoryError lowMemory) {
            failure = "Low memory while creating ONNX sessions";
            failureCode = "ONNX_LOW_MEMORY";
            status = STATE_FAILED_INITIALIZATION;
            stage = "model initialization";
            closeCandidate(candidate);
        } catch (Exception | LinkageError unavailable) {
            failure = failureCategory(unavailable);
            failureCode = "ONNX_INITIALIZATION_FAILED";
            status = STATE_FAILED_INITIALIZATION;
            stage = "model initialization";
            closeCandidate(candidate);
        }
        finishInitialization();
    }

    private void finishVerificationFailure(long generation, String code, String message,
            String failureStage, String failureStatus) {
        if (generation != initializationGeneration) return;
        clearVerificationDeadline();
        verification = null;
        verificationFuture = null;
        semanticEnabled = false;
        failureCode = code == null ? "MODEL_VERIFY_FAILED" : code;
        failure = message == null ? "Selected model could not be verified" : message;
        status = failureStatus;
        stage = failureStage;
        verifyingModelKey = "";
        verifyingRevision = "";
        closeProvider();
        finishInitialization();
    }

    private void finishInitialization() {
        initDurationMs = Math.max(0L, android.os.SystemClock.elapsedRealtime() - initializationStartedMs);
        sendStatus(initializationReply);
        initializationReply = null;
    }

    private void clearVerificationDeadline() {
        if (verificationTimeout != null && workerHandler != null) workerHandler.removeCallbacks(verificationTimeout);
        verificationTimeout = null;
    }

    private void cancelVerification() {
        clearVerificationDeadline();
        if (verification != null) verification.cancel();
        if (verificationFuture != null) verificationFuture.cancel(true);
        verification = null;
        verificationFuture = null;
    }

    private void classify(Message message) {
        Messenger replyTo = message.replyTo;
        if (replyTo == null) return;
        Bundle data = message.getData();
        long requestId = data.getLong(KEY_REQUEST_ID, -1L);
        if (requestId < 0L || !semanticEnabled || provider == null || !provider.isReady()) {
            sendUnknownResult(replyTo, requestId);
            return;
        }
        if (queuedRequests >= MAX_ACCEPTED_REQUESTS) {
            sendUnknownResult(replyTo, requestId);
            return;
        }
        queuedRequests++;
        long started = android.os.SystemClock.elapsedRealtime();
        try {
            String text = data.getString(KEY_TEXT, "");
            ArrayList<String> topics = data.getStringArrayList(KEY_TOPICS);
            float threshold = data.getFloat(KEY_THRESHOLD, Float.NaN);
            if (text.isEmpty() || text.length() > MAX_TEXT_CHARS || topics == null
                    || topics.isEmpty() || topics.size() > MAX_TOPICS
                    || Float.isNaN(threshold) || Float.isInfinite(threshold)
                    || threshold < 0.50f || threshold > 0.98f) {
                sendUnknownResult(replyTo, requestId);
                return;
            }
            List<String> safeTopics = new ArrayList<>(topics.size());
            for (String topic : topics) {
                if (topic == null || topic.trim().isEmpty() || topic.length() > MAX_TOPIC_CHARS) {
                    sendUnknownResult(replyTo, requestId);
                    return;
                }
                safeTopics.add(topic);
            }
            float similarity = provider.classify(text, safeTopics);
            if (Float.isNaN(similarity) || Float.isInfinite(similarity)
                    || similarity < -1f || similarity > 1f) {
                sendUnknownResult(replyTo, requestId);
                return;
            }
            lastInferenceDurationMs = Math.max(0L, android.os.SystemClock.elapsedRealtime() - started);
            stage = "active";
            Message result = Message.obtain(null, MSG_RESULT);
            Bundle response = new Bundle();
            response.putLong(KEY_REQUEST_ID, requestId);
            response.putFloat(KEY_SIMILARITY, similarity);
            response.putString(KEY_MODEL, modelKey);
            response.putString(KEY_REVISION, modelRevision);
            response.putLong(KEY_INFERENCE_MS, lastInferenceDurationMs);
            result.setData(response);
            try { replyTo.send(result); } catch (RemoteException ignored) { }
        } catch (OutOfMemoryError lowMemory) {
            failInference("Low memory during semantic inference", replyTo);
            sendUnknownResult(replyTo, requestId);
        } catch (Exception | LinkageError unavailable) {
            failInference(failureCategory(unavailable), replyTo);
            sendUnknownResult(replyTo, requestId);
        } finally {
            queuedRequests = Math.max(0, queuedRequests - 1);
        }
    }

    private void failInference(String reason, Messenger replyTo) {
        semanticEnabled = false;
        status = STATE_SERVICE_UNAVAILABLE;
        failure = reason;
        failureCode = "ONNX_INFERENCE_FAILED";
        stage = "inference";
        closeProvider();
        sendStatus(replyTo);
    }

    private void sendUnknownResult(Messenger target, long requestId) {
        if (target == null || requestId < 0L) return;
        Message result = Message.obtain(null, MSG_RESULT);
        Bundle response = new Bundle();
        response.putLong(KEY_REQUEST_ID, requestId);
        response.putFloat(KEY_SIMILARITY, Float.NaN);
        response.putString(KEY_MODEL, modelKey);
        response.putString(KEY_REVISION, modelRevision);
        response.putLong(KEY_INFERENCE_MS, 0L);
        result.setData(response);
        try { target.send(result); } catch (RemoteException ignored) { }
    }

    private void sendStatus(Messenger target) {
        if (target == null) return;
        Message update = Message.obtain(null, MSG_STATUS);
        Bundle state = new Bundle();
        state.putString(KEY_STATUS, status);
        state.putString(KEY_FAILURE, failure);
        state.putString(KEY_FAILURE_CODE, failureCode);
        state.putString(KEY_PHASE, stage);
        state.putString(KEY_MODEL, verifyingModelKey.isEmpty() ? modelKey : verifyingModelKey);
        state.putString(KEY_REVISION, verifyingRevision.isEmpty() ? modelRevision : verifyingRevision);
        state.putLong(KEY_INIT_MS, initDurationMs);
        state.putLong(KEY_LAST_INFERENCE_MS, lastInferenceDurationMs);
        state.putString(KEY_PROCESS, processName());
        state.putInt(KEY_PID, Process.myPid());
        state.putString(KEY_ABI, Build.SUPPORTED_ABIS.length == 0 ? "unknown" : Build.SUPPORTED_ABIS[0]);
        state.putInt(KEY_API, Build.VERSION.SDK_INT);
        state.putString(KEY_ORT, ORT_VERSION);
        Debug.MemoryInfo memory = new Debug.MemoryInfo();
        Debug.getMemoryInfo(memory);
        state.putInt(KEY_PSS_KB, memory.getTotalPss());
        state.putLong(KEY_VERIFY_BYTES, verificationBytes);
        state.putLong(KEY_VERIFY_TOTAL_BYTES, verificationTotalBytes);
        state.putLong(StopSlopAiProtocol.KEY_VERIFY_FILE_BYTES, verificationBytes);
        state.putLong(StopSlopAiProtocol.KEY_VERIFY_FILE_TOTAL_BYTES, verificationTotalBytes);
        state.putLong(StopSlopAiProtocol.KEY_VERIFY_PACKAGE_BYTES, verificationPackageBytes);
        state.putLong(StopSlopAiProtocol.KEY_VERIFY_PACKAGE_TOTAL_BYTES, verificationPackageTotalBytes);
        state.putLong(StopSlopAiProtocol.KEY_ACTIVATION_ID, activationId);
        update.setData(state);
        try { target.send(update); } catch (RemoteException ignored) { }
    }

    private void shutdown(Messenger target, long requestedActivationId) {
        if (requestedActivationId != activationId) {
            sendShutdownAck(target, requestedActivationId);
            return;
        }
        initializationGeneration++;
        cancelVerification();
        verifyingModelKey = "";
        verifyingRevision = "";
        initializationReply = null;
        semanticEnabled = false;
        closeProvider();
        status = STATE_OFF;
        failure = "";
        failureCode = "";
        stage = "stopped";
        sendStatus(target);
        sendShutdownAck(target, requestedActivationId);
    }

    private static void sendShutdownAck(Messenger target, long requestedActivationId) {
        if (target == null) return;
        Message ack = Message.obtain(null, MSG_SHUTDOWN_ACK);
        Bundle data = new Bundle();
        data.putLong(StopSlopAiProtocol.KEY_ACTIVATION_ID, requestedActivationId);
        ack.setData(data);
        try { target.send(ack); } catch (RemoteException ignored) { }
    }

    private void closeProvider() {
        OnnxE5SemanticProvider old = provider;
        provider = null;
        modelKey = "";
        modelRevision = "";
        if (old != null) closeCandidate(old);
    }

    private static void closeCandidate(OnnxE5SemanticProvider candidate) {
        if (candidate == null) return;
        try { candidate.close(); } catch (Exception | LinkageError ignored) { }
    }

    private static String failureCategory(Throwable failure) {
        if (failure instanceof LinkageError) return "Native ONNX runtime or ABI could not load";
        if (failure instanceof IOException) return "Model files or tensor contract are invalid";
        if (failure instanceof OrtException) return "ONNX Runtime could not execute the selected model";
        if (failure instanceof SecurityException) return "Android denied access to the selected model files";
        String name = failure == null ? "" : failure.getClass().getSimpleName();
        if (name.isEmpty()) return "ONNX Runtime operation failed";
        return name.length() > 48 ? name.substring(0, 48) : name;
    }

    private static String processName() {
        try (FileInputStream input = new FileInputStream("/proc/" + Process.myPid() + "/cmdline")) {
            StringBuilder name = new StringBuilder();
            int value;
            while ((value = input.read()) > 0) name.append((char) value);
            return name.length() == 0 ? "unknown" : name.toString();
        } catch (IOException unavailable) {
            return "unknown";
        }
    }

    @Override public void onDestroy() {
        if (!STATE_OFF.equals(status) && lastClient != null) {
            status = STATE_SERVICE_UNAVAILABLE;
            failure = "Isolated AI service was destroyed";
            failureCode = "SERVICE_DESTROYED";
            stage = "service destroyed";
            sendStatus(lastClient);
        }
        initializationGeneration++;
        cancelVerification();
        semanticEnabled = false;
        closeProvider();
        if (verificationExecutor != null) verificationExecutor.shutdownNow();
        if (worker != null) worker.quitSafely();
        super.onDestroy();
    }
}
