/**
 * HomeEye CCTV 멀티뷰 화면 스크립트 (viewer.js)
 *
 * 주요 역할:
 * 1. BFF(/bff/webrtc/config)에서 WebRTC ICE/TURN 설정 및 서버 중계 폴백 지원 여부 로드
 * 2. WebSocket 시그널링을 통해 온라인 카메라 목록 수신 및 다중 카메라 동시 모니터링
 * 3. 카메라별 WebRTC P2P 수신, 실패 시 서버 중계(Relay) 자동 폴백 및 양방향 음성 지원
 * 4. 카메라 카드 동적 생성 시 textContent/DOM API만 사용해 DOM XSS 차단
 */
document.addEventListener("DOMContentLoaded", function () {

    // 이 화면을 벗어나 메인으로 돌아갔을 때 자동 진입이 다시 일어나지 않도록 표시
    sessionStorage.setItem("skipAutoEnter", "1");

    // 1. HTML 요소 가져오기
    const cameraGrid = document.getElementById("cameraGrid");
    const infoMessage = document.getElementById("infoMessage");
    const infoText = document.getElementById("infoText");
    const loader = document.getElementById("loader");
    const statusBadge = document.getElementById("statusBadge");
    const btnDisconnect = document.getElementById("btnDisconnect");
    const btnShowAll = document.getElementById("btnShowAll");
    const btnSnapshot = document.getElementById("btnSnapshot");
    const btnFullscreen = document.getElementById("btnFullscreen");

    // 로컬 스냅샷 캡처 (서버 업로드 없이 브라우저 메모리에서 즉시 PNG 저장)
    if (btnSnapshot) {
        btnSnapshot.addEventListener("click", () => {
            const targetVideo = cameraGrid ? cameraGrid.querySelector("video") : null;
            const targetImg = cameraGrid ? cameraGrid.querySelector("img") : null;
            const canvas = document.createElement("canvas");
            if (targetVideo && targetVideo.videoWidth > 0 && targetVideo.videoHeight > 0) {
                canvas.width = targetVideo.videoWidth;
                canvas.height = targetVideo.videoHeight;
                canvas.getContext("2d").drawImage(targetVideo, 0, 0, canvas.width, canvas.height);
            } else if (targetImg && targetImg.naturalWidth > 0) {
                canvas.width = targetImg.naturalWidth;
                canvas.height = targetImg.naturalHeight;
                canvas.getContext("2d").drawImage(targetImg, 0, 0, canvas.width, canvas.height);
            } else {
                alert("캡처할 활성 CCTV 영상이 없습니다.");
                return;
            }
            const link = document.createElement("a");
            const ts = new Date().toISOString().replace(/[:.]/g, "-").slice(0, 19);
            link.download = `HomeEye_Snapshot_${ts}.png`;
            link.href = canvas.toDataURL("image/png");
            link.click();
        });
    }

    if (btnFullscreen) {
        btnFullscreen.addEventListener("click", () => {
            if (!document.fullscreenElement) {
                document.documentElement.requestFullscreen?.().catch(() => {});
            } else {
                document.exitFullscreen?.().catch(() => {});
            }
        });
    }

    let focusedPeerToken = null;
    let signalingSocket = null;
    let pendingWsTicket = null;
    let heartbeatTimer = null;
    let reconnectTimer = null;
    let sessionKeepAliveTimer = null;
    let reconnectAttempt = 0;
    let isStopping = false;
    let relaySupported = true;
    let e2eeSession = null;

    // cameraPeerToken (암호화 토큰) -> { peerToken, deviceName, pc, pendingCandidates, localAudioStream, connected, mode, retryStage, connectTimer, e2eeCtx, e2eeKeySent, lastRelayObjectUrl, els }
    const peers = new Map();

    let iceServersConfig = {
        iceServers: [
            { urls: 'stun:stun.l.google.com:19302' },
            { urls: 'stun:stun1.l.google.com:19302' }
        ],
        iceCandidatePoolSize: 4
    };

    // 인증된 서버 세션에서 WebRTC ICE/TURN 설정, 1회용 wsTicket 및 서버 중계 폴백 지원 여부 로드
    async function loadSessionConfig() {
        const res = await fetch('/bff/webrtc/config', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ role: 'VIEWER' })
        });
        if (res.status === 401) {
            isStopping = true;
            alert("로그인이 필요합니다.");
            window.location.href = '/login';
            return false;
        }
        if (res.status === 403) {
            isStopping = true;
            let msg = "뷰어로 등록된 기기에서만 CCTV 화면을 시청할 수 있습니다.";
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
            if (typeof data.relaySupported === 'boolean') {
                relaySupported = data.relaySupported;
            }
            if (data.wsTicket) {
                pendingWsTicket = data.wsTicket;
            }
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

    async function sendE2eePublicKey(entry) {
        if (!entry) return;
        const session = await ensureE2eeSession();
        if (!session) return;
        entry.e2eeKeySent = true;
        sendSignal({
            type: 'e2ee_key',
            targetPeerToken: entry.peerToken,
            jwk: session.publicJwk
        });
    }

    function startSessionKeepAlive() {
        if (sessionKeepAliveTimer) return;
        sessionKeepAliveTimer = setInterval(async () => {
            if (isStopping) return;
            try {
                const res = await fetch('/bff/session/keepalive', { method: 'POST' });
                if (res.status === 401) {
                    cleanupViewerSession();
                    alert("로그인 세션이 만료되었거나 원격 로그아웃되었습니다.");
                    window.location.href = '/login';
                }
            } catch (_) {
            }
        }, 5 * 60 * 1000);
    }

    function stopSessionKeepAlive() {
        if (sessionKeepAliveTimer) {
            clearInterval(sessionKeepAliveTimer);
            sessionKeepAliveTimer = null;
        }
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

    // 그리드 레이아웃 및 상단 상태 뱃지 갱신
    function updateLayoutAndStatus() {
        const total = peers.size;
        let connectedCount = 0;
        peers.forEach(p => {
            if (p.connected) connectedCount++;
        });

        if (total === 0) {
            cameraGrid.style.display = 'none';
            infoMessage.style.display = 'flex';
            loader.style.display = 'block';
            infoText.textContent = "CCTV 카메라 연결을 기다리는 중...";
            setFocusedCamera(null);

            if (signalingSocket && signalingSocket.readyState === WebSocket.OPEN) {
                statusBadge.className = 'status-badge connecting';
                statusBadge.innerHTML = '<i class="fa-solid fa-circle-notch fa-spin"></i> 연결 대기중';
            }
            return;
        }

        infoMessage.style.display = 'none';
        cameraGrid.style.display = 'grid';
        cameraGrid.dataset.count = total <= 4 ? String(total) : 'many';

        if (focusedPeerToken && !peers.has(focusedPeerToken)) {
            setFocusedCamera(null);
        }

        if (connectedCount > 0) {
            statusBadge.className = 'status-badge';
            statusBadge.innerHTML = `<i class="fa-solid fa-circle"></i> ${connectedCount}대 실시간 연결`;
        } else {
            statusBadge.className = 'status-badge connecting';
            statusBadge.innerHTML = `<i class="fa-solid fa-circle-notch fa-spin"></i> ${total}대 연결 중`;
        }
    }

    function setFocusedCamera(peerToken) {
        focusedPeerToken = peerToken;
        peers.forEach((peer, token) => {
            const isFocused = token === focusedPeerToken;
            peer.els.card.classList.toggle('focused', isFocused);
            peer.els.btnExpand.innerHTML = isFocused
                ? '<i class="fa-solid fa-compress"></i>'
                : '<i class="fa-solid fa-expand"></i>';
            peer.els.btnExpand.title = isFocused ? '분할 화면으로 돌아가기' : '전체 화면으로 확대';
        });

        if (focusedPeerToken) {
            cameraGrid.classList.add('focused-mode');
            if (btnShowAll) btnShowAll.style.display = 'flex';
        } else {
            cameraGrid.classList.remove('focused-mode');
            if (btnShowAll) btnShowAll.style.display = 'none';
        }
    }

    function clearConnectTimer(entry) {
        if (entry && entry.connectTimer) {
            clearTimeout(entry.connectTimer);
            entry.connectTimer = null;
        }
    }

    function showCardLoading(entry, messageText, stateLabel) {
        entry.connected = false;
        entry.els.loadingText.textContent = messageText;
        entry.els.loadingEl.style.display = 'flex';
        entry.els.dotEl.className = 'live-dot';
        entry.els.stateEl.textContent = stateLabel || '연결 중';
        updateLayoutAndStatus();
    }

    function formatLiveStateLabel(entry) {
        const base = entry.mode === 'server-relay'
            ? 'LIVE · E2EE 중계'
            : (entry.mode === 'turn-relay' ? 'LIVE · TURN' : 'LIVE');
        if (entry.e2eeCtx && entry.e2eeCtx.sasCode) {
            return `${base} · 🔒 ${entry.e2eeCtx.sasCode}`;
        }
        return base;
    }

    function markWebRtcConnected(entry) {
        if (!entry || entry.mode === 'server-relay') return;
        clearConnectTimer(entry);
        entry.connected = true;
        entry.els.relayImg.style.display = 'none';
        entry.els.video.style.display = 'block';
        entry.els.loadingEl.style.display = 'none';
        entry.els.dotEl.className = 'live-dot connected';
        entry.els.stateEl.textContent = formatLiveStateLabel(entry);
        updateLayoutAndStatus();
    }

    function escalateConnectionFallback(entry) {
        if (!entry || !peers.has(entry.peerToken) || entry.connected) return;
        clearConnectTimer(entry);

        // 1단계 실패(집 Wi-Fi <-> 외부 LTE/5G 직접 연결 실패) -> TURN 중계 강제 재시도
        if (entry.retryStage === 0) {
            entry.retryStage = 1;
            entry.mode = 'turn-relay';
            if (entry.pc) {
                entry.pc.onconnectionstatechange = null;
                entry.pc.oniceconnectionstatechange = null;
                entry.pc.close();
                entry.pc = null;
            }
            showCardLoading(entry, '외부망 중계(TURN)로 재연결 중...', 'TURN 재연결');
            sendSignal({
                type: 'ice_restart',
                targetPeerToken: entry.peerToken,
                forceRelay: true
            });
            entry.connectTimer = setTimeout(() => {
                escalateConnectionFallback(entry);
            }, 7000);
            return;
        }

        // 2단계 실패(엄격한 통신사 CGNAT/방화벽 또는 외부 TURN 장애) -> 서버 WebSocket 중계 자동 전환
        if (entry.retryStage === 1 && relaySupported) {
            entry.retryStage = 2;
            entry.mode = 'server-relay';
            if (entry.pc) {
                entry.pc.onconnectionstatechange = null;
                entry.pc.oniceconnectionstatechange = null;
                entry.pc.close();
                entry.pc = null;
            }
            entry.els.video.srcObject = null;
            showCardLoading(entry, '서버 중계 모드로 전환 중...', '서버 중계');
            sendSignal({
                type: 'relay_start',
                targetPeerToken: entry.peerToken
            });
            return;
        }

        entry.connected = false;
        entry.els.dotEl.className = 'live-dot error';
        entry.els.stateEl.textContent = '연결 끊김';
        updateLayoutAndStatus();
    }

    function manualReconnectCamera(peerToken) {
        const entry = peers.get(peerToken);
        if (!entry) return;
        clearConnectTimer(entry);

        if (entry.mode === 'server-relay') {
            sendSignal({ type: 'relay_stop', targetPeerToken: peerToken });
        }
        if (entry.pc) {
            entry.pc.onconnectionstatechange = null;
            entry.pc.oniceconnectionstatechange = null;
            entry.pc.close();
            entry.pc = null;
        }
        entry.els.video.srcObject = null;
        entry.els.relayImg.style.display = 'none';
        entry.els.video.style.display = 'block';
        entry.retryStage = 0;
        entry.mode = 'webrtc';
        showCardLoading(entry, '영상 다시 연결 중...', '재연결 중');

        sendSignal({
            type: 'ice_restart',
            targetPeerToken: peerToken,
            forceRelay: false
        });
        entry.connectTimer = setTimeout(() => {
            escalateConnectionFallback(entry);
        }, 7000);
    }

    // 카메라 카드 DOM 생성 또는 기존 엔트리 반환 (DOM 속성에 식별자 미노출)
    function ensureCameraEntry(peerToken, deviceName) {
        let entry = peers.get(peerToken);
        if (entry) {
            if (deviceName && deviceName !== entry.deviceName) {
                entry.deviceName = deviceName;
                entry.els.nameEl.textContent = deviceName;
            }
            return entry;
        }

        const displayName = deviceName || "카메라";

        const card = document.createElement('div');
        card.className = 'camera-card';

        const video = document.createElement('video');
        video.autoplay = true;
        video.playsInline = true;
        // 다중 자동재생 차단 및 하울링 방지를 위해 기본 음소거
        video.muted = true;

        const relayImg = document.createElement('img');
        relayImg.className = 'relay-feed';
        relayImg.alt = displayName;
        relayImg.referrerPolicy = 'no-referrer';

        if (window.HomeEyeE2EE && typeof window.HomeEyeE2EE.protectMediaElement === 'function') {
            window.HomeEyeE2EE.protectMediaElement(video);
            window.HomeEyeE2EE.protectMediaElement(relayImg);
        }

        const loadingEl = document.createElement('div');
        loadingEl.className = 'card-loading';
        const loadingSpinner = document.createElement('div');
        loadingSpinner.className = 'loader small';
        const loadingText = document.createElement('span');
        loadingText.textContent = '영상 연결 중...';
        loadingEl.appendChild(loadingSpinner);
        loadingEl.appendChild(loadingText);

        const header = document.createElement('div');
        header.className = 'card-header';

        const label = document.createElement('div');
        label.className = 'camera-label';

        const dotEl = document.createElement('span');
        dotEl.className = 'live-dot';

        const nameEl = document.createElement('span');
        nameEl.textContent = displayName;

        label.appendChild(dotEl);
        label.appendChild(nameEl);

        const stateEl = document.createElement('span');
        stateEl.className = 'card-state-text';
        stateEl.textContent = '연결 중';

        header.appendChild(label);
        header.appendChild(stateEl);

        const controls = document.createElement('div');
        controls.className = 'card-controls';

        // 스피커(음소거 해제/설정) 버튼
        const btnMute = document.createElement('button');
        btnMute.className = 'card-icon-btn';
        btnMute.title = '소리 켜기';
        btnMute.innerHTML = '<i class="fa-solid fa-volume-xmark"></i>';
        btnMute.addEventListener('click', () => {
            video.muted = !video.muted;
            if (video.muted) {
                btnMute.innerHTML = '<i class="fa-solid fa-volume-xmark"></i>';
                btnMute.title = '소리 켜기';
                btnMute.classList.remove('active');
            } else {
                btnMute.innerHTML = '<i class="fa-solid fa-volume-high"></i>';
                btnMute.title = '음소거';
                btnMute.classList.add('active');
                video.play().catch(() => {});
            }
        });

        // 양방향 마이크 버튼 (이 카메라에만 음성 전송)
        const btnMic = document.createElement('button');
        btnMic.className = 'card-icon-btn';
        btnMic.title = '이 카메라에 말하기';
        btnMic.innerHTML = '<i class="fa-solid fa-microphone-slash"></i>';
        btnMic.addEventListener('click', () => toggleMicForCamera(peerToken));

        // 재연결 버튼 (WebRTC 재시도)
        const btnReconnect = document.createElement('button');
        btnReconnect.className = 'card-icon-btn';
        btnReconnect.title = '연결 새로고침 (WebRTC 재시도)';
        btnReconnect.innerHTML = '<i class="fa-solid fa-rotate-right"></i>';
        btnReconnect.addEventListener('click', () => manualReconnectCamera(peerToken));

        // 확대/분할 전환 버튼
        const btnExpand = document.createElement('button');
        btnExpand.className = 'card-icon-btn';
        btnExpand.title = '전체 화면으로 확대';
        btnExpand.innerHTML = '<i class="fa-solid fa-expand"></i>';
        btnExpand.addEventListener('click', () => {
            if (focusedPeerToken === peerToken) {
                setFocusedCamera(null);
            } else {
                setFocusedCamera(peerToken);
            }
        });

        controls.appendChild(btnMute);
        controls.appendChild(btnMic);
        controls.appendChild(btnReconnect);
        controls.appendChild(btnExpand);

        card.appendChild(video);
        card.appendChild(relayImg);
        card.appendChild(loadingEl);
        card.appendChild(header);
        card.appendChild(controls);

        cameraGrid.appendChild(card);

        entry = {
            peerToken: peerToken,
            deviceName: displayName,
            pc: null,
            pendingCandidates: [],
            localAudioStream: null,
            connected: false,
            mode: 'webrtc',
            retryStage: 0,
            connectTimer: null,
            e2eeCtx: null,
            e2eeKeySent: false,
            lastRelayObjectUrl: null,
            els: { card, video, relayImg, loadingEl, loadingText, dotEl, stateEl, nameEl, btnMute, btnMic, btnReconnect, btnExpand }
        };

        video.addEventListener('playing', () => {
            if (entry.els.video.srcObject && entry.mode !== 'server-relay') {
                markWebRtcConnected(entry);
            }
        });
        video.addEventListener('loadeddata', () => {
            if (entry.els.video.srcObject && entry.mode !== 'server-relay' && entry.pc &&
                (entry.pc.iceConnectionState === 'connected' || entry.pc.iceConnectionState === 'completed' || entry.pc.connectionState === 'connected')) {
                markWebRtcConnected(entry);
            }
        });

        peers.set(peerToken, entry);

        updateLayoutAndStatus();
        return entry;
    }

    // 2. 특정 카메라용 WebRTC PeerConnection 초기화
    function initPeerConnection(peerToken, deviceName, forceRelay) {
        const entry = ensureCameraEntry(peerToken, deviceName);
        clearConnectTimer(entry);

        if (entry.pc) {
            entry.pc.onconnectionstatechange = null;
            entry.pc.oniceconnectionstatechange = null;
            entry.pc.close();
        }
        entry.pendingCandidates = [];
        entry.mode = forceRelay ? 'turn-relay' : 'webrtc';
        entry.retryStage = forceRelay ? 1 : 0;
        entry.els.relayImg.style.display = 'none';
        entry.els.video.style.display = 'block';
        showCardLoading(
            entry,
            forceRelay ? '외부망 중계(TURN) 연결 중...' : '영상 연결 중...',
            forceRelay ? 'TURN 연결 중' : '연결 중'
        );

        const rtcConfig = {
            iceServers: iceServersConfig.iceServers,
            iceCandidatePoolSize: iceServersConfig.iceCandidatePoolSize || 4
        };
        if (forceRelay) {
            rtcConfig.iceTransportPolicy = 'relay';
        }

        const pc = new RTCPeerConnection(rtcConfig);
        entry.pc = pc;

        pc.ontrack = (event) => {
            const stream = event.streams[0];
            if (stream && entry.els.video.srcObject !== stream) {
                entry.els.video.srcObject = stream;
                entry.els.video.play().catch(() => {});
            }
        };

        pc.onicecandidate = (event) => {
            if (event.candidate) {
                sendSignal({
                    type: "candidate",
                    targetPeerToken: peerToken,
                    candidate: event.candidate
                });
            }
        };

        const handleConnected = () => {
            if (entry.pc !== pc) return;
            markWebRtcConnected(entry);
        };

        const handleFailed = () => {
            if (entry.pc !== pc || entry.mode === 'server-relay') return;
            entry.connected = false;
            escalateConnectionFallback(entry);
        };

        const handleDisconnected = () => {
            if (entry.pc !== pc || entry.mode === 'server-relay') return;
            entry.connected = false;
            entry.els.dotEl.className = 'live-dot';
            entry.els.stateEl.textContent = '신호 불안정';
            updateLayoutAndStatus();
            clearConnectTimer(entry);
            entry.connectTimer = setTimeout(() => {
                if (entry.pc === pc && !entry.connected) {
                    escalateConnectionFallback(entry);
                }
            }, 3000);
        };

        pc.oniceconnectionstatechange = () => {
            if (entry.pc !== pc) return;
            if (pc.iceConnectionState === 'connected' || pc.iceConnectionState === 'completed') {
                handleConnected();
            } else if (pc.iceConnectionState === 'failed') {
                handleFailed();
            } else if (pc.iceConnectionState === 'disconnected') {
                handleDisconnected();
            }
        };

        pc.onconnectionstatechange = () => {
            if (entry.pc !== pc) return;
            if (pc.connectionState === 'connected') {
                handleConnected();
            } else if (pc.connectionState === 'failed') {
                handleFailed();
            } else if (pc.connectionState === 'disconnected') {
                handleDisconnected();
            }
        };

        // 7초 내에 영상 연결이 성립되지 않으면 자동으로 다음 단계(TURN 강제 -> 서버 중계)로 폴백
        entry.connectTimer = setTimeout(() => {
            if (entry.pc === pc && !entry.connected) {
                escalateConnectionFallback(entry);
            }
        }, 7000);

        return entry;
    }

    async function flushPendingCandidates(entry) {
        if (!entry || !entry.pc || entry.pendingCandidates.length === 0) return;
        const queue = entry.pendingCandidates.splice(0);
        for (const candidate of queue) {
            try {
                await entry.pc.addIceCandidate(new RTCIceCandidate(candidate));
            } catch (_) {
            }
        }
    }

    function removeCamera(peerToken) {
        const entry = peers.get(peerToken);
        if (!entry) return;

        clearConnectTimer(entry);
        if (entry.mode === 'server-relay') {
            sendSignal({ type: 'relay_stop', targetPeerToken: peerToken });
        }
        if (entry.localAudioStream) {
            entry.localAudioStream.getTracks().forEach(t => t.stop());
        }
        if (entry.pc) {
            entry.pc.onconnectionstatechange = null;
            entry.pc.oniceconnectionstatechange = null;
            entry.pc.close();
        }
        entry.els.video.srcObject = null;
        entry.els.relayImg.src = '';
        if (entry.lastRelayObjectUrl) {
            URL.revokeObjectURL(entry.lastRelayObjectUrl);
            entry.lastRelayObjectUrl = null;
        }
        entry.e2eeCtx = null;
        entry.els.card.remove();
        peers.delete(peerToken);

        updateLayoutAndStatus();
    }

    function closeAllPeers() {
        for (const peerToken of Array.from(peers.keys())) {
            removeCamera(peerToken);
        }
    }

    // 특정 카메라와의 양방향 마이크 토글
    async function toggleMicForCamera(peerToken) {
        const entry = peers.get(peerToken);
        if (!entry) return;
        if (entry.mode === 'server-relay' || !entry.pc) {
            alert("서버 중계 모드에서는 영상만 수신됩니다. 양방향 음성을 사용하려면 새로고침 버튼으로 WebRTC 연결을 시도해 주세요.");
            return;
        }

        if (!entry.localAudioStream) {
            if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
                alert("현재 환경(HTTP)에서는 보안 정책상 마이크를 사용할 수 없습니다.");
                return;
            }
            try {
                entry.localAudioStream = await navigator.mediaDevices.getUserMedia({ audio: true });
                const audioTrack = entry.localAudioStream.getAudioTracks()[0];
                entry.pc.addTrack(audioTrack, entry.localAudioStream);

                entry.els.btnMic.innerHTML = '<i class="fa-solid fa-microphone"></i>';
                entry.els.btnMic.classList.add('active');
                entry.els.btnMic.title = '마이크 끄기';

                const offer = await entry.pc.createOffer();
                await entry.pc.setLocalDescription(offer);
                sendSignal({
                    type: "offer",
                    targetPeerToken: peerToken,
                    sdp: entry.pc.localDescription
                });
            } catch (_) {
                alert("마이크를 사용할 수 없거나 권한이 거부되었습니다.");
            }
        } else {
            const audioTrack = entry.localAudioStream.getAudioTracks()[0];
            audioTrack.enabled = !audioTrack.enabled;
            if (audioTrack.enabled) {
                entry.els.btnMic.innerHTML = '<i class="fa-solid fa-microphone"></i>';
                entry.els.btnMic.classList.add('active');
                entry.els.btnMic.title = '마이크 끄기';
            } else {
                entry.els.btnMic.innerHTML = '<i class="fa-solid fa-microphone-slash"></i>';
                entry.els.btnMic.classList.remove('active');
                entry.els.btnMic.title = '이 카메라에 말하기';
            }
        }
    }

    function scheduleReconnect() {
        if (isStopping || reconnectTimer) return;
        const delay = Math.min(10000, 1500 * Math.pow(2, reconnectAttempt));
        reconnectAttempt = Math.min(reconnectAttempt + 1, 5);

        statusBadge.className = 'status-badge connecting';
        statusBadge.innerHTML = '<i class="fa-solid fa-circle-notch fa-spin"></i> 서버 재연결 중...';

        reconnectTimer = setTimeout(async () => {
            reconnectTimer = null;
            if (isStopping) return;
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

    // 3. 시그널링 서버(WebSocket) 연결 (1회용 wsTicket + 서버 세션 + HttpOnly 쿠키 + Origin 검증)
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
        await ensureE2eeSession();
        startSessionKeepAlive();

        const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
        const wsUrl = protocol + '//' + window.location.host
            + '/signaling?role=VIEWER&ticket=' + encodeURIComponent(ticket);
        const ws = new WebSocket(wsUrl);
        signalingSocket = ws;

        ws.onopen = () => {
            if (signalingSocket !== ws) return;
            reconnectAttempt = 0;
            updateLayoutAndStatus();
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
                cleanupViewerSession();
                alert("다른 기기에서 원격 로그아웃되었거나 세션이 만료되었습니다.");
                window.location.href = '/login';
                return;
            }

            if (message.type === 'camera_list') {
                if (Array.isArray(message.cameras)) {
                    for (const cam of message.cameras) {
                        if (cam.peerToken) {
                            const entry = ensureCameraEntry(cam.peerToken, cam.deviceName);
                            await sendE2eePublicKey(entry);
                            // 카메라가 offer를 보내기 전까지 8초 내 미응답 시 폴백 유도
                            if (!entry.pc && !entry.connectTimer) {
                                entry.connectTimer = setTimeout(() => {
                                    if (!entry.connected) {
                                        escalateConnectionFallback(entry);
                                    }
                                }, 8000);
                            }
                        }
                    }
                }
                if (message.focusPeerToken && peers.has(message.focusPeerToken)) {
                    setFocusedCamera(message.focusPeerToken);
                }
                return;
            }

            const peerToken = message.fromPeerToken;
            if (!peerToken) return;

            if (message.type === 'e2ee_key') {
                const entry = ensureCameraEntry(peerToken, message.deviceName);
                try {
                    const session = await ensureE2eeSession();
                    if (!session) return;
                    if (!entry.e2eeKeySent) {
                        await sendE2eePublicKey(entry);
                    }
                    entry.e2eeCtx = await window.HomeEyeE2EE.derivePeerContext(session, message.jwk);
                    if (entry.connected) {
                        entry.els.stateEl.textContent = formatLiveStateLabel(entry);
                    }
                } catch (_) {
                }
            } else if (message.type === 'camera_ready') {
                const entry = ensureCameraEntry(peerToken, message.deviceName);
                await sendE2eePublicKey(entry);
                sendSignal({
                    type: "viewer_ready",
                    targetPeerToken: peerToken
                });
            } else if (message.type === 'offer') {
                const entry = initPeerConnection(peerToken, message.deviceName, Boolean(message.forceRelay));
                if (!entry.e2eeKeySent) {
                    await sendE2eePublicKey(entry);
                }
                await entry.pc.setRemoteDescription(new RTCSessionDescription(message.sdp));
                await flushPendingCandidates(entry);

                const answer = await entry.pc.createAnswer();
                await entry.pc.setLocalDescription(answer);

                sendSignal({
                    type: "answer",
                    targetPeerToken: peerToken,
                    sdp: entry.pc.localDescription
                });
            } else if (message.type === 'answer') {
                const entry = peers.get(peerToken);
                if (entry && entry.pc) {
                    await entry.pc.setRemoteDescription(new RTCSessionDescription(message.sdp));
                    await flushPendingCandidates(entry);
                }
            } else if (message.type === 'candidate') {
                const entry = peers.get(peerToken);
                if (entry && entry.pc && entry.pc.remoteDescription) {
                    try {
                        await entry.pc.addIceCandidate(new RTCIceCandidate(message.candidate));
                    } catch (_) {
                    }
                } else if (entry) {
                    entry.pendingCandidates.push(message.candidate);
                }
            } else if (message.type === 'relay_frame_e2ee') {
                const entry = peers.get(peerToken);
                if (!entry || entry.mode !== 'server-relay' || !entry.e2eeCtx || !window.HomeEyeE2EE) {
                    return;
                }
                // 복호화 중 새 프레임이 도착하면 오래된 중간 프레임은 덮어써서 지연(lag) 누적을 방지
                entry.pendingRelayFrame = {
                    iv: message.iv,
                    seq: message.seq,
                    ct: message.ct
                };
                if (entry.isDecryptingRelay) {
                    return;
                }
                entry.isDecryptingRelay = true;
                try {
                    while (entry.pendingRelayFrame && peers.get(peerToken) === entry && entry.mode === 'server-relay') {
                        const frame = entry.pendingRelayFrame;
                        entry.pendingRelayFrame = null;

                        const plainBuffer = await window.HomeEyeE2EE.decryptFrame(
                            entry.e2eeCtx,
                            frame.iv,
                            frame.seq,
                            frame.ct
                        );
                        if (!plainBuffer) {
                            continue; // 복호화 실패·위변조·재전송 프레임 즉시 폐기
                        }
                        const header = new Uint8Array(plainBuffer, 0, Math.min(12, plainBuffer.byteLength));
                        const isWebp = header.length >= 12
                            && header[0] === 0x52 && header[1] === 0x49 && header[2] === 0x46 && header[3] === 0x46
                            && header[8] === 0x57 && header[9] === 0x45 && header[10] === 0x42 && header[11] === 0x50;
                        const blob = new Blob([plainBuffer], { type: isWebp ? 'image/webp' : 'image/jpeg' });
                        const objectUrl = URL.createObjectURL(blob);
                        const prevUrl = entry.lastRelayObjectUrl;
                        entry.lastRelayObjectUrl = objectUrl;

                        clearConnectTimer(entry);
                        entry.els.relayImg.src = objectUrl;
                        if (prevUrl) {
                            URL.revokeObjectURL(prevUrl);
                        }
                        entry.els.relayImg.style.display = 'block';
                        entry.els.video.style.display = 'none';
                        entry.els.loadingEl.style.display = 'none';
                        entry.els.dotEl.className = 'live-dot connected';
                        entry.els.stateEl.textContent = formatLiveStateLabel(entry);
                        if (!entry.connected) {
                            entry.connected = true;
                            updateLayoutAndStatus();
                        }
                    }
                } finally {
                    entry.isDecryptingRelay = false;
                }
            } else if (message.type === 'camera_disconnected') {
                removeCamera(peerToken);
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
            closeAllPeers();
            if (!isStopping) {
                scheduleReconnect();
            } else {
                statusBadge.className = 'status-badge disconnected';
                statusBadge.innerHTML = '<i class="fa-solid fa-circle-exclamation"></i> 서버 연결 끊김';
            }
        };
    }

    function cleanupViewerSession() {
        isStopping = true;
        clearSocketTimers();
        stopSessionKeepAlive();
        closeAllPeers();
        if (signalingSocket) {
            signalingSocket.onclose = null;
            signalingSocket.close();
            signalingSocket = null;
        }
    }

    // 4. 전체 분할 보기 버튼
    if (btnShowAll) {
        btnShowAll.addEventListener("click", () => {
            setFocusedCamera(null);
        });
    }

    // 5. 전체 종료 버튼
    if (btnDisconnect) {
        btnDisconnect.addEventListener("click", function () {
            cleanupViewerSession();
            window.location.href = '/';
        });
    }

    // 외부망 이동(Wi-Fi <-> LTE/5G 전환) 및 화면 복귀 시 자동 재연결
    window.addEventListener("online", function () {
        if (!isStopping && (!signalingSocket || signalingSocket.readyState !== WebSocket.OPEN)) {
            reconnectAttempt = 0;
            connectSignalingServer();
        }
    });

    document.addEventListener("visibilitychange", function () {
        if (document.visibilityState === 'visible' && !isStopping) {
            if (!signalingSocket || signalingSocket.readyState !== WebSocket.OPEN) {
                reconnectAttempt = 0;
                connectSignalingServer();
            }
        }
    });

    // 페이지 이탈 시 정리
    window.addEventListener("beforeunload", function () {
        cleanupViewerSession();
    });

    // 서버 세션에서 WebRTC 설정 로드 후 시그널링 연결
    loadSessionConfig()
        .then((ok) => {
            if (ok) connectSignalingServer();
        })
        .catch(() => {
            connectSignalingServer();
        });
});
