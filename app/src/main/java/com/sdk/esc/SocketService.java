package com.sdk.esc;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.TextureView;

import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.net.URISyntaxException;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import io.socket.client.Ack;
import io.socket.client.IO;
import io.socket.client.Manager;
import io.socket.client.Socket;

/**
 * Socket presence cho Device Manager — join machine-app + machine room (giống Lite/mlite).
 * Product cố định: mono; platform: android.
 * Control Page: live view + remote ISO/exposure/khung/ảnh phụ/chụp/in.
 */
public class SocketService {
    private static final String TAG = "SocketService";
    private static final String APP_PRODUCT = "mono";
    private static final long SOCKET_REBUILD_AFTER_DISCONNECT_MS = 60_000L;

    private static SocketService instance;
    private volatile Socket socket;
    private volatile Socket evfSocket;
    private volatile boolean lastCameraConnected;
    private volatile boolean deviceMgmtEvfMirror;
    private String lastBatterySignature = "";
    private android.content.Context appContext;
    private String boundSocketUrl;
    private String boundEvfSocketUrl;
    private volatile String joinedEvfMachineRoomId;
    private volatile String joinedEvfProduct;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService stateEmitExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mono-control-state");
        t.setDaemon(true);
        return t;
    });

    private String pendingMachineRoomId;
    private String pendingMachineAppRoomId;
    private String pendingAppPlatform;
    private String pendingAppProduct;
    private String pendingUserToken;

    private FrontCameraEvfStreamer evfStreamer;
    private volatile boolean evfWanted;
    private WeakReference<TextureView> previewTextureRef = new WeakReference<>(null);
    private WeakReference<ControlPageCommandHost> commandHostRef = new WeakReference<>(null);
    private Runnable evfTeardownRunnable;
    private Runnable evfStopStreamingRunnable;
    private final Runnable evfAttachRetry = new Runnable() {
        @Override public void run() {
            if (evfWanted && (evfStreamer == null || !evfStreamer.isRunning())) {
                startEvfStreaming();
            }
        }
    };
    private final Runnable evfWarmupRestart = new Runnable() {
        @Override public void run() {
            if (!evfWanted) return;
            try {
                if (evfStreamer != null && evfStreamer.isRunning()) evfStreamer.stop();
            } catch (Exception ignored) { }
            startEvfStreaming();
        }
    };
    private final AtomicInteger evfEmitGate = new AtomicInteger(0);
    private final AtomicInteger micEmitGate = new AtomicInteger(0);
    private final AtomicLong evfTransportGeneration = new AtomicLong(0L);
    private final AtomicLong micTransportGeneration = new AtomicLong(0L);
    private volatile long evfCooldownUntilMs = 0L;
    private volatile long evfLastAckMs = System.currentTimeMillis();
    private volatile boolean evfSocketFramesPaused;
    private volatile long evfSocketFramesPausedAtMs;
    private volatile boolean evfPingWaiting;
    private volatile long evfPingSentAtMs;
    private volatile long evfLastPingAckAtMs;
    private volatile long evfConnectAttemptStartedAtMs;
    private volatile long evfDisconnectedSinceMs;
    private volatile boolean evfSocketWatchStarted;
    private final ScheduledExecutorService evfSocketExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "Mono-EvfSocketWatchdog");
        t.setDaemon(true);
        return t;
    });
    private static final long EVF_HEALTH_PING_INTERVAL_MS = 8_000L;
    private static final long EVF_HEALTH_PING_TIMEOUT_MS = 18_000L;
    private static final long EVF_CONNECT_ATTEMPT_TIMEOUT_MS = 20_000L;
    private static final long EVF_RECONNECT_WINDOW_MS = 60_000L;
    private static final long EVF_RECONNECT_PROGRESS_TIMEOUT_MS = 60_000L;
    private static final int EVF_MIC_SOCKET_MAX_INFLIGHT = 3;
    private static final long EVF_MIC_SOCKET_ACK_TIMEOUT_MS = 400L;
    private volatile boolean wantConnected = false;
    private volatile boolean pingWaiting = false;
    private long pingSentAt = 0L;
    /** Thời điểm gần nhất server xác nhận socket bằng app-socket-ping. */
    private volatile long lastAppPingAckAtMs = 0L;
    private static final long SOCKET_HEALTH_STALE_MS = 30_000L;
    private volatile long disconnectedSinceMs = 0L;
    private volatile int missedAppPingCount = 0;
    private final Runnable connWatchRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                ensureLiveSocket();
                if (socket != null && socket.connected()) {
                    JSONObject battery = new JSONObject();
                    DeviceBatteryStatus.apply(appContext, battery);
                    String signature = battery.toString();
                    if (!signature.equals(lastBatterySignature)) {
                        emitCameraSettingsForControlPage(lastCameraConnected);
                        lastBatterySignature = signature;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "conn watch: " + e.getMessage());
            }
            mainHandler.postDelayed(this, 8000);
        }
    };

    /**
     * GetRealTimeStatus (USB) không được chạy trên main — sẽ đứng preview/app từng nhịp.
     * Cache + poll trên background thread.
     */
    private static final long PRINTER_STATUS_POLL_MS = 5000L;
    private HandlerThread printerIoThread;
    private Handler printerIoHandler;
    private volatile MonoPrinterStatusHelper.Snapshot cachedPrinter =
            new MonoPrinterStatusHelper.Snapshot(false, "Disconnected", false);
    private volatile String lastEmittedPrinterKey = "";
    private final Runnable printerStatusPollRunnable = new Runnable() {
        @Override
        public void run() {
            refreshPrinterCacheAndEmitIfChanged(false);
            Handler h = printerIoHandler;
            if (h != null) {
                h.postDelayed(this, PRINTER_STATUS_POLL_MS);
            }
        }
    };

    private SocketService() {
        ensureSocket();
    }

    public static synchronized SocketService getInstance() {
        if (instance == null) {
            instance = new SocketService();
        }
        return instance;
    }

    private synchronized void ensureSocket() {
        String url = ApiConfig.getBaseUrl();
        if (socket != null && url.equals(boundSocketUrl)) {
            return;
        }
        try {
            if (socket != null) {
                try {
                    socket.off();
                    socket.disconnect();
                } catch (Exception ignored) {
                }
            }
            IO.Options opts = new IO.Options();
            opts.forceNew = true;
            opts.reconnection = true;
            opts.reconnectionAttempts = Integer.MAX_VALUE;
            opts.timeout = 15000;
            opts.reconnectionDelay = 4000;
            opts.reconnectionDelayMax = 20000;
            opts.randomizationFactor = 0.25;
            opts.transports = new String[]{"polling", "websocket"};
            opts.upgrade = true;
            socket = IO.socket(url, opts);
            lastAppPingAckAtMs = 0L;
            boundSocketUrl = url;
            setupListeners();
            setupSocketManagerListeners(socket.io());
            mainHandler.removeCallbacks(connWatchRunnable);
            mainHandler.postDelayed(connWatchRunnable, 8000);
            startEvfSocketWatchdog();
            Log.d(TAG, "Socket bound to " + url);
        } catch (URISyntaxException e) {
            Log.e(TAG, "Socket init error", e);
        }
    }

    private void setupSocketManagerListeners(Manager manager) {
        if (manager == null) return;
        manager.on(Manager.EVENT_RECONNECT_ATTEMPT, args -> {
            Object attempt = args != null && args.length > 0 ? args[0] : "?";
            Log.w(TAG, "Socket.IO reconnect attempt=" + attempt);
        });
        manager.on(Manager.EVENT_RECONNECT_ERROR, args -> {
            Object error = args != null && args.length > 0 ? args[0] : "unknown";
            Log.e(TAG, "Socket.IO reconnect error: " + error);
        });
        manager.on(Manager.EVENT_RECONNECT_FAILED, args ->
                Log.e(TAG, "Socket.IO reconnection attempts exhausted"));
        manager.on(Manager.EVENT_RECONNECT, args ->
                Log.i(TAG, "Socket.IO manager reconnected"));
        manager.on(Manager.EVENT_ERROR, args -> {
            Object error = args != null && args.length > 0 ? args[0] : "unknown";
            Log.e(TAG, "Socket.IO manager error: " + error);
        });
    }

    /** EVF has its own Engine.IO manager so media congestion cannot rebuild app control. */
    private synchronized void ensureEvfSocket() {
        String url = ApiConfig.getBaseUrl();
        if (evfSocket != null && url.equals(boundEvfSocketUrl)) return;
        try {
            Socket previous = evfSocket;
            evfSocket = null;
            boundEvfSocketUrl = null;
            if (previous != null) {
                try {
                    previous.off();
                    previous.disconnect();
                } catch (Exception ignored) {
                }
            }

            IO.Options opts = new IO.Options();
            opts.forceNew = true;
            opts.reconnection = true;
            opts.reconnectionAttempts = Integer.MAX_VALUE;
            opts.timeout = 15000;
            opts.reconnectionDelay = 4000;
            opts.reconnectionDelayMax = 20000;
            opts.randomizationFactor = 0.25;
            opts.transports = new String[]{"polling", "websocket"};
            opts.upgrade = true;
            evfSocket = IO.socket(url, opts);
            boundEvfSocketUrl = url;
            resetEvfTransportState("socket-instance-created");
            setupEvfListeners(evfSocket);
            setupEvfSocketManagerListeners(evfSocket, evfSocket.io());
            Log.d(TAG, "EVF Socket.IO initialized on separate transport: " + url);
        } catch (URISyntaxException e) {
            Log.e(TAG, "EVF socket init error", e);
        } catch (Exception e) {
            Log.e(TAG, "EVF socket initialization error", e);
        }
    }

    private void setupEvfSocketManagerListeners(Socket owner, Manager manager) {
        if (manager == null) return;
        manager.on(Manager.EVENT_RECONNECT_ATTEMPT, args -> {
            if (evfSocket != owner) return;
            evfConnectAttemptStartedAtMs = System.currentTimeMillis();
            Object attempt = args != null && args.length > 0 ? args[0] : "?";
            Log.w(TAG, "EVF Socket.IO reconnect attempt=" + attempt);
        });
        manager.on(Manager.EVENT_RECONNECT_ERROR, args -> {
            if (evfSocket != owner) return;
            Object error = args != null && args.length > 0 ? args[0] : "unknown";
            Log.e(TAG, "EVF Socket.IO reconnect error: " + error);
        });
        manager.on(Manager.EVENT_RECONNECT_FAILED, args -> {
            if (evfSocket != owner) return;
            evfConnectAttemptStartedAtMs = 0L;
            Log.e(TAG, "EVF Socket.IO reconnection attempts exhausted");
        });
        manager.on(Manager.EVENT_ERROR, args -> {
            if (evfSocket != owner) return;
            Object error = args != null && args.length > 0 ? args[0] : "unknown";
            Log.e(TAG, "EVF Socket.IO manager error: " + error);
        });
    }

    private void resetEvfTransportState(String reason) {
        evfPingWaiting = false;
        evfPingSentAtMs = 0L;
        evfLastPingAckAtMs = 0L;
        evfConnectAttemptStartedAtMs = 0L;
        evfDisconnectedSinceMs = System.currentTimeMillis();
        joinedEvfMachineRoomId = null;
        joinedEvfProduct = null;
        evfTransportGeneration.incrementAndGet();
        evfEmitGate.set(0);
        micTransportGeneration.incrementAndGet();
        micEmitGate.set(0);
        evfSocketFramesPaused = true;
        evfSocketFramesPausedAtMs = System.currentTimeMillis();
        Log.d(TAG, "EVF transport reset: " + reason);
    }

    private synchronized void connectEvfSocketIfWanted() {
        if (!wantConnected || pendingMachineAppRoomId == null || pendingMachineAppRoomId.isEmpty()) return;
        ensureEvfSocket();
        Socket current = evfSocket;
        if (current == null) return;
        if (current.connected()) {
            emitJoinMachineEvfRoomIfPending();
            return;
        }
        Manager manager = current.io();
        if (manager != null && manager.isReconnecting()) return;
        long now = System.currentTimeMillis();
        if (evfConnectAttemptStartedAtMs > 0L) {
            long ageMs = now - evfConnectAttemptStartedAtMs;
            if (ageMs < EVF_CONNECT_ATTEMPT_TIMEOUT_MS) return;
            Log.w(TAG, "EVF socket open attempt timed out after " + ageMs + "ms; rebuilding EVF only");
            rebuildEvfSocket("connect-attempt-timeout");
            return;
        }
        evfConnectAttemptStartedAtMs = now;
        Log.d(TAG, "Opening separate EVF Socket.IO transport");
        try {
            current.connect();
        } catch (Exception e) {
            if (evfSocket == current) evfConnectAttemptStartedAtMs = 0L;
            Log.w(TAG, "EVF socket connect: " + e.getMessage());
        }
    }

    private synchronized void ensureLiveEvfSocket() {
        if (!wantConnected || pendingMachineAppRoomId == null || pendingMachineAppRoomId.isEmpty()) return;
        ensureEvfSocket();
        Socket current = evfSocket;
        if (current == null) return;
        long now = System.currentTimeMillis();
        if (!current.connected()) {
            if (evfDisconnectedSinceMs == 0L) evfDisconnectedSinceMs = now;
            Manager manager = current.io();
            if (manager != null && manager.isReconnecting()) {
                long downMs = now - evfDisconnectedSinceMs;
                long lastAttempt = evfConnectAttemptStartedAtMs;
                if (downMs >= EVF_RECONNECT_WINDOW_MS
                        || (lastAttempt > 0L && now - lastAttempt >= EVF_RECONNECT_PROGRESS_TIMEOUT_MS)) {
                    Log.w(TAG, "EVF reconnect stalled for " + downMs + "ms; rebuilding EVF only");
                    rebuildEvfSocket("reconnect-stalled");
                }
                return;
            }
            connectEvfSocketIfWanted();
            return;
        }

        if (evfPingWaiting) {
            if (now - evfPingSentAtMs >= EVF_HEALTH_PING_TIMEOUT_MS) {
                Log.w(TAG, "EVF health ping timed out; rebuilding EVF transport only");
                rebuildEvfSocket("health-ping-timeout");
            }
            return;
        }
        if (now - evfPingSentAtMs < EVF_HEALTH_PING_INTERVAL_MS) return;

        evfPingWaiting = true;
        evfPingSentAtMs = now;
        final long generation = evfTransportGeneration.get();
        try {
            JSONObject payload = new JSONObject();
            payload.put("machineCode", pendingMachineAppRoomId);
            payload.put("t", now);
            current.emit("evf-socket-ping", payload, (Ack) args -> {
                if (evfSocket != current || evfTransportGeneration.get() != generation) return;
                evfLastPingAckAtMs = System.currentTimeMillis();
                evfPingWaiting = false;
                evfPingSentAtMs = evfLastPingAckAtMs;
                evfDisconnectedSinceMs = 0L;
                recoverEvfFramesAfterPing(evfLastPingAckAtMs);
            });
        } catch (Exception e) {
            if (evfSocket == current && evfTransportGeneration.get() == generation) {
                evfPingWaiting = false;
            }
            Log.w(TAG, "EVF health ping: " + e.getMessage());
        }
    }

    private synchronized void rebuildEvfSocket(String reason) {
        if (!wantConnected) return;
        Socket previous = evfSocket;
        evfSocket = null;
        boundEvfSocketUrl = null;
        resetEvfTransportState(reason);
        if (previous != null) {
            try {
                previous.off();
                previous.disconnect();
            } catch (Exception ignored) {
            }
        }
        ensureEvfSocket();
        connectEvfSocketIfWanted();
    }

    private void startEvfSocketWatchdog() {
        if (evfSocketWatchStarted) return;
        synchronized (this) {
            if (evfSocketWatchStarted) return;
            evfSocketWatchStarted = true;
            evfSocketExecutor.scheduleWithFixedDelay(() -> {
                try {
                    ensureLiveEvfSocket();
                } catch (Exception e) {
                    Log.w(TAG, "EVF socket watchdog: " + e.getMessage());
                }
            }, 2, 8, TimeUnit.SECONDS);
            Log.d(TAG, "EVF socket watchdog started");
        }
    }

    /** Gọi sau khi đổi Local/Railway (debug). */
    public synchronized void reconnectForApiConfig() {
        wantConnected = false;
        ensureSocket();
        connect();
    }

    private void setupListeners() {
        if (socket == null) {
            return;
        }
        socket.on(Socket.EVENT_CONNECT, args -> {
            Log.d(TAG, "Socket connected id=" + socket.id());
            if (pendingMachineRoomId != null && !pendingMachineRoomId.isEmpty()) {
                try {
                    socket.emit("join-machine-room", pendingMachineRoomId);
                } catch (Exception e) {
                    Log.e(TAG, "rejoin machine-room failed", e);
                }
            }
            emitJoinMachineAppRoomIfPending();
            emitJoinUserRoomIfPending();
            connectEvfSocketIfWanted();
            startPrinterStatusPoll();
            pingWaiting = false;
            missedAppPingCount = 0;
            lastAppPingAckAtMs = System.currentTimeMillis();
            disconnectedSinceMs = 0L;
            if (evfWanted) {
                emitCameraSettingsForControlPage(true);
            }
        });
        socket.on(Socket.EVENT_DISCONNECT, args -> {
            String reason = args != null && args.length > 0
                    ? String.valueOf(args[0]) : "unknown";
            Log.w(TAG, "Socket disconnected: " + reason);
            pingWaiting = false;
            lastAppPingAckAtMs = 0L;
            if (wantConnected && disconnectedSinceMs == 0L) {
                disconnectedSinceMs = System.currentTimeMillis();
            }
            if (wantConnected) {
                if ("io server disconnect".equals(reason)) {
                    mainHandler.postDelayed(() -> {
                        synchronized (SocketService.this) {
                            if (wantConnected && socket != null && !socket.connected()) {
                                Log.w(TAG, "Server disconnected namespace; reconnecting explicitly");
                                socket.connect();
                            }
                        }
                    }, 1200);
                } else {
                    mainHandler.postDelayed(this::ensureLiveSocket, 1200);
                }
            }
        });
        socket.on(Socket.EVENT_CONNECT_ERROR, args -> {
            if (args != null && args.length > 0) {
                Log.e(TAG, "Socket connect error: " + args[0]
                        + " managerReconnecting=" + socket.io().isReconnecting());
            }
        });
        socket.on("gallery:upload-method-changed", args -> {
            try {
                if (args == null || args.length == 0 || !(args[0] instanceof JSONObject)) {
                    return;
                }
                JSONObject data = (JSONObject) args[0];
                String method = data.optString("galleryUploadMethod", "server");
                if (appContext != null) {
                    GalleryUploadMethodService.getInstance(appContext).apply(method);
                    Log.d(TAG, "gallery:upload-method-changed → " + method);
                }
            } catch (Exception e) {
                Log.e(TAG, "Error handling gallery:upload-method-changed", e);
            }
        });
        socket.on("auth:session-policy-changed", args -> handleSessionPolicySocket(args));
        socket.on("collection:retention-changed", args -> handleCollectionRetentionSocket(args));
        socket.on("auth:force-logout", args -> handleForceLogoutSocket(args));

        socket.on("request-camera-settings", args -> {
            if (!machineMatches(coerceJsonObject(args))) return;
            startPrinterStatusPoll();
            ensurePrinterIoThread();
            Handler h = printerIoHandler;
            if (h != null) {
                h.post(() -> refreshPrinterCacheAndEmitIfChanged(true));
            } else {
                emitCameraSettingsForControlPage(evfWanted || (evfStreamer != null && evfStreamer.isRunning()));
            }
        });
        socket.on("control-rtt-ping", args -> {
            if (args == null) return;
            for (int i = args.length - 1; i >= 0; i--) {
                if (args[i] instanceof Ack) {
                    try { ((Ack) args[i]).call(); } catch (Exception ignored) {}
                    return;
                }
            }
        });
        socket.on("camera-command", args -> {
            JSONObject data = coerceJsonObject(args);
            if (!machineMatches(data)) return;
            handleCameraCommand(data);
        });
    }

    private void setupEvfListeners(Socket owner) {
        owner.on(Socket.EVENT_CONNECT, args -> {
            if (evfSocket != owner) return;
            long now = System.currentTimeMillis();
            Log.i(TAG, "EVF transport connected; joining isolated room id=" + owner.id());
            evfPingWaiting = false;
            evfPingSentAtMs = now;
            evfLastPingAckAtMs = now;
            evfDisconnectedSinceMs = 0L;
            evfConnectAttemptStartedAtMs = 0L;
            evfTransportGeneration.incrementAndGet();
            evfEmitGate.set(0);
            micTransportGeneration.incrementAndGet();
            micEmitGate.set(0);
            evfLastAckMs = now;
            evfSocketFramesPaused = false;
            evfSocketFramesPausedAtMs = 0L;
            joinedEvfMachineRoomId = null;
            joinedEvfProduct = null;
            emitJoinMachineEvfRoomIfPending();
            EvfWebRtcService rtc = EvfWebRtcService.peek();
            if (rtc != null) rtc.reset();
            if (evfWanted) {
                startEvfStreaming();
                EvfMicSocketCapture.getInstance().setStreamActive(true);
            }
        });

        owner.on(Socket.EVENT_DISCONNECT, args -> {
            if (evfSocket != owner) return;
            String reason = args != null && args.length > 0
                    ? String.valueOf(args[0]) : "unknown";
            Log.w(TAG, "EVF transport disconnected: " + reason);
            resetEvfTransportState("disconnect:" + reason);
            EvfWebRtcService rtc = EvfWebRtcService.peek();
            if (rtc != null) rtc.reset();
            if (wantConnected && "io server disconnect".equals(reason)) {
                evfSocketExecutor.schedule(this::connectEvfSocketIfWanted, 1200, TimeUnit.MILLISECONDS);
            }
        });

        owner.on(Socket.EVENT_CONNECT_ERROR, args -> {
            if (evfSocket != owner) return;
            Object error = args != null && args.length > 0 ? args[0] : "unknown";
            Log.e(TAG, "EVF Socket.IO connection error: " + error
                    + " managerReconnecting=" + owner.io().isReconnecting());
        });

        owner.on("device-mgmt-evf-mirror", args -> {
            JSONObject payload = coerceJsonObject(args);
            if (evfSocket != owner || !machineMatches(payload)) return;
            deviceMgmtEvfMirror = payload.optBoolean("enabled", false);
            Log.d(TAG, "Device Manager socket mirror=" + deviceMgmtEvfMirror);
            EvfMicSocketCapture.getInstance().syncCaptureState();
        });

        owner.on("evf-stream-subscribe", args -> {
            if (evfSocket != owner || !machineMatches(coerceJsonObject(args))) return;
            if (evfTeardownRunnable != null) {
                mainHandler.removeCallbacks(evfTeardownRunnable);
                evfTeardownRunnable = null;
            }
            if (evfStopStreamingRunnable != null) {
                mainHandler.removeCallbacks(evfStopStreamingRunnable);
                evfStopStreamingRunnable = null;
            }
            Log.d(TAG, "EVF transport received evf-stream-subscribe");
            evfWanted = true;
            if (evfStreamer == null || !evfStreamer.isRunning()) startEvfStreaming();
            EvfMicSocketCapture.getInstance().setStreamActive(true);
            emitCameraSettingsForControlPage(true);
        });
        owner.on("evf-stream-unsubscribe", args -> {
            if (evfSocket != owner || !machineMatches(coerceJsonObject(args))) return;
            Log.d(TAG, "EVF transport received evf-stream-unsubscribe");
            evfWanted = false;
            EvfMicSocketCapture.getInstance().setStreamActive(false);
            scheduleEvfStopStreaming();
            scheduleEvfTeardownReset();
        });
        owner.on("evf-stream-resync", args -> {
            if (evfSocket != owner || !machineMatches(coerceJsonObject(args))) return;
            if (evfStopStreamingRunnable != null) {
                mainHandler.removeCallbacks(evfStopStreamingRunnable);
                evfStopStreamingRunnable = null;
            }
            Log.d(TAG, "EVF transport received evf-stream-resync");
            evfWanted = true;
            if (evfStreamer == null || !evfStreamer.isRunning()) startEvfStreaming();
            EvfMicSocketCapture.getInstance().setStreamActive(true);
            emitCameraSettingsForControlPage(true);
        });
        owner.on("evf-webrtc-signal", args -> {
            if (evfSocket != owner) return;
            try {
                JSONObject data = coerceJsonObject(args);
                Log.d(TAG, "EVF transport signal rawType="
                        + (args != null && args.length > 0 && args[0] != null
                        ? args[0].getClass().getName() : "null")
                        + " parsed=" + (data != null)
                        + " type=" + (data != null ? data.optString("type") : "-"));
                if (!machineMatches(data)) {
                    Log.w(TAG, "EVF WebRTC signal machine mismatch");
                    return;
                }
                String mc = resolveMachineCode();
                emitWebRtcDiag(mc, "offer-seen", data != null ? data.optString("type", "") : "null-data");
                EvfWebRtcService rtc = EvfWebRtcService.peek();
                if (rtc == null && appContext != null) {
                    EvfWebRtcService.init(appContext, this::emitWebRtcSignal);
                    rtc = EvfWebRtcService.peek();
                }
                if (rtc == null) {
                    Log.e(TAG, "EVF WebRTC signal: EvfWebRtcService null");
                    emitWebRtcDiag(mc, "error", "rtc-null");
                    return;
                }
                if (data == null) {
                    emitWebRtcDiag(mc, "error", "parse-null");
                    return;
                }
                rtc.handleSignal(mc, data);
            } catch (Throwable e) {
                Log.e(TAG, "EVF WebRTC signal", e);
                emitWebRtcDiag(resolveMachineCode(), "error",
                        e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        });
    }

    private boolean machineMatches(JSONObject data) {
        if (data == null) return true;
        String mc = data.optString("machineCode", "").trim();
        if (mc.isEmpty()) return true;
        String local = resolveMachineCode();
        return local != null && mc.equalsIgnoreCase(local);
    }

    private String resolveMachineCode() {
        if (pendingMachineAppRoomId != null && !pendingMachineAppRoomId.isEmpty()) {
            return pendingMachineAppRoomId;
        }
        if (appContext == null) return null;
        try {
            return MachineManager.getInstance(appContext).getMachineCode();
        } catch (Exception e) {
            return null;
        }
    }

    public void attachControlPageBridge(Activity activity, TextureView previewTexture) {
        if (activity != null) {
            attachAppContext(activity);
            DeviceWakeHelper.applyScreenOnFlags(activity);
        }
        previewTextureRef = new WeakReference<>(previewTexture);
        if (activity instanceof ControlPageCommandHost) {
            commandHostRef = new WeakReference<>((ControlPageCommandHost) activity);
        }
        if (evfWanted) {
            startEvfStreaming();
            // Manual/Settings may finish opening Camera2 after the bridge attaches.
            mainHandler.removeCallbacks(evfWarmupRestart);
            mainHandler.postDelayed(evfWarmupRestart, 1400);
        }
        startPrinterStatusPoll();
        notifyControlPageSettingsChanged();
    }

    public void attachControlPageHost(ControlPageCommandHost host) {
        commandHostRef = new WeakReference<>(host);
        if (host instanceof Activity) {
            attachAppContext((Activity) host);
        }
        startPrinterStatusPoll();
        notifyControlPageSettingsChanged();
    }

    public void clearControlPageBridge() {
        previewTextureRef = new WeakReference<>(null);
        commandHostRef = new WeakReference<>(null);
        stopEvfStreaming();
    }

    private void ensurePrinterIoThread() {
        if (printerIoThread != null && printerIoThread.isAlive()) return;
        printerIoThread = new HandlerThread("mono-printer-io");
        printerIoThread.start();
        printerIoHandler = new Handler(printerIoThread.getLooper());
    }

    private void startPrinterStatusPoll() {
        ensurePrinterIoThread();
        Handler h = printerIoHandler;
        if (h == null) return;
        h.removeCallbacks(printerStatusPollRunnable);
        h.post(printerStatusPollRunnable);
    }

    private void stopPrinterStatusPoll() {
        Handler h = printerIoHandler;
        if (h != null) {
            h.removeCallbacks(printerStatusPollRunnable);
        }
    }

    /** USB attach/detach / đổi setting — refresh printer trên bg rồi emit. */
    public void notifyControlPageSettingsChanged() {
        ensurePrinterIoThread();
        Handler h = printerIoHandler;
        if (h != null) {
            h.post(() -> refreshPrinterCacheAndEmitIfChanged(true));
        } else {
            emitCameraSettingsForControlPage(evfWanted || (evfStreamer != null && evfStreamer.isRunning()));
        }
    }

    /**
     * Đọc USB trên background. Chỉ emit socket khi status đổi, hoặc force=true.
     */
    private void refreshPrinterCacheAndEmitIfChanged(boolean forceEmit) {
        Context ctx = appContext;
        if (ctx == null) return;
        MonoPrinterStatusHelper.Snapshot snap;
        try {
            snap = MonoPrinterStatusHelper.refresh(ctx);
        } catch (Exception e) {
            Log.w(TAG, "printer refresh: " + e.getMessage());
            return;
        }
        cachedPrinter = snap;
        String key = (snap.connected ? "1" : "0") + "|" + snap.status;
        if (!forceEmit && key.equals(lastEmittedPrinterKey)) {
            return;
        }
        lastEmittedPrinterKey = key;
        boolean camOn = evfWanted || (evfStreamer != null && evfStreamer.isRunning());
        mainHandler.post(() -> emitCameraSettingsForControlPage(camOn));
    }

    public void emitCaptureCountdown(int remaining, int total) {
        if (socket == null || !socket.connected()) return;
        String mc = resolveMachineCode();
        if (mc == null || mc.isEmpty()) return;
        try {
            JSONObject payload = new JSONObject();
            payload.put("machineCode", mc.toUpperCase());
            payload.put("remaining", remaining);
            payload.put("total", total);
            socket.emit("capture-countdown-update", payload);
        } catch (Exception e) {
            Log.w(TAG, "emitCaptureCountdown: " + e.getMessage());
        }
    }

    private void applyEvfStreamProfile() {
        if (evfStreamer == null) return;
        EvfWebRtcService rtc = EvfWebRtcService.peek();
        boolean rtcActive = rtc != null && rtc.isVideoRtcActive();
        if (rtcActive) {
            evfStreamer.setStreamProfile(360, 36, 40);
        } else {
            evfStreamer.setStreamProfile(320, 32, 70);
        }
    }

    private void startEvfStreaming() {
        if (appContext == null || !evfWanted) return;
        try {
            if (evfStreamer == null) {
                evfStreamer = new FrontCameraEvfStreamer(appContext, this::emitEvfFrameUpdate);
            }
            applyEvfStreamProfile();
            TextureView tv = previewTextureRef.get();
            if (evfStreamer.isRunning() && tv != null) {
                Log.d(TAG, "EVF already streaming — skip restart");
                return;
            }
            // Gửi đúng khung ngang như tablet (TextureView + transform). Không xoay 90° → không thành dọc.
            evfStreamer.setControlPageTransform(0, false);
            evfStreamer.setApplySensorOrientation(false);
            evfStreamer.setCoverToLandscape32(false);
            if (tv == null) {
                mainHandler.removeCallbacks(evfAttachRetry);
                mainHandler.postDelayed(evfAttachRetry, 450);
                Log.w(TAG, "EVF: chưa có TextureView — đợi attachControlPageBridge");
                return;
            }
            if (tv.isAvailable()) {
                evfStreamer.startFromTextureView(tv);
                return;
            }
            mainHandler.removeCallbacks(evfAttachRetry);
            mainHandler.postDelayed(evfAttachRetry, 450);
            tv.post(() -> {
                if (!evfWanted) return;
                TextureView again = previewTextureRef.get();
                if (again != null && again.isAvailable()) {
                    if (evfStreamer != null) {
                        evfStreamer.startFromTextureView(again);
                    }
                } else {
                    Log.w(TAG, "EVF: TextureView chưa ready — bỏ qua (không mở camera 2)");
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "startEvfStreaming", t);
        }
    }

    private void stopEvfStreaming() {
        mainHandler.removeCallbacks(evfAttachRetry);
        mainHandler.removeCallbacks(evfWarmupRestart);
        if (evfStreamer != null) {
            evfStreamer.stop();
        }
    }

    private void scheduleEvfStopStreaming() {
        if (evfStopStreamingRunnable != null) {
            mainHandler.removeCallbacks(evfStopStreamingRunnable);
        }
        evfStopStreamingRunnable = () -> {
            evfStopStreamingRunnable = null;
            if (evfWanted) return;
            stopEvfStreaming();
            Log.d(TAG, "EVF stop streaming (debounced unsubscribe)");
        };
        mainHandler.postDelayed(evfStopStreamingRunnable, 6000);
    }

    private void scheduleEvfTeardownReset() {
        if (evfTeardownRunnable != null) {
            mainHandler.removeCallbacks(evfTeardownRunnable);
        }
        evfTeardownRunnable = () -> {
            evfTeardownRunnable = null;
            if (evfWanted) return;
            EvfWebRtcService rtc = EvfWebRtcService.peek();
            if (rtc != null) rtc.reset();
            Log.d(TAG, "EVF teardown reset (debounced unsubscribe)");
        };
        mainHandler.postDelayed(evfTeardownRunnable, 6000);
    }

    public void armEvfSocketFallbackCooldown(int ms) {
        long until = System.currentTimeMillis() + Math.max(100, ms);
        if (until > evfCooldownUntilMs) evfCooldownUntilMs = until;
    }

    /** Keep at most two fallback JPEG frames in flight. */
    private static final int EVF_SOCKET_MAX_INFLIGHT = 2;

    private void emitBinaryOneAtATime(String event, JSONObject payload, byte[] bin, int timeoutMs, AtomicInteger gate) {
        Socket frameSocket = evfSocket;
        if (!evfWanted || frameSocket == null || !frameSocket.connected()
                || evfSocketFramesPaused || payload == null || bin == null) return;
        long now = System.currentTimeMillis();
        if (now < evfCooldownUntilMs) return;
        int pending = gate.get();
        if (pending >= EVF_SOCKET_MAX_INFLIGHT) {
            if (now - evfLastAckMs > 1200L) {
                pauseEvfSocketFrames("waiting for frame ACK");
            }
            return;
        }
        long generation = evfTransportGeneration.get();
        if (!gate.compareAndSet(pending, pending + 1)) return;
        if (evfSocket != frameSocket || evfTransportGeneration.get() != generation) {
            if (evfTransportGeneration.get() == generation) {
                gate.compareAndSet(pending + 1, pending);
            }
            return;
        }
        try {
            frameSocket.emit(event, payload, bin, (Ack) args -> {
                if (evfSocket != frameSocket || evfTransportGeneration.get() != generation) return;
                gate.updateAndGet(v -> Math.max(0, v - 1));
                evfLastAckMs = System.currentTimeMillis();
                evfSocketFramesPausedAtMs = 0L;
                evfSocketFramesPaused = false;
            });
        } catch (Exception e) {
            if (evfTransportGeneration.get() == generation) {
                gate.updateAndGet(v -> Math.max(0, v - 1));
            }
            Log.w(TAG, event + ": " + e.getMessage());
        }
        if (gate == evfEmitGate && timeoutMs > 0) {
            long ackTimeoutMs = Math.max(500L, timeoutMs);
            evfSocketExecutor.schedule(() -> {
                if (!evfWanted || evfSocket != frameSocket
                        || evfTransportGeneration.get() != generation
                        || !frameSocket.connected() || gate.get() == 0
                        || evfSocketFramesPaused
                        || System.currentTimeMillis() - evfLastAckMs < ackTimeoutMs) return;
                synchronized (SocketService.this) {
                    if (!evfWanted || evfSocket != frameSocket
                            || evfTransportGeneration.get() != generation
                            || !frameSocket.connected() || gate.get() == 0
                            || evfSocketFramesPaused
                            || System.currentTimeMillis() - evfLastAckMs < ackTimeoutMs) return;
                    pauseEvfSocketFrames("frame ACK timeout after " + ackTimeoutMs + "ms");
                    evfPingSentAtMs = 0L;
                    ensureLiveEvfSocket();
                }
            }, ackTimeoutMs, TimeUnit.MILLISECONDS);
        }
    }

    private void emitEvfMicAudioUpdate(byte[] packet) {
        if (packet == null || packet.length < 6 || !evfWanted) return;
        String mc = resolveMachineCode();
        if (mc == null || mc.isEmpty()) return;
        try {
            Socket micSocket = evfSocket;
            if (micSocket == null || !micSocket.connected()) return;
            if (System.currentTimeMillis() < evfCooldownUntilMs) return;

            JSONObject payload = new JSONObject();
            payload.put("machineCode", mc.toUpperCase());
            payload.put("encoding", "bin");
            payload.put("ts", System.currentTimeMillis());

            int pending = micEmitGate.get();
            if (pending >= EVF_MIC_SOCKET_MAX_INFLIGHT
                    || !micEmitGate.compareAndSet(pending, pending + 1)) return;
            long generation = micTransportGeneration.get();
            if (evfSocket != micSocket || !micSocket.connected()
                    || micTransportGeneration.get() != generation) {
                if (micTransportGeneration.get() == generation) {
                    micEmitGate.updateAndGet(v -> Math.max(0, v - 1));
                }
                return;
            }

            java.util.concurrent.atomic.AtomicBoolean settled = new java.util.concurrent.atomic.AtomicBoolean(false);
            try {
                micSocket.emit("evf-mic-audio-update", payload, packet, (Ack) args -> {
                    if (evfSocket != micSocket || micTransportGeneration.get() != generation) return;
                    if (settled.compareAndSet(false, true)) {
                        micEmitGate.updateAndGet(v -> Math.max(0, v - 1));
                    }
                });
                evfSocketExecutor.schedule(() -> {
                    if (evfSocket != micSocket || !micSocket.connected()
                            || micTransportGeneration.get() != generation) return;
                    if (settled.compareAndSet(false, true)) {
                        micEmitGate.updateAndGet(v -> Math.max(0, v - 1));
                        armEvfSocketFallbackCooldown(2000);
                        Log.w(TAG, "EVF mic ACK timeout; backing off socket fallback");
                    }
                }, EVF_MIC_SOCKET_ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                if (evfSocket == micSocket && micTransportGeneration.get() == generation
                        && settled.compareAndSet(false, true)) {
                    micEmitGate.updateAndGet(v -> Math.max(0, v - 1));
                    armEvfSocketFallbackCooldown(2000);
                }
                Log.w(TAG, "emitEvfMicAudioUpdate: " + e.getMessage());
            }
        } catch (Exception e) {
            Log.w(TAG, "emitEvfMicAudioUpdate: " + e.getMessage());
        }
    }

    private void emitEvfFrameUpdate(byte[] jpeg, long tsMs, long seq) {
        if (jpeg == null || jpeg.length == 0) return;
        applyEvfStreamProfile();
        try {
            byte[] packet = EvfFramePacket.pack(jpeg, seq, tsMs);
            EvfWebRtcService rtc = EvfWebRtcService.peek();
            boolean sentOverRtc = rtc != null && rtc.isVideoRtcActive() && rtc.trySendFrame(packet);
            if (sentOverRtc && !deviceMgmtEvfMirror) {
                return;
            }
        } catch (Exception e) {
            Log.w(TAG, "WebRTC frame send: " + e.getMessage());
        }
        String mc = resolveMachineCode();
        if (mc == null || mc.isEmpty()) return;
        try {
            JSONObject payload = new JSONObject();
            payload.put("machineCode", mc.toUpperCase());
            payload.put("mime", "image/jpeg");
            payload.put("encoding", "bin");
            payload.put("ts", tsMs);
            payload.put("seq", seq);
            payload.put("liveViewSource", "front");
            payload.put("appProduct", APP_PRODUCT);
            payload.put("appPlatform", "android");
            emitBinaryOneAtATime("evf-frame-update", payload, jpeg, 700, evfEmitGate);
        } catch (Exception e) {
            Log.w(TAG, "emitEvfFrameUpdate: " + e.getMessage());
        }
    }

    private void emitWebRtcSignal(JSONObject payload) {
        Socket currentEvfSocket = evfSocket;
        if (currentEvfSocket == null || !currentEvfSocket.connected() || payload == null) return;
        try {
            String mc = payload.optString("machineCode", "").trim();
            if (mc.isEmpty()) {
                String local = resolveMachineCode();
                if (local != null) payload.put("machineCode", local.toUpperCase());
            }
            currentEvfSocket.emit("evf-webrtc-signal", payload);
        } catch (Exception e) {
            Log.w(TAG, "emitWebRtcSignal: " + e.getMessage());
        }
    }

    private void emitWebRtcDiag(String machineCode, String phase, String detail) {
        Socket currentEvfSocket = evfSocket;
        if (currentEvfSocket == null || !currentEvfSocket.connected()) return;
        try {
            String mc = machineCode != null ? machineCode : resolveMachineCode();
            if (mc == null || mc.isEmpty()) return;
            JSONObject payload = new JSONObject();
            payload.put("machineCode", mc.toUpperCase());
            payload.put("target", "control");
            payload.put("type", "diag");
            payload.put("phase", phase != null ? phase : "");
            payload.put("detail", detail != null ? detail : "");
            currentEvfSocket.emit("evf-webrtc-signal", payload);
            Log.d(TAG, "WebRTC diag " + phase + " " + detail);
        } catch (Exception e) {
            Log.w(TAG, "emitWebRtcDiag: " + e.getMessage());
        }
    }

    private void pauseEvfSocketFrames(String reason) {
        if (!evfSocketFramesPaused) evfSocketFramesPausedAtMs = System.currentTimeMillis();
        evfSocketFramesPaused = true;
        Log.w(TAG, "EVF socket frames paused: " + reason);
    }

    private void recoverEvfFramesAfterPing(long pingAckAtMs) {
        if (!evfSocketFramesPaused) return;
        long pausedAt = evfSocketFramesPausedAtMs;
        if (pausedAt <= 0L || pingAckAtMs < pausedAt) return;
        int abandonedFrames = evfEmitGate.getAndSet(0);
        evfTransportGeneration.incrementAndGet();
        evfLastAckMs = pingAckAtMs;
        evfSocketFramesPausedAtMs = 0L;
        evfSocketFramesPaused = false;
        Log.w(TAG, "EVF frame flow resumed after EVF ping ACK; cleared " + abandonedFrames + " stale frame ACK(s)");
    }

    public void refreshCameraSettingsForControlPage() {
        emitCameraSettingsForControlPage(lastCameraConnected);
    }

    public void emitCameraSettingsForControlPage(boolean cameraConnected) {
        // Payload construction reads APK/file/stat state; never do it on the UI thread.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stateEmitExecutor.execute(() -> emitCameraSettingsForControlPage(cameraConnected));
            return;
        }
        lastCameraConnected = cameraConnected;
        if (socket == null || !socket.connected()) return;
        String mc = resolveMachineCode();
        if (mc == null || mc.isEmpty()) return;
        Context ctx = appContext;
        try {
            JSONObject payload = new JSONObject();
            payload.put("machineCode", mc.toUpperCase());
            payload.put("isCameraConnected", cameraConnected);
            DeviceBatteryStatus.apply(appContext, payload);
            payload.put("appProduct", APP_PRODUCT);
            payload.put("appPlatform", "android");
            payload.put("liveViewSource", "front");
            payload.put("controlPageLiveViewSource", "Webcam");
            payload.put("evfWebRtc", true);
            payload.put("evfWebRtcVer", 2);
            WifiNetworkInfo.Result appWifiNetwork = WifiNetworkInfo.getConnectedNetwork(ctx);
            payload.put("appWifiSsid", appWifiNetwork.ssid);
            payload.put("appWifiSsidStatus", appWifiNetwork.status);

            ControlPageCommandHost host = commandHostRef.get();
            String windowState = host != null ? host.getControlPageWindowState() : "main";
            if (windowState == null || windowState.isEmpty()) windowState = "main";
            payload.put("appWindowState", windowState);
            payload.put("monoPostCapturePending", host != null && host.isMonoPostCapturePending());
            // APK update state consumed by the HTML Control Page (Mono).
            if (ctx != null) {
                payload.put("softwareUpdateDownloading", SoftwareUpdateHelper.isDownloading());
                payload.put("softwareUpdateProgressPercent",
                        Math.max(0, SoftwareUpdateHelper.getDownloadProgressPercent()));
                java.io.File updateApk = SoftwareUpdateHelper.getPendingApkFile(ctx);
                payload.put("softwareUpdateSetupReady", !SoftwareUpdateHelper.isDownloading()
                        && updateApk != null && updateApk.isFile());
                payload.put("softwareUpdateFileName",
                        updateApk != null ? updateApk.getName() : "");
                payload.put("softwareUpdateLastResult", "");
            }

            MonoPrinterStatusHelper.Snapshot printer = null;
            if (ctx != null) {
                SharedPreferences cam = ctx.getSharedPreferences("MyAppPrefs", Context.MODE_PRIVATE);
                String iso = cam.getString("isovalue", "400");
                String exposure = cam.getString("epxvalue", "30000000");
                payload.put("monoIso", iso);
                payload.put("monoIsoLabel", iso);
                payload.put("monoExposure", exposure);
                payload.put("monoExposureLabel", exposureLabel(exposure));

                SharedPreferences framePrefs = ctx.getSharedPreferences("FrameImage", Context.MODE_PRIVATE);
                payload.put("monoFrameIndex", framePrefs.getInt("current_index", 0));
                SharedPreferences subPrefs = ctx.getSharedPreferences("MyAppPrefs2", Context.MODE_PRIVATE);
                payload.put("monoSubIndex", subPrefs.getInt("indexImageView2", 0));

                int printMode = PrintBitmapMode.get(ctx);
                payload.put("monoPrintMode", printMode);
                String[] labels = PrintBitmapMode.labels(ctx);
                int li = PrintBitmapMode.indexOf(printMode);
                payload.put("monoPrintModeLabel",
                        (li >= 0 && li < labels.length) ? labels[li] : String.valueOf(printMode));
                payload.put("monoPrinterTest", PrinterTestMode.isEnabled(ctx));
                payload.put("monoQrPrint", ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .getBoolean("Download", false));
                payload.put("monoClickButtonHidden", ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .getBoolean("click_button_hidden", false));

                // Dùng cache — không gọi GetRealTimeStatus trên thread gọi (thường là main/UI).
                printer = cachedPrinter;
                if (printer == null) {
                    printer = new MonoPrinterStatusHelper.Snapshot(false, "Disconnected", false);
                }
                payload.put("isPrinterConnected", printer.connected);
                payload.put("printerStatus", printer.status);
                payload.put("isPrinterStatusGood",
                        printer.connected && MonoPrinterStatusHelper.classifyTone(printer.status) != MonoPrinterStatusHelper.Tone.BAD);
                payload.put("printerPaperUsed", -1);
                payload.put("printerPaperTotal", -1);
                payload.put("printerPaperRemaining", -1);

                try {
                    GalleryPrintStatsStore.PendingSummary pending =
                            GalleryPrintStatsStore.getPendingSummary(ctx, true);
                    payload.put("pendingPrintCount", pending.printCount);
                    payload.put("pendingPrintGalleryCount", pending.galleryCount);
                } catch (Exception ignored) {
                    payload.put("pendingPrintCount", 0);
                    payload.put("pendingPrintGalleryCount", 0);
                }
            }

            socket.emit("camera-settings-update", payload);
            Log.d(TAG, "camera-settings-update connected=" + cameraConnected
                    + " state=" + windowState
                    + " printer=" + (printer != null ? printer.status : "—"));
        } catch (Exception e) {
            Log.e(TAG, "emitCameraSettingsForControlPage", e);
        }
    }

    private static String exposureLabel(String ns) {
        if (ns == null) return "—";
        try {
            long v = Long.parseLong(ns.trim());
            if (v <= 0) return "—";
            double sec = v / 1_000_000_000.0;
            if (sec < 1.0) return String.format(java.util.Locale.US, "%.1fs", sec);
            if (Math.abs(sec - Math.rint(sec)) < 0.05) return ((int) Math.rint(sec)) + "s";
            return String.format(java.util.Locale.US, "%.1fs", sec);
        } catch (Exception e) {
            return ns;
        }
    }

    private void handleCameraCommand(JSONObject data) {
        if (data == null) return;
        String property = data.optString("property", "").trim();
        if (property.isEmpty()) return;
        int value = data.optInt("value", 0);
        String stringValue = data.optString("stringValue", "");
        String prop = property.toLowerCase(java.util.Locale.ROOT);
        Log.d(TAG, "camera-command " + prop + " value=" + value + " str=" + stringValue);

        mainHandler.post(() -> {
            ControlPageCommandHost host = commandHostRef.get();
            Context ctx = appContext;
            try {
                switch (prop) {
                    case "set-iso":
                    case "mono-set-iso": {
                        String iso = !stringValue.isEmpty() ? stringValue : String.valueOf(value);
                        if (host != null) host.onControlPageSetIso(iso);
                        else if (ctx != null) {
                            ctx.getSharedPreferences("MyAppPrefs", Context.MODE_PRIVATE)
                                    .edit().putString("isovalue", iso).apply();
                        }
                        break;
                    }
                    case "set-exposure":
                    case "mono-set-exposure": {
                        String exp = !stringValue.isEmpty() ? stringValue : String.valueOf(value);
                        if (host != null) host.onControlPageSetExposure(exp);
                        else if (ctx != null) {
                            ctx.getSharedPreferences("MyAppPrefs", Context.MODE_PRIVATE)
                                    .edit().putString("epxvalue", exp).apply();
                        }
                        break;
                    }
                    case "mono-set-print-mode":
                        if (host != null) host.onControlPageSetPrintMode(value);
                        else if (ctx != null) PrintBitmapMode.set(ctx, value);
                        break;
                    case "mono-set-printer-test":
                        if (host != null) host.onControlPageSetPrinterTest(value != 0);
                        else if (ctx != null) PrinterTestMode.setEnabled(ctx, value != 0);
                        break;
                    case "mono-set-qr-print":
                        if (host != null) host.onControlPageSetQrPrint(value != 0);
                        else if (ctx != null) {
                            ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                                    .edit().putBoolean("Download", value != 0).apply();
                        }
                        break;
                    case "mono-set-click-button-hidden":
                        if (host != null) host.onControlPageSetClickButtonHidden(value != 0);
                        else if (ctx != null) {
                            ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                                    .edit().putBoolean("click_button_hidden", value != 0).apply();
                        }
                        break;
                    case "web-apply-mono-frame":
                    case "mono-apply-frame":
                        // Async (có thể sync rồi mới apply) — host tự notify sau onApplied
                        if (host != null) host.onControlPageSelectFrame(stringValue);
                        else Log.w(TAG, "web-apply-mono-frame: no command host");
                        return;
                    case "web-apply-mono-sub":
                    case "mono-apply-sub":
                        if (host != null) host.onControlPageSelectSubPhoto(stringValue);
                        else Log.w(TAG, "web-apply-mono-sub: no command host");
                        return;
                    case "capture":
                        if (host != null) host.onControlPageCapture();
                        break;
                    case "mono-print":
                    case "web-print":
                        if (host != null) host.onControlPagePrint();
                        break;
                    case "mono-cancel":
                        if (host != null) host.onControlPageCancelPostCapture();
                        break;
                    case "navigate-back-to-main":
                    case "mono-back-to-main":
                        if (host != null) host.onControlPageNavigateBackToMain();
                        break;
                    case "restart-app":
                        restartAppProcess();
                        return;
                    case "shutdown-app":
                        shutdownAppProcess();
                        return;
                    case "wake-device":
                    case "wake-screen": {
                        Activity act = host instanceof Activity ? (Activity) host : null;
                        DeviceWakeHelper.wake(ctx, act);
                        if (host != null) host.onControlPageWakeDevice();
                        break;
                    }
                    case "evf-mic":
                    case "evf-mic-enable": {
                        boolean on = value != 0
                                || "on".equalsIgnoreCase(stringValue)
                                || "1".equals(stringValue)
                                || "true".equalsIgnoreCase(stringValue);
                        EvfWebRtcService rtc = EvfWebRtcService.peek();
                        if (rtc != null) rtc.setMicEnabled(on);
                        EvfMicSocketCapture.getInstance().setCaptureWanted(on);
                        Log.d(TAG, "evf-mic → " + on);
                        break;
                    }
                    case "web-request-mono-frames":
                        syncMonoFramesThenNotify();
                        return;
                    case "web-request-mono-subs":
                        syncMonoSubsThenNotify();
                        return;
                    case "web-sync-print-stats": {
                        final Context syncCtx = ctx;
                        new Thread(() -> {
                            try {
                                String token = syncCtx != null
                                        ? TokenManager.getInstance(syncCtx).getToken()
                                        : null;
                                if (token != null && !token.isEmpty()) {
                                    GalleryPrintStatsStore.syncPending(syncCtx, token, true);
                                } else {
                                    Log.w(TAG, "web-sync-print-stats: no token");
                                }
                            } catch (Exception e) {
                                Log.e(TAG, "web-sync-print-stats", e);
                            } finally {
                                mainHandler.post(() -> emitCameraSettingsForControlPage(true));
                            }
                        }, "web-sync-print-stats").start();
                        return;
                    }
                    case "software-update-check": {
                        Activity updateActivity = host instanceof Activity ? (Activity) host : null;
                        if (updateActivity == null) return;
                        SoftwareUpdateHelper.checkAndDownloadWithFeedback(
                                updateActivity, value != 0, null,
                                () -> emitCameraSettingsForControlPage(true));
                        return;
                    }
                    case "software-update-install": {
                        Activity updateActivity = host instanceof Activity ? (Activity) host : null;
                        if (updateActivity != null) SoftwareUpdateHelper.tryInstallPending(updateActivity);
                        return;
                    }
                    default:
                        Log.d(TAG, "camera-command ignored: " + prop);
                        return;
                }
                emitCameraSettingsForControlPage(true);
            } catch (Exception e) {
                Log.e(TAG, "handleCameraCommand " + prop, e);
            }
        });
    }

    /** Control Page: đóng hẳn app, không mở lại. */
    private void shutdownAppProcess() {
        mainHandler.post(() -> {
            try {
                if (socket != null) socket.disconnect();
            } catch (Exception ignored) {
            }
            try {
                ControlPageCommandHost host = commandHostRef.get();
                if (host instanceof Activity) {
                    ((Activity) host).finishAffinity();
                }
            } catch (Exception ignored) {
            }
            Log.d(TAG, "shutdown-app");
            Runtime.getRuntime().exit(0);
        });
    }

    /** Control Page: khởi động lại process, giữ phiên đăng nhập. */
    private void restartAppProcess() {
        if (appContext == null) return;
        try {
            Intent intent = new Intent(appContext, LoginActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            appContext.startActivity(intent);
            Log.d(TAG, "restart-app: relaunch");
        } catch (Exception e) {
            Log.e(TAG, "restart-app", e);
            return;
        }
        mainHandler.post(() -> {
            try {
                if (socket != null) socket.disconnect();
            } catch (Exception ignored) {
            }
            Runtime.getRuntime().exit(0);
        });
    }

    private void syncMonoFramesThenNotify() {
        if (appContext == null) return;
        String token = TokenManager.getInstance(appContext).getToken();
        if (token == null || token.isEmpty()) {
            emitCameraSettingsForControlPage(true);
            return;
        }
        MonoCacheSync.syncFramesInBackground(appContext, token, new MonoCacheSync.Listener() {
            @Override
            public void onSuccess() {
                ControlPageCommandHost host = commandHostRef.get();
                if (host instanceof Activity) {
                    ((Activity) host).runOnUiThread(() -> {
                        // refresh UI if host implements optional refresh via select current
                        emitCameraSettingsForControlPage(true);
                    });
                } else {
                    emitCameraSettingsForControlPage(true);
                }
            }

            @Override
            public void onError(String message) {
                Log.w(TAG, "sync frames: " + message);
                emitCameraSettingsForControlPage(true);
            }
        });
    }

    private void syncMonoSubsThenNotify() {
        if (appContext == null) return;
        String token = TokenManager.getInstance(appContext).getToken();
        if (token == null || token.isEmpty()) {
            emitCameraSettingsForControlPage(true);
            return;
        }
        MonoCacheSync.syncSubPhotosInBackground(appContext, token, new MonoCacheSync.Listener() {
            @Override
            public void onSuccess() {
                emitCameraSettingsForControlPage(true);
            }

            @Override
            public void onError(String message) {
                Log.w(TAG, "sync subs: " + message);
                emitCameraSettingsForControlPage(true);
            }
        });
    }

    private void handleSessionPolicySocket(Object[] args) {
        try {
            if (appContext == null || args == null || args.length == 0 || !(args[0] instanceof JSONObject)) {
                return;
            }
            JSONObject data = (JSONObject) args[0];
            String channel = data.optString("channel", "");
            if (!"mono".equalsIgnoreCase(channel)) {
                return;
            }
            Integer days = null;
            if (!data.isNull("loginDurationDays")) {
                int n = data.optInt("loginDurationDays", -1);
                days = n < 1 ? null : n;
            }
            SessionPolicyService.getInstance(appContext).applyLoginDuration(channel, days);
        } catch (Exception e) {
            Log.e(TAG, "auth:session-policy-changed", e);
        }
    }

    private void handleCollectionRetentionSocket(Object[] args) {
        try {
            if (appContext == null) {
                return;
            }
            JSONObject data = coerceJsonObject(args);
            if (data == null) {
                return;
            }
            String channel = data.optString("channel", "");
            if (!"mono".equalsIgnoreCase(channel)) {
                return;
            }
            int days = data.optInt(
                    "collectionRetentionDays",
                    SessionPolicyService.DEFAULT_COLLECTION_RETENTION_DAYS);
            SessionPolicyService.getInstance(appContext).applyCollectionRetention(channel, days);
        } catch (Exception e) {
            Log.e(TAG, "collection:retention-changed", e);
        }
    }

    private void handleForceLogoutSocket(Object[] args) {
        try {
            if (appContext == null) {
                return;
            }
            JSONObject data = coerceJsonObject(args);
            if (data == null) {
                return;
            }
            String targetMachine = data.optString("machineCode", "").trim();
            if (!targetMachine.isEmpty()) {
                String local = "";
                try {
                    local = MachineManager.getInstance(appContext).getMachineCode();
                } catch (Exception ignored) {
                }
                if (local == null || local.isEmpty()
                        || !targetMachine.equalsIgnoreCase(local.trim())) {
                    return;
                }
            } else {
                String channel = data.optString("channel", "");
                if (!"mono".equalsIgnoreCase(channel)) {
                    return;
                }
            }
            evfWanted = false;
            stopEvfStreaming();
            String iso = data.optString("forceLogoutAt", "");
            long ms = SessionPolicyService.parseIsoToMsPublic(iso);
            if (ms <= 0) {
                ms = System.currentTimeMillis();
            }
            SessionPolicyService.getInstance(appContext).applyForceLogout("mono", ms);
        } catch (Exception e) {
            Log.e(TAG, "auth:force-logout", e);
        }
    }

    private static JSONObject coerceJsonObject(Object[] args) {
        if (args == null || args.length == 0 || args[0] == null) {
            return null;
        }
        Object raw = args[0];
        if (raw instanceof JSONObject) {
            return (JSONObject) raw;
        }
        if (raw instanceof java.util.Map) {
            try {
                return mapToJsonObject((java.util.Map<?, ?>) raw);
            } catch (Exception e) {
                return null;
            }
        }
        try {
            String s = String.valueOf(raw);
            if (s.startsWith("{")) return new JSONObject(s);
        } catch (Exception ignored) {
        }
        return null;
    }

    private static JSONObject mapToJsonObject(java.util.Map<?, ?> map) throws org.json.JSONException {
        JSONObject out = new JSONObject();
        for (java.util.Map.Entry<?, ?> e : map.entrySet()) {
            if (e.getKey() == null) continue;
            out.put(String.valueOf(e.getKey()), wrapJsonValue(e.getValue()));
        }
        return out;
    }

    private static Object wrapJsonValue(Object v) throws org.json.JSONException {
        if (v == null || v == JSONObject.NULL) return JSONObject.NULL;
        if (v instanceof JSONObject || v instanceof org.json.JSONArray) return v;
        if (v instanceof java.util.Map) return mapToJsonObject((java.util.Map<?, ?>) v);
        if (v instanceof java.util.Collection) {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (Object item : (java.util.Collection<?>) v) arr.put(wrapJsonValue(item));
            return arr;
        }
        return v;
    }

    /** Gắn Application context để nhận realtime galleryUploadMethod. */
    public void attachAppContext(android.content.Context context) {
        if (context != null) {
            this.appContext = context.getApplicationContext();
            EvfWebRtcService.init(appContext, this::emitWebRtcSignal);
            EvfMicSocketCapture.getInstance().init(appContext);
            EvfMicSocketCapture.getInstance().setEmitter(this::emitEvfMicAudioUpdate);
            if (socket != null && socket.connected()) {
                startPrinterStatusPoll();
            }
        }
    }

    public boolean isDeviceMgmtEvfSocketMirrorEnabled() {
        return deviceMgmtEvfMirror;
    }

    private synchronized void ensureLiveSocket() {
        if (!wantConnected) return;
        if (socket == null) ensureSocket();
        if (socket == null) return;
        if (!socket.connected()) {
            pingWaiting = false;
            long now = System.currentTimeMillis();
            if (disconnectedSinceMs == 0L) disconnectedSinceMs = now;
            if (now - disconnectedSinceMs >= SOCKET_REBUILD_AFTER_DISCONNECT_MS) {
                Log.w(TAG, "ensureLive: disconnected for 60s, rebuilding stale socket");
                rebuildSocket();
                return;
            }
            if (socket.io() != null && socket.io().isReconnecting()) {
                Log.d(TAG, "ensureLive: Socket.IO retry is active");
                return;
            }
            Log.w(TAG, "ensureLive: disconnected and manager idle; restarting connect()");
            try {
                socket.connect();
            } catch (Exception e) {
                Log.w(TAG, "ensureLive connect: " + e.getMessage());
            }
            return;
        }
        if (pingWaiting && System.currentTimeMillis() - pingSentAt > 15000L) {
            missedAppPingCount++;
            Log.w(TAG, "ensureLive: no pong (" + missedAppPingCount + "/3)");
            pingWaiting = false;
            if (missedAppPingCount >= 3) {
                Log.w(TAG, "ensureLive: 3 missed pongs, rebuilding socket");
                missedAppPingCount = 0;
                rebuildSocket();
                return;
            }
        }
        if (!pingWaiting) {
            pingWaiting = true;
            pingSentAt = System.currentTimeMillis();
            try {
                final Socket pingSocket = socket;
                JSONObject payload = new JSONObject();
                payload.put("t", pingSentAt);
                pingSocket.emit("app-socket-ping", payload, (Ack) args -> {
                    if (socket != pingSocket) return;
                    lastAppPingAckAtMs = System.currentTimeMillis();
                    pingWaiting = false;
                    missedAppPingCount = 0;
                });
            } catch (Exception e) {
                pingWaiting = false;
                Log.w(TAG, "ensureLive ping: " + e.getMessage());
            }
        }
    }

    private synchronized void rebuildSocket() {
        if (!wantConnected) return;
        Log.w(TAG, "rebuild socket");
        try {
            if (socket != null) {
                socket.off();
                socket.disconnect();
            }
        } catch (Exception ignored) {
        }
        socket = null;
        boundSocketUrl = null;
        pingWaiting = false;
        missedAppPingCount = 0;
        lastAppPingAckAtMs = 0L;
        disconnectedSinceMs = System.currentTimeMillis();
        ensureSocket();
        if (socket != null) {
            try {
                socket.connect();
            } catch (Exception e) {
                Log.w(TAG, "rebuild connect: " + e.getMessage());
            }
        }
    }

    public synchronized void connect() {
        wantConnected = true;
        ensureSocket();
        if (socket != null && !socket.connected()) {
            if (socket.io() == null || !socket.io().isReconnecting()) {
                Log.d(TAG, "Socket.IO manager idle; calling connect()");
                socket.connect();
            } else {
                Log.d(TAG, "Socket.IO reconnection is active; leaving it to the client");
            }
        }
        connectEvfSocketIfWanted();
    }

    /** Reuse the watchdog's retry logic when an Activity or service returns to foreground. */
    public synchronized void ensureConnected() {
        wantConnected = true;
        ensureSocket();
        ensureLiveSocket();
        ensureLiveEvfSocket();
    }

    /** Explicit user retry: discard a possibly half-open transport and reconnect. */
    public synchronized void reconnectNow() {
        wantConnected = true;
        ensureSocket();
        if (socket == null) {
            Log.e(TAG, "Cannot reconnect: socket is null");
            return;
        }
        Log.w(TAG, "Explicit reconnect requested; resetting socket (connected=" + socket.connected() + ")");
        rebuildSocket();
        rebuildEvfSocket("manual-reconnect");
    }

    public boolean isConnected() {
        Socket currentSocket = socket;
        boolean transportConnected = currentSocket != null && currentSocket.connected();
        long ackAt = lastAppPingAckAtMs;
        long ackAgeMs = ackAt > 0L
                ? Math.max(0L, System.currentTimeMillis() - ackAt) : Long.MAX_VALUE;
        return transportConnected && ackAgeMs <= SOCKET_HEALTH_STALE_MS;
    }

    public synchronized void disconnect() {
        try {
            wantConnected = false;
            evfWanted = false;
            stopPrinterStatusPoll();
            stopEvfStreaming();
            resetEvfTransportState("explicit-disconnect");
            if (evfSocket != null) {
                try {
                    evfSocket.off();
                    evfSocket.disconnect();
                } catch (Exception ignored) {
                }
                evfSocket = null;
                boundEvfSocketUrl = null;
            }
            if (socket != null) {
                socket.disconnect();
            }
        } catch (Exception e) {
            Log.e(TAG, "disconnect", e);
        }
    }

    public void joinMachineRoom(String machineId) {
        if (machineId == null || machineId.trim().isEmpty()) {
            return;
        }
        pendingMachineRoomId = machineId.trim().toUpperCase();
        if (socket != null && socket.connected()) {
            try {
                socket.emit("join-machine-room", pendingMachineRoomId);
            } catch (Exception e) {
                Log.e(TAG, "joinMachineRoom error", e);
            }
        } else if (socket != null) {
            Log.d(TAG, "Machine room queued until socket connects: " + pendingMachineRoomId);
        }
    }

    public void joinMachineAppRoom(String machineId, String platform, String product) {
        if (machineId == null || machineId.trim().isEmpty()) {
            return;
        }
        pendingMachineAppRoomId = machineId.trim().toUpperCase();
        pendingAppPlatform = platform != null ? platform.trim().toLowerCase() : null;
        pendingAppProduct = product != null ? product.trim().toLowerCase() : null;
        if (socket != null && socket.connected()) {
            emitJoinMachineAppRoomIfPending();
        } else if (socket != null) {
            Log.d(TAG, "Machine-app room queued until socket connects: " + pendingMachineAppRoomId);
        }
        connectEvfSocketIfWanted();
    }

    public void joinUserRoom(String token) {
        if (token == null || token.trim().isEmpty()) {
            return;
        }
        pendingUserToken = token.trim();
        emitJoinUserRoomIfPending();
    }

    private void emitJoinUserRoomIfPending() {
        if (socket == null || !socket.connected()
                || pendingUserToken == null || pendingUserToken.isEmpty()) {
            return;
        }
        try {
            socket.emit("join-user-room", pendingUserToken);
            Log.d(TAG, "join-user-room");
        } catch (Exception e) {
            Log.e(TAG, "join-user-room error", e);
        }
    }

    /** Gọi sau khi người dùng vừa cấp quyền vị trí. */
    public void reportMachineLocation() {
        if (socket != null && socket.connected() && pendingMachineAppRoomId != null) {
            MachineLocationReporter.start(appContext, socket, pendingMachineAppRoomId);
        }
    }

    private void emitJoinMachineAppRoomIfPending() {
        if (socket == null || !socket.connected()
                || pendingMachineAppRoomId == null || pendingMachineAppRoomId.isEmpty()) {
            return;
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("machineCode", pendingMachineAppRoomId);
            if (pendingAppPlatform != null && !pendingAppPlatform.isEmpty()) {
                payload.put("platform", pendingAppPlatform);
            }
            if (pendingAppProduct != null && !pendingAppProduct.isEmpty()) {
                payload.put("product", pendingAppProduct);
            }
            socket.emit("join-machine-app-room", payload);
            Log.d(TAG, "join-machine-app-room " + payload);
            MachineLocationReporter.start(appContext, socket, pendingMachineAppRoomId);
        } catch (Exception e) {
            Log.e(TAG, "emitJoinMachineAppRoomIfPending error", e);
        }
    }

    private void emitJoinMachineEvfRoomIfPending() {
        Socket current = evfSocket;
        if (current == null || !current.connected()
                || pendingMachineAppRoomId == null || pendingMachineAppRoomId.isEmpty()) return;
        String product = pendingAppProduct != null ? pendingAppProduct : "";
        if (pendingMachineAppRoomId.equals(joinedEvfMachineRoomId)
                && product.equals(joinedEvfProduct)) return;
        try {
            JSONObject payload = new JSONObject();
            payload.put("machineCode", pendingMachineAppRoomId);
            if (pendingAppPlatform != null && !pendingAppPlatform.isEmpty()) {
                payload.put("platform", pendingAppPlatform);
            }
            if (pendingAppProduct != null && !pendingAppProduct.isEmpty()) {
                payload.put("product", pendingAppProduct);
            }
            current.emit("join-machine-evf-room", payload);
            joinedEvfMachineRoomId = pendingMachineAppRoomId;
            joinedEvfProduct = product;
            Log.i(TAG, "EVF transport joined machine-evf room: " + payload);
        } catch (Exception e) {
            Log.e(TAG, "EVF join-machine-evf-room error", e);
        }
    }
}
