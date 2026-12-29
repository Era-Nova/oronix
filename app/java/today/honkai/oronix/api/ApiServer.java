package today.honkai.oronix.api;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.BridgeEndpointRegistry;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;

/**
 * Per-instance host Unix {@code SOCK_SEQPACKET} + {@code SCM_RIGHTS} API broker daemon.
 *
 * Bridges guest {@code oronix-api} / {@code termux-*} CLI requests ({@code jx_vapi_proto.h})
 * on {@code <vapiDir>/ctl} (bind-mounted into guest {@code /run/user/0/api.sock}) to
 * {@link ApiBridgeClient}.
 *
 * Zero-cost when disabled: allocates 0 threads, 0 sockets, and 0 Binder connections unless API
 * Bridge is enabled in preferences AND an instance registers.
 */
public final class ApiServer {
    private static final String LOG_SOURCE = "ApiServer";
    private static final int WORKER_POOL_SIZE = ApiBridgeLogic.MAX_CONCURRENT_CALLS;
    private static final long ACCEPT_JOIN_TIMEOUT_MS = 1_000L;
    private static final int INITIAL_REQ_TIMEOUT_MS = 5_000;
    private static final int WRITE_TIMEOUT_MS = 5_000;
    private static final int CANCEL_POLL_SLICE_MS = 200;
    private static final long FAST_RPC_WAIT_MS = 15L;
    private static final long BIND_WAIT_MS = 2_500L;
    private static final long STATUS_BIND_WAIT_MS = 1_500L;

    public interface StatusListener {
        void onApiServerStatusChanged();
    }

    private static final BridgeEndpointRegistry<InstanceEndpoint> REGISTRY = new BridgeEndpointRegistry<>();
    private static final CopyOnWriteArrayList<StatusListener> statusListeners =
        new CopyOnWriteArrayList<>();
    private static volatile BridgeResources bridge;
    private static final AtomicInteger workerSeq = new AtomicInteger(0);
    private static final AtomicInteger liveCallCount = new AtomicInteger(0);

