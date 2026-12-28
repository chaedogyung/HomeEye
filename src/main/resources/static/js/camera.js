/**
 * HomeEye 카메라 송출 화면 스크립트 (camera.js)
 *
 * 주요 역할:
 * 1. 카메라/화면공유/테스트 스트림 캡처 및 전·후면 카메라 전환, Screen Wake Lock 유지
 * 2. 암호화된 peerToken 기반 WebSocket 시그널링 및 1:N WebRTC P2P 영상/음성 송출
 * 3. NAT/방화벽 등으로 P2P 연결 불가 시 서버 중계(JPEG 프레임) 폴백 송출 지원
 * 4. 세션 유지(/bff/session/keepalive) 및 원격 전체 로그아웃 시 즉시 송출 중단/로그인 이동
 */
document.addEventListener("DOMContentLoaded", function () {
    // 이 화면을 벗어나 메인으로 돌아갔을 때 자동 진입이 다시 일어나지 않도록 표시
    sessionStorage.setItem("skipAutoEnter", "1");

    // 1. HTML 요소 가져오기
    const videoElement = document.getElementById("cameraFeed");
    const errorMessage = document.getElementById("errorMessage");
    const errorTitle = document.getElementById("errorTitle");
    const errorDetail = document.getElementById("errorDetail");
    const statusBadge = document.getElementById("statusBadge");
    const driveBadge = document.getElementById("driveBadge");
    const btnSwitchCamera = document.getElementById("btnSwitchCamera");
    const btnToggleDriveRec = document.getElementById("btnToggleDriveRec");
    const btnStopCamera = document.getElementById("btnStopCamera");
    const btnRetryCamera = document.getElementById("btnRetryCamera");
    const btnScreenShare = document.getElementById("btnScreenShare");
    const btnTestStream = document.getElementById("btnTestStream");
    const btnPowerSave = document.getElementById("btnPowerSave");
    const powerSaveOverlay = document.getElementById("powerSaveOverlay");
    const powerSaveClock = document.getElementById("powerSaveClock");

    let powerSaveClockTimer = null;
    function updatePowerSaveClock() {
        if (!powerSaveClock) return;
        const now = new Date();
        const hh = String(now.getHours()).padStart(2, '0');
        const mm = String(now.getMinutes()).padStart(2, '0');
        powerSaveClock.textContent = `${hh}:${mm}`;
    }
    if (btnPowerSave && powerSaveOverlay) {
        btnPowerSave.addEventListener("click", () => {
            updatePowerSaveClock();
            powerSaveOverlay.style.display = "flex";
            powerSaveClockTimer = setInterval(updatePowerSaveClock, 15000);
        });
        powerSaveOverlay.addEventListener("click", () => {
            powerSaveOverlay.style.display = "none";
            if (powerSaveClockTimer) {
                clearInterval(powerSaveClockTimer);
                powerSaveClockTimer = null;
            }
        });
    }

    if (window.HomeEyeE2EE && typeof window.HomeEyeE2EE.protectMediaElement === 'function') {
        window.HomeEyeE2EE.protectMediaElement(videoElement);
    }

    let deviceName = "카메라";
    let currentStream = null;
    let currentBadgeLabel = "송출 중";
    let testStreamTimer = null;
    let useFrontCamera = true;
    let isStopping = false;

    // Google Drive 자동 녹화 및 업로드 상태 (Google 로그인 + 카메라 등록 기기 전용)
    let isGoogleLogin = false;
    let driveRecordingEnabled = false;
    let driveAutoRecordActive = true;
    let driveAuthNeeded = false;
    let driveSegmentMs = 60 * 1000;
    let mediaRecorder = null;
    let driveSegmentTimer = null;
    let driveUploadQueue = [];
    let isUploadingDrive = false;
    let driveSavedCount = 0;
    let driveLastError = null;
    let driveRestartOnStop = false;

    // WebRTC & WebSocket 관련 변수 (암호화된 peerToken별 1:1 관리)
    let signalingSocket = null;
    let pendingWsTicket = null;
    let heartbeatTimer = null;
    let reconnectTimer = null;
    let reconnectAttempt = 0;
    let sessionKeepAliveTimer = null;
    let wakeLockSentinel = null;

    // 종단간 암호화(ECDH P-256 + AES-256-GCM) 상태
    let e2eeSession = null;
    const e2eePeers = new Map(); // viewerPeerToken -> { aesKey, sasCode, sendSeq, lastRecvSeq }
    const e2eeKeySent = new Set(); // viewerPeerToken

    let iceServersConfig = {
        iceServers: [
            { urls: 'stun:stun.l.google.com:19302' },
            { urls: 'stun:stun1.l.google.com:19302' }
        ],
        iceCandidatePoolSize: 4
    };
    const peerConnections = new Map(); // viewerPeerToken -> RTCPeerConnection
    const pendingCandidates = new Map(); // viewerPeerToken -> RTCIceCandidateInit[]
    const remoteAudios = new Map(); // viewerPeerToken -> HTMLAudioElement

    // 외부망(엄격한 5G CGNAT/방화벽)에서 WebRTC가 차단된 뷰어용 E2EE 서버 중계 폴백
    const relayViewers = new Set(); // viewerPeerToken
    let relayTimer = null;
    let relayCanvas = null;
    let relayCtx = null;
    let isEncodingRelayFrame = false;

    function updateStatusBadge(customText) {
        if (!statusBadge) return;
        if (!currentStream) {
            statusBadge.style.display = 'none';
            return;
        }
        statusBadge.style.display = 'flex';
        statusBadge.textContent = '';

        const icon = document.createElement('i');
        if (customText) {
            icon.className = 'fa-solid fa-circle-notch fa-spin';
            icon.style.color = '#f59e0b';
            statusBadge.appendChild(icon);
            statusBadge.appendChild(document.createTextNode(' ' + customText));
            return;
        }

        icon.className = 'fa-solid fa-circle';
        icon.style.color = 'red';
        statusBadge.appendChild(icon);

        const activeViewers = new Set([...peerConnections.keys(), ...relayViewers]);
        let suffix = '';
        if (activeViewers.size === 1) {
            const onlyToken = activeViewers.values().next().value;
            const peerCtx = e2eePeers.get(onlyToken);
            suffix = peerCtx ? ` · 시청 1 · E2EE ${peerCtx.sasCode}` : ' · 시청 1';
        } else if (activeViewers.size > 1) {
            suffix = ` · 시청 ${activeViewers.size} · E2EE`;
        } else {
            suffix = ' · E2EE 대기';
        }
        statusBadge.appendChild(document.createTextNode(' ' + currentBadgeLabel + suffix));
    }

    // 집에서 거치한 스마트폰 화면이 꺼져 송출이 중단되지 않도록 Wake Lock 요청
    async function requestWakeLock() {
        if (!('wakeLock' in navigator) || wakeLockSentinel) return;
        try {
            wakeLockSentinel = await navigator.wakeLock.request('screen');
            wakeLockSentinel.addEventListener('release', () => {
                wakeLockSentinel = null;
            });
        } catch (_) {
        }
    }

    function releaseWakeLock() {
        if (wakeLockSentinel) {
            wakeLockSentinel.release().catch(() => {});
            wakeLockSentinel = null;
        }
    }

    // 인증된 서버 세션에서 WebRTC 설정, 1회용 WebSocket 티켓(wsTicket) 및 기기 이름 로드
    async function loadSessionConfig() {
        const res = await fetch('/bff/webrtc/config', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ role: 'CAMERA' })
        });
        if (res.status === 401) {
            isStopping = true;
            alert("로그인이 필요합니다.");
            window.location.href = '/login';
            return false;
        }
        if (res.status === 403) {
            isStopping = true;
            let msg = "카메라로 등록된 기기에서만 송출할 수 있습니다.";
            try {
                const errData = await res.json();
                if (errData && errData.message) msg = errData.message;
            } catch (_) {
            }
            alert(msg);
            window.location.href = '/';
            return false;
        }
        if (res.ok) {
            const data = await res.json();
            if (Array.isArray(data.iceServers) && data.iceServers.length > 0) {
                iceServersConfig = {
                    iceServers: data.iceServers,
                    iceCandidatePoolSize: data.iceCandidatePoolSize || 4
                };
            }
            if (data.deviceName) {
                deviceName = data.deviceName;
            }
            if (data.wsTicket) {
                pendingWsTicket = data.wsTicket;
            }
            isGoogleLogin = Boolean(data.googleLogin);
            driveRecordingEnabled = Boolean(data.driveRecordingEnabled);
            driveAutoRecordActive = data.driveOptIn !== false;
            if (typeof data.driveSegmentSeconds === 'number' && data.driveSegmentSeconds >= 15) {
                driveSegmentMs = data.driveSegmentSeconds * 1000;
            }
            if (isGoogleLogin && driveAutoRecordActive && !driveRecordingEnabled) {
                driveAuthNeeded = true;
            }
            updateDriveUi();
            return true;
        }
        return false;
    }

    async function ensureE2eeSession() {
        if (!window.HomeEyeE2EE || !window.HomeEyeE2EE.isSupported()) {
            return null;
        }
        if (!e2eeSession) {
            e2eeSession = await window.HomeEyeE2EE.createSession();
        }
        return e2eeSession;
    }

    async function sendE2eePublicKey(viewerToken) {
        const session = await ensureE2eeSession();
        if (!session) return;
        e2eeKeySent.add(viewerToken);
        sendSignal({
            type: 'e2ee_key',
            targetPeerToken: viewerToken,
            jwk: session.publicJwk
        });
    }

    function sendSignal(payload) {
        if (signalingSocket && signalingSocket.readyState === WebSocket.OPEN) {
            signalingSocket.send(JSON.stringify(payload));
        }
    }

    function clearSocketTimers() {
        if (heartbeatTimer) {
            clearInterval(heartbeatTimer);
            heartbeatTimer = null;
        }
        if (reconnectTimer) {
            clearTimeout(reconnectTimer);
            reconnectTimer = null;
        }
    }

    function startSessionKeepAlive() {
        if (sessionKeepAliveTimer) return;
        sessionKeepAliveTimer = setInterval(async () => {
            if (isStopping) return;
            try {
                const res = await fetch('/bff/session/keepalive', { method: 'POST' });
                if (res.status === 401) {
                    isStopping = true;
                    alert("로그인 세션이 만료되었습니다. 다시 로그인해 주세요.");
                    window.location.href = '/login';
                }
            } catch (_) {
            }
        }, 15 * 60 * 1000);
    }

    function stopSessionKeepAlive() {
        if (sessionKeepAliveTimer) {
            clearInterval(sessionKeepAliveTimer);
            sessionKeepAliveTimer = null;
        }
    }

    function scheduleReconnect() {
        if (isStopping || !currentStream || reconnectTimer) return;
        const delay = Math.min(10000, 1500 * Math.pow(2, reconnectAttempt));
        reconnectAttempt = Math.min(reconnectAttempt + 1, 5);
        updateStatusBadge('서버 재연결 중...');

        reconnectTimer = setTimeout(async () => {
            reconnectTimer = null;
            if (isStopping || !currentStream) return;
            try {
                const res = await fetch('/bff/session/keepalive', { method: 'POST' });
                if (res.status === 401) {
                    isStopping = true;
                    window.location.href = '/login';
                    return;
                }
            } catch (_) {
                scheduleReconnect();
                return;
            }
            connectSignalingServer();
        }, delay);
    }

    const RELAY_TARGET_INTERVAL_MS = 80;       // 목표 12.5 FPS (기존 160ms 대비 2배)
    const RELAY_BACKPRESSURE_INTERVAL_MS = 120;
    const RELAY_MAX_BUFFERED_BYTES = 96 * 1024; // 96KB 초과 시 프레임 드롭으로 지연 누적 방지
    const RELAY_SOFT_BUFFERED_BYTES = 32 * 1024;
    let relayMimeType = null;

    function detectRelayMimeType(canvas) {
        if (relayMimeType) return relayMimeType;
        try {
            const probe = document.createElement('canvas');
            probe.width = 2;
            probe.height = 2;
            if (probe.toDataURL('image/webp').startsWith('data:image/webp')) {
                relayMimeType = 'image/webp';
                return relayMimeType;
            }
        } catch (_) {
        }
        relayMimeType = 'image/jpeg';
        return relayMimeType;
    }

    // 종단간 암호화(AES-256-GCM) 서버 중계 스트리밍 폴백 루프 (E2EE 키가 확립된 뷰어에만 암호문 전송)
    function ensureRelayLoop() {
        if (relayTimer || relayViewers.size === 0) return;
        if (!relayCanvas) {
            relayCanvas = document.createElement('canvas');
            relayCtx = relayCanvas.getContext('2d');
        }
        const mimeType = detectRelayMimeType(relayCanvas);

        function scheduleNext(delayMs) {
            if (relayViewers.size === 0) {
                stopRelayLoop();
                return;
            }
            relayTimer = setTimeout(sendNextRelayFrame, Math.max(10, delayMs));
        }

        function sendNextRelayFrame() {
            relayTimer = null;
            if (relayViewers.size === 0) {
                stopRelayLoop();
                return;
            }
            if (isEncodingRelayFrame || !signalingSocket || signalingSocket.readyState !== WebSocket.OPEN) {
                scheduleNext(60);
                return;
            }
            // 네트워크 혼잡 시 버퍼 누적 방지 (지연 누적 대신 최신 프레임 우선)
            const buffered = signalingSocket.bufferedAmount || 0;
            if (buffered > RELAY_MAX_BUFFERED_BYTES) {
                scheduleNext(60);
                return;
            }
            if (!videoElement || videoElement.readyState < 2 || !videoElement.videoWidth) {
                scheduleNext(80);
                return;
            }

            const startedAt = performance.now();
            const srcW = videoElement.videoWidth;
            const srcH = videoElement.videoHeight;
            const targetW = Math.min(640, srcW);
            const targetH = Math.max(180, Math.round((srcH * targetW) / srcW));

            if (relayCanvas.width !== targetW || relayCanvas.height !== targetH) {
                relayCanvas.width = targetW;
                relayCanvas.height = targetH;
            }

            isEncodingRelayFrame = true;
            try {
                relayCtx.drawImage(videoElement, 0, 0, targetW, targetH);
                relayCanvas.toBlob(async (blob) => {
                    try {
                        if (!blob || relayViewers.size === 0 || !window.HomeEyeE2EE) {
                            return;
                        }
                        const plainBuffer = await blob.arrayBuffer();
                        const targets = Array.from(relayViewers);
                        for (const viewerToken of targets) {
                            const peerCtx = e2eePeers.get(viewerToken);
                            // E2EE 키가 아직 확립되지 않은 뷰어에게는 절대 평문 프레임을 보내지 않음
                            if (!peerCtx) {
                                continue;
                            }
                            const enc = await window.HomeEyeE2EE.encryptFrame(peerCtx, plainBuffer);
                            sendSignal({
                                type: 'relay_frame_e2ee',
                                targetPeerToken: viewerToken,
                                iv: enc.iv,
                                seq: enc.seq,
                                ct: enc.ct
                            });
                        }
                    } catch (_) {
                    } finally {
                        isEncodingRelayFrame = false;
                        const elapsed = performance.now() - startedAt;
                        const targetInterval = (signalingSocket && signalingSocket.bufferedAmount > RELAY_SOFT_BUFFERED_BYTES)
                            ? RELAY_BACKPRESSURE_INTERVAL_MS
                            : RELAY_TARGET_INTERVAL_MS;
                        scheduleNext(targetInterval - elapsed);
                    }
                }, mimeType, 0.60);
            } catch (_) {
                isEncodingRelayFrame = false;
                scheduleNext(RELAY_TARGET_INTERVAL_MS);
            }
        }

        scheduleNext(0);
    }

    function stopRelayLoop() {
        if (relayTimer) {
            clearTimeout(relayTimer);
            relayTimer = null;
        }
        isEncodingRelayFrame = false;
    }

    function startRelayForViewer(viewerToken) {
        closePeerConnection(viewerToken);
        relayViewers.add(viewerToken);
        if (!e2eeKeySent.has(viewerToken)) {
            sendE2eePublicKey(viewerToken);
        }
        ensureRelayLoop();
        updateStatusBadge();
    }

    function stopRelayForViewer(viewerToken) {
        relayViewers.delete(viewerToken);
        if (relayViewers.size === 0) {
            stopRelayLoop();
        }
        updateStatusBadge();
    }

    // 2. 시그널링 서버(WebSocket) 연결 (1회용 wsTicket + 서버 세션 + HttpOnly 쿠키 + Origin 검증)
    async function connectSignalingServer() {
        if (isStopping) return;
        clearSocketTimers();
        if (signalingSocket && (signalingSocket.readyState === WebSocket.OPEN || signalingSocket.readyState === WebSocket.CONNECTING)) {
            try {
                signalingSocket.onclose = null;
                signalingSocket.close();
            } catch (_) {
            }
        }

        if (!pendingWsTicket) {
            const ok = await loadSessionConfig();
            if (!ok || !pendingWsTicket || isStopping) {
                if (!isStopping) scheduleReconnect();
                return;
            }
        }
        const ticket = pendingWsTicket;
        pendingWsTicket = null;

        // 새 연결마다 새로운 임시 ECDH 키쌍 생성 (Forward Secrecy)
        e2eeSession = null;
        e2eePeers.clear();
        e2eeKeySent.clear();
        await ensureE2eeSession();

        const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
        const wsUrl = protocol + '//' + window.location.host
            + '/signaling?role=CAMERA&ticket=' + encodeURIComponent(ticket);
        const ws = new WebSocket(wsUrl);
        signalingSocket = ws;

        ws.onopen = () => {
            if (signalingSocket !== ws) return;
            reconnectAttempt = 0;
            updateStatusBadge();
            heartbeatTimer = setInterval(() => {
                sendSignal({ type: 'ping' });
            }, 20000);
        };

        ws.onmessage = async (event) => {
            let message;
            try {
                message = JSON.parse(event.data);
            } catch (_) {
                return;
            }
            if (message.type === 'pong') return;
            if (message.type === 'session_revoked') {
                cleanupCameraSession();
                alert("다른 기기에서 원격 로그아웃되었거나 세션이 만료되었습니다.");
                window.location.href = '/login';
                return;
            }

            const viewerToken = message.fromPeerToken;
            if (!viewerToken) return;

            if (message.type === 'e2ee_key') {
                try {
                    const session = await ensureE2eeSession();
                    if (!session) return;
                    if (!e2eeKeySent.has(viewerToken)) {
                        await sendE2eePublicKey(viewerToken);
                    }
                    const peerCtx = await window.HomeEyeE2EE.derivePeerContext(session, message.jwk);
                    e2eePeers.set(viewerToken, peerCtx);
                    updateStatusBadge();
                } catch (_) {
                }
            } else if (message.type === 'viewer_ready') {
                stopRelayForViewer(viewerToken);
                await sendE2eePublicKey(viewerToken);
                await createOfferForViewer(viewerToken, false);
            } else if (message.type === 'ice_restart') {
                stopRelayForViewer(viewerToken);
                if (!e2eeKeySent.has(viewerToken)) {
                    await sendE2eePublicKey(viewerToken);
                }
                await createOfferForViewer(viewerToken, Boolean(message.forceRelay));
            } else if (message.type === 'relay_start') {
                startRelayForViewer(viewerToken);
            } else if (message.type === 'relay_stop') {
                stopRelayForViewer(viewerToken);
            } else if (message.type === 'offer') {
                const pc = peerConnections.get(viewerToken) || createPeerConnection(viewerToken, false);
                await pc.setRemoteDescription(new RTCSessionDescription(message.sdp));
                await flushPendingCandidates(viewerToken, pc);
                const answer = await pc.createAnswer();
                await pc.setLocalDescription(answer);

                sendSignal({
                    type: "answer",
                    targetPeerToken: viewerToken,
                    sdp: pc.localDescription
                });
            } else if (message.type === 'answer') {
                const pc = peerConnections.get(viewerToken);
                if (pc) {
                    await pc.setRemoteDescription(new RTCSessionDescription(message.sdp));
                    await flushPendingCandidates(viewerToken, pc);
                }
            } else if (message.type === 'candidate') {
                const pc = peerConnections.get(viewerToken);
                if (pc && pc.remoteDescription) {
                    try {
                        await pc.addIceCandidate(new RTCIceCandidate(message.candidate));
                    } catch (_) {
                    }
                } else {
                    const queue = pendingCandidates.get(viewerToken) || [];
                    queue.push(message.candidate);
                    pendingCandidates.set(viewerToken, queue);
                }
            } else if (message.type === 'viewer_disconnected') {
                closePeerConnection(viewerToken);
                stopRelayForViewer(viewerToken);
                e2eePeers.delete(viewerToken);
                e2eeKeySent.delete(viewerToken);
                updateStatusBadge();
            }
        };

        ws.onerror = () => {
            try {
                ws.close();
            } catch (_) {
            }
        };

        ws.onclose = () => {
            if (signalingSocket !== ws) return;
            clearSocketTimers();
            stopRelayLoop();
            relayViewers.clear();
            e2eePeers.clear();
            e2eeKeySent.clear();
            closeAllPeerConnections();
            if (!isStopping && currentStream) {
                scheduleReconnect();
            } else if (statusBadge) {
                statusBadge.style.display = 'none';
            }
        };
    }

    async function flushPendingCandidates(viewerToken, pc) {
        const queue = pendingCandidates.get(viewerToken);
        if (!queue || queue.length === 0) return;
        pendingCandidates.delete(viewerToken);
        for (const candidate of queue) {
            try {
                await pc.addIceCandidate(new RTCIceCandidate(candidate));
            } catch (_) {
            }
        }
    }

    // 3. 특정 뷰어용 WebRTC PeerConnection 생성 (forceRelay=true 시 TURN 중계 강제)
    function createPeerConnection(viewerToken, forceRelay) {
        closePeerConnection(viewerToken);

        const rtcConfig = {
            iceServers: iceServersConfig.iceServers,
            iceCandidatePoolSize: iceServersConfig.iceCandidatePoolSize || 4
        };
        if (forceRelay) {
            rtcConfig.iceTransportPolicy = 'relay';
        }

        const pc = new RTCPeerConnection(rtcConfig);
        peerConnections.set(viewerToken, pc);
        updateStatusBadge();

        pc.onicecandidate = (event) => {
            if (event.candidate) {
                sendSignal({
                    type: "candidate",
                    targetPeerToken: viewerToken,
                    candidate: event.candidate
                });
            }
        };

        // 뷰어로부터 수신된 오디오 트랙 처리 (DOM id에 식별자 노출 없이 Map으로 관리)
        pc.ontrack = (event) => {
            let remoteAudio = remoteAudios.get(viewerToken);
            if (!remoteAudio) {
                remoteAudio = document.createElement("audio");
                remoteAudio.autoplay = true;
                document.body.appendChild(remoteAudio);
                remoteAudios.set(viewerToken, remoteAudio);
            }
            if (remoteAudio.srcObject !== event.streams[0]) {
                remoteAudio.srcObject = event.streams[0];
            }
        };

        pc.onconnectionstatechange = () => {
            if (pc.connectionState === 'closed') {
                closePeerConnection(viewerToken);
            }
        };

        if (currentStream) {
            currentStream.getTracks().forEach(track => {
                pc.addTrack(track, currentStream);
            });
        }

        return pc;
    }

    function closePeerConnection(viewerToken) {
        const pc = peerConnections.get(viewerToken);
        if (pc) {
            pc.onconnectionstatechange = null;
            pc.close();
            peerConnections.delete(viewerToken);
        }
        pendingCandidates.delete(viewerToken);
        const remoteAudio = remoteAudios.get(viewerToken);
        if (remoteAudio) {
            remoteAudio.srcObject = null;
            remoteAudio.remove();
            remoteAudios.delete(viewerToken);
        }
        updateStatusBadge();
    }

    function closeAllPeerConnections() {
        for (const viewerToken of Array.from(peerConnections.keys())) {
            closePeerConnection(viewerToken);
        }
    }

    // 4. 특정 뷰어에게 Offer 생성 및 전송
    async function createOfferForViewer(viewerToken, forceRelay) {
        if (!currentStream) return;
        const pc = createPeerConnection(viewerToken, forceRelay);
        const offer = await pc.createOffer({ iceRestart: Boolean(forceRelay) });
        await pc.setLocalDescription(offer);

        sendSignal({
            type: "offer",
            targetPeerToken: viewerToken,
            forceRelay: Boolean(forceRelay),
            sdp: pc.localDescription
        });
    }

    // 카메라 전환 시 기존 연결된 모든 뷰어의 트랙을 끊김 없이 교체
    function replaceTracksForAllPeers(newStream) {
        const newVideoTrack = newStream.getVideoTracks()[0];
        const newAudioTrack = newStream.getAudioTracks()[0];

        peerConnections.forEach((pc) => {
            pc.getSenders().forEach((sender) => {
                if (!sender.track) return;
                if (sender.track.kind === 'video' && newVideoTrack) {
                    sender.replaceTrack(newVideoTrack);
                } else if (sender.track.kind === 'audio' && newAudioTrack) {
                    sender.replaceTrack(newAudioTrack);
                }
            });
        });
    }

    function stopTestStreamLoop() {
        if (testStreamTimer) {
            clearInterval(testStreamTimer);
            testStreamTimer = null;
        }
    }

    // =========================================================================
    // Google Drive 자동 분할 녹화 및 업로드 (Google 로그인 사용자 전용)
    // =========================================================================
    function pickSupportedRecorderMimeType() {
        if (typeof MediaRecorder === 'undefined' || typeof MediaRecorder.isTypeSupported !== 'function') {
            return '';
        }
        const candidates = [
            'video/webm;codecs=vp9,opus',
            'video/webm;codecs=vp8,opus',
            'video/webm',
            'video/mp4'
        ];
        for (const mime of candidates) {
            if (MediaRecorder.isTypeSupported(mime)) {
                return mime;
            }
        }
        return '';
    }

    function updateDriveUi() {
        if (btnToggleDriveRec) {
            if (driveRecordingEnabled && !driveAuthNeeded) {
                btnToggleDriveRec.style.display = 'flex';
                btnToggleDriveRec.classList.toggle('active', driveAutoRecordActive);
                btnToggleDriveRec.classList.toggle('paused', !driveAutoRecordActive);
                btnToggleDriveRec.title = driveAutoRecordActive
                    ? 'Google Drive 자동 녹화 중 (클릭 시 일시정지)'
                    : 'Google Drive 자동 녹화 일시정지됨 (클릭 시 재개)';
            } else {
                btnToggleDriveRec.style.display = 'none';
            }
        }

        if (!driveBadge) return;
        if (!isGoogleLogin && !driveRecordingEnabled) {
            driveBadge.style.display = 'none';
            return;
        }

        driveBadge.style.display = 'flex';
        driveBadge.className = 'drive-badge';
        driveBadge.textContent = '';

        const icon = document.createElement('i');
        if (driveAuthNeeded) {
            driveBadge.classList.add('warn');
            icon.className = 'fa-solid fa-triangle-exclamation';
            driveBadge.appendChild(icon);
            driveBadge.appendChild(document.createTextNode(' Drive 권한 연결'));
            driveBadge.title = '클릭하여 Google 계정으로 다시 로그인하고 Drive 자동 저장 권한을 허용합니다.';
            return;
        }

        if (typeof MediaRecorder === 'undefined') {
            driveBadge.classList.add('paused');
            icon.className = 'fa-brands fa-google-drive';
            driveBadge.appendChild(icon);
            driveBadge.appendChild(document.createTextNode(' 브라우저 녹화 미지원'));
            return;
        }

        if (!driveAutoRecordActive) {
            driveBadge.classList.add('paused');
            icon.className = 'fa-solid fa-pause';
            driveBadge.appendChild(icon);
            const suffix = driveSavedCount > 0 ? ` (${driveSavedCount}개 저장)` : '';
            driveBadge.appendChild(document.createTextNode(' Drive 일시정지' + suffix));
            return;
        }

        if (isUploadingDrive) {
            driveBadge.classList.add('uploading');
            icon.className = 'fa-solid fa-cloud-arrow-up fa-fade';
            driveBadge.appendChild(icon);
            const pendingText = driveUploadQueue.length > 0 ? ` (+${driveUploadQueue.length})` : '';
            driveBadge.appendChild(document.createTextNode(' Drive 저장 중...' + pendingText));
            return;
        }

        if (driveLastError) {
            driveBadge.classList.add('warn');
            icon.className = 'fa-solid fa-cloud-exclamation';
            driveBadge.appendChild(icon);
            driveBadge.appendChild(document.createTextNode(' ' + driveLastError));
            return;
        }

        icon.className = 'fa-brands fa-google-drive';
        driveBadge.appendChild(icon);
        const savedText = driveSavedCount > 0
            ? ` Drive 녹화 중 · ${driveSavedCount}개 저장`
            : ' Drive 자동 녹화 중';
        driveBadge.appendChild(document.createTextNode(savedText));
    }

    function clearDriveSegmentTimer() {
        if (driveSegmentTimer) {
            clearTimeout(driveSegmentTimer);
            driveSegmentTimer = null;
        }
    }

    function enqueueDriveUpload(blob, mimeType) {
        if (!blob || blob.size < 1024) {
            return;
        }
        // 장시간 오프라인 시 메모리 과다 점유 방지를 위해 대기열 최대 3개 유지
        if (driveUploadQueue.length >= 3) {
            driveUploadQueue.shift();
        }
        driveUploadQueue.push({ blob, mimeType, retries: 0 });
        processDriveUploadQueue();
    }

    async function processDriveUploadQueue() {
        if (isUploadingDrive || driveUploadQueue.length === 0 || driveAuthNeeded) {
            updateDriveUi();
            return;
        }

        isUploadingDrive = true;
        updateDriveUi();

        const item = driveUploadQueue.shift();
        try {
            const baseMime = (item.mimeType || 'video/webm').split(';')[0].trim().toLowerCase();
            const ext = baseMime === 'video/mp4' ? 'mp4' : 'webm';
            const formData = new FormData();
            formData.append('file', item.blob, 'recording.' + ext);

            const res = await fetch('/bff/drive/upload', {
                method: 'POST',
                body: formData
            });

            if (res.ok) {
                driveSavedCount += 1;
                driveLastError = null;
            } else {
                let code = '';
                try {
                    const errJson = await res.json();
                    code = errJson && errJson.code ? errJson.code : '';
                } catch (_) {
                }

                if (res.status === 401) {
                    driveLastError = '세션 만료';
                    stopDriveRecording(false);
                } else if (code === 'DRIVE_AUTH_REQUIRED') {
                    driveAuthNeeded = true;
                    driveLastError = null;
                    driveUploadQueue = [];
                    stopDriveRecording(false);
                } else if (item.retries < 1) {
                    item.retries += 1;
                    driveUploadQueue.unshift(item);
                    driveLastError = 'Drive 재시도 중...';
                    await new Promise(resolve => setTimeout(resolve, 3000));
                } else {
                    driveLastError = 'Drive 저장 일시 오류';
                }
            }
        } catch (_) {
            if (item.retries < 1) {
                item.retries += 1;
                driveUploadQueue.unshift(item);
                driveLastError = '네트워크 재시도 중...';
                await new Promise(resolve => setTimeout(resolve, 3000));
            } else {
                driveLastError = 'Drive 연결 오류';
            }
        } finally {
            isUploadingDrive = false;
            updateDriveUi();
            if (driveUploadQueue.length > 0 && !driveAuthNeeded) {
                processDriveUploadQueue();
            }
        }
    }

    function startNextDriveSegment() {
        clearDriveSegmentTimer();
        if (isStopping || !currentStream || !driveRecordingEnabled || !driveAutoRecordActive || driveAuthNeeded) {
            updateDriveUi();
            return;
        }
        if (typeof MediaRecorder === 'undefined') {
            updateDriveUi();
            return;
        }

        const mimeType = pickSupportedRecorderMimeType();
        const options = { videoBitsPerSecond: 1000000 };
        if (mimeType) {
            options.mimeType = mimeType;
        }

        let recorder;
        try {
            recorder = new MediaRecorder(currentStream, options);
        } catch (err) {
            try {
                recorder = new MediaRecorder(currentStream);
            } catch (fallbackErr) {
                console.warn("MediaRecorder 초기화 실패:", fallbackErr);
                driveLastError = '녹화 시작 불가';
                updateDriveUi();
                return;
            }
        }

        const chunks = [];
        const activeMimeType = recorder.mimeType || mimeType || 'video/webm';
        mediaRecorder = recorder;
        driveRestartOnStop = true;

        recorder.ondataavailable = (event) => {
            if (event.data && event.data.size > 0) {
                chunks.push(event.data);
            }
        };

        recorder.onstop = () => {
            clearDriveSegmentTimer();
            const shouldContinue = driveRestartOnStop;
            if (mediaRecorder === recorder) {
                mediaRecorder = null;
            }
            if (chunks.length > 0) {
                const blob = new Blob(chunks, { type: activeMimeType });
                enqueueDriveUpload(blob, activeMimeType);
            }
            if (shouldContinue && !isStopping && currentStream && driveRecordingEnabled && driveAutoRecordActive && !driveAuthNeeded) {
                startNextDriveSegment();
            } else {
                updateDriveUi();
            }
        };

        recorder.onerror = (event) => {
            console.warn("MediaRecorder 오류:", event);
            driveLastError = '녹화 오류';
            updateDriveUi();
        };

        try {
            recorder.start();
            driveLastError = null;
            updateDriveUi();
            // 매 세그먼트마다 독립 재생 가능한 완전한 영상 파일(헤더 포함)로 분할 저장
            driveSegmentTimer = setTimeout(() => {
                if (mediaRecorder === recorder && recorder.state === 'recording') {
                    try {
                        recorder.stop();
                    } catch (_) {
                    }
                }
            }, driveSegmentMs);
        } catch (err) {
            console.warn("MediaRecorder start 실패:", err);
            mediaRecorder = null;
        }
    }

    function startDriveRecording() {
        if (!driveRecordingEnabled || !driveAutoRecordActive || driveAuthNeeded || !currentStream || isStopping) {
            updateDriveUi();
            return;
        }
        if (mediaRecorder && mediaRecorder.state === 'recording') {
            return;
        }
        startNextDriveSegment();
    }

    function stopDriveRecording(flushCurrentSegment) {
        clearDriveSegmentTimer();
        driveRestartOnStop = false;
        const recorder = mediaRecorder;
        mediaRecorder = null;
        if (!recorder) {
            updateDriveUi();
            return;
        }
        if (!flushCurrentSegment) {
            recorder.onstop = null;
        }
        if (recorder.state !== 'inactive') {
            try {
                recorder.stop();
            } catch (_) {
            }
        }
        if (!flushCurrentSegment) {
            updateDriveUi();
        }
    }

    if (driveBadge) {
        driveBadge.addEventListener("click", () => {
            if (driveAuthNeeded) {
                window.location.href = '/oauth2/authorization/google';
            }
        });
    }

    if (btnToggleDriveRec) {
        btnToggleDriveRec.addEventListener("click", () => {
            if (!driveRecordingEnabled || driveAuthNeeded) return;
            driveAutoRecordActive = !driveAutoRecordActive;
            if (driveAutoRecordActive) {
                startDriveRecording();
            } else {
                stopDriveRecording(true);
            }
            updateDriveUi();
        });
    }

    // 확보한 스트림(실제 카메라 / 화면 공유 / 테스트 영상)을 화면 및 WebRTC에 적용
    function applyStream(newStream, badgeLabel) {
        const prevStream = currentStream;
        // 스트림 교체 전 현재 녹화 중인 세그먼트를 저장 마감
        if (mediaRecorder && mediaRecorder.state === 'recording') {
            stopDriveRecording(true);
        }

        currentStream = newStream;
        currentBadgeLabel = badgeLabel;
        videoElement.srcObject = currentStream;

        errorMessage.style.display = 'none';
        videoElement.style.display = 'block';
        updateStatusBadge();
        requestWakeLock();
        startSessionKeepAlive();

        if (peerConnections.size > 0) {
            replaceTracksForAllPeers(currentStream);
        }

        if (prevStream) {
            prevStream.getTracks().forEach(track => track.stop());
        }

        if (!signalingSocket || signalingSocket.readyState !== WebSocket.OPEN) {
            connectSignalingServer();
        }

        // Google 로그인 + Drive 연동 시 카메라 송출과 동시에 자동 녹화 시작
        startDriveRecording();
    }

    function showCameraError(title, detail) {
        videoElement.style.display = 'none';
        statusBadge.style.display = 'none';
        if (errorTitle) errorTitle.textContent = title;
        if (errorDetail) errorDetail.textContent = detail;
        if (btnScreenShare) {
            const canScreenShare = !!(navigator.mediaDevices && navigator.mediaDevices.getDisplayMedia);
            btnScreenShare.style.display = canScreenShare ? 'flex' : 'none';
        }
        errorMessage.style.display = 'flex';
    }

    function describeCameraError(err) {
        const name = err && err.name ? err.name : 'UnknownError';
        if (name === 'NotAllowedError' || name === 'PermissionDeniedError' || name === 'SecurityError') {
            return {
                title: '카메라 권한이 차단되었습니다',
                detail: '브라우저 주소창 왼쪽 설정에서 카메라를 [허용]으로 변경하거나,\nWindows [설정 > 개인 정보 및 보안 > 카메라] 권한을 확인해 주세요.\n(사내 PC 등에서 웹캠이 막혀 있다면 아래 대체 송출을 사용하세요.)'
            };
        }
        if (name === 'NotFoundError' || name === 'DevicesNotFoundError') {
            return {
                title: '연결된 카메라를 찾을 수 없습니다',
                detail: '이 기기에 사용 가능한 웹캠이 연결되어 있지 않습니다.\n아래 [PC 화면 공유] 또는 [테스트 가상 영상]으로 송출할 수 있습니다.'
            };
        }
        if (name === 'NotReadableError' || name === 'TrackStartError') {
            return {
                title: '카메라가 다른 프로그램에서 사용 중입니다',
                detail: 'Zoom, Teams 또는 다른 브라우저 탭에서 카메라를 점유 중인지 확인 후 다시 시도해 주세요.'
            };
        }
        return {
            title: '카메라를 켤 수 없습니다',
            detail: `오류 코드: ${name}\n카메라 권한 및 연결 상태를 확인하거나 아래 대체 송출 방식을 사용해 주세요.`
        };
    }

    // 6. 카메라 스트림 시작 함수 (마이크 없는 PC를 위해 audio: false 폴백까지 순차 시도)
    async function startCamera() {
        stopTestStreamLoop();

        if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
            showCameraError(
                '보안 환경(HTTPS / localhost)이 필요합니다',
                'HTTP IP 주소에서는 브라우저 보안 정책상 카메라 접근이 차단됩니다.\nPC는 localhost로 접속하거나 HTTPS를 사용해 주세요.\n(테스트가 필요하다면 아래 [테스트 가상 영상 송출]을 사용할 수 있습니다.)'
            );
            return;
        }

        const attempts = [
            {
                label: '송출 중',
                constraints: {
                    video: {
                        facingMode: useFrontCamera ? "user" : "environment",
                        width: { ideal: 1280 },
                        height: { ideal: 720 }
                    },
                    audio: true
                }
            },
            {
                label: '송출 중',
                constraints: { video: true, audio: true }
            },
            {
                label: '송출 중 (무음)',
                constraints: {
                    video: {
                        facingMode: useFrontCamera ? "user" : "environment",
                        width: { ideal: 1280 },
                        height: { ideal: 720 }
                    },
                    audio: false
                }
            },
            {
                label: '송출 중 (무음)',
                constraints: { video: true, audio: false }
            }
        ];

        let newStream = null;
        let badgeLabel = '송출 중';
        let lastError = null;

        for (const attempt of attempts) {
            try {
                newStream = await navigator.mediaDevices.getUserMedia(attempt.constraints);
                badgeLabel = attempt.label;
                break;
            } catch (err) {
                lastError = err;
                console.warn("카메라 요청 실패, 다음 폴백 시도:", attempt.constraints, err.name);
            }
        }

        if (!newStream) {
            console.error("모든 카메라 접근 시도 실패:", lastError);
            const info = describeCameraError(lastError);
            showCameraError(info.title, info.detail);
            return;
        }

        applyStream(newStream, badgeLabel);
        console.log("카메라 스트리밍 시작됨:", badgeLabel);
    }

    // 대체 송출 1: PC 화면 공유 스트림
    async function startScreenShare() {
        if (!navigator.mediaDevices || !navigator.mediaDevices.getDisplayMedia) {
            alert("현재 브라우저 환경에서는 화면 공유를 지원하지 않습니다.");
            return;
        }
        stopTestStreamLoop();
        try {
            const screenStream = await navigator.mediaDevices.getDisplayMedia({
                video: true,
                audio: false
            });
            const videoTrack = screenStream.getVideoTracks()[0];
            if (videoTrack) {
                videoTrack.onended = () => {
                    showCameraError(
                        '화면 공유가 종료되었습니다',
                        '다시 송출하려면 아래 버튼을 선택해 주세요.'
                    );
                };
            }
            applyStream(screenStream, '화면 공유 송출 중');
        } catch (err) {
            console.error("화면 공유 실패:", err);
            if (err && err.name !== 'AbortError' && err.name !== 'NotAllowedError') {
                alert("화면 공유를 시작할 수 없습니다: " + err.name);
            }
        }
    }

    // 대체 송출 2: 카메라/마이크 권한 없이 동작하는 가상 테스트 CCTV 영상 (Canvas captureStream)
    function startTestCanvasStream() {
        stopTestStreamLoop();

        const canvas = document.createElement('canvas');
        canvas.width = 640;
        canvas.height = 360;
        const ctx = canvas.getContext('2d');

        if (!ctx || typeof canvas.captureStream !== 'function') {
            alert("현재 브라우저에서는 가상 테스트 영상 송출을 지원하지 않습니다.");
            return;
        }

        let tick = 0;
        const drawFrame = () => {
            tick++;
            // 배경
            ctx.fillStyle = '#0f172a';
            ctx.fillRect(0, 0, canvas.width, canvas.height);

            // 그리드 선
            ctx.strokeStyle = 'rgba(148, 163, 184, 0.12)';
            ctx.lineWidth = 1;
            for (let x = 0; x < canvas.width; x += 40) {
                ctx.beginPath();
                ctx.moveTo(x, 0);
                ctx.lineTo(x, canvas.height);
                ctx.stroke();
            }
            for (let y = 0; y < canvas.height; y += 40) {
                ctx.beginPath();
                ctx.moveTo(0, y);
                ctx.lineTo(canvas.width, y);
                ctx.stroke();
            }

            // 움직이는 테스트 바 (실시간 송출 확인용)
            const barX = (tick * 6) % (canvas.width + 80) - 80;
            ctx.fillStyle = 'rgba(59, 130, 246, 0.35)';
            ctx.fillRect(barX, 0, 80, canvas.height);

            // 상단 REC 표시
            ctx.fillStyle = (Math.floor(tick / 8) % 2 === 0) ? '#ef4444' : '#7f1d1d';
            ctx.beginPath();
            ctx.arc(32, 32, 8, 0, Math.PI * 2);
            ctx.fill();

            ctx.fillStyle = '#ffffff';
            ctx.font = 'bold 18px sans-serif';
            ctx.fillText('TEST CAM  |  ' + deviceName, 50, 38);

            // 중앙 실시간 시각
            const now = new Date();
            const timeStr = now.toLocaleTimeString('ko-KR', { hour12: false }) + '.' + String(now.getMilliseconds()).padStart(3, '0');
            ctx.fillStyle = '#38bdf8';
            ctx.font = 'bold 44px monospace';
            ctx.textAlign = 'center';
            ctx.fillText(timeStr, canvas.width / 2, canvas.height / 2 + 10);

            ctx.fillStyle = '#94a3b8';
            ctx.font = '15px sans-serif';
            ctx.fillText('가상 테스트 영상 송출 중 (PC 카메라 권한 대체)', canvas.width / 2, canvas.height / 2 + 48);
            ctx.textAlign = 'left';
        };

        drawFrame();
        testStreamTimer = setInterval(drawFrame, 100);

        const canvasStream = canvas.captureStream(15);
        applyStream(canvasStream, '테스트 영상 송출 중');
    }

    // 대체 송출 및 재시도 버튼 이벤트
    if (btnRetryCamera) {
        btnRetryCamera.addEventListener("click", () => startCamera());
    }
    if (btnScreenShare) {
        btnScreenShare.addEventListener("click", () => startScreenShare());
    }
    if (btnTestStream) {
        btnTestStream.addEventListener("click", () => startTestCanvasStream());
    }

    // 7. 카메라 전환 버튼
    if (btnSwitchCamera) {
        btnSwitchCamera.addEventListener("click", function() {
            useFrontCamera = !useFrontCamera;
            startCamera();
        });
    }

    function cleanupCameraSession() {
        isStopping = true;
        stopDriveRecording(false);
        clearSocketTimers();
        stopSessionKeepAlive();
        stopRelayLoop();
        relayViewers.clear();
        stopTestStreamLoop();
        releaseWakeLock();
        if (currentStream) {
            currentStream.getTracks().forEach(track => track.stop());
            currentStream = null;
            videoElement.srcObject = null;
        }
        closeAllPeerConnections();
        if (signalingSocket) {
            signalingSocket.onclose = null;
            signalingSocket.close();
            signalingSocket = null;
        }
    }

    // 8. 카메라 정지 버튼
    if (btnStopCamera) {
        btnStopCamera.addEventListener("click", function() {
            cleanupCameraSession();
            window.location.href = '/';
        });
    }

    // 9. 네트워크 복구 및 화면 복귀 시 자동 재연결 / Wake Lock 재획득
    window.addEventListener("online", function() {
        if (!isStopping && currentStream && (!signalingSocket || signalingSocket.readyState !== WebSocket.OPEN)) {
            reconnectAttempt = 0;
            connectSignalingServer();
        }
    });

    document.addEventListener("visibilitychange", function() {
        if (document.visibilityState === 'visible' && !isStopping && currentStream) {
            requestWakeLock();
            if (!signalingSocket || signalingSocket.readyState !== WebSocket.OPEN) {
                reconnectAttempt = 0;
                connectSignalingServer();
            }
        }
    });

    // 10. 페이지 이탈 시 정리
    window.addEventListener("beforeunload", function() {
        cleanupCameraSession();
    });

    // 서버 세션에서 WebRTC 설정 및 기기 이름 로드 후 카메라 시작
    loadSessionConfig()
        .then((ok) => {
            if (ok) startCamera();
        })
        .catch(() => {
            startCamera();
        });
});


