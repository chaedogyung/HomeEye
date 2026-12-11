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

    let focusedPeerToken = null;
    let signalingSocket = null;
    // cameraPeerToken (암호화 토큰) -> { peerToken, deviceName, pc, pendingCandidates, localAudioStream, connected, els }
    const peers = new Map();

    let iceServersConfig = {
        iceServers: [{ urls: 'stun:stun.l.google.com:19302' }]
    };

    // 인증된 서버 세션에서 WebRTC ICE/TURN 설정 로드
    async function loadSessionConfig() {
        const res = await fetch('/bff/webrtc/config', { method: 'POST' });
        if (res.status === 401) {
            alert("로그인이 필요합니다.");
            window.location.href = '/login';
            return false;
        }
        if (res.ok) {
            const data = await res.json();
            if (Array.isArray(data.iceServers) && data.iceServers.length > 0) {
                iceServersConfig = { iceServers: data.iceServers };
            }
        }
        return true;
    }

    function sendSignal(payload) {
        if (signalingSocket && signalingSocket.readyState === WebSocket.OPEN) {
            signalingSocket.send(JSON.stringify(payload));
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

            statusBadge.className = 'status-badge connecting';
            statusBadge.innerHTML = '<i class="fa-solid fa-circle-notch fa-spin"></i> 연결 대기중';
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

        const loadingEl = document.createElement('div');
        loadingEl.className = 'card-loading';
        loadingEl.innerHTML = '<div class="loader small"></div><span>영상 연결 중...</span>';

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
        controls.appendChild(btnExpand);

        card.appendChild(video);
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
            els: { card, video, loadingEl, dotEl, stateEl, nameEl, btnMute, btnMic, btnExpand }
        };
        peers.set(peerToken, entry);

        updateLayoutAndStatus();
        return entry;
    }

    // 2. 특정 카메라용 WebRTC PeerConnection 초기화
    function initPeerConnection(peerToken, deviceName) {
        const entry = ensureCameraEntry(peerToken, deviceName);

        if (entry.pc) {
            entry.pc.close();
        }
        entry.pendingCandidates = [];

        const pc = new RTCPeerConnection(iceServersConfig);
        entry.pc = pc;

        pc.ontrack = (event) => {
            const stream = event.streams[0];
            if (stream && entry.els.video.srcObject !== stream) {
                entry.els.video.srcObject = stream;
                entry.els.video.play().catch(() => {});
            }
            entry.connected = true;
            entry.els.loadingEl.style.display = 'none';
            entry.els.dotEl.className = 'live-dot connected';
            entry.els.stateEl.textContent = 'LIVE';
            updateLayoutAndStatus();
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

        pc.onconnectionstatechange = () => {
            if (pc.connectionState === 'connected') {
                entry.connected = true;
                entry.els.loadingEl.style.display = 'none';
                entry.els.dotEl.className = 'live-dot connected';
                entry.els.stateEl.textContent = 'LIVE';
                updateLayoutAndStatus();
            } else if (pc.connectionState === 'disconnected' || pc.connectionState === 'failed') {
                entry.connected = false;
                entry.els.dotEl.className = 'live-dot error';
                entry.els.stateEl.textContent = '연결 끊김';
                updateLayoutAndStatus();
            }
        };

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

        if (entry.localAudioStream) {
            entry.localAudioStream.getTracks().forEach(t => t.stop());
        }
        if (entry.pc) {
            entry.pc.close();
        }
        entry.els.video.srcObject = null;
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
        if (!entry || !entry.pc) return;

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

    // 3. 시그널링 서버(WebSocket) 연결 (계정/기기 ID는 서버 세션·HttpOnly 쿠키로 자동 인증)
    function connectSignalingServer() {
        const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
        signalingSocket = new WebSocket(protocol + '//' + window.location.host + '/signaling?role=VIEWER');

        signalingSocket.onmessage = async (event) => {
            const message = JSON.parse(event.data);

            if (message.type === 'camera_list') {
                if (Array.isArray(message.cameras)) {
                    message.cameras.forEach(cam => {
                        if (cam.peerToken) {
                            ensureCameraEntry(cam.peerToken, cam.deviceName);
                        }
                    });
                }
                if (message.focusPeerToken && peers.has(message.focusPeerToken)) {
                    setFocusedCamera(message.focusPeerToken);
                }
                return;
            }

            const peerToken = message.fromPeerToken;
            if (!peerToken) return;

            if (message.type === 'camera_ready') {
                ensureCameraEntry(peerToken, message.deviceName);
                sendSignal({
                    type: "viewer_ready",
                    targetPeerToken: peerToken
                });
            } else if (message.type === 'offer') {
                const entry = initPeerConnection(peerToken, message.deviceName);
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
            } else if (message.type === 'camera_disconnected') {
                removeCamera(peerToken);
            }
        };

        signalingSocket.onclose = () => {
            statusBadge.className = 'status-badge disconnected';
            statusBadge.innerHTML = '<i class="fa-solid fa-circle-exclamation"></i> 서버 연결 끊김';
        };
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
            closeAllPeers();
            if (signalingSocket) signalingSocket.close();
            window.location.href = '/';
        });
    }

    // 페이지 이탈 시 정리
    window.addEventListener("beforeunload", function () {
        closeAllPeers();
        if (signalingSocket) signalingSocket.close();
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