    private static final class BridgeResources {
        final Context app;
        final ExecutorService workerPool = Executors.newFixedThreadPool(WORKER_POOL_SIZE, r -> {
            Thread t = new Thread(r, "Oronix-ApiWorker-" + workerSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        private boolean consumerAcquired;
        private boolean stopped;

        BridgeResources(Context app) {
            this.app = app;
        }

        synchronized void activate() {
            if (stopped || consumerAcquired) return;
            consumerAcquired = true;
            ApiBridgeClient.getInstance().acquireConsumer(app);
        }

        synchronized void deactivate() {
            if (stopped) return;
            stopped = true;
            if (consumerAcquired) {
                ApiBridgeClient.getInstance().releaseConsumer();
            }
            workerPool.shutdownNow();
        }
    }

    private static final class ActiveClientCall {
        final int clientFd;
        final int reqId;
        final Object writeLock = new Object();
        final AtomicBoolean respSent = new AtomicBoolean(false);
        final CountDownLatch doneLatch = new CountDownLatch(1);
        volatile ApiBridgeClient.InvokeHandle handle;
        volatile boolean cancelledByHost = false;
        boolean clientClosed = false;

        ActiveClientCall(int clientFd, int reqId) {
            this.clientFd = clientFd;
            this.reqId = reqId;
        }

        void sendHostErrorIfNeeded(int resultCode, String message) {
            if (!respSent.compareAndSet(false, true)) {
                return;
            }
            byte[] pkt = ApiServerLogic.encodeErrorRespPacket(reqId, resultCode, message);
            synchronized (writeLock) {
                if (!clientClosed) {
                    PtyBridge.sendUnixPacketWithFd(
                        clientFd, pkt, 0, pkt.length, -1, WRITE_TIMEOUT_MS);
                }
            }
        }

        void cancelFromHost(String reason) {
            cancelledByHost = true;
            ApiBridgeClient.InvokeHandle h = handle;
            if (h != null) {
                h.cancel();
            }
            sendHostErrorIfNeeded(ApiBridgeLogic.ERR_DISABLED, reason);
            doneLatch.countDown();
        }
    }

    private static final class InstanceEndpoint {
        final String instId;
        final Context app;
        final ApiHostPolicy hostPolicy;
        final File ctlSockFile;
        final int listenFd;
        final int wakeReadFd;
        final int wakeWriteFd;
        final Object callsLock = new Object();
        final List<ActiveClientCall> activeCalls = new ArrayList<>();
        volatile boolean closed = false;
        Thread acceptThread;

        InstanceEndpoint(
                String instId,
                Context app,
                ApiHostPolicy hostPolicy,
                File ctlSockFile,
                int listenFd,
                int wakeReadFd,
                int wakeWriteFd) {
            this.instId = instId;
            this.app = app;
            this.hostPolicy = ApiHostPolicy.orFailClosed(hostPolicy);
            this.ctlSockFile = ctlSockFile;
            this.listenFd = listenFd;
            this.wakeReadFd = wakeReadFd;
            this.wakeWriteFd = wakeWriteFd;
        }
    }

    private ApiServer() {}

    public static void addStatusListener(StatusListener listener) {
        if (listener != null) {
            statusListeners.addIfAbsent(listener);
        }
    }

    public static void removeStatusListener(StatusListener listener) {
        if (listener != null) {
            statusListeners.remove(listener);
        }
    }

    public static int activeInstanceCount() {
        return REGISTRY.activeCount();
    }

    public static int activeCallCount() {
        return Math.max(0, liveCallCount.get());
    }

    public static boolean isRunning() {
        return activeInstanceCount() > 0;
    }

    /**
     * Immediately disconnects all active API Bridge sessions: marks every active endpoint
     * disconnected and cancels all in-flight companion calls while keeping bind-mounted
     * {@code ctl} sockets intact until instances stop.
     */
    public static void disconnectAllSessions() {
        for (InstanceEndpoint ep : REGISTRY.disconnectAll()) {
            cancelAllEndpointCalls(ep, "API Bridge disconnected");
        }
        notifyStatusListeners();
    }

    /**
     * Re-arms previously disconnected endpoints when the user toggles API Bridge back ON while
     * instances are already running, or disconnects them immediately when toggled OFF.
     */
    public static void onApiBridgeEnabledChanged(Context ctx, boolean enabled) {
        if (!enabled) {
            disconnectAllSessions();
            return;
        }
        Context app = ctx != null ? ctx.getApplicationContext() : null;
        if (REGISTRY.reconnectAll() && app != null) {
            ApiBridgeClient.getInstance().refreshStatus(app);
        }
        notifyStatusListeners();
    }

    public static boolean registerInstance(
            Context ctx, String instId, File vapiDir, ApiHostPolicy hostPolicy) {
        if (ctx == null || instId == null || instId.isEmpty() || vapiDir == null) {
            return false;
        }
        Context app = ctx.getApplicationContext();
        if (!PrefsStore.isApiBridgeEnabled(app)) {
            return false;
        }
        /* Tear down any prior endpoint for instId BEFORE binding the new ctl socket so old
         * cleanup cannot unlink the new socket. */
        InstanceEndpoint prior = REGISTRY.detachForReplace(instId);
        InstanceEndpoint ep = null;
        boolean committed = false;
        try {
            if (prior != null) teardownEndpoint(prior, null);
            ep = bindEndpoint(app, instId, vapiDir, hostPolicy);
            if (ep == null) return false;
            BridgeEndpointRegistry.Registration<InstanceEndpoint> registration;
            BridgeResources current;
            synchronized (REGISTRY) {
                registration = REGISTRY.commitRegister(
                    instId, ep, () -> PrefsStore.isApiBridgeEnabled(app), () -> {
                        bridge = new BridgeResources(app);
                        return true;
                    });
                current = registration.accepted ? bridge : null;
            }
            if (!registration.accepted) return false;
            committed = true;
            if (registration.startedBridge) current.activate();
            if (registration.replaced != null) teardownEndpoint(registration.replaced, ep);
            startAcceptThread(ep, current.workerPool);
            ApiBridgeClient.getInstance().refreshStatus(app);
            notifyStatusListeners();
            return true;
        } catch (RuntimeException | Error failure) {
            // SessionResources cannot unregister an endpoint until this method returns true.
            if (committed) unregisterInstance(instId);
            throw failure;
        } finally {
            if (!committed) {
                if (ep != null) teardownEndpoint(ep, null);
                if (prior != null) finishUnregister(instId);
            }
        }
    }

    private static InstanceEndpoint bindEndpoint(
            Context app, String instId, File vapiDir, ApiHostPolicy hostPolicy) {
        if (!PosixFs.ensurePrivateDirNoFollow(vapiDir, 0700)) {
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Failed to prepare vapi directory");
            return null;
        }

        File ctlSock = new File(vapiDir, "ctl");
        int listenFd = PtyBridge.listenUnixSeqpacket(ctlSock.getPath());
        if (listenFd < 0) {
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "listenUnixSeqpacket failed (err=" + listenFd + ")");
            return null;
        }
        int[] wakePipe = PtyBridge.createWakePipe();
        if (wakePipe == null || wakePipe.length != 2) {
            PtyBridge.closeFd(listenFd);
            PosixFs.removeIfFileOrSymlink(ctlSock);
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "createWakePipe failed");
            return null;
        }

        return new InstanceEndpoint(instId, app, hostPolicy, ctlSock, listenFd, wakePipe[0], wakePipe[1]);
    }

    private static void startAcceptThread(InstanceEndpoint ep, ExecutorService pool) {
        String shortId = ep.instId.substring(0, Math.min(ep.instId.length(), 8));
        Thread t = new Thread(() -> acceptLoop(ep, pool), "Oronix-ApiCtl-" + shortId);
        t.setDaemon(true);
        synchronized (ep) {
            if (ep.closed) return;
            ep.acceptThread = t;
            t.start();
        }
    }

    public static void unregisterInstance(String instId) {
        if (instId == null || instId.isEmpty()) return;
        InstanceEndpoint ep = REGISTRY.detachForUnregister(instId);
        if (ep == null) return;
        try {
            teardownEndpoint(ep, null);
        } finally {
            finishUnregister(instId);
        }
    }

    private static void finishUnregister(String instId) {
        BridgeResources toStop;
        synchronized (REGISTRY) {
            BridgeResources current = bridge;
            boolean stoppedBridge = REGISTRY.finishUnregister(instId, () -> bridge = null);
            toStop = stoppedBridge ? current : null;
        }
        if (toStop != null) {
            toStop.deactivate();
        }
        notifyStatusListeners();
    }

    private static void teardownEndpoint(InstanceEndpoint ep, InstanceEndpoint replacement) {
        Thread t;
        synchronized (ep) {
            ep.closed = true;
            t = ep.acceptThread;
        }
        cancelAllEndpointCalls(ep, "Instance API bridge stopped");
        try {
            PtyBridge.writeFd(ep.wakeWriteFd, new byte[]{1}, 1);
        } catch (Throwable ignored) {}
        /* Close write end before join so acceptThread wakes on POLLHUP even if pipe was full. */
        PtyBridge.closeFd(ep.wakeWriteFd);
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(ACCEPT_JOIN_TIMEOUT_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        PtyBridge.closeFd(ep.listenFd);
        PtyBridge.closeFd(ep.wakeReadFd);
        // A competing commit may already own the same path.
        if (replacement == null || !ep.ctlSockFile.equals(replacement.ctlSockFile)) {
            PosixFs.removeIfFileOrSymlink(ep.ctlSockFile);
        }
    }

    private static void cancelAllEndpointCalls(InstanceEndpoint ep, String reason) {
        if (ep == null) return;
        List<ActiveClientCall> calls;
        synchronized (ep.callsLock) {
            if (ep.activeCalls.isEmpty()) return;
            calls = new ArrayList<>(ep.activeCalls);
        }
        for (ActiveClientCall call : calls) {
            call.cancelFromHost(reason);
        }
    }

    private static void acceptLoop(InstanceEndpoint ep, ExecutorService pool) {
        while (!ep.closed) {
            int clientFd = PtyBridge.acceptUnixClient(ep.listenFd, ep.wakeReadFd);
            if (clientFd == -2 || ep.closed) {
                if (clientFd >= 0) PtyBridge.closeFd(clientFd);
                break;
            }
            if (clientFd < 0) {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            try {
                pool.execute(() -> handleClient(ep, clientFd));
            } catch (RejectedExecutionException rejected) {
                PtyBridge.closeFd(clientFd);
            }
        }
    }

    private static void handleClient(InstanceEndpoint ep, int clientFd) {
        ParcelFileDescriptor inPfd = null;
        ActiveClientCall activeCall = null;
        boolean callCounted = false;
        boolean fdClosed = false;
        try {
            byte[] reqBuf = new byte[ApiServerLogic.VAPI_MAX_PACKET_BYTES];
            int[] outFd = new int[] { -1 };
            int n = PtyBridge.recvUnixPacketWithFd(
                clientFd, reqBuf, 0, reqBuf.length, outFd, INITIAL_REQ_TIMEOUT_MS);
            int rawInFd = outFd[0];
            if (rawInFd >= 0) {
                try {
                    inPfd = ParcelFileDescriptor.adoptFd(rawInFd);
                } catch (Throwable t) {
                    PtyBridge.closeFd(rawInFd);
                }
            }
            if (n <= 0) {
                return;
            }

            ApiServerLogic.PacketHeader hdr = ApiServerLogic.parseHeader(reqBuf, 0, n);
            if (hdr == null || hdr.msgType != ApiServerLogic.VAPI_MSG_REQ || hdr.reqId == 0) {
                int rid = (hdr != null) ? hdr.reqId : 0;
                sendPacketDirect(
                    clientFd,
                    ApiServerLogic.encodeErrorRespPacket(
                        rid, ApiBridgeLogic.ERR_INVALID_ARGS, "Invalid VAPI request header"),
                    -1);
                return;
            }

            ApiServerLogic.ParsedRequest req = ApiServerLogic.parseRequestJson(
                reqBuf, ApiServerLogic.VAPI_HDR_SIZE, hdr.payloadLen);
            if (req == null) {
                sendPacketDirect(
                    clientFd,
                    ApiServerLogic.encodeErrorRespPacket(
                        hdr.reqId, ApiBridgeLogic.ERR_INVALID_ARGS, "Invalid VAPI request JSON"),
                    -1);
                return;
            }

            Context ctx = ep.app;
            if (ApiBridgeLogic.METHOD_SYSTEM_STATUS.equals(req.method)) {
                handleSystemStatus(ctx, ep, clientFd, hdr.reqId);
                return;
            }

            if (!REGISTRY.isEndpointActive(ep) || !PrefsStore.isApiBridgeEnabled(ctx)) {
                sendPacketDirect(
                    clientFd,
                    ApiServerLogic.encodeErrorRespPacket(
                        hdr.reqId, ApiBridgeLogic.ERR_DISABLED, "API Bridge disconnected"),
                    -1);
                return;
            }

            activeCall = new ActiveClientCall(clientFd, hdr.reqId);
            boolean endpointInactive = false;
            synchronized (ep.callsLock) {
                if (!REGISTRY.isEndpointActive(ep)) {
                    endpointInactive = true;
                } else {
                    ep.activeCalls.add(activeCall);
                }
            }
            if (endpointInactive) {
                activeCall = null;
                sendPacketDirect(
                    clientFd,
                    ApiServerLogic.encodeErrorRespPacket(
                        hdr.reqId, ApiBridgeLogic.ERR_DISABLED, "API Bridge disconnected"),
                    -1);
                return;
            }

            liveCallCount.incrementAndGet();
            callCounted = true;
            notifyStatusListeners();

            final ActiveClientCall callRef = activeCall;
            final int reqId = hdr.reqId;
            ApiBridgeClient.CallListener callListener = new ApiBridgeClient.CallListener() {
                @Override
                public void onEvent(int eventType, String jsonPayload) {
                    String guestPayload = (eventType == ApiBridgeLogic.EVENT_ACTION_REQUIRED)
                        ? ApiServerLogic.redactActionToken(jsonPayload)
                        : jsonPayload;
                    byte[] pkt = ApiServerLogic.encodeEventPacket(reqId, eventType, guestPayload);
                    synchronized (callRef.writeLock) {
                        if (callRef.respSent.get() || callRef.clientClosed) {
                            return;
                        }
                        PtyBridge.sendUnixPacketWithFd(
                            clientFd, pkt, 0, pkt.length, -1, WRITE_TIMEOUT_MS);
                    }
                }

                @Override
                public void onResult(int resultCode, String jsonPayload, ParcelFileDescriptor outPfd) {
                    try {
                        boolean hasFd = (outPfd != null && resultCode == ApiBridgeLogic.RESULT_OK);
                        byte[] pkt = ApiServerLogic.encodeRespPacket(
                            reqId, resultCode, jsonPayload, hasFd);
                        int fdToSend = -1;
                        if (hasFd) {
                            ApiServerLogic.PacketHeader encodedHdr =
                                ApiServerLogic.parseHeader(pkt, 0, pkt.length);
                            if (encodedHdr != null
                                    && (encodedHdr.flags & ApiServerLogic.VAPI_FLAG_HAS_FD) != 0) {
                                fdToSend = outPfd.getFd();
                            }
                        }
                        synchronized (callRef.writeLock) {
                            if (callRef.respSent.compareAndSet(false, true) && !callRef.clientClosed) {
                                PtyBridge.sendUnixPacketWithFd(
                                    clientFd, pkt, 0, pkt.length, fdToSend, WRITE_TIMEOUT_MS);
                            }
                        }
                    } finally {
                        ApiBridgeProtocol.closeQuietly(outPfd);
                        callRef.doneLatch.countDown();
                    }
                }
            };

            int invokeFlags = 0;
            if ((hdr.flags & ApiServerLogic.VAPI_FLAG_STREAM) != 0) {
                invokeFlags |= ApiBridgeLogic.INVOKE_FLAG_STREAM;
            }
            if (ep.hostPolicy.isHostForeground()) {
                invokeFlags |= ApiBridgeLogic.INVOKE_FLAG_HOST_FOREGROUND;
            }

            ParcelFileDescriptor fdToPass = inPfd;
            inPfd = null; /* Ownership transferred to ApiBridgeClient.invokeAsync. */
            ApiBridgeClient.InvokeHandle handle = ApiBridgeClient.getInstance().invokeAsync(
                ctx, invokeFlags, req.method, req.paramsJson, fdToPass, BIND_WAIT_MS, ep.hostPolicy, callListener);
            callRef.handle = handle;

            if (handle == null) {
                return;
            }
            if (!REGISTRY.isEndpointActive(ep) || callRef.cancelledByHost) {
                handle.cancel();
                callRef.sendHostErrorIfNeeded(ApiBridgeLogic.ERR_DISABLED, "API Bridge disconnected");
                return;
            }

            boolean isStream = (hdr.flags & ApiServerLogic.VAPI_FLAG_STREAM) != 0;
            long startNs = System.nanoTime();
            if (!callRef.doneLatch.await(FAST_RPC_WAIT_MS, TimeUnit.MILLISECONDS)) {
                byte[] ctrlBuf = new byte[Math.max(256, ApiServerLogic.VAPI_HDR_SIZE + 64)];
                while (callRef.doneLatch.getCount() > 0L) {
                    if (!REGISTRY.isEndpointActive(ep) || callRef.cancelledByHost) {
                        handle.cancel();
                        callRef.sendHostErrorIfNeeded(
                            ApiBridgeLogic.ERR_DISABLED, "API Bridge disconnected");
                        break;
                    }
                    if (!isStream) {
                        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                        if (elapsedMs >= ApiServerLogic.VAPI_ACTION_TIMEOUT_MS) {
                            handle.cancel();
                            callRef.sendHostErrorIfNeeded(
                                ApiBridgeLogic.ERR_TIMEOUT, "API call timed out");
                            break;
                        }
                    }
                    int cn = PtyBridge.recvUnixPacket(
                        clientFd, ctrlBuf, 0, ctrlBuf.length, CANCEL_POLL_SLICE_MS);
                    if (cn > 0) {
                        ApiServerLogic.PacketHeader ch = ApiServerLogic.parseHeader(ctrlBuf, 0, cn);
                        if (ch != null && ch.msgType == ApiServerLogic.VAPI_MSG_CANCEL
                                && (ch.reqId == 0 || ch.reqId == reqId)) {
                            handle.cancel();
                            callRef.sendHostErrorIfNeeded(
                                ApiBridgeLogic.ERR_CANCELLED, "Cancelled by guest");
                            break;
                        }
                    } else if (cn == 0) {
                        /* Guest closed socket (SIGINT/SIGTERM/crash): cancel companion immediately. */
                        handle.cancel();
                        break;
                    } else if (cn != -2) {
                        handle.cancel();
                        break;
                    }
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (activeCall != null && activeCall.handle != null) {
                activeCall.handle.cancel();
            }
        } catch (Throwable t) {
            AppLogStore.append(ep.instId, AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Client handler error: " + t.getClass().getSimpleName());
        } finally {
            ApiBridgeProtocol.closeQuietly(inPfd);
            if (activeCall != null) {
                synchronized (ep.callsLock) {
                    ep.activeCalls.remove(activeCall);
                }
                synchronized (activeCall.writeLock) {
                    activeCall.clientClosed = true;
                    PtyBridge.closeFd(clientFd);
                    fdClosed = true;
                }
            }
            if (!fdClosed) {
                PtyBridge.closeFd(clientFd);
            }
            if (callCounted) {
                liveCallCount.decrementAndGet();
                notifyStatusListeners();
            }
        }
    }

    private static void handleSystemStatus(
            Context ctx, InstanceEndpoint ep, int clientFd, int reqId) {
        ApiBridgeClient client = ApiBridgeClient.getInstance();
        ApiBridgeClient.StatusSnapshot snap =
            (REGISTRY.isEndpointActive(ep) && PrefsStore.isApiBridgeEnabled(ctx))
                ? client.refreshStatusBlocking(ctx, STATUS_BIND_WAIT_MS)
                : client.getStatusSnapshot(ctx);
        String json = ApiServerLogic.buildSystemStatusJson(
            snap.state.name().toLowerCase(Locale.ROOT),
            snap.enabledInOronix,
            snap.installed,
            snap.signatureValid,
            snap.bound,
            snap.protocolVersion,
            snap.statusFlags,
            snap.domainPolicyPacked,
            snap.activeCalls);
        sendPacketDirect(
            clientFd,
            ApiServerLogic.encodeRespPacket(reqId, ApiBridgeLogic.RESULT_OK, json, false),
            -1);
    }

    private static void sendPacketDirect(int clientFd, byte[] pkt, int fdToSend) {
        PtyBridge.sendUnixPacketWithFd(
            clientFd, pkt, 0, pkt.length, fdToSend, WRITE_TIMEOUT_MS);
    }

    private static void notifyStatusListeners() {
        for (StatusListener l : statusListeners) {
            try {
                l.onApiServerStatusChanged();
            } catch (Throwable ignored) {}
        }
    }
}
